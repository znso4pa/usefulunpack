//! Reference local plugin: the synthetic `UUPK` container.
//!
//! Layout: `UUPK` + version(1) + count(u32 LE) + entries
//! (`name_len(u16 LE) + name + data_len(u32 LE) + data XOR 0x55`).
//! This is not a real game format; it exists to exercise the host/ABI without
//! shipping a built-in parser.

use archive_plugin_api::{UuPluginV1, UU_PLUGIN_ABI_V1, UU_PLUGIN_CAP_EXTRACT, UU_PLUGIN_CAP_LIST};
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

struct Api(UuPluginV1);
unsafe impl Sync for Api {}

static API: Api = Api(UuPluginV1 {
    abi_version: UU_PLUGIN_ABI_V1,
    id: c"sample-uupk".as_ptr() as *const c_char,
    name: c"Sample UUPK".as_ptr() as *const c_char,
    version: c"1.0".as_ptr() as *const c_char,
    extensions: c"uupk".as_ptr() as *const c_char,
    capabilities: UU_PLUGIN_CAP_LIST | UU_PLUGIN_CAP_EXTRACT,
    list: Some(plugin_list),
    extract: Some(plugin_extract),
    pack: None,
    free_string: Some(plugin_free),
});

#[no_mangle]
pub extern "C" fn uu_plugin_v1() -> *const UuPluginV1 {
    &API.0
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

unsafe extern "C" fn plugin_list(request: *const c_char) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
        let request = unsafe { CStr::from_ptr(request) }.to_string_lossy();
        let value: Value = serde_json::from_str(&request).map_err(|e| format!("request: {e}"))?;
        let archive = value.get("archive").and_then(Value::as_str).ok_or("missing archive")?;
        let entries = parse(archive)?;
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

unsafe extern "C" fn plugin_extract(request: *const c_char) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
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
        for (name, body) in entries {
            if let Some(selected) = &selected {
                if !selected.iter().any(|wanted| wanted == &name || name.starts_with(&format!("{wanted}/"))) {
                    continue;
                }
            }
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
            std::fs::write(&destination, body).map_err(|e| format!("write {name}: {e}"))?;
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
        let listed = unsafe { CStr::from_ptr(plugin_list(list_req.as_ptr())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&listed).unwrap();
        assert_eq!(value["entries"].as_array().unwrap().len(), 2);

        let output = temp("out");
        let extract_req = CString::new(serde_json::json!({
            "archive": archive, "output": output, "entries": ["a.txt"]
        }).to_string()).unwrap();
        let extracted = unsafe { CStr::from_ptr(plugin_extract(extract_req.as_ptr())) }.to_string_lossy().to_string();
        let value: Value = serde_json::from_str(&extracted).unwrap();
        assert_eq!(value["extracted"], 1);
        assert_eq!(std::fs::read(output.join("a.txt")).unwrap(), b"one");
        assert!(!output.join("dir/b.txt").exists());
        std::fs::remove_dir_all(output).ok();
        std::fs::remove_file(archive).ok();
    }
}
