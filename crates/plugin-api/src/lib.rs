//! Stable C ABI shared by the local plugin host and out-of-tree plugins.
//!
//! A plugin is a Rust `cdylib` exporting `uu_plugin_v1() -> *const UuPluginV1`.
//! Strings are NUL-terminated UTF-8; every request/response is UTF-8 JSON.
//! The ABI is deliberately tiny and versioned: the host refuses anything other
//! than `UU_PLUGIN_ABI_V1`.

use std::os::raw::c_char;

pub const UU_PLUGIN_ABI_V1: u32 = 1;
pub const UU_PLUGIN_CAP_LIST: u32 = 1;
pub const UU_PLUGIN_CAP_EXTRACT: u32 = 2;
pub const UU_PLUGIN_CAP_PACK: u32 = 4;

/// One operation: `request` is a JSON object, return is a heap JSON string.
pub type UuPluginCall = unsafe extern "C" fn(*const c_char) -> *mut c_char;

#[repr(C)]
pub struct UuPluginV1 {
    pub abi_version: u32,
    pub id: *const c_char,
    pub name: *const c_char,
    pub version: *const c_char,
    /// Comma-separated extensions without a leading dot, e.g. `uupk,tpk`.
    pub extensions: *const c_char,
    pub capabilities: u32,
    pub list: Option<UuPluginCall>,
    pub extract: Option<UuPluginCall>,
    pub pack: Option<UuPluginCall>,
    /// Frees a string returned by `list`/`extract`/`pack`. If null the host
    /// copies the string and leaks the plugin allocation (bounded, never UB).
    pub free_string: Option<unsafe extern "C" fn(*mut c_char)>,
}

/// Request for `list`: `{"archive":"/abs/path"}`.
/// Response: `{"entries":[{"n":"name","s":123,"d":false}]}` or `{"error":"..."}`.
pub const LIST_REQUEST: &str = "archive";

/// Request for `extract`:
/// `{"archive":"/abs/path","output":"/abs/dir","entries":["a","b"]}`.
/// `entries` is optional; omission means all. Response:
/// `{"extracted":N,"errors":0}` or `{"error":"..."}`.
pub const EXTRACT_REQUEST: &str = "output";
