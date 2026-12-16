//! Local plugin host. A plugin is an app-private `cdylib` exposing the
//! versioned `uu_plugin_v1` or `uu_plugin_v2` C ABI; this crate is the only
//! place that `dlopen`s it, so the Kotlin layer never links native code directly.

use archive_plugin_api::{
    UuPluginHostV2, UuPluginV1, UuPluginV2, UU_PLUGIN_ABI_V1, UU_PLUGIN_ABI_V2,
    UU_PLUGIN_CAP_EXTRACT, UU_PLUGIN_CAP_LIST, UU_PLUGIN_CAP_PACK, UU_PLUGIN_CAP_PROGRESS,
};
use jni::objects::{JClass, JString};
use jni::sys::{jlong, jstring};
use jni::JNIEnv;
use libloading::{Library, Symbol};
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

struct Entry {
    _library: Library,
    version: u32,
    v1: *const UuPluginV1,
    v2: *const UuPluginV2,
    capabilities: u32,
}
// The plugin ABI struct lives in the loaded library and is immutable. The
// host only calls its function pointers while holding an Arc, so the pointers
// outlive every call.
unsafe impl Send for Entry {}
unsafe impl Sync for Entry {}

fn cache() -> &'static Mutex<HashMap<String, Arc<Entry>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, Arc<Entry>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn progress_name() -> &'static Mutex<String> {
    static NAME: OnceLock<Mutex<String>> = OnceLock::new();
    NAME.get_or_init(|| Mutex::new(String::new()))
}

static PROGRESS_COUNT: AtomicU64 = AtomicU64::new(0);
static PROGRESS_TOTAL: AtomicU64 = AtomicU64::new(0);
static CANCELLED: AtomicBool = AtomicBool::new(false);
static ACTIVE: AtomicBool = AtomicBool::new(false);
// One plugin call at a time in this host library: progress/cancel are a single
// global slot (same rule as every other native library's progress store) and
// the host callback table has a stable lifetime for the duration of a call.
static CALL_LOCK: Mutex<()> = Mutex::new(());
const MAX_HOST_NAME_CHARS: usize = 512;

fn reset_progress() {
    PROGRESS_COUNT.store(0, Ordering::Relaxed);
    PROGRESS_TOTAL.store(0, Ordering::Relaxed);
    CANCELLED.store(false, Ordering::Relaxed);
    if let Ok(mut name) = progress_name().lock() { name.clear(); }
}

extern "C" fn host_progress(_context: *mut c_void, done: u64, total: u64) {
    if !ACTIVE.load(Ordering::Relaxed) { return; }
    PROGRESS_COUNT.store(done, Ordering::Relaxed);
    PROGRESS_TOTAL.store(total, Ordering::Relaxed);
}

extern "C" fn host_set_name(_context: *mut c_void, value: *const c_char) {
    if !ACTIVE.load(Ordering::Relaxed) { return; }
    let raw = if value.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(value) }.to_string_lossy().to_string()
    };
    let name: String = raw.chars()
        .filter(|c| !c.is_control())
        .take(MAX_HOST_NAME_CHARS)
        .collect();
    if let Ok(mut slot) = progress_name().lock() { *slot = name; }
}

extern "C" fn host_cancelled(_context: *mut c_void) -> u8 {
    if ACTIVE.load(Ordering::Relaxed) && CANCELLED.load(Ordering::Relaxed) { 1 } else { 0 }
}

struct HostHolder(UuPluginHostV2);
unsafe impl Sync for HostHolder {}

// Static host table: a buggy or hostile plugin cannot hold a dangling pointer
// to a stack-allocated callback table after the call returns. Callbacks are
// inert unless ACTIVE is set for this host's single serialized call.
static HOST_V2: HostHolder = HostHolder(UuPluginHostV2 {
    abi_version: UU_PLUGIN_ABI_V2,
    context: std::ptr::null_mut(),
    progress: Some(host_progress),
    set_name: Some(host_set_name),
    is_cancelled: Some(host_cancelled),
});

struct ActiveGuard;
impl Drop for ActiveGuard {
    fn drop(&mut self) {
        ACTIVE.store(false, Ordering::Relaxed);
    }
}

fn guarded<T: Send + 'static>(f: impl FnOnce() -> Result<T, String> + Send + 'static) -> Result<T, String> {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(_) => Err("plugin host panicked".to_string()),
    }
}

fn validate_caps(capabilities: u32, version: u32, list: bool, extract: bool, pack: bool) -> Result<(), String> {
    let known = UU_PLUGIN_CAP_LIST | UU_PLUGIN_CAP_EXTRACT | UU_PLUGIN_CAP_PACK | UU_PLUGIN_CAP_PROGRESS;
    if capabilities & !known != 0 {
        return Err("plugin declares unknown capabilities".to_string());
    }
    if capabilities & UU_PLUGIN_CAP_PROGRESS != 0 && version < UU_PLUGIN_ABI_V2 {
        return Err("progress capability requires plugin ABI 2".to_string());
    }
    if (capabilities & UU_PLUGIN_CAP_LIST != 0) != list ||
        (capabilities & UU_PLUGIN_CAP_EXTRACT != 0) != extract ||
        (capabilities & UU_PLUGIN_CAP_PACK != 0) != pack {
        return Err("plugin capabilities do not match function pointers".to_string());
    }
    Ok(())
}

fn load(path: &str) -> Result<Arc<Entry>, String> {
    let key = std::fs::canonicalize(path)
        .map_err(|e| format!("plugin path: {e}"))?
        .to_string_lossy()
        .to_string();
    let mut cache = cache().lock().unwrap_or_else(|e| e.into_inner());
    if let Some(entry) = cache.get(&key) {
        return Ok(entry.clone());
    }
    let library = unsafe { Library::new(&key) }.map_err(|e| format!("load plugin: {e}"))?;
    let v2_symbol: Result<Symbol<unsafe extern "C" fn() -> *const UuPluginV2>, _> =
        unsafe { library.get(b"uu_plugin_v2\0") };
    let entry = if let Ok(factory) = v2_symbol {
        let api = unsafe { factory() };
        if api.is_null() {
            return Err("plugin returned a null ABI v2 table".to_string());
        }
        let abi = unsafe { (*api).abi_version };
        if abi != UU_PLUGIN_ABI_V2 {
            return Err(format!("unsupported plugin ABI {abi}"));
        }
        let declared = unsafe { &*api };
        validate_caps(declared.capabilities, abi, declared.list.is_some(), declared.extract.is_some(), declared.pack.is_some())?;
        let capabilities = declared.capabilities;
        drop(factory);
        Arc::new(Entry {
            _library: library,
            version: abi,
            v1: std::ptr::null(),
            v2: api,
            capabilities,
        })
    } else {
        let factory: Symbol<unsafe extern "C" fn() -> *const UuPluginV1> = unsafe {
            library.get(b"uu_plugin_v1\0")
                .map_err(|e| format!("missing uu_plugin_v2/uu_plugin_v1 export: {e}"))?
        };
        let api = unsafe { factory() };
        if api.is_null() {
            return Err("plugin returned a null ABI table".to_string());
        }
        let abi = unsafe { (*api).abi_version };
        if abi != UU_PLUGIN_ABI_V1 {
            return Err(format!("unsupported plugin ABI {abi}"));
        }
        let declared = unsafe { &*api };
        validate_caps(declared.capabilities, abi, declared.list.is_some(), declared.extract.is_some(), declared.pack.is_some())?;
        let capabilities = declared.capabilities;
        drop(factory);
        Arc::new(Entry {
            _library: library,
            version: abi,
            v1: api,
            v2: std::ptr::null(),
            capabilities,
        })
    };
    cache.insert(key, entry.clone());
    Ok(entry)
}

unsafe fn text(value: *const c_char) -> String {
    if value.is_null() { String::new() } else { CStr::from_ptr(value).to_string_lossy().to_string() }
}

fn probe(path: &str) -> Result<String, String> {
    let entry = load(path)?;
    let (id, name, version, extensions, capabilities, abi) = if entry.version == UU_PLUGIN_ABI_V2 {
        let api = unsafe { &*entry.v2 };
        (
            unsafe { text(api.id) }, unsafe { text(api.name) }, unsafe { text(api.version) },
            unsafe { text(api.extensions) }, api.capabilities, api.abi_version,
        )
    } else {
        let api = unsafe { &*entry.v1 };
        (
            unsafe { text(api.id) }, unsafe { text(api.name) }, unsafe { text(api.version) },
            unsafe { text(api.extensions) }, api.capabilities, api.abi_version,
        )
    };
    let extensions: Vec<String> = extensions
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    Ok(serde_json::json!({
        "abi": abi,
        "id": id,
        "name": name,
        "version": version,
        "extensions": extensions,
        "capabilities": capabilities,
        "progress": capabilities & UU_PLUGIN_CAP_PROGRESS != 0,
    }).to_string())
}

fn call(path: &str, operation: &str, request: &str) -> Result<String, String> {
    let entry = load(path)?;
    let capability = match operation {
        "list" => UU_PLUGIN_CAP_LIST,
        "extract" => UU_PLUGIN_CAP_EXTRACT,
        "pack" => UU_PLUGIN_CAP_PACK,
        other => return Err(format!("unknown plugin operation {other}")),
    };
    if entry.capabilities & capability == 0 {
        return Err(format!("plugin does not advertise {operation}"));
    }
    let _call_guard = CALL_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    reset_progress();
    ACTIVE.store(true, Ordering::Relaxed);
    let _active = ActiveGuard;
    let request = CString::new(request).map_err(|_| "request contains NUL".to_string())?;
    let returned = if entry.version == UU_PLUGIN_ABI_V2 {
        let api = unsafe { &*entry.v2 };
        let function = match operation {
            "list" => api.list,
            "extract" => api.extract,
            "pack" => api.pack,
            _ => None,
        }.ok_or_else(|| format!("plugin does not support {operation}"))?;
        catch_unwind(AssertUnwindSafe(|| unsafe { function(request.as_ptr(), &HOST_V2.0) }))
            .map_err(|_| "plugin panicked".to_string())?
    } else {
        let api = unsafe { &*entry.v1 };
        let function = match operation {
            "list" => api.list,
            "extract" => api.extract,
            "pack" => api.pack,
            _ => None,
        }.ok_or_else(|| format!("plugin does not support {operation}"))?;
        catch_unwind(AssertUnwindSafe(|| unsafe { function(request.as_ptr()) }))
            .map_err(|_| "plugin panicked".to_string())?
    };
    let free = if entry.version == UU_PLUGIN_ABI_V2 {
        unsafe { (*entry.v2).free_string }
    } else {
        unsafe { (*entry.v1).free_string }
    };
    if CANCELLED.load(Ordering::Relaxed) {
        if !returned.is_null() {
            if let Some(free) = free { unsafe { free(returned) }; }
        }
        return Err("CANCELLED_PLUGIN".to_string());
    }
    if returned.is_null() {
        return Err("plugin returned a null response".to_string());
    }
    let response = unsafe { CStr::from_ptr(returned) }.to_string_lossy().to_string();
    if let Some(free) = free {
        unsafe { free(returned) };
    }
    Ok(response)
}

fn forget(path: &str) -> Result<(), String> {
    let key = std::fs::canonicalize(path)
        .unwrap_or_else(|_| std::path::PathBuf::from(path))
        .to_string_lossy()
        .to_string();
    let mut cache = cache().lock().unwrap_or_else(|e| e.into_inner());
    cache.remove(&key);
    if !path.is_empty() && std::path::Path::new(path).is_absolute() {
        cache.remove(path);
    }
    if std::path::Path::new(path).is_dir() {
        let prefix = format!("{key}/");
        cache.retain(|cached, _| !cached.starts_with(&prefix));
    }
    Ok(())
}

fn s(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value).map(|v| v.into()).unwrap_or_default()
}

fn throw(env: &mut JNIEnv, error: String) {
    if error == "CANCELLED_PLUGIN" {
        let _ = env.throw_new("java/util/concurrent/CancellationException", "cancelled");
    } else {
        let _ = env.throw_new("java/io/IOException", error);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginProbe(mut env: JNIEnv, _: JClass, path: JString) -> jstring {
    let path = s(&mut env, &path);
    match guarded(move || probe(&path)) {
        Ok(json) => match env.new_string(json) { Ok(value) => value.into_raw(), Err(_) => std::ptr::null_mut() },
        Err(error) => { let _ = env.throw_new("java/io/IOException", error); std::ptr::null_mut() }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginCall(
    mut env: JNIEnv,
    _: JClass,
    path: JString,
    operation: JString,
    request: JString,
) -> jstring {
    let path = s(&mut env, &path);
    let operation = s(&mut env, &operation);
    let request = s(&mut env, &request);
    match guarded(move || call(&path, &operation, &request)) {
        Ok(json) => match env.new_string(json) { Ok(value) => value.into_raw(), Err(_) => std::ptr::null_mut() },
        Err(error) => { throw(&mut env, error); std::ptr::null_mut() }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginForget(mut env: JNIEnv, _: JClass, path: JString) {
    let path = s(&mut env, &path);
    let _ = guarded(move || forget(&path));
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginProgressCount(_: JNIEnv, _: JClass) -> jlong {
    PROGRESS_COUNT.load(Ordering::Relaxed) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginProgressTotal(_: JNIEnv, _: JClass) -> jlong {
    PROGRESS_TOTAL.load(Ordering::Relaxed) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginProgressName(env: JNIEnv, _: JClass) -> jstring {
    let name = progress_name().lock().map(|v| v.clone()).unwrap_or_default();
    if name.is_empty() {
        return std::ptr::null_mut();
    }
    match env.new_string(name) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginCancel(_: JNIEnv, _: JClass) {
    if ACTIVE.load(Ordering::Relaxed) {
        CANCELLED.store(true, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_unknown_caps_and_progress_on_v1() {
        assert!(validate_caps(UU_PLUGIN_CAP_PROGRESS, UU_PLUGIN_ABI_V1, false, false, false).is_err());
        assert!(validate_caps(UU_PLUGIN_CAP_PROGRESS | UU_PLUGIN_CAP_LIST, UU_PLUGIN_ABI_V2, true, false, false).is_ok());
        assert!(validate_caps(64, UU_PLUGIN_ABI_V2, false, false, false).is_err());
        assert!(validate_caps(UU_PLUGIN_CAP_LIST, UU_PLUGIN_ABI_V2, false, false, false).is_err());
    }

    #[test]
    fn host_callbacks_ignore_inactive_calls_and_bound_names() {
        reset_progress();
        ACTIVE.store(false, Ordering::Relaxed);
        host_progress(std::ptr::null_mut(), 5, 10);
        assert_eq!(PROGRESS_COUNT.load(Ordering::Relaxed), 0);
        ACTIVE.store(true, Ordering::Relaxed);
        host_progress(std::ptr::null_mut(), 5, 10);
        assert_eq!(PROGRESS_COUNT.load(Ordering::Relaxed), 5);
        assert_eq!(PROGRESS_TOTAL.load(Ordering::Relaxed), 10);
        let long = CString::new("x".repeat(MAX_HOST_NAME_CHARS + 100)).unwrap();
        host_set_name(std::ptr::null_mut(), long.as_ptr());
        assert_eq!(progress_name().lock().unwrap().chars().count(), MAX_HOST_NAME_CHARS);
        CANCELLED.store(true, Ordering::Relaxed);
        assert_eq!(host_cancelled(std::ptr::null_mut()), 1);
        ACTIVE.store(false, Ordering::Relaxed);
        assert_eq!(host_cancelled(std::ptr::null_mut()), 0);
        reset_progress();
    }
}
