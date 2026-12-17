package com.usefulunpacker

import android.content.Context
import java.io.File

// Layout params helpers (moved out of MainActivity's companion object).
internal val MATCH = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
internal val WRAP = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT

// Magic numbers / timing constants
const val DOUBLE_TAP_INTERVAL_MS = 800L
const val FILE_OBSERVER_DEBOUNCE_MS = 400L
const val SEARCH_POLL_INTERVAL_MS = 200L
const val TEXT_PREVIEW_MAX_CHARS = 50000
const val RECYCLE_BIN_CLEAN_INTERVAL_MS = 86400000L

/**
 * 颜色 token 表的**资源映射** —— 唯一事实是 `res/values/colors.xml`。
 *
 * 早先这张表把色值硬编码在 Kotlin 里，与 `colors.xml` 手工同步（`accent_on` 的注释
 * 自己就写着「与 colors.xml 同值」）。现在两边只有一份：这里只留「键 → 资源名」，
 * 色值在 [initTokens] 里解析一次（`App.onCreate`）。
 *
 * ⚠️ 两个易错点：
 * - `accent_soft` 映射到 `accent_soft_strong`（`#2E35ACC6`）**不是** `accent_soft`
 *   （`#2235acc6`）—— 后者更淡，是图标盒用的另一档。
 * - `tertiary` / `tertiary_light` 与 XML 档的 `text_tertiary` 是**不同**的灰，
 *   收 token 时按原值各留了一条 `text_tertiary_dim` / `text_tertiary_light`。
 */
private val C_RES = mapOf(
    "accent" to R.color.accent,
    "accent_on" to R.color.accent_on,
    "accent_soft" to R.color.accent_soft_strong,
    "accent_line" to R.color.accent_line,
    "hairline" to R.color.hairline,
    "ripple" to R.color.ripple_light,
    "primary" to R.color.text_primary,
    "secondary" to R.color.text_secondary,
    "tertiary" to R.color.text_tertiary_dim,
    "tertiary_light" to R.color.text_tertiary_light,
    "hint" to R.color.text_hint,
    "surface" to R.color.bg_surface,
    "surface_card" to R.color.bg_surface_card,
    "surface_dim" to R.color.bg_surface_dim,
    "surface_dark" to R.color.bg_surface_dark,
    "surface_raised" to R.color.bg_surface_raised,
    "nav_bg" to R.color.bg_drawer_header,
    "divider" to R.color.divider,
    "divider_subtle" to R.color.divider_subtle,
    "toggle_on" to R.color.bg_surface_raised,
    "warning" to R.color.state_warning,
    "error" to R.color.state_error,
    "success" to R.color.state_success,
    "search_hilite_sel" to R.color.search_highlight_selected,
    "search_hilite_oth" to R.color.search_highlight_other,
    // ── HomeHub 专用：本轮从字面量收进 token ──
    "stroke_white_20" to R.color.stroke_white_20,
    "hero_grad_teal" to R.color.hero_grad_teal,
    "hero_grad_plain" to R.color.hero_grad_plain,
    "mode_files_start" to R.color.mode_files_start,
    "mode_terminal_start" to R.color.mode_terminal_start,
    "mode_ide_start" to R.color.mode_ide_start,
    "mode_translation_start" to R.color.mode_translation_start,
    "text_bright" to R.color.text_bright,
    "icon_gray_dim" to R.color.icon_gray_dim,
)

private var cTokens: Map<String, Int>? = null

/** 解析颜色 token 表（`App.onCreate` 调一次；见 [C]）。 */
internal fun initTokens(ctx: Context) {
    val app = ctx.applicationContext
    cTokens = C_RES.mapValues { (_, id) -> app.getColor(id) }
}

/**
 * 颜色 token 表 —— 唯一事实在 `res/values/colors.xml`（经 [initTokens] 解析）。
 * 用法不变：`C["primary"]!!`。解析前访问会明确报错，而不是静默拿到错的色。
 */
internal val C: Map<String, Int>
    get() = cTokens ?: error("initTokens() 未调用 —— App.onCreate 应先跑")

// 归档格式 → 文件图标着色（ZArchiver 风格，按格式区分）
val FORMAT_COLORS = mapOf(
    "xp3" to 0xFFf39c12.toInt(),
    "pfs" to 0xFFe74c3c.toInt(),
    "nsa" to 0xFF9b59b6.toInt(),
    "iso" to 0xFF1abc9c.toInt(),
    "ypf" to 0xFFe91e63.toInt(),
    "rgss" to 0xFFd35400.toInt(),
    "rpgmv" to 0xFFb26500.toInt(),
    "rpgmvp" to 0xFFb26500.toInt(),
    "rpgmvo" to 0xFFb26500.toInt(),
    "rpgmvm" to 0xFFb26500.toInt(),
    "rpa" to 0xFF2ecc71.toInt(),
    "int" to 0xFF34495e.toInt(),
    "bgi" to 0xFF6d4c41.toInt(),
    "lpk" to 0xFF00897b.toInt(),
    "zip" to 0xFF3498db.toInt(),
    "7z" to 0xFF8e44ad.toInt(),
    "rar" to 0xFFc0392b.toInt(),
    "lz4" to 0xFF16a085.toInt(),
    "gz" to 0xFF7f8c8d.toInt(),
    "bz2" to 0xFF7f8c8d.toInt(),
    "xz" to 0xFF7f8c8d.toInt(),
    "zst" to 0xFF7f8c8d.toInt(),
    "lzma" to 0xFF7f8c8d.toInt(),
    "tar" to 0xFF7f8c8d.toInt(),
    "ksd" to 0xFF95a5a6.toInt(),
    "br" to 0xFF7f8c8d.toInt(),
)
private val FILE_GRAY = 0xFFb0b0b0.toInt()

/**
 * Maps an archive file name to its format key (single source of truth used by
 * [detectFormat], [iconTintForName] and the format pickers). Multi-extension
 * tar variants must be checked before `substringAfterLast`, otherwise
 * `foo.tar.gz` would be misdetected as GZIP.
 */
fun formatOfName(name: String): String? {
    val n = name.lowercase()
    if (n.endsWith(".tar.gz") || n.endsWith(".tar.bz2") ||
        n.endsWith(".tar.xz") || n.endsWith(".tar.zst")) return "tar"
    return when (n.substringAfterLast('.')) {
        "xp3" -> "xp3"
        "pfs", "pf6", "pf8" -> "pfs"
        "nsa", "sar" -> "nsa"
        // Ren'Py. `.rpi` is the RPA-1.0 layout (index-only file with the data
        // appended); it reads through the same key because the parser takes
        // the layout from the header.
        "rpa", "rpi" -> "rpa"
        // CatSystem2 (KIF): the engine writes `.int` for its archives.
        "int" -> "int"
        // BGI/Ethornell and Lucifen both use short, generic extensions; the
        // native readers reject anything that is not really theirs, so the
        // extension is a hint rather than a promise.
        "arc" -> "bgi"
        "lpk" -> "lpk"
        "iso" -> "iso"
        "ypf" -> "ypf"
        // All three RGSS container versions read through one key: the parser
        // takes the layout from the archive header, so there is nothing for
        // the user to choose. Packing still offers them separately
        // (COMPRESS_GROUPS) because there the target version IS a decision.
        "rgssad", "rgss2a", "rgss3a" -> "rgss"
        // RPG Maker MV/MZ: one obfuscated file per asset, extension says
        // nothing about the real format (it is recovered from the header).
        "rpgmvp", "rpgmvo", "rpgmvm", "png_", "ogg_", "m4a_" -> "rpgmv"
        "zip" -> "zip"
        "7z" -> "7z"
        "rar" -> "rar"
        "lz4" -> "lz4"
        "gz" -> "gz"
        "bz2" -> "bz2"
        "xz" -> "xz"
        "zst" -> "zst"
        "lzma" -> "lzma"
        "tar", "tgz", "tbz2", "txz", "tzst" -> "tar"
        "ksd" -> "ksd"
        "br" -> "br"
        else -> PluginRegistry.formatFor(n)
    }
}

fun isArchiveFile(f: File): Boolean =
    formatOfName(f.name) != null || isVolumeFile(f) != null

fun iconTintForName(name: String): Int {
    val fmt = formatOfName(name) ?: return FILE_GRAY
    return FORMAT_COLORS[fmt] ?: FILE_GRAY
}

fun iconTintFor(f: File): Int {
    val fmt = formatOfName(f.name) ?: isVolumeFile(f) ?: return FILE_GRAY
    return FORMAT_COLORS[fmt] ?: FILE_GRAY
}

val ARCHIVE_EXTS = setOf(
    "xp3", "pfs", "pf6", "pf8", "nsa", "sar", "iso", "ypf", "zip", "7z", "rar", "lz4",
    "gz", "bz2", "xz", "zst", "lzma", "tar", "tgz", "tbz2", "txz", "tzst", "ksd", "br",
    "rgssad", "rgss2a", "rgss3a", "rpgmvp", "rpgmvo", "rpgmvm", "png_", "ogg_", "m4a_",
    "rpa", "rpi", "int", "arc", "lpk",
)

// 归档模式格式选择器：格式 key → 显示标签
val FORMAT_LABELS = mapOf(
    "xp3" to "XP3", "pfs" to "PFS/PF6/PF8", "nsa" to "NSA/SAR", "iso" to "ISO", "ypf" to "YPF",
    "rgss" to "RGSS (.rgssad/.rgss2a/.rgss3a)",
    "rpgmv" to "RPG Maker MV/MZ",
    "rpa" to "RPA (.rpa/.rpi)",
    "int" to "INT (.int, CatSystem2)",
    "lpk" to "Lucifen (.lpk)",
    "bgi" to "BGI/Ethornell (.arc)",
    "zip" to "ZIP", "7z" to "7z", "rar" to "RAR", "lz4" to "LZ4",
    "tar" to "TAR (.tar/.tgz/.tar.gz/.tbz2/.txz)", "gz" to "GZIP (.gz)", "bz2" to "BZIP2 (.bz2)",
    "xz" to "XZ (.xz)", "zst" to "ZSTD (.zst)", "lzma" to "LZMA (.lzma)",
    "ksd" to "KSD", "br" to "BROTLI (.br)",
)

// 归档模式格式选择器分组顺序（表头用 string 资源，格式 key 列表）
val FORMAT_GROUPS = listOf(
    Pair(R.string.format_group_generic, listOf("zip", "7z", "rar", "lz4", "tar", "gz", "bz2", "xz", "zst", "lzma", "br")),
    Pair(R.string.format_group_other, listOf("xp3", "pfs", "nsa", "iso", "ypf", "ksd", "rgss", "rpgmv", "rpa", "int", "bgi", "lpk")),
)

// 压缩模式格式选择器分组（zip/7z + tar 变体 = 归档打包；单流 = 单文件压缩）
internal fun formatGroupsWithPlugins(): List<Pair<Int, List<String>>> {
    val formats = PluginRegistry.extractablePlugins().map { "plugin:${it.id}" }
    return FORMAT_GROUPS + formats.takeIf { it.isNotEmpty() }?.let { listOf(R.string.format_group_plugin to it) }.orEmpty()
}

internal fun formatLabelsWithPlugins(): Map<String, String> = buildMap {
    putAll(FORMAT_LABELS)
    for (plugin in PluginRegistry.extractablePlugins()) put("plugin:${plugin.id}", PluginRegistry.labelFor(plugin.id) ?: plugin.name)
}

val COMPRESS_GROUPS = listOf(
    Pair(R.string.format_group_generic, listOf("zip", "7z", "tar", "tgz", "tbz2", "txz", "tzst")),
    Pair(R.string.format_group_single, listOf("gz", "bz2", "xz", "zst", "lzma", "lz4", "br", "ksd")),
    Pair(R.string.format_group_other, listOf("xp3", "pfs", "pf6", "nsa", "iso", "ypf", "rgssad", "rgss2a", "rgss3a", "rpgmvp", "rpgmvo", "rpgmvm", "lpk")),
)

// 压缩输出扩展名（dir.name + 该扩展名）
val COMPRESS_EXT = mapOf(
    "xp3" to "xp3", "pfs" to "pfs", "pf6" to "pfs", "nsa" to "nsa", "iso" to "iso", "ypf" to "ypf",
    "rgssad" to "rgssad", "rgss2a" to "rgss2a", "rgss3a" to "rgss3a",
    "rpgmvp" to "rpgmvp", "rpgmvo" to "rpgmvo", "rpgmvm" to "rpgmvm",
    "rpa" to "rpa",
    "int" to "int",
    // LPK 的密钥由**文件名**派生，所以产物名必须和游戏里的原名一致；
    // CompressionDialogs 里专门为它去掉了 `_extracted` 后缀。
    "lpk" to "lpk",
    "zip" to "zip", "7z" to "7z",
    "tar" to "tar", "tgz" to "tar.gz", "tbz2" to "tar.bz2", "txz" to "tar.xz", "tzst" to "tar.zst",
    "gz" to "gz", "bz2" to "bz2", "xz" to "xz", "zst" to "zst", "lzma" to "lzma", "lz4" to "lz4",
    "br" to "br", "ksd" to "ksd",
)

// 单文件压缩格式（选中文件夹时不可用）
// MV/MZ obfuscation is one asset in, one asset out, so it belongs here: a folder
// cannot become a single .rpgmvp. (Derived from the key list so the two cannot
// drift apart.)
val SINGLE_FILE_COMPRESS = setOf("gz", "bz2", "xz", "zst", "lzma", "lz4", "br", "ksd") + MV_PACK_KEYS.toSet()

// 批量"合并为一个压缩包"可用格式（多条目归档，排除单文件格式）
val MERGE_COMPRESS_GROUPS = listOf(
    Pair(R.string.format_group_generic, listOf("zip", "7z", "tar", "tgz", "tbz2", "txz", "tzst")),
    Pair(R.string.format_group_other, listOf("xp3", "pfs", "pf6", "nsa", "iso", "ypf", "rgssad", "rgss2a", "rgss3a", "rpa", "int", "lpk")),
)

// 压缩模式格式选择器：格式 key → 显示标签
/** Dynamic plugin formats appended to the compression/merge pickers. */
internal fun pluginCompressFormats(): List<String> = PluginRegistry.packablePlugins().map { "plugin:${it.id}" }

internal fun compressGroupsWithPlugins(): List<Pair<Int, List<String>>> =
    COMPRESS_GROUPS + pluginCompressFormats().takeIf { it.isNotEmpty() }?.let { listOf(R.string.format_group_plugin to it) }.orEmpty()

internal fun mergeCompressGroupsWithPlugins(): List<Pair<Int, List<String>>> =
    MERGE_COMPRESS_GROUPS + pluginCompressFormats().takeIf { it.isNotEmpty() }?.let { listOf(R.string.format_group_plugin to it) }.orEmpty()

internal fun compressLabelsWithPlugins(): Map<String, String> = buildMap {
    putAll(COMPRESS_LABELS)
    for (plugin in PluginRegistry.packablePlugins()) {
        put("plugin:${plugin.id}", PluginRegistry.labelFor(plugin.id) ?: plugin.name)
    }
}

internal fun compressExtension(fmt: String): String =
    if (fmt.startsWith("plugin:")) PluginRegistry.extensionFor(fmt.removePrefix("plugin:")) ?: fmt
    else COMPRESS_EXT[fmt] ?: fmt

internal fun mergeableFormats(): Set<String> =
    MERGE_COMPRESS_GROUPS.flatMap { it.second }.toSet() + PluginRegistry.mergeablePlugins().map { "plugin:${it.id}" }

val COMPRESS_LABELS = mapOf(
    "xp3" to "XP3 (.xp3)", "pfs" to "PFS/PF8 (.pfs)", "pf6" to "PF6 (.pfs)", "nsa" to "NSA (.nsa/.sar)", "iso" to "ISO (.iso)", "ypf" to "YPF (.ypf)",
    "rpa" to "RPA (.rpa)",
    "int" to "INT (.int, CatSystem2)",
    "lpk" to "Lucifen (.lpk)",
    "rgssad" to "RGSS XP (.rgssad)", "rgss2a" to "RGSS VX (.rgss2a)", "rgss3a" to "RGSS VX Ace (.rgss3a)",
    "zip" to "ZIP (.zip)", "7z" to "7z (.7z)",
    "tar" to "TAR (.tar)", "tgz" to "TAR.GZ (.tar.gz)", "tbz2" to "TAR.BZ2 (.tar.bz2)",
    "txz" to "TAR.XZ (.tar.xz)", "tzst" to "TAR.ZST (.tar.zst)",
    "gz" to "GZIP (.gz)", "bz2" to "BZIP2 (.bz2)", "xz" to "XZ (.xz)",
    "zst" to "ZSTD (.zst)", "lzma" to "LZMA (.lzma)", "lz4" to "LZ4 (.lz4)",
    "br" to "BROTLI (.br)", "ksd" to "KSD (.ksd)",
    // Kept short for the 3-column picker. The source-type rule (rpgmvp←.png,
    // rpgmvo←.ogg, rpgmvm←.m4a) is still enforced before packing by
    // mvExtMismatch, which toasts the required extension; it is no longer
    // spelled out in the label.
    "rpgmvp" to "rpgm picture（rpgmvp）",
    "rpgmvo" to "rpgm sound（rpgmvo）",
    "rpgmvm" to "rpgm movie（rpgmvm）",
)

val TEXT_SEARCH_EXTS = setOf(
    "txt", "json", "ini", "ks", "lua", "py", "js", "html", "css", "xml", "cfg", "log",
    "rtf", "md", "yaml", "yml", "toml", "conf", "properties", "sh", "java", "kt", "rs",
    "c", "cpp", "h", "hpp", "swift", "rb", "php", "pl", "sql", "tsv",
    "srt", "ass", "lrc", "vtt", "bat", "cmd", "ps1", "go", "dart", "r", "csv", "tjs",
    "xhtml", "vsq", "ksc"
)

val PREVIEW_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "mp3", "ogg", "wav", "aac", "flac", "aif", "aiff", "m4a", "mp4", "mkv", "avi", "mov", "webm") + TEXT_SEARCH_EXTS

/** Script/plain-text extensions the 编辑 (localization) workflow treats as editable. */
val EDIT_SCRIPT_EXTS = setOf("ks", "tjs", "csv", "txt", "ini", "cfg", "json", "log")

/** Content search loads whole files into RAM (strict decode), so even the
 *  "extreme" size limit never lets a file above this into content search —
 *  a multi-hundred-MB text file would OOM the device. */
const val CONTENT_SEARCH_MAX = 50L * 1024 * 1024

/** 预览工作区大包保护阈值：超过此大小的整包解压到 cacheDir 需二次确认。
 *  暂定 200MB，写死常量（设计上可入设置，本轮不做）。 */
const val WS_SIZE_LIMIT_BYTES = 200L * 1024 * 1024
