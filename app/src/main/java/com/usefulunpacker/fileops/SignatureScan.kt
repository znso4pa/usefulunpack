package com.usefulunpacker

import android.app.AlertDialog
import android.app.ProgressDialog
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import com.usefulunpacker.featureThread as thread

private fun MainActivity.dp(id: Int) = resources.getDimensionPixelSize(id)
private fun MainActivity.spx(id: Int) = resources.getDimension(id) / resources.displayMetrics.scaledDensity

/** One detected signature: file offset + a technical format label, plus
 *  optional parsed metadata (ZIP EOCD validation gives size + file count).
 *
 *  [note] is DISPLAY ONLY and never part of the label: the archive tables
 *  (`ARCHIVE_LABELS`, `ARCHIVE_EXT_FOR_LABEL`, the CLI's fdN key lookup) all
 *  match on the native label string, so enriching the label itself would break
 *  routing. It carries the XP3 encryption state, which no magic can express. */
data class ScanHit(
    val offset: Long, val label: String, val size: Long? = null,
    val fileCount: Int? = null, val note: String = ""
)

/**
 * Adds the notes a label cannot carry. One place, called by both the scan
 * window and `uu scan`, so the two can never disagree about what a hit is.
 * Only XP3 needs it today: a cxdec archive's header and index are identical to
 * a plain one, so nothing in the bytes distinguishes them — the game folder
 * does (see `xp3SchemeToken`).
 */
fun enrichScanHits(f: File, hits: List<ScanHit>): List<ScanHit> = hits.map { h ->
    if (ARCHIVE_LABELS[h.label] != "xp3") h
    else {
        val token = xp3SchemeToken("xp3", f)
        if (token.isEmpty() || token == "plain") h else h.copy(note = token)
    }
}

/**
 * Parses the scan-core JNI result: `[{"o":offset,"l":"label","s":size,"c":count}]`.
 */
fun parseScanHits(json: String?): List<ScanHit> {
    if (json.isNullOrEmpty()) return emptyList()
    return try {
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            ScanHit(
                offset = o.optLong("o", 0),
                label = o.optString("l", ""),
                size = if (o.isNull("s")) null else o.optLong("s", 0),
                fileCount = if (o.isNull("c")) null else o.optInt("c", 0)
            )
        }
    } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", failureCause); emptyList() }
}

/** hit label → archive format key (null = not an archive → save the segment only).
 *
 *  `internal` 而非 private：uu CLI 的 fdN 需要同一张 label→key 表来判定
 *  命中能否当归档列/解。手抄的第二张表当场就漂了（多了 ypf、少了 POSIX tar），
 *  所以只有这一份，共享。
 */
internal val ARCHIVE_LABELS = mapOf(
    "7-zip archive" to "7z",
    "ZIP archive" to "zip",
    "RAR archive" to "rar",
    "RAR archive v5" to "rar",
    "gzip compressed data" to "gz",
    "bzip2 compressed data" to "bz2",
    "XZ compressed data" to "xz",
    "Zstandard compressed data" to "zst",
    "LZ4 compressed data" to "lz4",
    "LZMA compressed data" to "lzma",
    "XP3 archive" to "xp3",
    "PF6 archive" to "pfs",
    "PF8 archive" to "pfs",
    "RGSS archive" to "rgss",
    "ISO 9660 disc image" to "iso",
    "POSIX tar archive" to "tar",
    // The two formats this expansion was asked for (both readers want the
    // archive at byte 0, so they are also in NEEDS_CARVE below).
    "Ren'Py archive" to "rpa",
    "CatSystem2 INT archive" to "int",
    "BGI/Ethornell archive" to "bgi",
    // Lucifen LPK is deliberately absent: its index key is derived from the
    // archive's own FILE NAME, so a carved copy (renamed to a synthetic temp
    // name) can never be opened. Offering the hit would only promise an open
    // that always bounces — the same reasoning that keeps `int` out of the
    // nested-open set.
)

/** Formats whose native readers require the archive at byte 0 (must carve first). */
internal val NEEDS_CARVE = setOf("7z", "gz", "bz2", "xz", "zst", "lzma", "lz4", "xp3", "tar", "pfs", "rgss", "rpa", "int", "bgi")

/** rars scans only the first 8 MiB for an embedded RAR signature. */
internal const val RAR_SCAN_LIMIT = 8L * 1024 * 1024

/** non-archive hit label → file extension when saving the segment. */
internal val EXT_FOR_LABEL = mapOf(
    "PNG image" to "png",
    "JPEG image" to "jpg",
    "GIF image" to "gif",
    "TIFF image (little-endian)" to "tif",
    "TIFF image (big-endian)" to "tif",
    "PDF document" to "pdf",
    "ELF executable" to "elf",
    "RIFF (AVI/WAV/WebP)" to "webp",
    "ISO 9660 disc image" to "iso",
    "MPEG program stream" to "mpg",
    // Expansion formats: the carve gets a recognizable extension instead of
    // .bin. Formats whose magic is a trailer (DMG's koly, VHD's conectix) are
    // deliberately absent — carving from there would produce a 512-byte stub.
    "Criware ADX audio" to "adx",
    "Criware HCA audio" to "hca",
    "Criware ACB catalogue" to "acb",
    "Criware AWB/AFS2 archive" to "awb",
    "Criware CPK archive" to "cpk",
    "Unity asset bundle" to "unity3d",
    "Unreal Engine pak" to "pak",
    "Godot engine package" to "pck",
    "MIDI sequence" to "mid",
    "AIFF audio" to "aiff",
    "Sun/NeXT audio" to "au",
    "Apple CAF audio" to "caf",
    "AMR audio" to "amr",
    "Matroska/WebM video" to "mkv",
    "ISO media (MP4/MOV/HEIC/AVIF)" to "mp4",
    "Windows icon/cursor" to "ico",
    "Photoshop PSD image" to "psd",
    "GIMP XCF image" to "xcf",
    "DirectDraw surface" to "dds",
    "QOI image" to "qoi",
    "JPEG 2000 image" to "jp2",
    "OpenEXR image" to "exr",
    "KTX texture" to "ktx",
    "ASTC texture" to "astc",
    "TrueType/OpenType font" to "ttf",
    "TrueType collection" to "ttc",
    "WOFF web font" to "woff",
    "Windows Metafile" to "wmf",
    "Windows Enhanced Metafile" to "emf",
    "SVG image" to "svg",
    "Microsoft Cabinet archive" to "cab",
    "CPIO archive" to "cpio",
    "Unix ar archive" to "ar",
    "XAR archive" to "xar",
    "SquashFS filesystem" to "squashfs",
    "CramFS filesystem" to "cramfs",
    "RomFS filesystem" to "romfs",
    "LHA/LZH archive" to "lzh",
    "ARJ archive" to "arj",
    "ACE archive" to "ace",
    "lzip compressed data" to "lz",
    "lzop compressed data" to "lzo",
    "Snappy framed stream" to "sz",
    "zlib stream" to "zlib",
    "compress'd data" to "Z",
    "Android boot image" to "img",
    "Android sparse image" to "img",
    "Dalvik executable" to "dex",
    "Android resource table" to "arsc",
    "Android binary XML" to "xml",
    "SQLite database" to "sqlite",
    "Mach-O binary" to "macho",
    "Windows PE binary" to "exe",
    "WebAssembly module" to "wasm",
    "Java class" to "class",
    "CHM help file" to "chm",
    "Windows registry hive" to "hive",
    "Windows event log" to "evtx",
    "Outlook PST/OST" to "pst",
    "BitTorrent metainfo" to "torrent",
    "PEM text" to "pem",
    "FAT12/16 filesystem" to "img",
    "FAT32 filesystem" to "img",
    "NTFS filesystem" to "img",
    "EXT filesystem" to "img",
    "APFS container" to "img",
    "BTRFS filesystem" to "img",
    "UBI image" to "ubi",
    "JFFS2 filesystem" to "jffs2",
    "Device tree blob" to "dtb",
    "QEMU QCOW image" to "qcow2",
    "VMware VMDK image" to "vmdk",
    "Microsoft WIM image" to "wim",
    "LUKS encrypted volume" to "luks",
    "libpcap capture" to "pcap",
    "DOS MBR partition table" to "mbr",
    "EFI GPT partition table" to "gpt",
    "Debian package" to "deb",
    "Apple icon image" to "icns",
)

/** Archive hit label → file extension for a raw dd carve (so the carved file
 *  keeps a recognizable extension instead of a generic .bin). */
internal val ARCHIVE_EXT_FOR_LABEL = mapOf(
    "7-zip archive" to "7z",
    "ZIP archive" to "zip",
    "RAR archive" to "rar",
    "RAR archive v5" to "rar",
    "gzip compressed data" to "gz",
    "bzip2 compressed data" to "bz2",
    "XZ compressed data" to "xz",
    "Zstandard compressed data" to "zst",
    "LZ4 compressed data" to "lz4",
    "LZMA compressed data" to "lzma",
    "XP3 archive" to "xp3",
    // Carve extension only (the read side routes through ARCHIVE_LABELS above).
    // The container version is not recoverable without opening the segment, so
    // the dominant VX Ace extension is the useful default.
    "RGSS archive" to "rgss3a",
    "ISO 9660 disc image" to "iso",
    "POSIX tar archive" to "tar",
    // The two formats this expansion was asked for (both readers want the
    // archive at byte 0, so they are also in NEEDS_CARVE below).
    "Ren'Py archive" to "rpa",
    "CatSystem2 INT archive" to "int",
)

/** Copies [src] from [offset] for [length] bytes (null = to the end of the
 *  file) into [dest] (dd-like). Length is honored so an archive embedded in
 *  the middle of a host file is carved WITHOUT the trailing data — the exact
 *  archive size is known from the scan hit (zip EOCD / rar EOF marker / 7z
 *  header / zstd / lz4 / iso). */
fun carveToFile(src: File, offset: Long, length: Long?, dest: File, onProgress: (Long) -> Unit) {
    FileOutputStream(dest).use { out ->
        carveTo(src, offset, length, onProgress) { b, n -> out.write(b, 0, n) }
    }
}

/**
 * [carveToFile] 的通用形态：切出来的字节交给 [sink]，而不是写死一个新建文件。
 *
 * `uu dd seek=` 要**就地改写**已有文件的中间一段（`RandomAccessFile`），那不是一个
 * 新建的 `FileOutputStream` 能表达的，所以读取侧（skip 循环 / 分块 / 中断检查）抽到
 * 这里，两个方向共用同一份 —— 否则「skip 短读要循环」这条理由会漂成两份。
 */
fun carveTo(
    src: File, offset: Long, length: Long?,
    onProgress: (Long) -> Unit, sink: (ByteArray, Int) -> Unit,
) {
    FileInputStream(src).use { input ->
        // skip() is not guaranteed to advance the full distance — loop it.
        var toSkip = offset
        while (toSkip > 0) {
            val n = input.skip(toSkip)
            if (n <= 0) break
            toSkip -= n
        }
        val buf = ByteArray(1 shl 20)
        var remaining = length
        while (!Thread.currentThread().isInterrupted) {
            val want = (remaining?.coerceAtMost(buf.size.toLong()) ?: buf.size.toLong()).toInt()
            if (want <= 0) break
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            sink(buf, n)
            onProgress(n.toLong())
            remaining = remaining?.let { it - n }
        }
    }
}

/** Signature / magic-pattern counts reported by the Rust scan-core, kept in
 *  sync with validators.rs by `signature_counts_match_the_kotlin_footer` (the
 *  Rust test fails the moment the table changes without this). Multi-variant
 *  signatures carry most of the patterns: bzip2 9, lzma 36 (4 props × 9 dict
 *  prefixes), lh0-lh7 8, the RPA headers 5, mp3 4, Mach-O 4, zlib 4, pcap 4,
 *  EXT 3, ksd/jpeg 3, gif/pf6+pf8/ttf/ico-ish 2-3, everything else 1. */
private const val SCAN_SIG_COUNT = 119
private const val SCAN_PATTERN_COUNT = 204

/** binwalk-style scan dialog (Rust scan-core + byte-level progress bar). */
internal fun MainActivity.showSignatureScan(f: File) {
    val _intentScope = com.usefulunpacker.AppDiagnostics.enterIntent("scan_and_carve", newChain = true)
    try {
    if (!f.isFile) { toast(getString(R.string.scan_dir_error)); return }
    val total = f.length()
    val pd = com.usefulunpacker.UuProgressDialog(this).apply {
        setTitle(getString(R.string.action_scan))
        setMessage(getString(R.string.scan_progress))
        setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
        max = 1000
        progress = 0
        setCancelable(true)
        setOnCancelListener { _intentScope.trace.cancelled(); ScanCore.scanCancel() }
        show()
    }
    pd.keepTabsTappable()
    // Poll the JNI progress statics every 100ms and update the bar.
    val poller = thread {
        while (!Thread.currentThread().isInterrupted) {
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            val bytes = ScanCore.scanProgressBytes()
            val tot = ScanCore.scanProgressTotal()
            runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread;
                if (!pd.isShowing) return@runFeatureOnUiThread
                val pct = if (tot > 0) (bytes * 100 / tot).toInt().coerceIn(0, 100) else 0
                pd.progress = pct * 10
                pd.setMessage(getString(R.string.scan_progress_bytes, fmt(bytes), fmt(tot), pct))
            }
        }
    }
    thread {
        val start = System.currentTimeMillis()
        val json = try { AppDiagnostics.step("scan") { ScanCore.scanFile(f.absolutePath) } } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", failureCause); null }
        val elapsed = System.currentTimeMillis() - start
        val hits = enrichScanHits(f, parseScanHits(json))
        poller.interrupt()
        runFeatureOnUiThread {
            // pd.isShowing alone can't catch a finished activity — the result
            // dialog would still crash with BadTokenException.
            if (isFinishing || isDestroyed || !pd.isShowing) return@runFeatureOnUiThread
            pd.dismiss()
            showScanResultDialog(f, hits, elapsed)
        }
    }
    } catch (intentCancelled: java.util.concurrent.CancellationException) {
        _intentScope.trace.cancelled(); throw intentCancelled
    } catch (intentFailure: Exception) {
        _intentScope.trace.fail(com.usefulunpacker.FailureCode.UNEXPECTED, intentFailure.message ?: intentFailure.javaClass.simpleName, intentFailure)
        throw intentFailure
    } finally { com.usefulunpacker.AppDiagnostics.leaveIntent(_intentScope) }
}

private fun MainActivity.showScanResultDialog(f: File, hits: List<ScanHit>, elapsed: Long) {
    val scanChain = AppDiagnostics.currentTrace()
    val sep = "-".repeat(72)
    val header = buildString {
        appendLine(f.name)
        appendLine(getString(R.string.scan_hits_count, hits.size))
        appendLine(sep)
        appendLine("${getString(R.string.scan_decimal)}  ${getString(R.string.scan_hex)}  ${getString(R.string.scan_description)}")
        appendLine(sep)
    }
    val footer = buildString {
        appendLine(sep)
        append(getString(R.string.scan_footer, 1, SCAN_SIG_COUNT, SCAN_PATTERN_COUNT, elapsed))
    }
    fun hitLine(hit: ScanHit): String {
        val desc = buildString {
            append(hit.label)
            if (hit.note.isNotEmpty()) {
                append(getString(R.string.enc_suffix_paren, xp3SchemeLabel(strFnOf(this@showScanResultDialog), hit.note)))
            }
            if (hit.fileCount != null) append(getString(R.string.scan_zip_info, hit.fileCount))
            if (hit.size != null) append(", ${fmt(hit.size)}")
        }
        return "%9d  0x%x  %s".format(hit.offset, hit.offset, desc)
    }

    val tvHeader = TextView(this).apply {
        text = header
        setTypeface(Typeface.MONOSPACE)
        textSize = spx(R.dimen.text_sm)
        setTextColor(C["primary"]!!)
        setPadding(dp(R.dimen.space_lg), dp(R.dimen.space_lg), dp(R.dimen.space_lg), 0)
    }
    val tvFooter = TextView(this).apply {
        text = footer
        setTypeface(Typeface.MONOSPACE)
        textSize = spx(R.dimen.text_sm)
        setTextColor(C["primary"]!!)
        setPadding(dp(R.dimen.space_lg), 0, dp(R.dimen.space_lg), dp(R.dimen.space_lg))
    }

    val adapter = object : BaseAdapter() {
        override fun getCount() = hits.size
        override fun getItem(pos: Int) = hits.getOrNull(pos)
        override fun getItemId(pos: Int) = pos.toLong()
        override fun getView(pos: Int, v: View?, p: ViewGroup?): View {
            val row = v ?: layoutInflater.inflate(R.layout.item_scan_hit, p, false)
            val hit = hits.getOrNull(pos) ?: return row
            row.findViewById<TextView>(R.id.scan_hit_text).text = hitLine(hit)
            val extract = row.findViewById<Button>(R.id.btnExtract)
            // Non-archive hits have nothing to extract — hide the dead button
            // and leave the useful "Carve (dd)" action.
            extract.visibility = if (ARCHIVE_LABELS[hit.label] != null) View.VISIBLE else View.GONE
            extract.setOnClickListener { if (scanChain == null) extractHit(f, hit) else AppDiagnostics.withTrace(scanChain) { extractHit(f, hit) } }
            row.findViewById<Button>(R.id.btnCarve).setOnClickListener { if (scanChain == null) carveHit(f, hit) else AppDiagnostics.withTrace(scanChain) { carveHit(f, hit) } }
            return row
        }
    }
    val list = ListView(this).apply {
        this.adapter = adapter
        divider = android.graphics.drawable.ColorDrawable(C["surface_dark"]!!)
        dividerHeight = 1
        enableFastScroll()
    }
    if (hits.isEmpty()) {
        tvFooter.text = getString(R.string.scan_no_results) + "\n" + tvFooter.text
    }

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(tvHeader)
        addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(tvFooter)
    }

    val dlg = com.usefulunpacker.UuDialogBuilder(this)
        .setTitle(getString(R.string.action_scan))
        .setView(root)
        .setNeutralButton(R.string.scan_copy_report, null)
        .setNegativeButton(getString(R.string.action_close), null)
        .create()
    // Neutral buttons dismiss by default; copying a report should keep the
    // result list open so the user can still extract/carve a hit afterwards.
    dlg.setOnShowListener {
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val report = buildString {
                append(header.trimEnd('\n'))
                if (hits.isNotEmpty()) {
                    append('\n')
                    for (hit in hits) append('\n').append(hitLine(hit))
                }
                append('\n').append(footer)
            }
            copyToClipboard(this, report)
            toast(getString(R.string.scan_report_copied))
        }
    }
    // Tall scan-result list — bottom-anchor below the tab strip.
    dlg.belowTabs()
    dlg.show()
}

/** "Extract" entry: archive hits only — per-format handling, then a destination dialog. */
internal fun MainActivity.extractHit(f: File, hit: ScanHit) {
    val _intentScope = com.usefulunpacker.AppDiagnostics.enterIntent("scan_extract")
    try {
    val fmt = ARCHIVE_LABELS[hit.label]
    if (fmt == null) {
        toast(getString(R.string.scan_extract_not_archive))
        return
    }
    // Formats whose readers need the archive at byte 0 — carve only when it is
    // not already there. A standalone .int/.rpa at offset 0 opens in place,
    // which also keeps anything the reader needs *next to the file* (INT derives
    // its index key from the game's exe) reachable; carving it into another
    // folder would lose that.
    if (fmt in NEEDS_CARVE && hit.offset > 0L) {
        showSeparateDestDialog(f, hit, extract = true, message = getString(R.string.msg_separate_needs_carve))
        return
    }
    // RAR embedded deeper than the 8MiB scan window.
    if (fmt == "rar" && hit.offset > RAR_SCAN_LIMIT) {
        showSeparateDestDialog(f, hit, extract = true, message = getString(R.string.msg_separate_rar_deep))
        return
    }
    // A ZIP embedded at a nonzero offset can't be read in place — the zip
    // reader expects the archive at byte 0, so it must be carved out first.
    if (fmt == "zip" && hit.offset > 0) {
        showSeparateDestDialog(f, hit, extract = true, message = getString(R.string.msg_separate_needs_carve))
        return
    }
    // ISO 9660: the magic sits at offset 32768 but the image starts at 0 —
    // preview/extract the whole file directly.
    // ISO 9660: a standalone image has its CD001 magic at exactly offset
    // 32768 (so the file IS the image) → preview the whole file directly.
    // An embedded image (magic past 32768) must be carved out first.
    if (fmt == "iso" && hit.offset > 32768L) {
        showSeparateDestDialog(f, hit, extract = true, message = getString(R.string.msg_separate_needs_carve))
        return
    }
    if (fmt == "iso") {
        // JNI listing can take seconds on large images — keep it off the UI
        // thread (this handler runs on it).
        thread {
            val json = try { IsoCore.isoListEntries(f.path) } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", failureCause); null }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                if (json != null && json != "[]") {
                    showPreviewDialog(f, parseEntries(json), fmt, "")
                    return@runFeatureOnUiThread
                }
                showSeparateDestDialog(f, hit, extract = true, message = getString(R.string.msg_separate_iso_invalid))
            }
        }
        return
    }
    // ZIP at offset 0 and RAR (≤8MiB) can be previewed/extracted directly.
    thread {
        // ONE dispatch for the in-place case too: the per-format listing lives in
        // listEntriesJson, so a format added there is listable from a scan hit
        // without touching this file (the hand-written zip/rar pair had already
        // started to drift).
        val json = try {
            when (fmt) {
                "zip" -> { ZipCore.zipSetEncoding(prefs.getString("zip_encoding", "UTF-8") ?: "UTF-8"); listEntriesJson(fmt, f, "", false) }
                else -> listEntriesJson(fmt, f, "", false)
            }
        } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", failureCause); null }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            if (json != null && json != "[]") {
                showPreviewDialog(f, parseEntries(json), fmt, "")
                return@runFeatureOnUiThread
            }
            val needsPw = fmt == "rar" && com.usefulunpacker.observedAttempt("SignatureScan") { RarCore.rarNeedsPassword(f.path) }.getOrDefault(false)
            val msg = when {
                needsPw -> getString(R.string.msg_separate_rar_encrypted)
                fmt == "rar" -> getString(R.string.msg_separate_rar_invalid)
                else -> getString(R.string.msg_separate_zip_invalid)
            }
            showSeparateDestDialog(f, hit, extract = true, message = msg)
        }
    }
    } catch (intentCancelled: java.util.concurrent.CancellationException) {
        _intentScope.trace.cancelled(); throw intentCancelled
    } catch (intentFailure: Exception) {
        _intentScope.trace.fail(com.usefulunpacker.FailureCode.UNEXPECTED, intentFailure.message ?: intentFailure.javaClass.simpleName, intentFailure)
        throw intentFailure
    } finally { com.usefulunpacker.AppDiagnostics.leaveIntent(_intentScope) }
}

/** "Carve" entry: every hit — raw dd of [offset..EOF] into a standalone file,
 *  no parsing, no extraction. */
internal fun MainActivity.carveHit(f: File, hit: ScanHit) {
    val _intentScope = com.usefulunpacker.AppDiagnostics.enterIntent("scan_carve")
    try {
    showSeparateDestDialog(f, hit, extract = false, message = null)
    } catch (intentCancelled: java.util.concurrent.CancellationException) {
        _intentScope.trace.cancelled(); throw intentCancelled
    } catch (intentFailure: Exception) {
        _intentScope.trace.fail(com.usefulunpacker.FailureCode.UNEXPECTED, intentFailure.message ?: intentFailure.javaClass.simpleName, intentFailure)
        throw intentFailure
    } finally { com.usefulunpacker.AppDiagnostics.leaveIntent(_intentScope) }
}

/** Destination choice: separate to a deduped new folder, or to the current directory.
 *  Options live in a custom view body instead of setItems / positive+neutral
 *  buttons: on some EMUI builds those get hidden and only the negative
 *  (cancel) button stays visible. */
private fun MainActivity.showSeparateDestDialog(f: File, hit: ScanHit, extract: Boolean, message: String?) {
    val base = f.nameWithoutExtension
    val newFolder = uniqueFile(currentDir, base)
    lateinit var dialog: AlertDialog
    fun optionRow(text: String, color: Int, onClick: () -> Unit) = UuActionRow(this).apply {
        bind(text, onClick = {
            dialog.dismiss()
            onClick()
        })
        setTextColor(color)
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(C["surface"]!!)
        if (message != null) {
            addView(TextView(this@showSeparateDestDialog).apply {
                text = message
                setTextColor(C["secondary"]!!)
                textSize = spx(R.dimen.text_md)
                setPadding(dp(R.dimen.space_lg), dp(R.dimen.space_lg), dp(R.dimen.space_lg), dp(R.dimen.space_md))
            })
        }
        addView(optionRow(getString(R.string.separate_new_folder, newFolder.name), C["accent"]!!) {
            if (extract) separateAndExtract(f, hit, newFolder)
            else separateToFile(f, hit, newFolder)
        })
        addView(View(this@showSeparateDestDialog).apply {
            setBackgroundColor(C["divider_subtle"]!!)
            layoutParams = LinearLayout.LayoutParams(MATCH, 1).apply { setMargins(24, 0, 24, 0) }
        })
        addView(optionRow(getString(R.string.separate_to_current), C["primary"]!!) {
            if (extract) separateAndExtract(f, hit, currentDir)
            else separateToFile(f, hit, currentDir)
        })
    }
    dialog = com.usefulunpacker.UuDialogBuilder(this)
        .setTitle(getString(R.string.separate))
        .setView(body)
        .setNegativeButton(R.string.action_cancel, null)
        .create()
    dialog.show()
    dialog.keepTabsTappable()
}

/** Magic internal offset: bytes BEFORE the magic where the container itself
 *  starts. ISO's CD001 lives at +32768 (system area), tar's "ustar" at +257
 *  (the first header field). For these, the archive start is at
 *  hit.offset - adjust, and the region extends hit.size + adjust bytes. */
private fun magicStartAdjust(label: String): Long = when (label) {
    "ISO 9660 disc image" -> 32768L
    "POSIX tar archive" -> 257L
    // Expansion formats whose magic is not at the container's first byte.
    "ISO media (MP4/MOV/HEIC/AVIF)" -> 4L        // the "ftyp" box type
    "LHA/LZH archive" -> 2L                      // header size + checksum come first
    "FAT12/16 filesystem" -> 54L                 // volume label in the boot sector
    "FAT32 filesystem" -> 82L
    "NTFS filesystem" -> 3L
    "EXT filesystem" -> 0x438L                   // superblock magic
    "BTRFS filesystem" -> 0x10000L               // superblock offset
    "DOS MBR partition table" -> 510L            // 0x55AA at the sector end
    "EFI GPT partition table" -> 512L            // header follows the protective MBR
    else -> 0L
}

/** Carve start offset for a hit. Formats whose magic sits inside the container
 *  (ISO/tar) must start carving before the magic offset. */
private fun carveOffsetOf(hit: ScanHit): Long =
    (hit.offset - magicStartAdjust(hit.label)).coerceAtLeast(0L)

/** Carve length for a hit: the exact archive size when the validator computed
 *  it (zip/rar/7z/zstd/lz4/iso/tar), else null → carve to the end of the file
 *  (gzip/bz2/xz/lzma/xp3). hit.size is the extent FROM the magic offset, so
 *  ISO/tar add their internal offset back. Clamped to the available bytes. */
private fun carveLengthOf(f: File, hit: ScanHit): Long? {
    val avail = (f.length() - carveOffsetOf(hit)).coerceAtLeast(0L)
    val size = hit.size ?: return null
    val full = if (size > 0) size + magicStartAdjust(hit.label) else 0L
    return if (full > 0) full.coerceAtMost(avail) else null
}

/** Carve the archive out of the host file (when needed), then run the normal extract flow. */
private fun MainActivity.separateAndExtract(f: File, hit: ScanHit, destDir: File) {
    val _intentScope = com.usefulunpacker.AppDiagnostics.enterIntent("scan_extract")
    try {
    val fmt = ARCHIVE_LABELS[hit.label] ?: return
    val needsCarve = fmt in NEEDS_CARVE || (fmt == "rar" && hit.offset > RAR_SCAN_LIMIT) || (fmt == "zip" && hit.offset > 0) || (fmt == "iso" && hit.offset > 32768L)
    if (!needsCarve) {
        extractAll(destDir, f, fmt)
        return
    }
    // Carve to a per-format temp file. The whole carve phase holds the
    // OperationLock and uses a serialized temp dir so two concurrent carves
    // can't delete each other's in-progress file.
    val tempDir = File(cacheDir, "separate")
    val temp = File(tempDir, "${f.nameWithoutExtension}.${fmt}")
    val carveOffset = carveOffsetOf(hit)
    val carveLen = carveLengthOf(f, hit)
    val carveTotal = carveLen ?: (f.length() - carveOffset).coerceAtLeast(0L)
    var carved = 0L
    var carveThread: Thread? = null
    val pd = com.usefulunpacker.UuProgressDialog(this).apply {
        setTitle(getString(R.string.separate))
        setMessage(getString(R.string.msg_carving))
        setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
        max = 1000
        progress = 0
        setCancelable(true)
        setOnCancelListener { carveThread?.interrupt() }
        show()
    }
    pd.keepTabsTappable()
    carveThread = thread {
        if (!OperationLock.acquire()) {
            runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread; pd.dismiss(); toast(getString(R.string.msg_op_in_progress)) }
            return@thread
        }
        try {
            // Clean stale carved temps, then carve [offset..EOF].
            com.usefulunpacker.deleteOutputChecked(tempDir, recursive = true)
            tempDir.mkdirs()
            carveToFile(f, carveOffset, carveLen, temp) { n ->
                carved += n
                runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread;
                    if (!pd.isShowing) return@runFeatureOnUiThread
                    val pct = if (carveTotal > 0) (carved * 1000 / carveTotal).toInt().coerceIn(0, 1000) else 0
                    pd.progress = pct
                    pd.setMessage(getString(R.string.msg_carving_bytes, fmt(carved), fmt(carveTotal)))
                }
            }
            if (Thread.currentThread().isInterrupted) {
                runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread; pd.dismiss(); toast(getString(R.string.msg_cancelled)) }
                return@thread
            }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
                // extractAll acquires its own lock (we released ours on carve).
                extractAll(destDir, temp, fmt)
            }
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", e);
            runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread; pd.dismiss(); failureNotice(getString(R.string.err_extract_io, e.message ?: "")) }
        } finally {
            OperationLock.release()
        }
    }
    } catch (intentCancelled: java.util.concurrent.CancellationException) {
        _intentScope.trace.cancelled(); throw intentCancelled
    } catch (intentFailure: Exception) {
        _intentScope.trace.fail(com.usefulunpacker.FailureCode.UNEXPECTED, intentFailure.message ?: intentFailure.javaClass.simpleName, intentFailure)
        throw intentFailure
    } finally { com.usefulunpacker.AppDiagnostics.leaveIntent(_intentScope) }
}

/** dd: carve [offset..EOF] into a standalone file inside [destDir]. */
private fun MainActivity.separateToFile(f: File, hit: ScanHit, destDir: File) {
    val _intentScope = com.usefulunpacker.AppDiagnostics.enterIntent("scan_carve")
    try {
    val ext = ARCHIVE_EXT_FOR_LABEL[hit.label] ?: EXT_FOR_LABEL[hit.label] ?: "bin"
    destDir.mkdirs()
    val out = uniqueFile(destDir, "${f.nameWithoutExtension}.$ext")
    val carveOffset = carveOffsetOf(hit)
    val carveLen = carveLengthOf(f, hit)
    val carveTotal = carveLen ?: (f.length() - carveOffset).coerceAtLeast(0L)
    var carved = 0L
    val pd = com.usefulunpacker.UuProgressDialog(this).apply {
        setTitle(getString(R.string.separate))
        setMessage(getString(R.string.msg_carving))
        setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
        max = 1000
        progress = 0
        setCancelable(false)
        show()
    }
    pd.keepTabsTappable()
    thread {
        try {
            carveToFile(f, carveOffset, carveLen, out) { n ->
                carved += n
                runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread;
                    if (!pd.isShowing) return@runFeatureOnUiThread
                    val pct = if (carveTotal > 0) (carved * 1000 / carveTotal).toInt().coerceIn(0, 1000) else 0
                    pd.progress = pct
                    pd.setMessage(getString(R.string.msg_carving_bytes, fmt(carved), fmt(carveTotal)))
                }
            }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
                toast(getString(R.string.msg_separate_done, out.name))
                nav(currentDir)
            }
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("SignatureScan", e);
            runFeatureOnUiThread { if (isFinishing || isDestroyed) return@runFeatureOnUiThread; pd.dismiss(); failureNotice(getString(R.string.err_extract_io, e.message ?: "")) }
        }
    }
    } catch (intentCancelled: java.util.concurrent.CancellationException) {
        _intentScope.trace.cancelled(); throw intentCancelled
    } catch (intentFailure: Exception) {
        _intentScope.trace.fail(com.usefulunpacker.FailureCode.UNEXPECTED, intentFailure.message ?: intentFailure.javaClass.simpleName, intentFailure)
        throw intentFailure
    } finally { com.usefulunpacker.AppDiagnostics.leaveIntent(_intentScope) }
}
