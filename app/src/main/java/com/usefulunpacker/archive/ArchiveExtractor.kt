package com.usefulunpacker

import android.app.AlertDialog
import android.content.SharedPreferences
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.usefulunpacker.featureThread as thread
import java.io.File
import com.usefulunpacker.archive.OpScheduler

/**
 * Single-operation lock. The app drives one long-running extract/compress at a
 * time; concurrent operations would clobber the shared per-format progress
 * statics. Acquire/release are a plain mutual-exclusion pair: the UI thread
 * (or any entry thread) calls [acquire] before showing the progress dialog and
 * the worker thread calls [release] in a `finally`. Release is intentionally
 * thread-agnostic — the acquire and release always happen on different threads
 * (UI acquires, worker releases), so a holder check would never fire.
 */
object OperationLock {
    @Volatile private var busy = false

    fun acquire(): Boolean = synchronized(this) {
        if (busy) false else { busy = true; true }
    }

    fun release() = synchronized(this) {
        busy = false
    }
}

/** Collapses a format key onto the scheduler slot it must actually share.
 *
 * Format keys that are handled by the SAME native library also share that
 * library's single `extract_progress` / `compress_progress` store, so running
 * them concurrently under separate keys would cross-contaminate both progress
 * bars. Three such families exist today:
 *  - `pf6` and `pfs` both live in `libarchive_pfs_core` -> slot `pfs`
 *  - `rgssad` / `rgss2a` / `rgss3a` all live in `libarchive_rgss_core` and
 *    share the read key `rgss` -> slot `rgss`
 *  - the five tar variants are ONE `tarCompress(fmt, …)` entry point in
 *    `libarchive_tar_core` -> slot `tar` (they differ only in the container,
 *    not in the native side; packing a `.tar` and a `.tgz` at once reset each
 *    other's total and let one cancel abort the other)
 *
 * Done here, inside the single choke point every operation goes through, so a
 * new call site cannot forget it (the `pf6` collapse was previously duplicated
 * by hand at each of its three sites and had to be re-audited twice). */
fun schedulerKeyOf(fmtKey: String): String = when (fmtKey) {
    "pf6" -> "pfs"
    "tar", "tgz", "tbz2", "txz", "tzst" -> "tar"
    // `rpgmv` shares libarchive_rgss_core with the archive side, so it shares
    // the progress store too — hence one slot rather than two.
    "rgssad", "rgss2a", "rgss3a", "rpgmv", "rpgmvp", "rpgmvo", "rpgmvm" -> "rgss"
    else -> fmtKey
}

/** Acquires a scheduler slot for [fmtKey] (never refuses — busy operations are
 *  QUEUED with live position/ETA shown in the progress dialog). The worker
 *  thread must call `handle.await()` before touching the format layer and
 *  `handle.release()` in its finally. Delete/scan flows intentionally stay on
 *  the legacy OperationLock (see OpScheduler docs). */
fun tryStartOperation(activity: AppCompatActivity, fmtKey: String): OpScheduler.OpHandle =
    tryStartOperation(fmtKey)

internal fun tryStartOperation(fmtKey: String): OpScheduler.OpHandle =
    OpScheduler.obtain(schedulerKeyOf(fmtKey), priority = TaskKernel.currentPriority())

/** Atomically reserves every native library used by a composite flow, using one global slot. */
fun tryStartCompositeOperation(vararg formats: String): OpScheduler.OpHandle =
    OpScheduler.obtain("merge", formats.map(::schedulerKeyOf).toSet() + "merge", priority = TaskKernel.currentPriority())

/** Maps the raw JNI error message to a user-facing string. */
fun friendlyExtractError(activity: AppCompatActivity, error: String?): String {
    val msg = error
    if (msg.isNullOrEmpty()) return activity.getString(R.string.title_extract_failed)
    val m = msg.lowercase()
    return when {
        // Rust sevenz-rust Error Display = Debug, so variants are camelCase
        // with no spaces: PasswordRequired / MaybeBadPassword /
        // ChecksumVerificationFailed. Match both spaced prose and the
        // camelCase spellings.
        m.contains("wrong password") || m.contains("bad password") || m.contains("password required") ||
            m.contains("maybe bad password") || m.contains("checksum verification failed") ||
            m.contains("passwordrequired") || m.contains("maybebadpassword") ||
            m.contains("checksumverificationfailed") ->
            activity.getString(R.string.err_pwd_wrong)
        m.contains("buffered") || m.contains("configured limit") || m.contains("decode limit") || m.contains("memory") ->
            activity.getString(R.string.err_large_member)
        else -> activity.getString(R.string.err_extract_io, msg)
    }
}

fun rarExtractDispatch(src: String, out: String, sel: String, pw: String): String? {
    val vols = resolveRarVolumes(File(src))
    return if (vols.size > 1) {
        val joined = volumeJoin(vols)
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> RarCore.rarExtractSelectedVolumesWithPassword("", joined, out, sel, pw)
            sel.isNotEmpty() -> RarCore.rarExtractSelectedVolumes("", joined, out, sel)
            pw.isNotEmpty() -> RarCore.rarExtractVolumesWithPassword("", joined, out, pw)
            else -> RarCore.rarExtractVolumes("", joined, out)
        }
    } else {
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> RarCore.rarExtractSelectedWithPassword("", src, out, sel, pw)
            sel.isNotEmpty() -> RarCore.rarExtractSelected("", src, out, sel)
            pw.isNotEmpty() -> RarCore.rarExtractWithPassword("", src, out, pw)
            else -> RarCore.rarExtract("", src, out)
        }
    }
}

/** ZIP selected+password is now a first-class JNI combo; plain full/password paths remain. */
fun zipExtractDispatch(src: String, out: String, sel: String, pw: String): String? {
    val vols = resolveZipVolumes(File(src))
    return if (vols.size > 1) {
        val joined = volumeJoin(vols)
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> ZipCore.zipExtractSelectedVolumesWithPassword("", joined, out, sel, pw)
            pw.isNotEmpty() -> ZipCore.zipExtractVolumesWithPassword("", joined, out, pw)
            sel.isNotEmpty() -> ZipCore.zipExtractSelectedVolumes("", joined, out, sel)
            else -> ZipCore.zipExtractVolumes("", joined, out)
        }
    } else {
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> ZipCore.zipExtractSelectedWithPassword("", src, out, sel, pw)
            pw.isNotEmpty() -> ZipCore.zipExtractWithPassword("", src, out, pw)
            sel.isNotEmpty() -> ZipCore.zipExtractSelected("", src, out, sel)
            else -> ZipCore.zipExtract("", src, out)
        }
    }
}

fun szExtractDispatch(src: String, out: String, sel: String, pw: String): String? {
    val vols = resolveSevenZVolumes(File(src))
    return if (vols.size > 1) {
        val joined = volumeJoin(vols)
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> SevenZCore.szExtractSelectedVolumesWithPassword("", joined, out, sel, pw)
            sel.isNotEmpty() -> SevenZCore.szExtractSelectedVolumes("", joined, out, sel)
            pw.isNotEmpty() -> SevenZCore.szExtractVolumesWithPassword("", joined, out, pw)
            else -> SevenZCore.szExtractVolumes("", joined, out)
        }
    } else {
        when {
            sel.isNotEmpty() && pw.isNotEmpty() -> SevenZCore.szExtractSelectedWithPassword("", src, out, sel, pw)
            sel.isNotEmpty() -> SevenZCore.szExtractSelected("", src, out, sel)
            pw.isNotEmpty() -> SevenZCore.szExtractWithPassword("", src, out, pw)
            else -> SevenZCore.szExtract("", src, out)
        }
    }
}

fun rarVolumesNeedsPassword(src: String): Boolean {
    val vols = resolveRarVolumes(File(src))
    return if (vols.size > 1) RarCore.rarVolumesNeedsPassword(volumeJoin(vols)) else RarCore.rarNeedsPassword(src)
}

fun szVolumesNeedsPassword(src: String): Boolean {
    val vols = resolveSevenZVolumes(File(src))
    return if (vols.size > 1) SevenZCore.szVolumesNeedsPassword(volumeJoin(vols)) else SevenZCore.szNeedsPassword(src)
}

fun zipVolumesNeedsPassword(src: String): Boolean {
    val vols = resolveZipVolumes(File(src))
    return if (vols.size > 1) ZipCore.zipVolumesNeedsPassword(volumeJoin(vols)) else ZipCore.zipNeedsPassword(src)
}

/**
 * True when the archive sits next to a cxdec filter sidecar — the game
 * folder's xp3filter.tjs, or a .tpm/.dat carrying the control block. A .dat
 * match is only a hint: the cxdec probe validates the scheme and the caller
 * falls back to plain extraction when it cannot.
 */
fun hasCxdecFilterSidecar(src: String): Boolean {
    val dir = File(src).parentFile ?: return false
    return dir.listFiles()?.any {
        it.name.equals("xp3filter.tjs", ignoreCase = true) ||
            it.name.endsWith(".tpm", ignoreCase = true) ||
            it.name.endsWith(".dat", ignoreCase = true)
    } ?: false
}

/**
 * XP3 extraction routing: cxdec when a filter sidecar sits next to the archive,
 * a keyless scheme when the content probe names one, plain otherwise.
 *
 * The two encrypted families are routed differently because they are
 * DISCOVERED differently. cxdec needs a sidecar, and a sidecar is a cheap,
 * definitive signal the caller already has. A keyless scheme has no sidecar at
 * all — the token is the only signal that exists, so it is computed here and
 * the scheme name it carries is handed to the extractor, which re-derives the
 * identical cipher. That is what keeps the bytes decrypted identical to the
 * scheme the preview and scan already showed the user.
 */
private fun xp3ExtractDispatch(src: String, out: String, selected: String): String? {
    // Memoized so an extraction probes at most once. The probe opens the
    // archive and scores entries, which is real work, and the cxdec-success
    // path — the common one — must not pay for it at all.
    var cached: String? = null
    fun tokenOf(): String = cached ?: xp3SchemeToken("xp3", File(src)).also { cached = it }

    val gameDir = File(src).parent
    if (gameDir != null && hasCxdecFilterSidecar(src)) {
        val json = try {
            if (selected.isEmpty()) Xp3Core.xp3CxdecExtract("", gameDir, src, out)
            else Xp3Core.xp3CxdecExtractSelected("", gameDir, src, out, selected)
        } catch (e: Exception) { AppDiagnostics.failure("ArchiveExtractor", e);
            null // probe failed / not actually cxdec — fall through to plain
        }
        if (json != null) return json
        // The sidecar proves this IS a cxdec folder, so a scheme that does not
        // match means plain extraction would write ciphertext to disk. Refuse
        // and let the native reason surface (the INT-missing-exe precedent)
        // instead of silently handing the user garbage.
        if (tokenOf() == "cxdec:?") {
            throw IllegalStateException(
                "XP3: 目录内有 cxdec 配套文件，但没有任何已知方案能解开这个归档（无法解密）")
        }
    }
    val token = tokenOf()
    if (token.startsWith("crypt:")) {
        val scheme = token.removePrefix("crypt:")
        val json = try {
            if (selected.isEmpty()) Xp3Core.xp3CryptExtract("", src, out, scheme)
            else Xp3Core.xp3CryptExtractSelected("", src, out, scheme, selected)
        } catch (e: Exception) { AppDiagnostics.failure("ArchiveExtractor", e);
            null
        }
        if (json != null) return json
        // Unlike the cxdec branch above, the scheme here was scored off the
        // archive's OWN content, so a failure is a real decryption failure —
        // there is no "maybe it wasn't encrypted after all" to fall back on.
        throw IllegalStateException("XP3: 检测到 $scheme 加密，但解密失败")
    }
    return if (selected.isEmpty()) Xp3Core.xp3Extract("", src, out)
           else Xp3Core.xp3ExtractSelected("", src, out, selected)
}

/**
 * The encryption state of one XP3 as a machine token, or "" when the probe
 * cannot say (wrong format, unreadable archive). The token set is defined by
 * the native probe (`probe_scheme_token`) so the UI and the extractor can
 * never disagree about what an archive is.
 *
 * `plain`          — not protected (or no evidence either way)
 * `cxdec:<scheme>` — cxdec-protected, scheme scored against real entries
 * `cxdec:?`        — a cxdec folder, but no known scheme decrypts it
 * `crypt:<scheme>` — a keyless scheme (the `Scheme::ALL` set in
 *                    `xp3crypt-core`), scored against real entries; needs no
 *                    sidecar
 * `suspect`        — no sidecar and no scheme matched, yet the index marks
 *                    entries protected
 */
fun xp3SchemeToken(fmt: String, src: File): String {
    if (fmt != "xp3") return ""
    return try {
        Xp3Core.xp3ProbeScheme(src.absolutePath) ?: ""
    } catch (caughtFailure: Exception) { AppDiagnostics.failure("ArchiveExtractor", caughtFailure);
        ""
    }
}

/**
 * Localized label for an [xp3SchemeToken] — the ONE place the tokens turn into
 * words, so the preview title, the scan row and `uu l` can never drift apart.
 * The two scheme-bearing families carry the scheme NAME through, because "which
 * one" is the whole question a user is asking. "" means "say nothing" (plain
 * archives and probe failures).
 */
fun xp3SchemeLabel(str: StrFn, token: String): String {
    // Checked before the prefix match below: `cxdec:?` is a sentinel, not a
    // scheme named "?".
    if (token == "cxdec:?") return str(R.string.xp3_enc_unknown, emptyArray())
    val name = when {
        token.startsWith("cxdec:") -> token.removePrefix("cxdec:")
        token.startsWith("crypt:") -> token.removePrefix("crypt:")
        else -> null
    }
    if (name != null) {
        // A bare prefix with no name would render as "encrypted: " — say
        // nothing instead, same rule as an unrecognized token.
        return if (name.isEmpty()) "" else str(R.string.xp3_enc_named, arrayOf(name))
    }
    return when (token) {
        "suspect" -> str(R.string.xp3_enc_suspect, emptyArray())
        "plain" -> str(R.string.xp3_enc_plain, emptyArray())
        else -> ""
    }
}

/**
 * The `enc` argument [Xp3Core.xp3CreateArchive] needs in order to mirror a
 * source archive's encryption — used by the GUI repack, the merge path and the
 * CLI alike, so all three cannot disagree.
 *
 * `cxdec` goes through as the bare family name because the packer DISCOVERS the
 * concrete cxdec scheme from the folder. A keyless scheme has nothing to
 * discover (its key is each entry's own ADLR), so its `crypt:<name>` token is
 * passed through verbatim. `""` covers plain, and also `suspect` / `cxdec:?`,
 * where there is no scheme to mirror — a guess would be worse than plain.
 */
fun xp3RepackEnc(token: String): String = when {
    token.startsWith("crypt:") -> token
    token.startsWith("cxdec:") && token != "cxdec:?" -> "cxdec"
    else -> ""
}

/** [StrFn] backed by a Context — the GUI counterpart of the CLI's text fn, so
 *  both feed the same label mapping. */
fun strFnOf(ctx: android.content.Context): StrFn = { id, args -> ctx.getString(id, *args) }

fun extractByFormat(
    format: String, src: String, out: String, selected: String,
    prefs: SharedPreferences, password: String = ""
): ExtractOutcome {
    val trace = AppDiagnostics.begin("extract:$format", listOf(password))
    trace.note("input=$src output=$out")
    return AppDiagnostics.withTrace(trace) { try {
        val json = when (format) {
            "xp3" -> xp3ExtractDispatch(src, out, selected)
            "pfs" -> if (selected.isEmpty()) PfsCore.pfsExtract("", src, out)
                     else PfsCore.pfsExtractSelected("", src, out, selected)
            "iso" -> if (selected.isEmpty()) IsoCore.isoExtract("", src, out)
                     else IsoCore.isoExtractSelected("", src, out, selected)
            "ypf" -> if (selected.isEmpty()) YpfCore.ypfExtract("", src, out)
                     else YpfCore.ypfExtractSelected("", src, out, selected)
            // One key for all three RGSS container versions: the parser picks
            // the layout from the archive header.
            "rgss" ->
                     if (selected.isEmpty()) RgssCore.rgssExtract("", src, out)
                     else RgssCore.rgssExtractSelected("", src, out, selected)
            // MV/MZ loose assets: one obfuscated file per asset, exposed as a
            // one-entry "archive" whose member is the decoded file.
            "rpgmv" ->
                     if (selected.isEmpty()) RgssCore.rgssMvExtract("", src, out)
                     else RgssCore.rgssMvExtractSelected("", src, out, selected)
            "zip" -> { ZipCore.zipSetEncoding(prefs.getString("zip_encoding", "UTF-8") ?: "UTF-8"); zipExtractDispatch(src, out, selected, password) }
            "7z" -> szExtractDispatch(src, out, selected, password)
            "nsa" -> if (selected.isEmpty()) NsaCore.nsaExtract("", src, out)
                     else NsaCore.nsaExtractSelected("", src, out, selected)
            "rpa" -> if (selected.isEmpty()) RpaCore.rpaExtract("", src, out)
                     else RpaCore.rpaExtractSelected("", src, out, selected)
            "int" -> if (selected.isEmpty()) IntCore.intExtract("", src, out)
                     else IntCore.intExtractSelected("", src, out, selected)
            "bgi" -> if (selected.isEmpty()) BgiCore.bgiExtract("", src, out)
                     else BgiCore.bgiExtractSelected("", src, out, selected)
            "lpk" -> if (selected.isEmpty()) LpkCore.lpkExtract("", src, out)
                     else LpkCore.lpkExtractSelected("", src, out, selected)
            "rar" -> rarExtractDispatch(src, out, selected, password)
            "lz4" -> Lz4Core.lz4Extract("", src, out)
            "gz" -> GzipCore.gzExtract("", src, out)
            "bz2" -> Bzip2Core.bz2Extract("", src, out)
            "xz" -> XzCore.xzExtract("", src, out)
            "zst" -> ZstdCore.zstExtract("", src, out)
            "lzma" -> LzmaCore.lzmaExtract("", src, out)
            "ksd" -> KsdCore.ksdExtract("", src, out)
            "br" -> BrotliCore.brotliExtract("", src, out)
            "tar" -> if (selected.isEmpty()) TarCore.tarExtract("", src, out)
                     else TarCore.tarExtractSelected("", src, out, selected)
            else -> if (format.startsWith("plugin:")) {
                PluginAccess.requireFormat(format, PluginCapability.EXTRACT)
                val id = format.removePrefix("plugin:")
                val plugin = PluginRegistry.plugin(id) ?: throw IllegalStateException("Plugin is disabled")
                if (!plugin.canExtract) throw IllegalStateException("Plugin does not support extraction")
                val request = org.json.JSONObject().put("archive", src).put("output", out)
                val entries = selected.lines().filter(String::isNotBlank)
                if (entries.isNotEmpty()) request.put("entries", org.json.JSONArray(entries))
                val raw = PluginCore.pluginCall(PluginStore.verifiedLibrary(plugin).absolutePath, "extract",
                    request.toString()) ?: throw IllegalStateException("Plugin returned no response")
                val response = org.json.JSONObject(raw)
                val error = response.optString("error")
                if (error.isNotEmpty()) throw IllegalStateException(error)
                if (!response.has("extracted")) throw IllegalStateException("Plugin did not report extracted entries")
                val extracted = response.optInt("extracted", -1)
                val errors = response.optInt("errors", 0)
                if (extracted < 0) throw IllegalStateException("Plugin returned invalid counts")
                org.json.JSONObject().put("total", extracted + errors).put("success", extracted).put("error", errors).toString()
            } else null
        }
        val counts = ExtractCounts.fromJson(json)
        trace.note("total=${counts.total} success=${counts.success} errors=${counts.error}")
        val failure = if (counts.ok) { trace.success(); null }
            else trace.fail(if (counts.success > 0) FailureCode.PARTIAL_FAILURE else FailureCode.INVALID_RESULT, "Extraction returned unsuccessful counts")
        ExtractOutcome(counts, failure?.detail, failure)
    } catch (e: java.util.concurrent.CancellationException) {
        trace.cancelled(); throw e
    } catch (e: Exception) {
        val failure = trace.fail(FailureCode.IO, e.message ?: e.javaClass.simpleName, e)
        ExtractOutcome(ExtractCounts(0, 0, 1), failure.detail, failure)
    } catch (e: LinkageError) {
        val failure = trace.fail(FailureCode.UNSUPPORTED, "Plugin host is unavailable", e)
        ExtractOutcome(ExtractCounts(0, 0, 1), failure.detail, failure)
    }
    }
}

/**
 * Synchronously asks for a password on the UI thread and blocks the caller
 * (a background thread) until the user confirms or cancels. Returns the
 * entered password, or null when cancelled / the activity is gone / timed
 * out. Never called on the main thread.
 */
fun promptPasswordSync(activity: AppCompatActivity, message: String = ""): String? {
    val latch = java.util.concurrent.CountDownLatch(1)
    val holder = arrayOf<String?>(null)
    activity.runFeatureOnUiThread(onUnavailable = { latch.countDown() }) {
        // The activity may be finishing (e.g. rotation/back): showing a
        // dialog on a dead window throws BadTokenException and would leave
        // the caller blocked forever — count down and bail out instead.
        if (activity.isFinishing || activity.isDestroyed) {
            latch.countDown()
            return@runFeatureOnUiThread
        }
        try {
            val inp = com.usefulunpacker.UuTextField(activity).apply {
                hint = activity.getString(R.string.prompt_password)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val dlg = com.usefulunpacker.UuDialogBuilder(activity)
                .setTitle(activity.getString(R.string.title_password))
                .setView(inp)
                .setPositiveButton(activity.getString(R.string.action_confirm)) { _, _ -> holder[0] = inp.text.toString(); latch.countDown() }
                .setNegativeButton(R.string.action_cancel) { _, _ -> latch.countDown() }
                .create()
            if (message.isNotEmpty()) dlg.setMessage(message)
            dlg.show()
            // `also` keeps the latch release on dismiss while the helper also
            // re-arms the pager (a dismiss listener set here would clobber it).
            dlg.keepTabsTappable { latch.countDown() }
        } catch (failure: Exception) {
            // BadTokenException / WindowManager errors: never leave the
            // caller blocked on the latch.
            latch.countDown()
            AppDiagnostics.failure("password_prompt", failure)
        }
    }
    // 30s ceiling so a wedged UI can't block the worker thread forever.
    val finished = try {
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        AppDiagnostics.currentTrace()?.cancelled()
        false
    }
    if (!finished) {
        if (!AppDiagnostics.isCancellationRequested()) AppDiagnostics.begin("password_prompt").fail(FailureCode.IO, "Password prompt timed out")
        return null
    }
    return holder[0]
}

fun extractProgressMessage(activity: AppCompatActivity, name: String, bytes: Long, total: Long): String =
    activity.getString(R.string.msg_extracting_file, name) + " — ${fmt(bytes)} / ${fmt(total)}"

fun compressProgressMessage(activity: AppCompatActivity, name: String, bytes: Long, total: Long): String =
    activity.getString(R.string.msg_compressing_file, name) + " — ${fmt(bytes)} / ${fmt(total)}"

fun showPasswordDialog(
    activity: AppCompatActivity,
    fmt: String, src: String, out: String,
    sel: String = "",
    showProgress: Boolean = true,
    onCancel: () -> Unit = {},
    onResult: (ExtractOutcome) -> Unit,
    ownerTab: TabState? = null
) {
    val inp = com.usefulunpacker.UuTextField(activity).apply {
        hint = activity.getString(R.string.prompt_password)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    com.usefulunpacker.UuDialogBuilder(activity)
        .setTitle(activity.getString(R.string.title_password))
        .setView(inp)
        .setPositiveButton(activity.getString(R.string.retry)) { _, _ ->
            // Acquire a scheduler slot BEFORE showing the progress dialog —
            // queued ops surface their position/ETA in that dialog.
            val opH = tryStartOperation(activity, fmt)
            val pwd = inp.text.toString()
            var cancelled = false
            val accessors = extractAccessors(fmt)
            val prog = if (showProgress) PollingProgressDialog(
                activity,
                activity.getString(R.string.extracting_please),
                accessors,
                { n, b, t -> extractProgressMessage(activity, n, b, t) },
                activity.getString(R.string.action_cancel),
                { cancelled = true; accessors.cancel() },
                opH,
                ownerTab
            ) else null
            prog?.start()
            thread {
                // Queued ops block here until a slot+format frees up; a cancel
                // while queued aborts silently (nothing was started).
                if (!opH.await()) return@thread
                try {
                    val outcome = extractByFormat(fmt, src, out, sel,
                        activity.getSharedPreferences("bm", android.content.Context.MODE_PRIVATE), pwd)
                    activity.runFeatureOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                        prog?.dismiss()
                        if (cancelled) onCancel()
                        else onResult(outcome)
                    }
                } finally {
                    opH.release()
                }
            }
        }
        .setNegativeButton(R.string.action_cancel, null)
        .show().also { it.keepTabsTappable() }
}

fun tryExtractWithPassword(
    activity: AppCompatActivity,
    fmt: String, src: String, out: String, sel: String,
    prefs: SharedPreferences,
    showProgress: Boolean = true,
    initialPassword: String = "",
    onCancel: () -> Unit = {},
    onResult: (ExtractOutcome) -> Unit,
    ownerTab: TabState? = null
) {
    // Acquire a scheduler slot BEFORE showing the progress dialog — a queued
    // op surfaces position/ETA in that dialog instead of being refused.
    val opH = tryStartOperation(activity, fmt)
    var cancelled = false
    val accessors = extractAccessors(fmt)
    val prog = if (showProgress) PollingProgressDialog(
        activity,
        activity.getString(R.string.extracting_please),
        accessors,
        { n, b, t -> extractProgressMessage(activity, n, b, t) },
        activity.getString(R.string.action_cancel),
        { cancelled = true; accessors.cancel() },
        opH,
        ownerTab
    ) else null
    prog?.start()

    fun doExtract(pwd: String = ""): ExtractOutcome = extractByFormat(fmt, src, out, sel, prefs, pwd)
    thread {
        // The handle is released on EVERY exit below — including the password
        // retry dialog, which is shown AFTER release so the retry can enqueue
        // cleanly (an acquire inside the retry while this thread still held
        // the lock was the "already in progress" deadlock).
        if (!opH.await()) return@thread
        var result: ExtractOutcome? = null
        try {
            result = doExtract(initialPassword)
        } finally {
            opH.release()
        }
        val finalResult = result
        activity.runFeatureOnUiThread {
            // Activity died while the extraction ran (rotate/back) — showing
            // dialogs on a dead window token would crash (BadTokenException).
            // Guard FIRST, dismiss after (project invariant).
            if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
            prog?.dismiss()
            if (cancelled) { onCancel(); return@runFeatureOnUiThread }
            val ok = finalResult?.counts?.ok ?: false
            if (ok) { onResult(finalResult!!) }
            else if (fmt in setOf("zip", "7z", "rar")) {
                // The lock is free now — the retry acquires it like any fresh
                // operation, so it can never report "operation in progress".
                val inp = com.usefulunpacker.UuTextField(activity).apply {
                    hint = activity.getString(R.string.prompt_password)
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                com.usefulunpacker.UuDialogBuilder(activity)
                    .setTitle(activity.getString(R.string.title_password))
                    .setView(inp)
                    .setPositiveButton(activity.getString(R.string.retry)) { _, _ ->
                        val opH2 = tryStartOperation(activity, fmt)
                        val pwd = inp.text.toString()
                        var cancelled2 = false
                        val accessors2 = extractAccessors(fmt)
                        val prog2 = if (showProgress) PollingProgressDialog(
                            activity,
                            activity.getString(R.string.extracting_please),
                            accessors2,
                            { n, b, t -> extractProgressMessage(activity, n, b, t) },
                            activity.getString(R.string.action_cancel),
                            { cancelled2 = true; accessors2.cancel() },
                            opH2,
                            ownerTab
                        ) else null
                        prog2?.start()
                        thread {
                            if (!opH2.await()) return@thread
                            try {
                                val outcome2 = doExtract(pwd)
                                activity.runFeatureOnUiThread {
                                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                                    prog2?.dismiss()
                                    if (cancelled2) onCancel()
                                    else onResult(outcome2)
                                }
                            } finally {
                                opH2.release()
                            }
                        }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show().also { it.keepTabsTappable() }
            } else { onResult(finalResult!!) }
        }
    }
}
