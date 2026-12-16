//! Reference local plugin: the synthetic `UUPK` container.
//!
//! Layout: `UUPK` + version(1) + count(u32 LE) + entries
//! (`name_len(u16 LE) + name + data_len(u32 LE) + data XOR 0x55`).
//! This is not a real game format; it exists to exercise the host/ABI without
//! shipping a built-in parser.

use archive_plugin_api::{
    UuPluginHostV2, UuPluginV2, UU_PLUGIN_ABI_V2, UU_PLUGIN_CAP_EXTRACT, UU_PLUGIN_CAP_LIST,
    UU_PLUGIN_CAP_PACK, UU_PLUGIN_CAP_PROGRESS,
};
use serde_json::{json, Value};
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Component, Path, PathBuf};

const MAGIC: &[u8; 4] = b"UUPK";
const XOR: u8 = 0x55;
const MAX_COUNT: u32 = 100_000;
const MAX_NAME: usize = 1024;
const MAX_DATA: usize = 64 * 1024 * 1024;
const MAX_ARCHIVE: u64 = 64 * 1024 * 1024;

struct Api(UuPluginV2);
unsafe impl Sync for Api {}

static API: Api = Api(UuPluginV2 {
    abi_version: UU_PLUGIN_ABI_V2,
    id: c"sample-uupk".as_ptr() as *const c_char,
    name: c"Sample UUPK".as_ptr() as *const c_char,
    version: c"1.0".as_ptr() as *const c_char,
    extensions: c"uupk".as_ptr() as *const c_char,
    capabilities: UU_PLUGIN_CAP_LIST | UU_PLUGIN_CAP_EXTRACT | UU_PLUGIN_CAP_PACK | UU_PLUGIN_CAP_PROGRESS,
    list: Some(plugin_list),
    extract: Some(plugin_extract),
    pack: Some(plugin_pack),
    free_string: Some(plugin_free),
});

#[no_mangle]
pub extern "C" fn uu_plugin_v2() -> *const UuPluginV2 {
    &API.0
}

unsafe fn report(host: *const UuPluginHostV2, done: u64, total: u64) {
    if host.is_null() { return; }
    if let Some(progress) = (*host).progress {
        progress((*host).context, done, total);
    }
}

unsafe fn set_name(host: *const UuPluginHostV2, name: &str) {
    if host.is_null() { return; }
    if let Some(set) = (*host).set_name {
        if let Ok(text) = CString::new(name) {
            set((*host).context, text.as_ptr());
        }
    }
}

unsafe fn cancelled(host: *const UuPluginHostV2) -> bool {
    if host.is_null() { return false; }
    (*host).is_cancelled.map(|check| check((*host).context) != 0).unwrap_or(false)
}

fn u16_at(data: &[u8], at: usize) -> Option<u16> {
    Some(u16::from_le_bytes(data.get(at..at + 2)?.try_into().ok()?))
}
fn u32_at(data: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(data.get(at..at + 4)?.try_into().ok()?))
}

fn parse(path: &str) -> Result<Vec<(String, Vec<u8>)>, String> {
    let metadata = std::fs::metadata(path).map_err(|e| format!("read archive: {e}"))?;
    if metadata.len() > MAX_ARCHIVE {
        return Err("archive is too large".to_string());
    }
    let data = std::fs::read(path).map_err(|e| format!("read archive: {e}"))?;
    if data.len() < 9 || &data[..4] != MAGIC {
        return Err("not a UUPK archive".to_string());
    }
    if data[4] != 1 {
        return Err("unsupported UUPK version".to_string());
    }
    let count = u32_at(&data, 5).ok_or("truncated header")?;
    if count > MAX_COUNT {
        return Err("too many entries".to_string());
    }
    let mut at = 9usize;
    let mut entries = Vec::with_capacity(count as usize);
    for _ in 0..count {
        let name_len = u16_at(&data, at).ok_or("truncated name length")? as usize;
        at += 2;
        if name_len == 0 || name_len > MAX_NAME {
            return Err("invalid name length".to_string());
        }
        let name = String::from_utf8(data.get(at..at + name_len).ok_or("truncated name")?.to_vec())
            .map_err(|_| "entry name is not UTF-8".to_string())?;
        at += name_len;
        let data_len = u32_at(&data, at).ok_or("truncated data length")? as usize;
        at += 4;
        if data_len > MAX_DATA {
            return Err("entry too large".to_string());
        }
        let mut body = data.get(at..at + data_len).ok_or("truncated entry")?.to_vec();
        at += data_len;
        for byte in &mut body { *byte ^= XOR; }
        entries.push((name, body));
    }
    if at != data.len() {
        return Err("trailing data after UUPK entries".to_string());
    }
    Ok(entries)
}

fn safe_relative(name: &str) -> Option<PathBuf> {
    let path = Path::new(name);
    if path.is_absolute() || name.contains('\\') || name.contains('\0') { return None; }
    if path.components().any(|part| !matches!(part, Component::Normal(_))) { return None; }
    Some(path.to_path_buf())
}

fn respond(value: Value) -> *mut c_char {
    match CString::new(value.to_string()) {
        Ok(text) => text.into_raw(),
        Err(_) => CString::new("{\"error\":\"invalid response\"}").unwrap().into_raw(),
    }
}

fn error(message: &str) -> *mut c_char {
    respond(json!({ "error": message }))
}

unsafe extern "C" fn plugin_list(request: *const c_char, host: *const UuPluginHostV2) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
        if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
        let request = unsafe { CStr::from_ptr(request) }.to_string_lossy();
        let value: Value = serde_json::from_str(&request).map_err(|e| format!("request: {e}"))?;
        let archive = value.get("archive").and_then(Value::as_str).ok_or("missing archive")?;
        let entries = parse(archive)?;
        unsafe { report(host, 1, 1); }
        Ok(json!({
            "entries": entries.into_iter().map(|(name, body)| json!({
                "n": name,
                "s": body.len(),
                "d": false,
            })).collect::<Vec<_>>()
        }))
    }));
    match result {
        Ok(Ok(value)) => respond(value),
        Ok(Err(message)) => error(&message),
        Err(_) => error("plugin panicked"),
    }
}

unsafe extern "C" fn plugin_extract(request: *const c_char, host: *const UuPluginHostV2) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
        if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
        let request = unsafe { CStr::from_ptr(request) }.to_string_lossy();
        let value: Value = serde_json::from_str(&request).map_err(|e| format!("request: {e}"))?;
        let archive = value.get("archive").and_then(Value::as_str).ok_or("missing archive")?;
        let output = value.get("output").and_then(Value::as_str).ok_or("missing output")?;
        let selected: Option<Vec<String>> = value.get("entries").and_then(Value::as_array)
            .map(|rows| rows.iter().filter_map(Value::as_str).map(str::to_string).collect());
        let entries = parse(archive)?;
        let root = Path::new(output);
        std::fs::create_dir_all(root).map_err(|e| format!("create output: {e}"))?;
        let mut extracted = 0usize;
        let total: u64 = entries.iter().map(|(_, body)| body.len() as u64).sum();
        let mut done = 0u64;
        for (name, body) in entries {
            if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
            if let Some(selected) = &selected {
                if !selected.iter().any(|wanted| wanted == &name || name.starts_with(&format!("{wanted}/"))) {
                    continue;
                }
            }
            unsafe { set_name(host, &name); }
            let relative = safe_relative(&name).ok_or_else(|| format!("unsafe entry name: {name}"))?;
            let root_canon = std::fs::canonicalize(root).unwrap_or_else(|_| root.to_path_buf());
            let destination = root.join(relative);
            if let Some(parent) = destination.parent() {
                std::fs::create_dir_all(parent).map_err(|e| format!("create parent: {e}"))?;
                let parent_canon = std::fs::canonicalize(parent).map_err(|e| format!("parent: {e}"))?;
                if !parent_canon.starts_with(&root_canon) {
                    return Err(format!("output escapes root for {name}"));
                }
            }
            if let Ok(existing) = std::fs::symlink_metadata(&destination) {
                if existing.file_type().is_symlink() {
                    return Err(format!("refusing to overwrite symlink: {name}"));
                }
            }
            std::fs::write(&destination, &body).map_err(|e| format!("write {name}: {e}"))?;
            done += body.len() as u64;
            unsafe { report(host, done, total); }
            extracted += 1;
        }
        Ok(json!({ "extracted": extracted, "errors": 0 }))
    }));
    match result {
        Ok(Ok(value)) => respond(value),
        Ok(Err(message)) => error(&message),
        Err(_) => error("plugin panicked"),
    }
}


unsafe extern "C" fn plugin_pack(request: *const c_char, host: *const UuPluginHostV2) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
        if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
        let request = unsafe { CStr::from_ptr(request) }.to_string_lossy();
        let value: Value = serde_json::from_str(&request).map_err(|e| format!("request: {e}"))?;
        let source = value.get("source").and_then(Value::as_str).ok_or("missing source")?;
        let output = value.get("output").and_then(Value::as_str).ok_or("missing output")?;
        let root = Path::new(source);
        let mut files = Vec::new();
        if root.is_file() {
            let name = root.file_name().and_then(|n| n.to_str()).ok_or("invalid source file name")?.to_string();
            if safe_relative(&name).is_none() { return Err("unsafe source file name".to_string()); }
            files.push((name, root.to_path_buf()));
        } else if root.is_dir() {
            collect_files(root, root, &mut files)?;
        } else {
            return Err("source does not exist".to_string());
        }
        files.sort_by(|a, b| a.0.cmp(&b.0));
        if files.is_empty() { return Err("source directory has no files".to_string()); }
        if files.len() > 100_000 { return Err("too many files".to_string()); }
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        out.push(1);
        out.extend_from_slice(&(files.len() as u32).to_le_bytes());
        let mut total = 0usize;
        let file_count_total = files.len() as u64;
        for (index, (name, path)) in files.iter().enumerate() {
            if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
            unsafe { set_name(host, name); }
            let body = std::fs::read(path).map_err(|e| format!("read {name}: {e}"))?;
            if body.len() > MAX_DATA { return Err(format!("file too large: {name}")); }
            total += body.len() + name.len() + 6;
            if total > MAX_DATA { return Err("packed archive would be too large".to_string()); }
            let name_bytes = name.as_bytes();
            if name_bytes.len() > MAX_NAME { return Err(format!("name too long: {name}")); }
            out.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
            out.extend_from_slice(name_bytes);
            out.extend_from_slice(&(body.len() as u32).to_le_bytes());
            out.extend(body.iter().map(|b| b ^ XOR));
            unsafe { report(host, (index + 1) as u64, file_count_total); }
        }
        if unsafe { cancelled(host) } { return Err("cancelled".to_string()); }
        std::fs::write(output, out).map_err(|e| format!("write output: {e}"))?;
        Ok(json!({ "packed": files.len() }))
    }));
    match result {
        Ok(Ok(value)) => respond(value),
        Ok(Err(message)) => error(&message),
        Err(_) => error("plugin panicked"),
    }
}

fn collect_files(root: &Path, dir: &Path, out: &mut Vec<(String, PathBuf)>) -> Result<(), String> {
    let mut entries: Vec<_> = std::fs::read_dir(dir)
        .map_err(|e| format!("read_dir {}: {e}", dir.display()))?
        .collect::<Result<_, _>>()
        .map_err(|e| format!("read_dir entry: {e}"))?;
    entries.sort_by_key(|entry| entry.file_name());
    for entry in entries {
        let path = entry.path();
        if path.file_name().and_then(|n| n.to_str()).map(|n| n.starts_with('.')).unwrap_or(false) { continue; }
        let metadata = std::fs::symlink_metadata(&path).map_err(|e| format!("metadata {}: {e}", path.display()))?;
        if metadata.file_type().is_symlink() { continue; }
        if metadata.is_dir() {
            collect_files(root, &path, out)?;
        } else if metadata.is_file() {
            let relative = path.strip_prefix(root).map_err(|_| "relative path")?;
            let name = relative.components().map(|part| part.as_os_str().to_string_lossy().to_string()).collect::<Vec<_>>().join("/");
            if safe_relative(&name).is_none() { return Err(format!("unsafe file name: {name}")); }
            out.push((name, path));
        }
    }
    Ok(())
}

unsafe extern "C" fn plugin_free(value: *mut c_char) {
    if !value.is_null() { drop(CString::from_raw(value)); }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn archive_bytes(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        out.push(1);
        out.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for (name, body) in entries {
            out.extend_from_slice(&(name.len() as u16).to_le_bytes());
            out.extend_from_slice(name.as_bytes());
            out.extend_from_slice(&(body.len() as u32).to_le_bytes());
            out.extend(body.iter().map(|b| b ^ XOR));
        }
        out
    }

    fn temp(name: &str) -> PathBuf {
        let stamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        std::env::temp_dir().join(format!("uu-plugin-{}-{}-{}", std::process::id(), stamp, name))
    }

    #[test]
    fn parses_synthetic_container_and_reverses_xor() {
        let path = temp("a.uupk");
        std::fs::write(&path, archive_bytes(&[("a.txt", b"hello"), ("dir/b.bin", b"\x00\x01")])).unwrap();
        let entries = parse(path.to_str().unwrap()).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].0, "a.txt");
        assert_eq!(entries[0].1, b"hello");
        assert_eq!(entries[1].1, vec![0x00, 0x01]);
        std::fs::remove_file(path).ok();
    }

    static TEST_PROGRESS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    static TEST_TOTAL: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    static TEST_CANCEL: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

    unsafe extern "C" fn test_progress(_: *mut std::ffi::c_void, done: u64, total: u64) {
        TEST_PROGRESS.store(done, std::sync::atomic::Ordering::Relaxed);
        TEST_TOTAL.store(total, std::sync::atomic::Ordering::Relaxed);
    }

    unsafe extern "C" fn test_cancelled(_: *mut std::ffi::c_void) -> u8 {
        if TEST_CANCEL.load(std::sync::atomic::Ordering::Relaxed) { 1 } else { 0 }
    }

    #[test]
    fn v2_host_callbacks_report_progress_and_cooperative_cancel() {
        let archive = temp("callbacks.uupk");
        std::fs::write(&archive, archive_bytes(&[("a.txt", b"one"), ("b.txt", b"two")])).unwrap();
        let output = temp("callbacks-out");
        let host = UuPluginHostV2 {
            abi_version: UU_PLUGIN_ABI_V2,
            context: std::ptr::null_mut(),
            progress: Some(test_progress),
            set_name: None,
            is_cancelled: Some(test_cancelled),
        };
        TEST_CANCEL.store(false, std::sync::atomic::Ordering::Relaxed);
        let request = CString::new(serde_json::json!({
            "archive": archive, "output": output
        }).to_string()).unwrap();
        let response = unsafe { CStr::from_ptr(plugin_extract(request.as_ptr(), &host)) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&response).unwrap();
        assert_eq!(value["extracted"], 2);
        assert_eq!(TEST_PROGRESS.load(std::sync::atomic::Ordering::Relaxed), TEST_TOTAL.load(std::sync::atomic::Ordering::Relaxed));

        TEST_CANCEL.store(true, std::sync::atomic::Ordering::Relaxed);
        let archive2 = temp("callbacks-cancel.uupk");
        std::fs::write(&archive2, archive_bytes(&[("a.txt", b"one")])).unwrap();
        let output2 = temp("callbacks-cancel-out");
        let request2 = CString::new(serde_json::json!({
            "archive": archive2, "output": output2
        }).to_string()).unwrap();
        let cancelled = unsafe { CStr::from_ptr(plugin_extract(request2.as_ptr(), &host)) }.to_string_lossy().to_string();
        TEST_CANCEL.store(false, std::sync::atomic::Ordering::Relaxed);
        assert!(cancelled.contains("cancelled"));
        std::fs::remove_dir_all(output).ok();
        std::fs::remove_file(archive).ok();
        std::fs::remove_file(archive2).ok();
    }

    #[test]
    fn rejects_unsafe_or_absolute_names() {
        assert!(safe_relative("../x").is_none());
        assert!(safe_relative("/etc/passwd").is_none());
        assert!(safe_relative("a\\b").is_none());
        assert_eq!(safe_relative("dir/file.txt"), Some(PathBuf::from("dir/file.txt")));
    }

    #[test]
    fn list_and_extract_respect_selection() {
        let archive = temp("b.uupk");
        std::fs::write(&archive, archive_bytes(&[("a.txt", b"one"), ("dir/b.txt", b"two")])).unwrap();
        let list_req = CString::new(serde_json::json!({"archive": archive}).to_string()).unwrap();
        let listed = unsafe { CStr::from_ptr(plugin_list(list_req.as_ptr(), std::ptr::null())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&listed).unwrap();
        assert_eq!(value["entries"].as_array().unwrap().len(), 2);

        let output = temp("out");
        let extract_req = CString::new(serde_json::json!({
            "archive": archive, "output": output, "entries": ["a.txt"]
        }).to_string()).unwrap();
        let extracted = unsafe { CStr::from_ptr(plugin_extract(extract_req.as_ptr(), std::ptr::null())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&extracted).unwrap();
        assert_eq!(value["extracted"], 1);
        assert_eq!(std::fs::read(output.join("a.txt")).unwrap(), b"one");
        assert!(!output.join("dir/b.txt").exists());
        std::fs::remove_dir_all(output).ok();
        std::fs::remove_file(archive).ok();
    }

    #[test]
    fn pack_round_trips_directory_and_single_file() {
        let source = temp("pack-src");
        std::fs::create_dir_all(source.join("sub")).unwrap();
        std::fs::write(source.join("a.txt"), b"one").unwrap();
        std::fs::write(source.join("sub/b.txt"), b"two").unwrap();
        let output = temp("packed.uupk");
        let request = CString::new(serde_json::json!({"source": source, "output": output}).to_string()).unwrap();
        let response = unsafe { CStr::from_ptr(plugin_pack(request.as_ptr(), std::ptr::null())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&response).unwrap();
        assert_eq!(value["packed"], 2);
        let entries = parse(output.to_str().unwrap()).unwrap();
        assert_eq!(entries.iter().map(|(n, _)| n.as_str()).collect::<Vec<_>>(), vec!["a.txt", "sub/b.txt"]);
        assert_eq!(entries[1].1, b"two");

        let single = temp("packed-one.uupk");
        let request = CString::new(serde_json::json!({"source": source.join("a.txt"), "output": single}).to_string()).unwrap();
        let response = unsafe { CStr::from_ptr(plugin_pack(request.as_ptr(), std::ptr::null())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&response).unwrap();
        assert_eq!(value["packed"], 1);
        std::fs::remove_dir_all(source).ok();
        std::fs::remove_file(output).ok();
        std::fs::remove_file(single).ok();
    }
}
