# Local native plugins (ABI v1/v2)

This is an opt-in developer feature, not a format registry. A plugin is a Rust
`cdylib` built for the device ABI and installed from an app-private package.
Archives, the File Agent, local MCP and UU/UUT never load a plugin
automatically; only **Settings → Local plugins** does, after you explicitly
install and enable it.

> **Security model (important).** Permissions follow the process, not the
> plugin file. Once a `.so` is loaded it shares the app's UID and runs in the
> app process, so it automatically inherits every permission the app has been
> granted (shared-storage access, network, etc.). There is no kernel sandbox
> and no "this plugin may only touch one directory" kernel guarantee. Therefore
> the risk is not whether the `.so` sits on local disk: a malicious or tampered
> `.so` plus an already-authorized app equals full app capability abuse. Local
> installation only removes the remote-download step; it does not lower the
> upper bound of same-process execution. Install only code you built or
> reviewed, keep `sha256` in `plugin.json` for integrity pinning, and verify
> updates. Android 10+ allows `dlopen` of app-private files but not `exec`;
> some OEM builds may still reject it, and app-store policies usually forbid
> dynamic code loading. This feature is for local/self-built use.

## Package layout

A plugin is a `.zip`:

```text
plugin.json
lib/arm64-v8a/libmy_plugin.so
lib/armeabi-v7a/libmy_plugin.so
```

`plugin.json`:

```json
{
  "id": "sample-uupk",
  "name": "Sample UUPK",
  "version": "1.0",
  "abi": 2,
  "sha256": {
    "arm64-v8a": "<64-hex SHA-256 of the arm64 .so>",
    "armeabi-v7a": "<64-hex SHA-256 of the armv7 .so>"
  },
  "extensions": ["uupk"],
  "library": {
    "arm64-v8a": "lib/arm64-v8a/libarchive_plugin_sample.so",
    "armeabi-v7a": "lib/armeabi-v7a/libarchive_plugin_sample.so"
  }
}
```

The app reads `plugin.json`, chooses the first `Build.SUPPORTED_ABIS` entry
present in `library`, probes the `.so` through the ABI, and only then moves the
package under `noBackupFilesDir/local-plugins/<id>/`. If `plugin.json` carries
`sha256` (recommended), it must be either a 64-character lowercase hex SHA-256
of the chosen `.so` (single-ABI package) or an object keyed by ABI with the hash
for each shipped library; a mismatch refuses installation. The installed record pins the `.so`
SHA-256 and verifies it before every later native call. Limits: 64 MiB zip,
128 MiB extracted, 64 entries (directories included), 32 MiB per file, 64 KiB
manifest, safe relative paths only. Installation requires an explicit
same-process/no-sandbox acknowledgement in Settings.

## Rust ABI

The stable header is `crates/plugin-api/src/lib.rs`. ABI v1 remains supported:

```rust
#[repr(C)]
pub struct UuPluginV1 {
    pub abi_version: u32,          // must be 1
    pub id: *const c_char,         // NUL-terminated UTF-8
    pub name: *const c_char,
    pub version: *const c_char,
    pub extensions: *const c_char, // "uupk,tpk"
    pub capabilities: u32,         // 1 list, 2 extract, 4 pack
    pub list: Option<UuPluginCall>,
    pub extract: Option<UuPluginCall>,
    pub pack: Option<UuPluginCall>,
    pub free_string: Option<unsafe extern "C" fn(*mut c_char)>,
}
```

Export `uu_plugin_v1() -> *const UuPluginV1` for that version. ABI v2 is preferred
when present: export `uu_plugin_v2() -> *const UuPluginV2` (manifest `"abi": 2`).
It keeps the same JSON request/response contract and adds a host table passed to
each `extract`/`pack`/`list` operation:

```rust
#[repr(C)]
pub struct UuPluginHostV2 {
    pub abi_version: u32,          // 2
    pub context: *mut c_void,      // pass back unchanged (may be null)
    pub progress: Option<unsafe extern "C" fn(*mut c_void, u64, u64)>,
    pub set_name: Option<unsafe extern "C" fn(*mut c_void, *const c_char)>,
    pub is_cancelled: Option<unsafe extern "C" fn(*mut c_void) -> u8>,
}
pub type UuPluginCallV2 = unsafe extern "C" fn(*const c_char, *const UuPluginHostV2) -> *mut c_char;
```

A v2 plugin may set capability bit `8` (`UU_PLUGIN_CAP_PROGRESS`) and call the
callbacks while doing work; the host exposes one serialized call at a time, keeps
the callback table alive for the duration of a call, ignores callbacks outside an
active call, and bounds/cleans the reported entry name. `progress(done, total)` drives the app's top progress
bar, `set_name(name)` shows the current entry, and `is_cancelled(context)` returns
1 after the user cancels. Cancellation is cooperative: check it between entries or
chunks and stop early; the host also converts a completed call into
`CancellationException` when cancellation was requested. ABI v1 plugins keep
working but show indeterminate progress and cannot observe cancellation.

Each call takes a JSON request and returns a heap JSON response:

| Operation | Request | Response |
|---|---|---|
| `list` | `{"archive":"/abs/path"}` | `{"entries":[{"n":"name","s":123,"d":false}]}` |
| `extract` | `{"archive":"/abs/path","output":"/abs/dir","entries":["a"]}` | `{"extracted":1,"errors":0}` |
| `pack` | `{"source":"/abs/dir-or-file","output":"/abs/out.uupk"}` | `{"packed":N}` or `{"error":"..."}` |

`entries` in `extract` is optional (omit for all). Return `{"error":"..."}` for
a controlled failure. Keep names relative and reject `..`, absolute paths and
backslashes. The host copies the returned string and calls `free_string` when
provided; return null only on a fatal error. The host checks the capability bit
for each operation, serializes calls per loaded plugin, and rejects a plugin
whose capability bits and function pointers disagree. Rust panics must be
caught inside the plugin: a panic crossing the C ABI can abort the process.

## Reference plugin

`crates/plugin-sample` implements the synthetic `UUPK` container (magic +
entry table + XOR 0x55) and exercises list/extract/pack. It is built separately and
is **not** part of the APK:

```bash
bash scripts/build_plugin_sample.sh
# then install dist/sample-uupk.zip from Settings → Local plugins
```

Build requirements: Android NDK, `cargo-ndk`, and the two targets used by
`build.sh` (`aarch64-linux-android`, `armv7-linux-androideabi`). The sample
plugin source is for the ABI demonstration only; it is not a real game format.

## Current scope and next steps

- Implemented: install/probe/list/extract test lab, ABI/version/arch checks,
  enable enforcement for test calls, enable/disable/remove, bounded zip/extract
  with update rollback, per-plugin entry list, and main file preview/extraction
  for enabled plugin extensions (`formatOfName` → `plugin:<id>` →
  `listEntriesJson`/`extractByFormat`).
- Implemented pack/merge: a plugin advertising `pack` appears in compression and
  merge format pickers (`plugin:<id>` → `compressDispatch`), and the reference
  sample implements `UUPK` packing. The merge pipeline extracts both sides and
  repacks through the same `pack` call.
- Manual extraction picker also lists extractable enabled plugins; list-only
  plugins appear as preview/source recognition only. Plugin `pack` does not
  receive the app-wide level/password/split settings (ABI v1/v2 have no fields
  for them); use plugin-specific options when available.
- Implemented ABI v2 host callbacks: cooperative progress, current entry name
  and cancellation; legacy ABI v1 remains accepted and stays indeterminate.
- Trust boundary: no publisher-signature chain is implemented in ABI v1/v2.
  The host pins the installed library SHA-256 (record) and optional manifest
  `sha256` at install time; this is integrity pinning, not authenticity, and
  the explicit same-process/no-sandbox confirmation remains required. Signature
  scan intentionally does not auto-load or recognize plugin archives; the File
  Agent, local MCP and UU/UUT explicitly reject plugin formats.

## 7.3 automation permission gate

Installing or enabling a plugin in Settings is not enough for automated callers. The plugin detail has a separate **Allow Agent / MCP / UU calls** switch (default off; enabling shows a same-process risk confirmation). Only enabled plugins with this permission appear as dynamic `PLUGIN_<ID>` skills in MCP `skill_list` and in the in-app Agent (ARCHIVES permission or higher; each Agent call still requires user approval). The bundled `uu plugin list|status|call` command exposes the same state and capabilities; `uu l/x` and plugin-format packing in automated contexts also check the permission. If the workspace root is initialized as a workspace project, the plugin id must additionally be listed in that project's `pluginWhitelist` (an empty whitelist allows any authorized plugin). Disabling or removing the plugin always clears its automation permission.

## 7.4 per-capability automation grants

Since 7.4.0, Agent/MCP/UU automation is granted per capability instead of a
single per-plugin switch: `list`, `extract`, `pack`, `progress`,
`media-preview` and `transcode`. A plugin's detail page shows one switch per
capability and asks for confirmation when enabling a capability. Disabling or
removing the plugin clears all grants. The legacy all-or-nothing
`local_plugins_tools` set is migrated once to `local_plugins_caps_v2`, granting
only the list/extract/pack/progress capabilities the plugin actually declares.

`PluginAccess.requirePlugin(id, capability)` and
`requireFormat(format, capability)` enforce the grant for automated callers, and
the workspace project whitelist is still checked separately. Plugin native
calls now expose progress as a TaskKernel step detail and register a
TaskCenter cancellation control that invokes the ABI v2 cancel callback.

External media providers can be exposed through
`MediaPipeline.registerPluginPreviewProvider(pluginId, provider)` and
`registerPluginTranscodeProvider(pluginId, provider)`. They are only selected
while the plugin holds `media-preview` or `transcode`, respectively; when a
provider is unavailable or fails, `MediaPipeline` falls back to the next
provider and finally to the built-in text preview. Descriptor metadata reports
the engine (`android`, `external`, or `ffmpeg+mediacodec/v2v` for the built-in
converter; v2v remains an optional video-core compile feature while system
MediaCodec decoding is handled in the native pipeline).
