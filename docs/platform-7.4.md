# 7.4.0 平台接口收口（为 8.0 做最后定版）

7.4.0 不新增独立的 8.0 平台叙事，而是在 7.3.0 六项平台底座之上补齐生产化接口、入口一致性与迁移兼容。版本号提升为 **7.4.0（versionCode 40）**。

## 1. TaskKernel 全链路恢复与配额

- 任务存储升级为带 `schema` 的 v2 对象格式；启动时兼容读取 v1 扁平数组并自动迁移，`retrySpec` 与旧 `recovery` 字段双向兼容。
- `TaskKernel.listJson` 支持 `state / source / workspace` 筛选，返回 `schemaVersion`、`activeCount`、`averageDurationMs` 与排队任务 `etaMs`。
- 新增 `TaskKernel.clearFinished()` 清理已结束记录，活动任务保留。
- 配额由“并发准入”扩展为线程、内存、磁盘与输出大小配额：
  - `TaskQuota` 新增 `maxThreads / maxMemoryBytes / maxDiskBytes`；
  - `tryReserveResources / releaseResources / resourceUsage` 在 workflow、MCP 任务、插件调用中生效；
  - `addOutput` 检查累计输出磁盘占用，超限时不登记新产物。
- 统一恢复入口覆盖 UI、CLI/`uu task`、MCP `task_retry/task_skip/task_resolve`、Agent 工具与工作流：
  - MCP / Agent 工具任务持久化 `mcp_tool` retrySpec（记录技能名、输入与工作区路径，含密码/密钥的请求不落盘）；
  - UI 解压/压缩等重要操作持久化 `ui_command` retrySpec，重启后由无界面 `uu` 重放；
  - 工作流恢复保留参数变量与 `nextStep`，支持 retry/skip/resolve。

## 2. MCP 动态 tools/list

- `tools/list` 现在动态返回当前全部工具，包括 `PLUGIN_<ID>`、`WORKFLOW_<ID>`、`TASK_*` 与 `scan_signatures`；`skill_list` / `skill_call` 继续保留用于按需发现 schema。
- 新增 `task_list` 的来源/工作区筛选与 `task_retry`、`task_skip`、`task_resolve` 工具。
- `WORKFLOW` 工具与动态 `WORKFLOW_<ID>` 技能支持声明参数覆盖。

## 3. Workspace 配置真正被消费

- `.uu-workspace.json` manifest 升级为 schema 2，读取 schema 1 时自动迁移并保留 id/name/config。
- 配置作用域落到实际流程：
  - `encoding`：IDE/翻译模式/文本预览/搜索/MCP 写入默认编码/`LOCALIZATION_CHECK` 与 `uu check` 默认源编码；
  - `dictionary`：`source=target`（或 Tab/`=>`）术语表注入 Agent 与翻译系统上下文；
  - `parallel`：进入工作区时应用到 rar/zip 原生并行线程配置；
  - `pluginWhitelist`：自动调用插件的项目白名单校验；
  - `artifacts/`：CLI/MCP/终端/工作流默认输出目录与项目 UI 展示；
  - `chains/`：任务完成后写入审计记录，可在项目面板查看。
- `workspace_project` 工具新增 `migrate / export / import`；`uu workspace` 新增同名子命令；项目面板支持初始化、编辑、导入导出、打开 artifacts、查看链审计、跳转工作流管理。
- `findFor` 支持从任意子目录定位最近项目工作区。

## 4. 插件按能力授权与媒体 Provider

- 插件自动化授权从整插件开关升级为 `PluginCapability` 分能力授权：
  `list / extract / pack / progress / media-preview / transcode`。
- 旧 `local_plugins_tools` 授权集合在首次读取时迁移到 `local_plugins_caps_v2`，只授予插件声明且原语义覆盖的 list/extract/pack/progress 能力。
- 插件详情页展示 6 个分能力开关，开启前逐项确认；关闭插件或移除插件时清空能力授权。
- `PluginAccess.requirePlugin/requireFormat` 按操作能力校验；`plugin_list`、`uu plugin status -j` 返回 `allowedCapabilities`。
- 插件调用进度与取消接入 TaskKernel step 明细与 TaskCenter 取消控件（v2 progress 回调轮询写入 step detail）。
- `MediaPipeline` 支持多 provider 顺序回退与异常回退，新增：
  - `registerPluginPreviewProvider / registerPluginTranscodeProvider`，按 `media-preview` / `transcode` 能力门控；
  - provider 描述带 `engine` 字段（内置音视频转换明确标注 `ffmpeg+mediacodec/v2v`，其中 v2v 为 video-core 可选的编译特性，系统 MediaCodec 路径在原生侧兜底）。

## 5. 工作区与工作流产品化

- `.uuwf` 在 schema 1 内向后兼容地扩展：
  - `parameters` 声明与 `${name}` 占位符；
  - 步骤 `condition`（`key`、`!key`、`key=value`、`key!=value`，支持 `&&` 串联）；
  - 步骤 `retries`（0..3）重试策略；
  - `version` 格式校验（如 `1.0`、`1.2.3`）；
  - 未知占位符、未声明参数/条件、越权路径与非法版本在安装时全部拒绝。
- 内置模板库扩展为：项目工作区总览、汉化检查、解包回封校验、译文目录比对。
- 新增设置页“工作流”管理界面：安装（JSON 或工作区路径）、查看参数/条件/重试与步骤、带参数运行、导出复制 JSON、删除；恢复统一在任务中心处理。
- IDE 顶栏新增“项目工作区”入口；翻译模式与 IDE 显示项目工作区及 `artifacts/` 状态。

## 6. 任务中心与策略可配置

- 任务中心新增来源/状态/工作区筛选、活动与平均耗时摘要、排队预计等待时间、全部报告导出（项目工作区写入 `artifacts/task-report-*.txt`，否则复制剪贴板）、清理历史、步骤明细展开/收起与人工处理备注。
- `AgentToolPolicy` 支持工作区 `.uu-policy.json`（schema 1）收紧式覆盖：
  - 追加 `forbid` 工具（支持前缀 `*` 通配）；
  - 提升 `approvalTiers`（只允许提高审批级别）；
  - 收紧 `quotas`（并发、线程、内存、磁盘、输出等取默认值与配置值的较小者）；
  - `document()` 输出生效策略、覆盖标记与解析错误；设置页新增“Agent 工具策略”查看/复制/编辑/重置界面。

## 7. 通用脚本框架与脚本汉化中心

- 新增 `scripttext` 通用框架（SExtractor 风格、无引擎特化）：JSON `ScriptProfile` schema 1、Python/SExtractor 命名组正则规则与段落/`name`/`unfinish`/`pre_*` 语义、TEXT/BIN/JSON 驱动、`ScriptTextAdapter` SPI 与可扩展 Profile/翻译导入导出。
- 二进制通用回写管线支持 `keepBytes` 占位保护、`lengthPrefix`、`addressFix` 指针修正、`lengthPolicy=preserve` 固定长度与编码/BOM 保持；`strict` 解码/编码与占位符校验阻止不安全写入。
- 脚本汉化中心界面（翻译模式首页、设置页、项目工作区入口）：管理内置/工作区 Profile JSON、提取并搜索片段、编辑或载入词典/`{name,message}` 译文、配置输出目录，先展示回写预检再确认写入完整镜像副本。
- `ScriptTextPipeline.preflight` 与 `uu script compile --dry-run` 仅生成计划与错误/改动报告，不创建输出目录或写入文件；正式编译以临时文件原子落盘并保持源目录只读。
- 工作区联动：Profile 未显式指定编码时继承工作区 `encoding`，`dictionary` 的 `source=target` 条目预填导出模板，UI 默认输出到 `artifacts/script-<profile>-<时间>/` 并把产物与任务链写入 `chains/`。
- 新增内置 `.uuwf` 模板 `script-extract` 与 `script-compile`（预检后由 `write=yes` 控制写入），复用工作区参数/条件/恢复链路。

## 8. 兼容迁移与验证

- 迁移覆盖：`.uu-workspace.json` v1→v2、TaskKernel v1 数组→v2 对象、`.uuwf` 旧包缺省字段、插件授权旧集合→分能力映射。
- 主机测试新增 `Platform74Test`（11 项）覆盖迁移、配额、工作流参数/条件/恢复、工作区编码/词典、MCP 动态工具与任务恢复、持久化 MCP/UI 重放、插件能力迁移与媒体 provider 门控、策略覆盖与 UI 命令重放安全；`ScriptFrameworkTest`（13 项）与 `ScriptLocalizationClosureTest`（4 项）覆盖通用脚本提取/回写、预检、Profile 存储、工作区联动与内置脚本工作流。
- 真机 smoke 新增 7.4 平台断言（工作流参数与条件跳过、旧工作区迁移、策略文件收紧、插件能力迁移与媒体门控、动态 `tools/list`、插件分能力拒绝/恢复）及脚本导出/预检/编译/内置模板断言。

## 安全边界

- `retrySpec` 不保存密码、密钥等敏感字段；含密码的插件/归档调用不生成持久化重试规格。
- 工作流仍仅允许字面 `uu` 命令，不支持 shell、串联、管道、重定向与越界路径。
- 策略文件只能收紧安全限制，不能放开内置 `RUN_SHELL` 等禁止项或降低审批级别。
- 外部媒体 provider 仅在用户显式授予对应能力后生效；内置 provider 与文本预览回退始终保留。
