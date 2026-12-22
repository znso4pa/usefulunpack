# UsefulUnpack

> 当前开发版本：**7.5.0** · `versionCode 41`。本文对应 `main` 源码，已发布安装包见 [Releases](https://github.com/znso4pa/usefulunpack/releases)。[CI 范围与本地检查](docs/ci.md)。

[**中文**](README-zh.md) | [**English**](README.md) | [**繁體中文**](README-zh-TW.md) | [**日本語**](README-ja.md)

轻量级 Android 文件管理器 & 归档打包/解压工具

支持 **XP3**（吉里吉里）、**PFS**（Artemis）、**NSA/SAR**（NScripter）、**YPF**（YU-RIS）、**RGSS**（RPG Maker XP/VX/VX Ace）、**KSD**（吉里吉里2）、**RPA**（Ren'Py）、**INT**（CatSystem2）、**BGI/Ethornell**（`.arc`）、**Lucifen**（`.lpk`）、**ISO 9660** 光盘镜像，以及 **ZIP**、**7z**、**RAR**、**TAR**、**GZIP**、**BZIP2**、**XZ**、**ZSTD**、**LZMA**、**LZ4** 等通用格式，由 Rust 原生核心处理；各格式的读写能力见下表。

---

## 功能

| 功能 | 说明 |
|------|------|
| **Agent 翻译工作台** | 从文本预览或搜索命中打开独立标签页。选段翻译后可从首行逐句试读，关闭后从会话接着改。支持撤销，第三档权限确认后保存副本。[使用与真机测试](docs/agent-translation.md)。 |
| **项目术语 / 确认译文记忆** | 工作台更多菜单：手动启用命中术语和人物卡；仅收录确认行，精确检索、预览套用与撤销。术语规则与记忆支持通过剪贴板以 JSON/CSV 导入导出；记忆复用不请求模型。[使用说明](docs/agent-translation.md)。 |
| **文件 Agent / 任务中心** | 从首页或更多菜单进入。四档权限、任务模式、本地会话、按需文档和改动回执。只读二进制探针（`binary_inspect`、`binary_read`、`binary_entropy`、`binary_strings`、`binary_struct`、`binary_disasm`）支持有界多轮调查、偏移、分页与 PE `.exe/.dll` 反汇编。文件工具在本地执行；模型会话及获准工具结果发送到用户配置的 Base URL。[本地 MCP](docs/local-mcp.md) · [Token 验收](docs/agent-token-matrix.md)。 |
| **四模式首页 / IDE / 翻译模式** | 手机竖屏与平板横屏使用固定一屏首页（文件、终端、IDE 工作区、翻译四张模式卡）；手机横屏和矮屏自动切换为可滚动布局。IDE 模式支持工作区文本编辑、撤销/重做、查找替换、跳转行、编码选择、安全保存/副本与过期源检查；翻译模式复用现有工作台与最近会话。模式层共用顶部栏、保留 tab 栏与弹窗/触摸护盾层级，并带按下缩放、卡片渐入与模式切换动效。 |
| **目录对比 / UU 检查** | 长按文件夹 → 与另一个目录对比。只读比较真实字节、筛选变化，在原窗口查看文本增删。共享 `COMPARE_DIRECTORY`、`uu dircmp` / `uu check`，UUT 可直接调用。[规则与退出码](docs/directory-comparison.md)。 |
| **项目交付检查** | 目录对比进入，配对文本目录，保留缺失/额外与未覆盖范围，手动导出本地哈希报告；复用 `uu check --project` / MCP 接口。[范围](docs/agent-translation.md)。 |
| **二进制分析 / PE 反汇编** | 只读 `uu inspect / entropy / strings / struct / json / disasm`，有界 JSON 输出并可用 UUT 循环；PE 导入/导出/资源/overlay、ELF 节/依赖/符号摘要、`disasm --text` 可读输出，以及应用内四标签二进制分析面板（概览/反汇编/字符串/结构）。未知字节保留 `.byte`，不构成控制流或安全结论。[命令契约](docs/binary-analysis.md)。 |
| **引擎文本提取** | 长按游戏文件夹 → **提取可翻译文本**。只读扫描 KAG/Tyrano 脚本、Ren'Py `.rpy` 与 RPG Maker MV/MZ 的 data JSON；结果显示物理行号或事件/页面/命令定位、说话人、搜索与源文件预览。文本行可在工作台打开、另存 `原名.edited.扩展名` 副本，或写回原文件（自动 `.bak` 备份、保留编码/BOM、过期源拒绝与原子替换）；结构化 JSON 行保持只读。 |
| **脚本本地化中心** | 通用 Profile 驱动的提取与回写：管理内置/工作区 ScriptProfile JSON，搜索提取片段，编辑或载入词典、`{name,message}` 段落或 CSV/TSV 译文，先做带逐片段 diff 的回写预检，再仅输出改动文件或写入完整镜像副本。接入工作区编码/词典默认值、`artifacts/` 输出与任务链审计。内置引擎适配器覆盖 Ren'Py `.rpy`、KAG/Tyrano `.ks/.scn` 与 RPG Maker MV/MZ data JSON（文本/JSON 级，不做 VM/字节码特化）。CLI 提供 `uu script profiles/export/compile [--dry-run] [--changed-only]`，并新增内置 `script-extract` / `script-compile` 工作流。[Profile 与规则](docs/script-framework.md)。 |
| **批量重命名** | 跨窗口多选文件后，用查找替换、正则或 `{name}/{ext}/{n}` 模板批量改名；执行前实时预览改动与冲突，采用两阶段回滚避免部分改名。 |
| **归档格式转换** | 长按 ZIP、7z 或 TAR 归档 → 转换为另一种格式。内容解到缓存后重新封包并另存到源归档旁，原文件不动；支持进度、取消、源密码输入与任务产物记录。 |
| **汉化检查** | 文本预览 → 汉化检查。完全本地只读，默认仅严格编码；确认语法与逐行对应后可启用 Python 格式字段 / POSIX printf 参数检查。明确显示跳过范围，Agent/MCP 共享分页摘要。[规则与限制](docs/localization-check.md)。 |
| **日志与通用组件** | 设置 → 日志与诊断 / 通用组件。按用户操作分链，界面与本地日志共用短 ID，取消与清理失败可追溯；日志由用户主动分享。 |
| **本地原生插件** | 实验性插件入口：安装为 arm64/armv7 编译的 `.zip`，探测 ABI v1/v2，再测试列表/解压/封包；ABI v2 支持协同进度、当前条目名与取消。启用扩展名进入预览/解压/压缩/合并。插件加载后与 App 同进程、同 UID 并继承全部已授权限，没有内核沙箱；只安装审查过的代码。Agent、MCP 与 UU/UUT 不会自动加载。[ABI](docs/local-plugins.md)。 |
| ✂️ **XP3** | 解压 + 封包吉里吉里 `.xp3`；**cxdec 内容过滤**（经典）可识别、可显示（预览标题 / 扫描 / `uu l`）并**可回写** —— 重封 cxdec 游戏的归档会保持原加密 |
| 📦 **PFS** | 解压 + 封包 Artemis `.pfs` / `.pf6` / `.pf8` |
| 📜 **NSA/SAR** | 解压 NScripter `.nsa` / `.sar` 封包（LZSS + SPB），**封包**（stored / LZSS） |
| 📦 **YPF** | 解压 YU-RIS `.ypf` 封包，三层自适应边界检测 |
| 🐍 **INT** | 解压 CatSystem2（KIF）`.int`：条目名逐条置换、偏移/大小与载荷走 Blowfish，**密钥来自游戏 exe 的 key_code / v_code / v_code2 资源**，所以 .int 旁边要有那个 exe；无 exe 明确报错不猜 |
| 🏗️ **BGI/Ethornell** | 解压 `.arc` 封包：经典的 `Pack`+`File    ` 布局与 Buriko 的 `BURI`+`KO ARC20` 都由包头自动区分，不用用户选。`DSC FORMAT 1.00` 条目（带密钥的规范 Huffman）就地解码。**只读格式，不封包** —— 参考实现写不了，DSC 编码器也从未公开 |
| 🔐 **Lucifen LPK** | 解压并封包 Lucifen 引擎 `.lpk`。密钥由**文件名**派生，所以打出来的包必须用游戏期望的原名；索引是加密的字母 trie，条目还可能再叠 LZSS / 整体混淆 / 头部加密。整包前缀只存在**索引里一份**，不在每个条目重复，所以条目记录的 size 是还原后的长度、不是磁盘上的字节数。常量有**两套**，由包头自动探测。数据包按文件逐个加密：密钥对取自同目录 `SCRIPT.LPK`，缺失时会**扫描游戏目录暴力恢复**（每个候选都要通过真实索引结构校验）。**可封包，但不做压缩** —— 引擎的 LZSS 编码器从未公开，写错会静默产出坏文件 |
| 🐍 **RPA** | 解压 + 封包 Ren'Py `.rpa` / `.rpi`；索引是 zlib 压缩的 Python pickle，RPA-1.0 / 2.0 / 3.0 三种形态（另兼容 RPA-3.2 / 4.0 与 ALT-1.0），条目名为 UTF-8；**封包写出 RPA-3.0，pickle 协议 2**（Python 2 时代的 Ren'Py 6.x 与现代引擎都能读），可编辑脚本；ZiX-12A/B 需要游戏自带的 `renpy/loader.pyo`，明确报错不猜 |
| 🎮 **RGSS** | 解压 + 打包 RPG Maker 加密归档：`.rgssad`（XP）、`.rgss2a`（VX）、`.rgss3a`（VX Ace）；布局按包头自动识别，三种扩展名互相都能打开；文件名 UTF-8 / Shift-JIS；可编辑脚本；**封包产物默认命名为 `Game.<ext>`**（RPG Maker 只认这个名字），封包选项里可关 |
| 🎮 **RPG Maker MV/MZ** | 解码 + 回封逐文件混淆素材（回封需自填密钥）：`.rpgmvp` 图片、`.rpgmvo` 音频、`.rpgmvm` 视频（以及 MZ 的 `.png_` / `.ogg_` / `.m4a_`）；16 字节文件头可从文件自身还原，**无需密钥**（文件没有扩展名时也认得出来，靠内容判断类型）；回封密钥接受 32 位十六进制（原样使用）或任意文本（按 RPG Maker 的规则做 MD5）；**每个格式只收自己的类型：`.rpgmvp` 收 `.png`、`.rpgmvo` 收 `.ogg`、`.rpgmvm` 收 `.m4a`**，其余一律拦住，因为引擎是按扩展名选解码器的；产物按真实扩展名命名，可直接进图片 / 音频预览；批量模式一次解码整个文件夹 |
| 💾 **KSD** | 解压/打包 `.ksd`（mode 0/1/2 解扰 + UTF-16→UTF-8） |
| 🗜️ **ZIP** | 浏览和提取标准 ZIP 压缩包，支持压缩、加密；**包内编辑**（替换/删除/新增条目，**未触及加密条目保留 AES**，保存为 `原名-cn.zip` 副本不破坏原归档）；**PKWARE 多盘分卷**（`.z01/.z02/.zip`，支持**跨盘条目**） |
| 📦 **7z** | 浏览和提取 7-Zip 压缩包，支持压缩、加密；**包内编辑**（编辑脚本后重压为 `原名-cn.7z` 副本） |
| 🗜️ **RAR** | 解压 RAR 封包（RAR4/5），支持密码；**头加密（-hp）归档**弹密码框后可用密码预览/解压；**>64MB 成员流式解码**（字节级进度、内存有界，100~500MB 成员不再整块缓冲）；**非 solid 归档选中解压/预览随机访问**（末尾 txt 秒开，跳过前面所有成员）；**Huffman 查表解码加速**（~30%） |
| ⚡ **LZ4** | 打包/解包 LZ4 帧压缩文件 |
| 🗜️ **TAR** | 打包/解包 `.tar`、`.tar.gz`、`.tgz`、`.tar.bz2`、`.tbz2`、`.tar.xz`、`.txz`、`.tar.zst` |
| 🗜️ **GZIP** | 打包/解包 `.gz` |
| 🗜️ **BZIP2** | 打包/解包 `.bz2` |
| 🗜️ **XZ** | 打包/解包 `.xz` |
| 🗜️ **ZSTD** | 打包/解包 `.zst` |
| 🗜️ **LZMA** | 打包/解包 `.lzma` |
| 💿 **ISO 9660** | 浏览和提取 ISO 光盘镜像，**封包**（Level 1）；**CSO↔ISO 双向转换**（PSP CISO） |
| 🔍 **归档预览** | 树形预览归档内容，可折叠/展开，复选框选择性解压 |
| 📊 **预览统计** | 实时文件总数/总大小 + 已选统计 |
| 🔎 **全局搜索** | 文件名搜索 + 内容搜索（支持 30+ 文本格式），结果高亮导航，继续扫描 |
| 📦 **归档内搜索** | 预览归档时一键解包并搜索内部文件，复刻全局搜索的完整功能 |
| 🖼️ **文件预览** | 图片（JPG/PNG/**GIF/WebP 动图**/BMP）、音频、视频、文本/代码（md/rtf/yaml/vtt/csv/xhtml/vsq/ksc…）直接预览，搜索结果自动跳转匹配行；**Markdown/RTF 富文本渲染**（渲染/纯文本切换）；大文本有界读取不 OOM，预览框更大 + **可拖滚动条** |
| 📂 **本地预览** | 浏览器中直接点击可预览文件 |
| 🗂 **文件浏览器** | 类 ZArchiver 界面，路径面包屑，文件夹 ⭐ 星标 |
| 🪟 **多窗口 Tab** | 最多 6 个独立窗口（ViewPager2 滑动切换，可新建/关闭），每窗口各自记住路径、选中文件、多选状态、批量栏与粘贴/移动状态，互不串扰；**长按标签可重命名窗口**；Chrome 式顶置 Tab 栏（活动标签圆角高亮） |
| 📦 **内嵌归档预览** | FAB 预览归档直接渲染进当前窗口（非弹窗），**预览时可滑动切换窗口**；底部一键解压全部/提取选中/合并到（无可合并目标时按钮置灰，不会点出死路），顶栏搜索 + **⋮ 溢出菜单**（编辑/ZIP 管理/ISO 转换，按格式显隐，不支持时 toast 提示）；预览中进入全局搜索后关闭搜索回到预览 |
| 🔀 **跨归档合并提取** | 预览勾选条目 → 「合并到…」→ 目标可选**本文件夹，或其他窗口正打开的归档**（分组列表，标注所属窗口）→ 把源的选中条目与目标解包到同一个暂存目录（同名路径由源覆盖），再封包成 `目标-cn.ext` 副本放在目标旁边。**目标全程只读、原归档一个字节不动**，所以合并进别人正预览着的归档也是安全的；没有可合并目标时按钮置灰 |
| 📍 **选择路径/文件方式** | 一般设置可选「直接打开路径界面」或「在新窗口中打开选择」——后者开新窗口浏览选择，选中后关闭该窗口返回原窗口（适用于搜索范围/提取目标/ZIP 加条目/压缩目标） |
| 📌 **书签** | 文件夹星标 + 侧滑抽屉 |
| 🏠 **根目录** | 一键回到 `/storage/emulated/0` |
| 🗜️ **通用压缩** | ZIP/7z + gzip/bzip2/xz/zstd/lzma/lz4（单文件）+ tar（文件夹 5 变体）+ xp3/pfs/nsa/iso/ksd，5 级压缩程度，AES-256（ZIP） |
| 📚 **分卷支持** | 解压 `.7z.001` / `.zip.001` / `.rar` 分卷；zip/7z 压缩支持按大小切分卷（兼容 7-Zip） |
| 🎚️ **自定义分卷大小** | 分卷大小自定义（MB/GB，1MB~2GB） |
| 🔐 **解压密码** | 加密的 ZIP/7z/RAR 先弹密码框再解压；批量解压只需输入一次密码，全部归档复用 |
| 🔒 **密码标记** | 文件浏览器和预览列表中，需要密码的归档显示锁图标 |
| 📊 **双层进度条** | 顶部=全量进度，底部=当前文件进度（解压+压缩）；大（>64MB）RAR 成员流式解码，顶条字节级平滑推进而非每文件跳段 |
| 📋 **分组格式选择器** | 可滚动分组格式选择（通用压缩 / 单文件 / 其他），解压/批量/压缩共用 |
| 📄 **单文件压缩按钮** | 压缩模式下点击任意文件，右下角弹出压缩按钮 |
| 📦 **批量压缩选择器** | 批量合并/分别压缩都弹格式选择器，合并排除单文件格式 |
| ✂️ **文件操作** | 长按重命名、移动、删除（默认进回收站；永久删除需明确选择或配置）、新建文件夹 |
| ☑️ **多选批量** | 进入多选模式后批量解压/压缩/删除/移动 |
| 📂 **批量预览** | 多选归档统一查看内容并勾选解压 |
| 🛡️ **防连点** | 800ms 冷却 |
| 🌙 **深色主题** | 护眼暗色 |
| 🔬 **签名扫描** | Rust scan-core 引擎：**119 种签名 / 204 个魔数模式**任意偏移检测（含 **tar** `ustar` 与 **ISO 9660**），逐格式头部验证（真实大小 + 文件数），**gzip/xz/lzma 解压 dry-run 降误报**，**头加密 RAR5 兜底**，AhoCorasick 匹配器缓存、嵌套 tar/zip 条目扫描、流式扫描（整文件不进内存），一键解压或切割（dd）原始片段——夹在其它文件中间的归档也能找出来 |
| 🖥️ **内置终端（CLI）** | 全屏终端 + `uu` 命令集——`uu fmt / help / info / l / cat / hash / grep / cp / mv / rn / rm / mkdir / tree / du / stat / x / c / set / scan / cso / enc / mvdec / rmd / add / find / diff / hex / strings / inspect / entropy / struct / json / disasm / draft / engine / sed / tr / guess / script / task / workspace / workflow / plugin / img / fd / b64`；支持管道（`| grep/head/tail/wc/sort/uniq/json <路径>`；支持 `grep -i/-v/-c/-n`、`head/tail -n N`、`wc -l/-w/-c`、`sort -r/-n/-u`、`uniq -c/-d/-u`）、`> 文件` 重定向、`&&` / `;` 串联，以及 `uu run <file.uut>` 的 **UUT 脚本**（变量、`$1`/`$argc` 脚本参数、`$(...)` 捕获输出、行内与块式 `if`/`else`、`for a in *.zip ... end`、`for i in 1..5` 计数循环、`while` + `break`/`continue`、`else if` 链、整数算术（`set n = $n + 1`，含取模）、数值比较（`if n > 3`）、`assert <条件>` 自检（为假停止）、比较两侧 `$var` 展开、`||` 串联、`for x in $(命令)` 按行遍历输出、`if exist <路径>` 文件测试、`$?`（上一条退出码）与 `return [退出码]`；只允许 `uu`/`ls`/`cd`/`pwd`/`help`/`echo`，脚本永远不会变成 shell）。无界面 UUT 自动化通过已配对的本地 MCP 执行。解压/封包的进度**只写在终端里**（约 30 字符 ASCII 条 + 字节数/当前文件名/条目计数，不弹任何对话框），完成给 all set 提示。解压可按通配符挑条目（`uu x game.xp3 "*.png"`），`uu l -j` 输出原始条目 JSON（`n/s/d/e`）给脚本用、`uu l -t` 把条目画成树；`uu cp / uu mv` 支持 `-f` 覆盖（幂等脚本）、`uu l -S` 按大小排序（`uu l` 还会报出吉里吉里归档的 cxdec 加密状态）、`uu cat` 可直接读纯文本文件（`-e` 强制编码）、`uu rmd` 条目通配、UUT 行尾支持 `#` 注释；扫描命中注册为 `fN` 字节区间描述符：`uu scan video.mp4` 后 `uu l f3` 直接列内嵌 ZIP，无需先落盘；内建 `ls / pwd / cd`（cd 导航终端扎根的窗口），其余命令走系统 shell。按 tab 扎根：切走隐藏、切回会话还在 |
| 🪟 **预览工作区** | 归档预览 ⋮ →「在窗口中打开」：包内容实体化成普通浏览窗口，多选/复制/移动/重命名/分享/文件信息全部白拿；套娃归档天然递归（工作区里还能再开工作区）；大包（>200MB）先确认；关闭时可选清理缓存；缓存仍在时会话恢复直接还原 |
| 🔤 **文本编码** | 全局文本编码设置（UTF-8 / SHIFT-JIS / GBK / UTF-16）严格应用于所有文本预览与内容搜索；UTF-8/UTF-16 自动去 BOM 且 **按 BOM 自动探测**（UTF-16 脚本开箱即显）；预览/编辑器内置编码切换行，切完立即重渲染；乱码提示 + 严格 UTF-8 校验兜住"合法但错"的交叉误读 |
| ✏️ **归档文本编辑** | 在 XP3/PFS 归档里改脚本/文本：解包 → 选脚本（`.ks`/`.tjs`/`.csv`…）→ 显式编码 + 原 BOM 保真地编辑 → 重新打包成 `原名-cn.xp3/pfs`，应用内完整闭环 |
| 🎨 **图片编辑器** | 图片预览 **⋮** 菜单进入：水彩/荧光笔（色板 + 透明度 + 粗细 —— 每条笔画**记住自己画时的透明度**，所以调低不透明度不会把已画的笔迹重新着色）、**矩形裁剪**（拖框 → 再点「裁剪」确认）、**拉伸到 1:1 / 4:3 / 3:4 / 16:9 / 9:16**、**像素取色**（按住拖动自动采样，点击读数复制 HEX/RGB）、**双指缩放（1–8×）+ 平移**、撤销/还原。另存 `原名-edit.png` 副本——不覆盖原图（~2048px 工作上限，旋转安全自动保存 + 恢复提示） |
| 🔄 **图片格式转换** | 图片预览 **⋮** 菜单：静态 **JPG/PNG/WebP 互转**，以及**动图 GIF/WebP → 静态首帧**（JPG/PNG/WebP）。另存副本，不覆盖原图 |
| 📤 **分享** | 长按任意文件 → **分享**：经 FileProvider + `ACTION_SEND` 交给其他应用——无需联网权限、无需改 manifest |
| 💾 **恢复上次会话** | 设置 → **通用设置** →「恢复上次会话」：启动时重开上次的窗口/目录**以及打开着的归档预览**（最多 6 个 tab，超出弹 toast）。回收站设置从设置首页单独进入 |
| 🎨 **UI 全面重构** | 统一设计令牌（圆角/间距/字号/行高）、所有预览的 **⋮ 溢出菜单**、平板/横屏对话框限宽、**宽屏主从布局**（≥600dp 文件列表在左 + 窗口内预览在右） |
| 🖱️ **可拖滚动** | 长列表（归档预览/扫描结果/脚本列表/浏览器/搜索）有常显可拖快滑把手；文本预览/编辑器有自定义可拖滚动条（荣耀/EMUI 兼容） |
| 🔄 **自动刷新** | 后台监听当前目录，文件列表自动同步——重命名/移动/删除/解压/压缩及外部改动（adb push、USB）无需退出重进 |
| ✂️ **精确切割** | 签名扫描的切割/解压按验证出的归档大小（zip/rar/7z/zstd/lz4/iso）精确切取——夹在其它文件中间的归档（如 `mp4 + zip + mp4`）能干净提出，不带尾部数据，解压成功 |
| 📲 **APK 安装** | 点 APK 调系统安装器（FileProvider + PackageInstaller 兜底）；安装前可选保留副本（部分系统安装器装完会删除安装包） |
| 🦀 **Rust 核心** | 每种格式独立 `.so`，互不干扰（26 个原生核心，含签名扫描与音视频转换） |
| 🔒 **权限与网络** | 文件操作使用存储权限；可选本机 MCP 绑定回环接口；启用 Agent 时仅向用户配置的模型 Base URL 发送会话及获准工具结果 |

## 多窗口常见问题（FAQ）

**1. 三个窗口同时解压，会不会 OOM？**

归档操作共享 3 个全局并发槽位（`OpScheduler`）：使用同一个原生库（同格式家族）的操作会按序排队，不同原生库的操作可以并行；跨归档合并会原子预留源和目标两个原生库。取消排队中的任务不会打断正在运行的同格式任务。注意单个归档内部的「并行解压线程」仍是全局设置（RAR 非 solid ≤4 线程、ZIP 条目级并行 ≤32MiB batch，大成员 >64MB 流式解码），多任务并行时总体内存占用会相应叠加。

**2. 多窗口同时打开同一个文件，改动会同步到其他窗口吗？**

每窗口有独立的目录监听（FileObserver）。**两个窗口在同一个目录时**（如都在 `/Download`），任一窗口解压/改名/删除产生目录事件，两个监听各自收到并各自刷新——**即刻同步**。两个窗口在不同目录则互不干扰。

同一归档（含分卷，如 `name.zip.001/.zip` 视为一体）**不会同时在两个窗口打开**：内置同归档互斥锁（OpenArchiveRegistry），第二个窗口尝试打开时会提示「该归档已在『窗口 N』打开」并自动跳到那个窗口。归档预览/编辑期间占用该锁，关闭对话框或关闭窗口即释放。

**3. 预览归档时能切换窗口吗？**

能。归档预览**内嵌在当前窗口**（不是弹窗），ViewPager 全程可滑动——预览归档的同时可以左右滑动切换窗口，每个窗口的预览/勾选状态互不干扰。预览中进入全局搜索后，搜索框关闭会自动回到预览。

**4. 选择路径/文件时能开新窗口吗？**

能。一般设置 →「选择路径/文件方式」可切换：默认是**直接打开路径界面**（弹窗），也可以设为**在新窗口中打开选择**——点选择（如搜索范围/提取目标/ZIP 加条目/压缩目标）会开一个新窗口浏览，选中后自动关闭该窗口并返回原窗口（原窗口状态保留），按返回键则取消选择。

## 截图

<p align="middle">
  <img src="screenshots/screenshot_01.jpg" width="45%" />
  <img src="screenshots/screenshot_02.jpg" width="45%" />
</p>
<p align="middle">
  <img src="screenshots/screenshot_03.jpg" width="45%" />
  <img src="screenshots/screenshot_04.jpg" width="45%" />
</p>

## 本地 MCP

在设置中选择工作目录并开启本机端口，同一台 Android 设备上的 Agent 可以连接并提交解包、复制与封包任务。见[连接配置和 UUT 示例](docs/local-mcp.md)。

## 安装

从 [Releases](https://github.com/znso4pa/usefulunpack/releases) 下载最新 APK。

最低 Android 8.0（API 26）。

## 从源码构建

```bash
bash build.sh
```

每个格式独立编译为 `.so`，通过 Cargo workspace 管理，Gradle 打包 APK。

## 架构 (v4.0+)

```
用户操作 → Kotlin UI → 格式专属 JNI
                  ↓
         libarchive_xp3_core.so  → XP3
         libarchive_pfs_core.so  → PFS
         libarchive_nsa_core.so  → NSA/SAR
         libarchive_iso_core.so  → ISO 9660
         libarchive_ypf_core.so  → YPF (YU-RIS)
         libarchive_rgss_core.so → RGSS (XP/VX/VX Ace) + MV/MZ 散素材
         libarchive_rpa_core.so  → RPA (Ren'Py)
         libarchive_int_core.so  → INT (CatSystem2)
         libarchive_bgi_core.so  → BGI/Ethornell (.arc)
         libarchive_lpk_core.so  → Lucifen (.lpk)
         libarchive_zip_core.so  → ZIP
         libarchive_sevenz_core.so → 7z
         libarchive_rar_core.so  → RAR
         libarchive_lz4_core.so  → LZ4
         libarchive_gzip_core.so → GZIP
         libarchive_bzip2_core.so → BZIP2
         libarchive_xz_core.so   → XZ
         libarchive_zstd_core.so → ZSTD
         libarchive_lzma_core.so → LZMA
         libarchive_tar_core.so  → TAR (+ tgz/tbz2/txz/tzst)
         libarchive_ksd_core.so  → KSD
                  ↓
          文件写入目标目录
```

各格式独立在 `crates/<format>-core/`，公共工具在 `crates/common/`。

### YPF 三层防线

YPF 文件名经 XOR 混淆 + Shift-JIS 编码。解析器逐层处理：

1. **GARbro SwapTable** — 配对字节查表转换 marker→长度
2. **固定 Kaitai 映射表** — 表中无匹配时回退
3. **自适应边界检测** — 扫描 `file_type`（0–6）+ `compressed`（0–1）字节对，自动重新对齐

XOR 密钥（0xFF / 0xC9）按文件首条目自动判断。

## 源码来源与致谢

| 格式 | 来源 / 参考 | 协议 |
|------|-----------|------|
| **XP3** | [xp3 crate](https://crates.io/crates/xp3) | MIT / Apache-2.0 |
| **cxdec（XP3 内容过滤解密）** | [Cxdec_Tools](https://github.com/1F1E33-float32/Cxdec_Tools)（vendored 解密核心 + XP3 解析，MIT），游戏参数表参考 [arc_unpacker](https://github.com/vn-tools/arc_unpacker) | MIT |
| **PFS / PF6 / PF8** | [pf8 crate](https://crates.io/crates/pf8) | 见 crates.io |
| **NSA / SAR** | [NSA 格式规范](https://orin.page/w/index.php?title=NSA), LZSS/SPB via [GARbro](https://github.com/morkt/GARbro) / [ONScripter](https://github.com/nscripter/nscripter) | 公开规范 / MIT / GPL |
| **YPF** | [YU-RIS 格式解析参考](https://github.com/mwzzhang/python-YU-RIS-package-file-unpacker) (Kaitai), [GARbro](https://github.com/morkt/GARbro) SwapTable, XOR + Shift-JIS, zlib | 公开规范 / MIT |
| **RPG Maker MV/MZ 素材** | 格式对照 [Petschko's RPG-Maker-MV-Decrypter](https://gitlab.com/Petschko/RPG-Maker-MV-Decrypter) 与 [rpgm-asset-decrypter-lib](https://github.com/RPG-Maker-Translation-Tools/rpgm-asset-decrypter-lib)（MIT）；密钥流从文件自身头部还原，无需 MD5 或 `System.json` 侧车文件 | 公开规范 / MIT |
| **RGSS（RPG Maker）** | 布局对照 [uuksu/RPGMakerDecrypter](https://github.com/uuksu/RPGMakerDecrypter)（MIT）、[mkxp-z `crypto/rgssad.cpp`](https://github.com/mkxp-z/mkxp-z)（BSD-3-Clause）、[rpgm-archive-decrypter-lib](https://github.com/RPG-Maker-Translation-Tools/rpgm-archive-decrypter-lib)（Apache-2.0/MIT）；crates.io 上无同类 crate，解析器为自研 | 公开规范 / MIT / BSD-3-Clause / Apache-2.0 |
| **RPA（Ren'Py）** | [Ren'Py 官方读取实现 `renpy/loader.py`](https://github.com/renpy/renpy/blob/master/renpy/loader.py) 与[官方写入器 `launcher/game/archiver.rpy`](https://github.com/renpy/renpy/blob/master/launcher/game/archiver.rpy)（布局与固定密钥均以官方实现为准，解析器为自研纯 Rust）；对账工具 unrpa / rpatool | MIT |
| **INT（CatSystem2 / KIF）** | [arc_unpacker 的 CatSystem2 解码器与真实样本](https://github.com/vn-tools/arc_unpacker/tree/master/tests/dec/cat_system)（GPL-3.0，仅作参考阅读；样本 + 13 个期望输出用于逐字节对账）、[GARbro `ArcINT`](https://github.com/morkt/GARbro)（MIT）；Blowfish / MT19937 为标准算法，自带测试向量 | 公开格式 / MIT / GPL-3.0（参考） |
| **BGI/Ethornell（`.arc`）** | [GARbro `ArcBGI`](https://github.com/morkt/GARbro/blob/master/ArcFormats/Ethornell/ArcBGI.cs)（MIT）—— DSC 的 Huffman 树构造与 BSE 头部的 LCG 逐行移植，解析器为自研 Rust。用 [arc_unpacker](https://github.com/vn-tools/arc_unpacker) 那份独立 C++ 实现的公开样本交叉验证过：`setupforgallery` 解出的字节与期望文件完全一致，三张图像样本的宽高、位深与像素长度也全部吻合。这一步抓出一个真 bug —— 解压循环必须由声明的输出大小驱动，而不是 0x18 处的计数字段 | MIT |
| **Lucifen（`.lpk`）** | [GARbro `ArcLPK`](https://github.com/morkt/GARbro/blob/master/ArcFormats/Lucifen/ArcLPK.cs)（MIT）—— 密钥调度、索引解密、trie 遍历与 `gameinit.sob` 密钥扫描按参考实现移植，解析器与写入器均为自研 Rust。第二套常量与目录密钥扫描取自 [UBTL/Lucifen-Tools](https://github.com/UBTL/Lucifen-Tools)（MIT）。用自建 fixture 验证（双向往返 + 完整解码链），**并对真实游戏验证过** —— 后者抓到一个 fixture 漏掉的前缀长度计算 bug，现已由专门的回归测试守住 | MIT |
| **ISO 9660** | [isomage crate](https://crates.io/crates/isomage) | MIT |
| **ZIP** | [zip crate](https://crates.io/crates/zip) | MIT |
| **7z** | [sevenz-rust crate](https://crates.io/crates/sevenz-rust) | MIT / Apache-2.0 |
| **RAR** | [rars crate](https://crates.io/crates/rars)（vendored fork，流式过滤器） | MIT / Apache-2.0 |
| **LZ4** | [lz4_flex crate](https://crates.io/crates/lz4_flex) | MIT |
| **GZIP** | [flate2 crate](https://crates.io/crates/flate2)（Rust 后端） | MIT / Apache-2.0 |
| **MD5** | 自研（约 60 行，见 TODO） | RFC 1321 | MV `encryptionKey` → 密钥流（格式要求，非安全用途） |
| **BZIP2** | [oxiarc-bzip2 crate](https://crates.io/crates/oxiarc-bzip2) | Apache-2.0 |
| **XZ / LZMA** | [xz2 crate](https://crates.io/crates/xz2)（liblzma，`.xz`）+ [lzma-sys](https://crates.io/crates/lzma-sys)（`.lzma`） | 公有领域 / 0BSD |
| **KSD** | [krkr-save-tools](https://github.com/Luv-Ray/krkr-save-tools)、[KirikiriTools](https://github.com/arcusmaximus/KirikiriTools) | MIT |
| **ZSTD** | [ruzstd crate](https://crates.io/crates/ruzstd)（解压）/ [oxiarc-zstd crate](https://crates.io/crates/oxiarc-zstd)（压缩） | MIT / Apache-2.0 |
| **TAR** | [tar crate](https://crates.io/crates/tar) | MIT / Apache-2.0 |
| **签名扫描** | 魔数定义与验证思路参考 [binwalk](https://github.com/ReFirmLabs/binwalk) | MIT |

### 文件 Agent 文档广场

[本地 Markdown 指南](app/src/main/resources/agent-documents)随应用打包，覆盖已注册的拆封包格式及排障场景。你可以选择一篇随下条消息提供，文件 Agent 遇到具体问题时也可按需查阅。本地 MCP 可检索同一文档目录并读取指定指南。

### 文件 Agent Token 验收

[公开 Token 验收矩阵](docs/agent-token-matrix.md)记录合成用例、权限边界和实测的输入、输出、思考及缓存用量。

新增[连续文章上下文对照](docs/acceptance/translation-context-story/results.md)：公开原创日文、两组译文、人工复查与逐请求用量，同时记录改善和剩余错误，全部使用合成素材。

在文件 Agent 输入区上方可以选通用、文件查询、拆封包、VN 汉化或 UU／UUT。模式与会话权限共同决定模型可调用的工具，写入仍需逐次确认。可从更多菜单、设置或 Agent 的会话设置打开任务中心，查看界面、Agent 和本地 MCP 的任务状态、诊断和本次运行记录的产物。

Agent 完成本轮操作后，会显示本地捕获的文件改动入口。单文件可直接查看，多文件展开清单。差异页替换当前 Agent 的内容区，返回时保留对话与草稿。同一会话中，同文件的新改动会替换旧入口。小型文本显示逐行增删，二进制、较大文件或超出对比上限时显示状态与大小。记录有容量和路径数量上限，未能完整捕获时会提示。差异记录随本地会话保存，不加入模型请求上下文。

感谢为这些指南提供参考的文档作者和维护者。[Ren'Py](https://www.renpy.org/doc/html/translation.html)、[TyranoScript](https://tyrano.jp/tag/)、[吉里吉里／KAG3](https://krkrz.github.io/krkr2doc/kag3doc/contents/Tags.html)、[RPG Maker MV](https://rpgmakerofficial.com/product/MV_Help/page/01_10.html)及 [RPG Maker MZ](https://rpgmakerofficial.com/product/MZ_help-en/01_10.html)。

拆封包指南还参考了公开的格式说明与实现。[7-Zip](https://www.7-zip.org/7z.html)、[GARbro](https://github.com/morkt/GARbro)及 [YU-RIS 解包器](https://github.com/mwzzhang/python-YU-RIS-package-file-unpacker)。

## 许可证

本项目：**MIT License** — 详见 [LICENSE](LICENSE)。

所有第三方依赖保留各自协议。

## 作者

**znso4pa（锌帕）**

GitHub：[github.com/znso4pa/usefulunpack](https://github.com/znso4pa/usefulunpack)

---

## 免责声明

本工具仅用于**管理和访问您合法拥有的文件**。
- 不包含、不提供、不绕过任何数字版权管理（DRM）或复制保护机制
- 所有格式解析均基于公开的格式规范或开源参考实现
- YPF 格式使用的 XOR 键值是 YU-RIS 引擎公开格式规范的一部分，并非逆向工程所得的秘密密钥
- 请勿将本工具用于未经授权的内容提取或分发
- 开发者不对任何非法或不当使用承担责任
