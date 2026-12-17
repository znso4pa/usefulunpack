# 7.3.0 平台前置能力（为 8.0 打底）

7.3.0 在不改变既有解包/预览/终端/IDE/翻译体验的前提下，提前落地了 8.0 所需的六项平台基础。所有路径仍限制在当前工作区或用户选定根目录；本地插件默认安装后停用且不允许自动调用。

## 1. 统一 Task/Chain 内核

- `TaskKernel`（`tasking/TaskKernel.kt`）是 UI、UU/CLI、UUT、本地 MCP 与文件 Agent 共用的任务账本：链 ID 与诊断日志 ID、MCP `taskId` 一致，贯穿界面、日志与工具回执。
- `AppDiagnostics` 的 chain 生命周期自动登记到内核；步骤、错误码、产物、工作区绑定、链耗时与来源（`UI/CLI/MCP/AGENT/UUT/SYSTEM`）均持久化到应用私有 `tasks/task-kernel.json`（原子写入，最近 200 条）；进程重启时运行中任务转为 `INTERRUPTED`。
- 工作区若已初始化为项目，任务结束会在 `chains/<taskId>.json` 留下审计记录；`TaskCenter` 合并显示内核记录、诊断日志与产物，并提供「重试 / 跳过此步 / 标记已处理」恢复入口。
- 调度与额度：`OpScheduler` 按任务优先级排队（用户 UI > CLI/UUT > Agent/MCP）；`TaskQuota` 约束并发任务数（按来源分档）、任务步骤/产物数、工作流步数、插件输出字节；工作流与插件调用通过准入配额执行。
- UU/CLI/UUT/MCP 可用 `uu task list|status|retry|skip|resolve` 查询或恢复；MCP `task_status` 可回退查询内核记录，`task_list` 附带 `chains` 视图；Agent 只读 `TASK_LIST` 提供统一视图。

## 2. 插件进入 Agent/MCP/UU/UUT 调用面（显式权限）

- 设置 → 本地插件仍要求先安装、再启用；新增「允许 Agent / MCP / UU 调用」开关，默认关闭，开启时弹出风险确认。
- 启用并授权后，`WorkspaceSkillRuntime.skills()` / MCP `skill_list` 动态出现 `PLUGIN_<ID>` 工具（按能力提供 `list`/`extract`/`pack`）；Agent 在 ARCHIVES 及以上权限可用，且每次调用仍需用户批准。
- 工作区若已初始化成项目，插件还必须出现在项目 `pluginWhitelist` 中（空列表表示不限制）。
- UU/UUT 支持 `uu plugin list|status|call <id> <list|extract|pack> ...`，也支持对已授权插件归档执行 `uu l/x` 与插件格式打包；自动化上下文未授权的调用返回 `PLUGIN_PERMISSION_REQUIRED` / `PLUGIN_NOT_ALLOWED_IN_WORKSPACE`，不会加载原生库。
- 命令行工具 `uu plugin` 可查看插件启用、自动化授权与工作区白名单状态；SHA-256 校验仍在每次调用前执行。

## 3. Workspace 项目模型

- `WorkspaceProject` 在目录内创建 `.uu-workspace.json` 清单与 `sources/`、`edits/`、`tools/`、`artifacts/`、`chains/` 布局；支持配置编码、词典相对路径、并行度（0–8）与插件白名单，拒绝符号链接、绝对路径与越界路径。
- 入口：IDE 工作区菜单「初始化项目工作区」、`uu workspace init|status|set`、MCP/Agent 工具 `WORKSPACE_PROJECT`。
- 工作流默认输出目录为 `artifacts/`；工作流各步骤共享同一链 ID，并把链记录写入 `chains/`，满足「解包 → 修改 → 回封 → 校验」绑定同一 workspace/chain 的要求。

## 4. Agent 可约束工作流与可分享包

- 策略文件可由 `AgentToolPolicy.document()` 机器读取：包含 `schemaVersion`、`forbid`（如 `RUN_SHELL`、`WRITE_OUTSIDE_WORKSPACE`）、`approvalTiers`、权限矩阵、任务模式、路径边界、额度与最大轮次；`AgentClient` 在主循环前强制校验，禁止列表内的工具永不进入模型工具表或执行路径。
- 审批分档：`WORKSPACE_WRITE`、`DESTRUCTIVE`、`PLUGIN_EXEC`；审批弹窗显示级别；破坏性/插件/工作流调用要求先给出计划。
- 工作流包 `.uuwf` 是 `schema=1` 的 JSON，只允许字面 `uu` 命令（禁止 shell、串联、管道、重定向与越界路径），最多 32 步；可通过 `uu workflow install|export|show|list|remove|run|retry|skip|resolve` 或 MCP/Agent `WORKFLOW` 工具安装、导出、执行与恢复。安装后的工作流也以 `WORKFLOW_<ID>` 动态技能进入 Agent/MCP 技能列表。
- 失败步骤记录 `nextStep` 恢复点：重试从失败步重新执行，跳过失败步后继续剩余步骤；旧任务标记为已处理，新任务通过 `retryOf` 关联原链。内置示例 `workspace-overview` 展示初始化项目并检查目录。

## 5. 内容管道预留接口

- `MediaPipeline` 提供 `MediaPreviewProvider` / `MediaTranscodeProvider` 接口与注册表；内置 provider 包装现有图片/音频/视频/文本预览与音频/视频转换，外部或可选编解码模块可按扩展名/目标格式注册并优先匹配。
- `previewLocalFile` 与媒体转换入口改为通过管线派发；预览/转换仍绑定 TaskKernel 链（`media_preview`、`audio_convert`、`video_convert`）。现有 ffmpeg/MediaCodec 细节保持在 provider 内部，不向上层泄漏。

## 6. 安全边界与资源额度

- 路径沙箱：MCP/Agent 工作区解析、工作流步骤路径预检、工作区项目配置与插件白名单全部做规范化与符号链接/越界拒绝。
- 插件加载策略：安装默认停用、启用与自动化授权分离、授权需确认、移除/停用自动收回自动调用权限。
- 额度：`TaskQuota` 约束并发（全局 4，MCP/Agent/UUT 各 2）、步骤 64、产物 64、跟踪任务 200、工作流 32 步、插件输出 512 MiB；超限返回明确错误码（如 `QUOTA_EXCEEDED` / `OUTPUT_QUOTA_EXCEEDED`），不写半成品。
- UU 与 MCP/Agent 的策略、帮助与启动检查保持同源；新增 UI 文案四语言一致。

## 验证

- 主机单测覆盖：`TaskKernelTest`、`WorkspaceProjectTest`、`WorkflowTest`（含失败重试/跳过恢复与工作区链绑定）、`MediaPipelineTest`、`AgentToolPolicyTest`，以及既有 `AgentClientTest` 更新后的工具矩阵。
- 设备 smoke 增补工作区/工作流/任务恢复/媒体管线/策略文档与插件自动化授权/白名单断言（`inspection_checks` 增加）；仍只使用离线合成样例。
