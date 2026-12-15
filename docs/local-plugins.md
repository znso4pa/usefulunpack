# Local native plugins (ABI v1)

This is an opt-in developer feature, not a format registry. A plugin is a Rust
`cdylib` built for the device ABI and installed from an app-private package.
Archives, the File Agent, local MCP and UU/UUT never load a plugin
automatically; only **Settings → Local plugins** does, after you explicitly
install and enable it.

> **Security.** The plugin runs inside the app process with the app's full file
> and network access. There is no sandbox. Install only code you built or
> reviewed. Android 10+ allows `dlopen` of app-private files but not `exec`;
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
  "abi": 1,
  "extensions": ["uupk"],
  "library": {
    "arm64-v8a": "lib/arm64-v8a/libarchive_plugin_sample.so",
    "armeabi-v7a": "lib/armeabi-v7a/libarchive_plugin_sample.so"
  }
}
```

The app reads `plugin.json`, chooses the first `Build.SUPPORTED_ABIS` entry
present in `library`, probes the `.so` through the ABI, and only then moves the
package under `noBackupFilesDir/local-plugins/<id>/`. Limits: 64 MiB zip,
128 MiB extracted, 64 entries (directories included), 32 MiB per file, 64 KiB manifest, safe relative paths only.

## Rust ABI

The stable header is `crates/plugin-api/src/lib.rs`:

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

Export `uu_plugin_v1() -> *const UuPluginV1`. Each call takes a JSON request and
returns a heap JSON response:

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
  receive the app-wide level/password/split settings (ABI v1 has no fields for
  them); use plugin-specific options when available.
- Not implemented yet: signature scan, progress/cancel hooks (ABI v1 has none;
  extraction/packing show indeterminate progress), and per-plugin trust
  signatures. The File Agent, local MCP and UU/UUT explicitly reject plugin
  formats.
