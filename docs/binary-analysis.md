# 二进制分析与 UUT 循环

这一页是未知文件分析的稳定命令行契约。能力都从 `uu` / UUT 暴露，不需要模型内置专用工具；内置 Agent 工具只是同一实现的薄封装。

## 命令（全部只读）

| 命令 | 输出 | 边界 |
|---|---|---|
| `uu inspect <file\|fN>` | JSON：头尾十六进制、尾部反转文件头候选、PE 深度结构（数据目录、导入/导出、资源、节熵、overlay）或 ELF 摘要（节、程序头、`DT_NEEDED`、动态符号、notes/build-id、符号版本） | 每侧最多 64 字节；结构字段均有数量和大小上限 |
| `uu entropy <file\|fN> [offset] [len]` | JSON：分块 Shannon 熵、最高/最低/均值、高熵区间、`nextOffset` | 每次最多 16 MiB / 256 块；高熵不等于加密 |
| `uu strings <file\|fN> [min] [-e ENC] [-n max] [-a]` | 带偏移的可读串 | `ascii/utf8/utf16le/utf16be/shift_jis/gbk`；默认最多 8 MiB |
| `uu struct <file\|fN> <schema.json> [offset]` | JSON：字段偏移、值、截断/溢出/未解析错误 | 声明式 Schema；不执行表达式或代码 |
| `uu hex <file\|fN> [offset] [len] [-j]` | 文本十六进制；`-j` 输出 `offset/hex/ascii/nextOffset/eof` | 每调用最多 8 KiB |
| `uu disasm <file\|fN> [offset] [len] [--arch x86\|x64] [--max N] [--text]` | JSON：PE 机器/节/入口、指令地址/原始字节/文本/分支目标；`--text` 输出可读表格 | PE `.exe/.dll` 自动识别 x86/x64；最多 4 KiB / 128 条；子集解码器，未知字节为 `.byte` |
| `uu json <file.json> <path>` 或 `... \| json <path>` | 取字段/数组下标；支持 `summary.max`、`fields[0].offset` | 不做 jq 表达式或过滤器 |

PE 的入口地址按 `imageBase + entryRva` 展示，PE32+ 的 64 位 imageBase 按十六进制字符串展示。PE 结构解析包含导入表、导出表、资源目录、数据目录、overlay 和节区熵摘要；ELF 解析包含 32/64 位头、节、程序头、依赖库、动态符号、notes/build-id 及版本定义/需求摘要（`buildId`、`notes`、`versionDefinitions`、`versionRequirements`、`versionedSymbols`，动态符号可带 `version`/`versionHidden`）。两者均为有界只读解析。反汇编结果中的分支/调用目标会额外带 `targetAddress` 与可映射时的 `targetOffset`；`--text` 在终端显示地址/字节/指令表格。反汇编结果是定位辅助，不是控制流、安全或兼容性结论。

## 文件界面

长按文件、预览文件的选择菜单或文件信息弹窗中的「二进制分析」会打开只读分析面板，包含概览（格式/架构/入口/overlay/熵热图/节区；点击节区可跳转到对应文件偏移的反汇编）、反汇编（入口或偏移分页、十六进制跳转偏移输入、分支目标提示、复制）、字符串（多编码、搜索、点击复制）和结构（PE/ELF 详情；可复制 PE/ELF JSON 报告，PE 导入表按 DLL 折叠展开，ELF 展示 notes/build-id 与符号版本摘要）四个标签。面板不写文件、不执行代码；它复用与 `uu`/MCP/Agent 相同的解析核心。

## Schema 形状

```json
{
  "name": "Example",
  "fields": [
    {"name": "magic", "type": "bytes", "length": 4},
    {"name": "version", "type": "u32le"},
    {"name": "offset", "type": "u64le"},
    {"name": "items", "type": "array", "count": 2, "fields": [
      {"name": "value", "type": "u16le"}
    ]}
  ]
}
```

支持 `bytes`、`skip`、`u8/i8`、`u16/i16/u32/i32/u64/i64`（`le/be`）、`f32/f64`（`le/be`）、`array`，字段可用 `offset`（相对解析起点）。字节字段只回显预览；错误以 `errors` 数组返回。

## UUT 循环

`set` 捕获命令输出后，用管道 `json` 取游标，不需要临时文件：

```uut
set next = $(uu entropy game.dat 0 65536 | json nextOffset)
while next > 0
  echo checking from $next
  set next = $(uu entropy game.dat $next 65536 | json nextOffset)
end

set magic = $(uu struct game.dat schema.json 0 | json fields[0].hex)
echo magic=$magic
```

`uu inspect` / `uu disasm` 支持 `fN` 字节区间（`uu scan game.dat` 后），因此可以把扫描命中直接交给后续分析。长扫描显示进度行，可点进度行确认取消。UUT 循环、分支和算术边界见 `uu docs`。

UUT 条件中的 `$var` 在比较两侧都会展开（`if n = $m`、`assert n = $m`），`assert <条件>` 为假时立即以退出码 1 停止脚本。管道过滤器支持 `grep [-i|-v|-c|-n]`、`head/tail [-n N]`、`wc [-l|-w|-c]`、`sort [-r|-n|-u]`、`uniq [-c|-d|-u]` 与 `json <path>`；非零退出命令的输出仍会传给后续过滤段。

## 与其他接口的关系

- 本地 MCP 通过 `BINARY_*` / `UU_*` skill 暴露同一实现对 `WorkspaceSkillRuntime` 调用；外部 AI 也可以只依据本页和 `uu docs` 使用 CLI/UUT。
- 插件格式（`plugin:<id>`）仍由 `uu l/x/c` 统一调度；插件能力位和扩展名在启用后进入对应分派，不绕过宿主校验。
- `uu disasm` 和 `BINARY_DISASM` 目前覆盖 PE x86/x64 和原始 x86/x64 字节的常见指令子集；ELF 可查看节/依赖/符号摘要，但 ARM/ARM64 反汇编、.NET 元数据、导入表重写和完整反编译不在当前边界内。
