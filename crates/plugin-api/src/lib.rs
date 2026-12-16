//! Stable C ABI shared by the local plugin host and out-of-tree plugins.
//!
//! ABI v1 exports `uu_plugin_v1() -> *const UuPluginV1`. ABI v2 exports
//! `uu_plugin_v2() -> *const UuPluginV2`; it keeps the same JSON request/response
//! contract and adds host callbacks for progress, current entry name and
//! cooperative cancellation. Strings are NUL-terminated UTF-8.
//! The host refuses anything other than `UU_PLUGIN_ABI_V1` or
//! `UU_PLUGIN_ABI_V2`.

use std::os::raw::{c_char, c_void};

pub const UU_PLUGIN_ABI_V1: u32 = 1;
pub const UU_PLUGIN_ABI_V2: u32 = 2;
pub const UU_PLUGIN_CAP_LIST: u32 = 1;
pub const UU_PLUGIN_CAP_EXTRACT: u32 = 2;
pub const UU_PLUGIN_CAP_PACK: u32 = 4;
/// Optional v2 capability: the plugin invokes the host progress/cancel callbacks.
pub const UU_PLUGIN_CAP_PROGRESS: u32 = 8;

/// One operation: `request` is a JSON object, return is a heap JSON string.
pub type UuPluginCall = unsafe extern "C" fn(*const c_char) -> *mut c_char;
pub type UuPluginCallV2 = unsafe extern "C" fn(*const c_char, *const UuPluginHostV2) -> *mut c_char;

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

/// Host callbacks passed to every ABI v2 operation. `context` is an opaque
/// host pointer and must be passed back unchanged; it may be null.
#[repr(C)]
pub struct UuPluginHostV2 {
    pub abi_version: u32,
    pub context: *mut c_void,
    /// Report overall progress as `done` / `total` units chosen by the plugin.
    pub progress: Option<unsafe extern "C" fn(*mut c_void, u64, u64)>,
    /// Report the current entry/source name, or null to clear it.
    pub set_name: Option<unsafe extern "C" fn(*mut c_void, *const c_char)>,
    /// Return 1 when the user requested cooperative cancellation, else 0.
    pub is_cancelled: Option<unsafe extern "C" fn(*mut c_void) -> u8>,
}

#[repr(C)]
pub struct UuPluginV2 {
    pub abi_version: u32,
    pub id: *const c_char,
    pub name: *const c_char,
    pub version: *const c_char,
    pub extensions: *const c_char,
    /// Same capability bits as v1, optionally including `UU_PLUGIN_CAP_PROGRESS`.
    pub capabilities: u32,
    pub list: Option<UuPluginCallV2>,
    pub extract: Option<UuPluginCallV2>,
    pub pack: Option<UuPluginCallV2>,
    pub free_string: Option<unsafe extern "C" fn(*mut c_char)>,
}
