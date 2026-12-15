//! Local plugin host. A plugin is an app-private `cdylib` exposing the
//! versioned `uu_plugin_v1` C ABI; this crate is the only place that `dlopen`s
//! it, so the Kotlin layer never links native code directly.

use archive_plugin_api::{
    UuPluginV1, UU_PLUGIN_ABI_V1, UU_PLUGIN_CAP_EXTRACT, UU_PLUGIN_CAP_LIST, UU_PLUGIN_CAP_PACK,
};
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use libloading::{Library, Symbol};
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, Mutex, OnceLock};

struct Entry {
    _library: Library,
    api: *const UuPluginV1,
    calls: Mutex<()>,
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

fn guarded<T: Send + 'static>(f: impl FnOnce() -> Result<T, String> + Send + 'static) -> Result<T, String> {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(_) => Err("plugin host panicked".to_string()),
    }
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
    let factory: Symbol<unsafe extern "C" fn() -> *const UuPluginV1> = unsafe {
        library.get(b"uu_plugin_v1\0")
            .map_err(|e| format!("missing uu_plugin_v1: {e}"))?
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
    let caps = declared.capabilities;
    let known = UU_PLUGIN_CAP_LIST | UU_PLUGIN_CAP_EXTRACT | UU_PLUGIN_CAP_PACK;
    if caps & !known != 0 {
        return Err("plugin declares unknown capabilities".to_string());
    }
    if (caps & UU_PLUGIN_CAP_LIST != 0) != declared.list.is_some() ||
        (caps & UU_PLUGIN_CAP_EXTRACT != 0) != declared.extract.is_some() ||
        (caps & UU_PLUGIN_CAP_PACK != 0) != declared.pack.is_some() {
        return Err("plugin capabilities do not match function pointers".to_string());
    }
    let entry = Arc::new(Entry { _library: library, api, calls: Mutex::new(()) });
    cache.insert(key, entry.clone());
    Ok(entry)
}

unsafe fn text(value: *const c_char) -> String {
    if value.is_null() { String::new() } else { CStr::from_ptr(value).to_string_lossy().to_string() }
}

fn probe(path: &str) -> Result<String, String> {
    let entry = load(path)?;
    let api = unsafe { &*entry.api };
    let extensions: Vec<String> = unsafe { text(api.extensions) }
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    Ok(serde_json::json!({
        "abi": api.abi_version,
        "id": unsafe { text(api.id) },
        "name": unsafe { text(api.name) },
        "version": unsafe { text(api.version) },
        "extensions": extensions,
        "capabilities": api.capabilities,
    }).to_string())
}

fn call(path: &str, operation: &str, request: &str) -> Result<String, String> {
    let entry = load(path)?;
    let api = unsafe { &*entry.api };
    let (capability, function) = match operation {
        "list" => (UU_PLUGIN_CAP_LIST, api.list),
        "extract" => (UU_PLUGIN_CAP_EXTRACT, api.extract),
        "pack" => (UU_PLUGIN_CAP_PACK, api.pack),
        other => return Err(format!("unknown plugin operation {other}")),
    };
    if api.capabilities & capability == 0 {
        return Err(format!("plugin does not advertise {operation}"));
    }
    let function = function.ok_or_else(|| format!("plugin does not support {operation}"))?;
    let _guard = entry.calls.lock().unwrap_or_else(|e| e.into_inner());
    let request = CString::new(request).map_err(|_| "request contains NUL".to_string())?;
    let returned = catch_unwind(AssertUnwindSafe(|| unsafe { function(request.as_ptr()) }))
        .map_err(|_| "plugin panicked".to_string())?;
    if returned.is_null() {
        return Err("plugin returned a null response".to_string());
    }
    let response = unsafe { CStr::from_ptr(returned) }.to_string_lossy().to_string();
    if let Some(free) = api.free_string {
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
        Err(error) => { let _ = env.throw_new("java/io/IOException", error); std::ptr::null_mut() }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_usefulunpacker_PluginCore_pluginForget(mut env: JNIEnv, _: JClass, path: JString) {
    let path = s(&mut env, &path);
    let _ = guarded(move || forget(&path));
}
