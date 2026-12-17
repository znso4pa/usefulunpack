# 通用脚本文本抽取 / 编译框架（SExtractor 风格，无引擎特化）

本框架把 `satan53x/SExtractor` 的通用层拆出来移植到 Kotlin：**配置驱动的规则提取 + 段落/词典/导入导出 + 可插拔适配器 + 字节级回写编译**。当前只包含通用 `regex` 适配器（`text / bin / json` 三种文件驱动），不包含任何具体引擎特化模块；后续引擎适配器通过 `ScriptTextAdapter` SPI 注册。

代码位置：`app/src/main/java/com/usefulunpacker/scripttext/`

| 文件 | 作用 |
|---|---|
| `ScriptProfile.kt` | Profile JSON schema、正则编译（兼容 Python `(?P<name>)` 下划线命名组）、内置通用模板、工作区 Profile 目录加载 |
| `ScriptTextCore.kt` | 提取模型/定位器、适配器 SPI 与注册表、编码/BOM/转义/JSON 工具 |
| `ScriptRegexAdapter.kt` | 通用 `regex` 适配器：TEXT/BIN/JSON 驱动、规则状态机、`name/unfinish/pre_*/predel_*/AND` 语义、段落装配 |
| `ScriptRegexCompiler.kt` | 通用回写：文本/JSON span 替换、二进制编码替换、`keepBytes` 占位符、`preLen` 长度字段、`addressFix` 指针修正、固定长度/截断填充 |
| `ScriptTextPipeline.kt` | 受限额/取消约束的目录扫描、提取报告、词典/段落导入导出、输出目录原子写入 |
| `UuScriptCommands.kt` | `uu script` CLI / UUT / MCP（通过 `UU_SCRIPT` 技能）入口 |

## Profile JSON（schema=1）

```json
{
  "schema": 1,
  "id": "my-generic-profile",
  "name": "My generic profile",
  "adapter": "regex",
  "driver": "bin",
  "extensions": ["dat"],
  "sourceEncoding": "CP932",
  "targetEncoding": "GBK",
  "separatorMode": "literal",
  "separator": "\\x00",
  "startLine": 0,
  "paragraphSeparator": "\r\n",
  "structure": "paragraph",
  "rules": [
    {"name": "00_skip", "pattern": "^error"},
    {"name": "10_search", "pattern": "^(?P<name>Name.*)$"},
    {"name": "20_search", "pattern": "^(?P<pre_name>「.+」)$"},
    {"name": "30_search", "pattern": "^(?P<unfinish>.*)$"}
  ],
  "options": {
    "postSkip": "^[0-9]",
    "ignoreDecodeError": false,
    "pureText": false,
    "checkJisAllowedSingle": "[ -~]",
    "keepBytes": "[\\x00-\\x08]+",
    "skipIgnoreUnfinish": false,
    "skipIgnoreCtrl": false,
    "lengthPrefix": {"width": 1, "offset": -1, "scale": 1, "add": 0, "strict": true, "relativeToMatch": false},
    "addressFix": [{"pattern": "^(.{4})", "group": 1, "base": 0, "width": 4, "endian": "little"}],
    "lengthPolicy": "variable",
    "padHex": "20",
    "truncate": false,
    "allowEmptyTranslation": false
  }
}
```

- 驱动：`text`（解码后的行/字面分隔/正则分隔）、`bin`（原始字节 + 字节正则，或 `pureText=true` 时先按源编码解码并用字符→字节边界映射）、`json`（解析所有 JSON 字符串值，保留原始转义/空白并在原位替换）。
- 规则数组有序；`*_skip` 或 `kind":"skip"` 命中则跳过该单元并清理段落状态；`search` 规则第一个产出文本的规则生效。
- 捕获组语义兼容 SExtractor：
  - 未命名/普通命名组：文本片段
  - `name`：角色名；`unfinish` / `un`：续接同一段；`pre_name` / `predel_*`：修改上一片段标记；`AND` 可组合（如 `pre_nameANDunfinish`）；末尾数字会被忽略
  - `type_<x>`：标记类型（`select/choice/option` 导出为 CHOICE）
  - `start_<x>` / `end_<x>`：区间标记；`not_<x>`：禁止后续 `pre_x` 添加
  - `skip*` 组不提取
  - 正则支持 Python 风格 `(?P<name>...)`，内部转换为 Java 捕获组并保留组号→名称映射（支持下划线）。
- `bin` 专属能力：
  - `pureText` + 源编码严格解码与字节边界映射
  - `checkJisAllowedSingle` 校验 Shift-JIS 原始字节（允许的单字节用正则描述）
  - `keepBytes` 把匹配到的控制字节替换成 `<HEX>` 占位符，回写时还原；翻译丢失/改动占位符会拒绝写入
  - `lengthPrefix` 读取并在回写时修正长度前缀（`scale` 不整除时按 `padHex` 补齐）
  - `addressFix` 在回写前扫描指针（宽 1..8、大小端、可选 `base`），按文本长度变化修正指向目标/指针位置
  - `lengthPolicy=preserve` 强制写回等长字节（`truncate` 控制超长截断，不足按 `padHex` 填充）
- `sourceEncoding` / `targetEncoding` 支持 `UTF-8 / CP932(Shift-JIS) / GBK / GB18030 / UTF-16 / UTF-16LE / UTF-16BE` 及 JDK 可解析编码；TEXT/JSON 保留兼容 BOM，BIN 按原字节保留未改区域。

## 提取、导出与导入

- `ScriptTextPipeline.extract(root, profile, limits, isCancelled)` 产出：
  - `pieces`：按文件/顺序的片段（`path/line/locator/text/kind/flags/speaker/start/end`）
  - `items`：按 `name/unfinish` 段落状态机合并的 `{name,message}` 逻辑段落
  - `notes / skipped / truncated / filesScanned`
- 翻译模板支持两种格式：
  - `dict`：`{原文: 译文}`（同一原文所有出现位置共用译文；值为空默认保留原文，除非 `allowEmptyTranslation=true`）
  - `items`：`[{name?, message}]`（按顺序对应提取段落；多片段段落按 `paragraphSeparator` 拆分，不匹配时拒绝）
- 编译输出到独立目录，保持相对目录结构；未修改文件按字节原样复制；修改文件经过对应驱动重新编码/替换；每个文件通过临时文件原子落盘。
- 注意：`retry` / 具体引擎的复杂布局修正仍应由将来注册的 `ScriptTextAdapter` 实现；本层只提供规则驱动的通用语义与安全回写基础设施。

## CLI / MCP

```text
uu script profiles [-j]
uu script export <folder> --profile <id|file> [--format dict|items] [-o template.json] [-j]
uu script compile <folder> --profile <id|file> --translations <file> -o <outDir> [-j]
```

- `--profile` 可引用内置 `plain-text` / `plain-json-strings`，也可指向 workspace 下的 JSON 文件或 `.uu-script-profiles/<id>.json`。
- `uu script export` 未给 `-o` 时直接输出翻译模板 JSON；给 `-o` 时写文件并输出摘要（`-j` 为 JSON）。
- `uu script compile` 必须显式给 `-o` 输出目录（不能等于或包含源目录）；`-j` 返回 `profile/filesScanned/filesWritten/changedPieces/unchangedPieces/emptyTranslationPieces/outputs/errors/notes`。
- `uu script` 自动进入 UUT/UU 技能目录（`UU_SCRIPT`），MCP 调用会对源目录、Profile 路径、翻译文件和输出目录进行工作区路径校验。

## 扩展引擎适配器

```kotlin
internal class MyEngineAdapter : ScriptTextAdapter {
    override val id = "my-engine"
    override fun extract(context: ScriptAdapterExtractContext): ScriptDocument { ... }
    override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult { ... }
}
ScriptTextAdapters.register(MyEngineAdapter())
```

Profile 设置 `"adapter":"my-engine"` 即可复用目录扫描、限额/取消、词典/段落模板导出、原子输出和 `uu script` 入口；具体引擎的 VM/字节码解析在适配器内部实现。
