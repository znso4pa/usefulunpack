package com.usefulunpacker

import android.app.AlertDialog
import android.app.PendingIntent
import android.app.ProgressDialog
import android.content.ClipData
import android.content.Intent
import android.view.View
import android.widget.*
import androidx.core.content.FileProvider
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.io.File
import java.io.FileInputStream
import com.usefulunpacker.featureThread as thread

/** Shares a file with another app via ACTION_SEND + FileProvider (no network
 *  permission needed — the receiving app handles any transfer). Delivers the
 *  EXACT file name via DISPLAY_NAME (FileProvider), ClipData label and
 *  EXTRA_TITLE, so receivers keep `123.zip` instead of re-deriving a name. */
internal fun MainActivity.shareFile(f: File) {
    if (f.isDirectory) { toast(getString(R.string.msg_share_folder)); return }
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeOf(f)
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_TITLE, f.name)
        // ClipData label = exact name + proper read grant on every Android.
        clipData = ClipData.newUri(contentResolver, f.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
}

/**
 * 导航 vs 刷新 —— 这条规则是「图层错乱」那一类 bug 的唯一闸门，**必须守住**：
 *
 * * [navTab] **只换列表，不切层**。它完全不碰 `homeVisible` / `homeRoot` / `panel` /
 *   `pathBar` —— 所以在 hub 显示时调它，列表只会在 hub **底下**渲染，用户什么都看不到
 *   （「主页搜完不跳转」就是这么来的）。
 * * **切到文件浏览器只有一扇门：[enterBrowserAt]**（HomeHub.kt）。它配平 4 个视图的
 *   可见性再调 [navTab]。
 *
 * 于是调用点只有两种合法写法：
 *  1. `navTab(tab, tab.currentDir)` —— **原地刷新**（解压完/删除完/FileObserver），hub 该留着；
 *  2. `enterBrowserAt(tab, 某个目录)` —— **导航**（点文件夹 / 上一级 / 搜索定位 / 复制完成）。
 *
 * 想新增导航路径时先问一句：这是「用户要去别的地方」还是「当前列表要重扫」？
 * 前者走门，后者才用 [navTab]。写完用
 * `grep -rn "navTab(" | grep -v currentDir` 自查一遍，不该再出现第三类。
 */
/** Navigates the active tab. Kept as the entry point used by legacy code. */
internal fun MainActivity.nav(dir: File) = navTab(activeTab, dir)

/**
 * 当前列表顶部那一项的「路径 + 行顶偏移」。
 *
 * 重设 adapter 会把 ListView 的滚动清零 —— [FileAdapter] 没重写 `hasStableIds()`，
 * `BaseAdapter` 默认返回 false，ListView 就没法按 item id 恢复位置。所以同目录
 * 刷新前后要把这个锚点搬过去：用户正在看第 30 个文件，别的进程（ROM 扫描器 /
 * 下载完成 / 本应用写临时文件）往这个目录写一个文件，不该把他弹回顶部。
 */
private fun android.widget.ListView.topAnchor(): Pair<String, Int>? {
    val a = adapter as? FileAdapter ?: return null
    val f = a.itemAt(firstVisiblePosition) ?: return null
    return f.absolutePath to (getChildAt(0)?.top ?: 0)
}

internal fun MainActivity.navTab(tab: TabState, dir: File) {
        // If this tab's fragment hasn't bound its views yet (e.g. right after
        // startup addTab), just record the directory — the fragment re-renders
        // on creation via viewsBound.
        val prevDir = tab.currentDir
        tab.currentDir = dir
        if (!tab.viewsBound) return
        // 同目录刷新 = FileObserver 的自动刷新（或同目录重复 nav）。这一路必须
        // 保住滚动位置，也要先取锚点/旧列表 —— 下面换 adapter 就晚了。
        val sameDir = prevDir == dir
        val anchor = if (sameDir) tab.listFiles.topAnchor() else null
        val prevPaths = if (sameDir) (tab.listFiles.adapter as? FileAdapter)?.paths() else null
        // Leave an in-tab preview if we're navigating this tab elsewhere.
        if (tab.previewActive) {
            tab.previewActive = false
            tab.previewOpenKey?.let { OpenArchiveRegistry.unregister(it) }
            tab.previewOpenKey = null
            tab.previewEntries = emptyList()
            tab.previewSelected.clear()
            tab.previewExpanded.clear()
        }
        // 预览态已作废 → 交给 applyLayer 统一收层（它同时保证 hub 显示时列表不外露：
        // homeVisible 为真则 panel 仍是 GONE，不会再出现「hub 盖着、列表在底下渲染」）。
        applyLayer(tab)
        // Clear any leftover multi-select when navigating to a DIFFERENT
        // directory — otherwise the batch bar persists and the selection mixes
        // files from old dirs (batch delete could target files the user can no
        // longer see). Same-dir calls must NOT clear: onCreateView re-renders
        // (rebuildPager from addTab/openWorkspaceTab/closeTab recreates every
        // fragment) and FileObserver debounce refreshes both call navTab with
        // the SAME dir — clearing there would wipe cross-tab selections on
        // every tab open/close and every auto-refresh.
        if (tab.multiSelectMode && prevDir != dir) exitMultiSelect(tab)
        val prevSelected = if (sameDir && !tab.multiSelectMode) tab.selectedFile else null
        if (!sameDir || tab.multiSelectMode) {
            clearSelectedFileUi(tab)
        }
        saveSession()
        restartDirObserverFor(tab)
        tab.tvPath.text = tab.displayPath().absolutePath
        val isCompress = prefs.getInt("work_mode", 0) == 1
        updateTitle()
        tab.tvCount.text = "…"
        tab.tvEmpty.visibility = View.GONE
        // 换目录才先塞空 adapter（清列表、给扫描让位）。同目录刷新不塞 ——
        // 那一塞就把滚动清零、列表还要白闪一下。
        if (!sameDir) {
            tab.listFiles.adapter = FileAdapter(this, emptyList(), bookmarks, { path -> if (bookmarks.contains(path)) bookmarks.remove(path) else bookmarks.add(0, path); saveBookmarks() }, df)
        }

        thread {
            val raw = dir.listFiles()?.filter { it.name != ".recycle" }
            val sortMode = prefs.getString("sort_mode", "name_asc") ?: "name_asc"
            val files: List<File> = when {
                raw != null -> raw.sortedWith(when (sortMode) {
                    "name_asc" -> compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }
                    "name_desc" -> compareBy<File> { !it.isDirectory }.thenByDescending { it.name.lowercase() }
                    "size_asc" -> compareBy<File> { !it.isDirectory }.thenBy { it.length() }
                    "size_desc" -> compareBy<File> { !it.isDirectory }.thenByDescending { it.length() }
                    "date_asc" -> compareBy<File> { !it.isDirectory }.thenBy { it.lastModified() }
                    "date_desc" -> compareBy<File> { !it.isDirectory }.thenByDescending { it.lastModified() }
                    else -> compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }
                })
                else -> {
                    val probed = mutableListOf<File>()
                    for (name in arrayOf("0", "self", "primary")) {
                        val child = File(dir, name)
                        if (child.isDirectory) probed.add(child)
                    }
                    probed
                }
            }
            val adapter = FileAdapter(this, files, bookmarks, { path -> if (bookmarks.contains(path)) bookmarks.remove(path) else bookmarks.add(0, path); saveBookmarks() }, df)
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                // Stale-navigation guard: if the user navigated this tab to another
                // dir while the background scan was running, don't overwrite.
                if (tab.currentDir != dir) return@runFeatureOnUiThread
                tab.tvCount.text = getString(R.string.selected_count, files.size)
                if (files.isEmpty()) {
                    tab.tvEmpty.text = if (raw == null) getString(R.string.no_permission) else getString(R.string.empty_folder)
                    tab.tvEmpty.visibility = View.VISIBLE
                } else tab.tvEmpty.visibility = View.GONE
                val newPaths = files.map { it.absolutePath }
                if (prevSelected != null) {
                    val kept = files.firstOrNull { it.absolutePath == prevSelected.absolutePath }
                    if (kept != null && !tab.multiSelectMode) restoreSelectedFileUi(tab, kept)
                    else clearSelectedFileUi(tab)
                }
                // 列表内容没变就别换 adapter：换一次闪一次，还把滚动位置丢掉
                //（FileObserver 的自动刷新经常是同内容重扫）。
                if (prevPaths == null || prevPaths != newPaths) {
                    tab.listFiles.adapter = adapter
                    // 同目录刷新：把顶部锚点搬回新列表里的同一项（项没了就不动，
                    // 让它停在原位置附近，别硬跳回顶部）。
                    anchor?.let { (path, top) ->
                        val idx = newPaths.indexOf(path)
                        if (idx >= 0) tab.listFiles.setSelectionFromTop(idx, top)
                    }
                }
                // 「定位到文件」请求（全局搜索点结果）：必须排在换 adapter **之后** ——
                // 换之前那一份列表里还没有目标。而同目录刷新（上面那个 if 不成立）也得
                // 能定位，所以这段放在 if 外面。目标不在这一层（已删 / 改名）就静默丢掉。
                tab.pendingLocatePath?.let { target ->
                    tab.pendingLocatePath = null
                    val idx = newPaths.indexOf(target)
                    if (idx >= 0) {
                        // 顺序有讲究：先高亮（内部 notifyDataSetChanged 会把 ListView
                        // 标成 dataChanged），**再** setSelectionFromTop —— 反过来的话
                        // 那次 notify 可能把待处理的 LAYOUT_SPECIFIC 冲掉，列表停在顶部。
                        (tab.listFiles.adapter as? FileAdapter)?.flashLocated(target)
                        // 往下压 72dp（≈一行半）：目标别顶死在列表第一行，头顶留点上下文
                        tab.listFiles.setSelectionFromTop(
                            idx, (72 * resources.displayMetrics.density).toInt())
                    }
                }
            }
            // Background password detection for archive files → 🔒 badge.
            val archives = files.filter { it.isFile && isArchiveFile(it) }
            if (archives.isNotEmpty()) {
                val pw = archives.filter { isPasswordProtected(it) }.map { it.absolutePath }.toSet()
                if (pw.isNotEmpty()) {
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (tab.listFiles.adapter === adapter) {
                            adapter.passwordProtected = pw
                            adapter.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
    }

internal fun MainActivity.clearSelectedFileUi(tab: TabState) {
    tab.selectedFile = null
    tab.bottomBar.visibility = View.GONE
    tab.fabExtract.visibility = View.GONE
    tab.btnExtract.text = getString(R.string.msg_extract_title)
    tab.btnExtract.setOnClickListener { extract(tab) }
    if (activeTab === tab) tab.btnFolderNext?.visibility = View.GONE
}

internal fun MainActivity.restoreSelectedFileUi(tab: TabState, f: File) {
    val isCompress = prefs.getInt("work_mode", 0) == 1
    if (f.isDirectory) {
        if (isCompress && tab.pickerCallback == null) {
            tab.selectedFile = f
            tab.tvSelected.text = getString(R.string.folder_selected, f.name)
            tab.bottomBar.visibility = View.VISIBLE
            tab.fabExtract.visibility = View.GONE
            tab.btnExtract.text = getString(R.string.msg_compress_title)
            tab.btnExtract.setOnClickListener { showCompressFormatPicker(this, f, prefs, tab.currentDir, tab) { navTab(tab, tab.currentDir) } }
            if (activeTab === tab) tab.btnFolderNext?.visibility = View.VISIBLE
            tab.progress.visibility = View.GONE
        } else {
            clearSelectedFileUi(tab)
        }
        return
    }
    val ext = f.name.lowercase().substringAfterLast('.')
    val volumeFmt = isVolumeFile(f)
    val isApk = ext == "apk"
    val isArchive = !isApk && (isArchiveFile(f) || volumeFmt != null || detectFormatByMagic(f) != null)
    if (isArchive && !isCompress || isApk || ext == "cso" || ext == "ciso" || (!isArchive && isCompress)) {
        select(tab, f)
    } else {
        clearSelectedFileUi(tab)
    }
}

internal fun MainActivity.extract() = extract(activeTab)

internal fun MainActivity.extract(tab: TabState) {
        val src = tab.selectedFile ?: return
        val ext = src.name.lowercase().substringAfterLast('.')
        // Accept magic-detected archives too — the manual format picker must
        // be reachable for extensionless / mislabeled files.
        if (!isArchiveFile(src) && isVolumeFile(src) == null && detectFormatByMagic(src) == null && !src.isDirectory) {
            com.usefulunpacker.UuDialogBuilder(this)
                .setTitle(getString(R.string.title_extract_failed))
                                .setMessage(getString(R.string.err_not_archive))
                .setPositiveButton(getString(R.string.action_confirm), null)
                .show().also { it.keepTabsTappable() }
            return
        }
        showFormatPicker(this, getString(R.string.title_select_format)) { format ->
            showExtractOptions(src, format)
        }
    }

internal fun MainActivity.select(f: File) = select(activeTab, f)

internal fun MainActivity.select(tab: TabState, f: File) {
        val ext = f.name.lowercase().substringAfterLast('.')
        val volumeFmt = isVolumeFile(f)

        val isApk = ext == "apk"
        // APK files are NEVER treated as archives — magic sniffing would read
        // them as ZIP (they are zip containers), which would make the app look
        // like an unpacker. APKs only ever go through the system installer.
        if (!isApk && (isArchiveFile(f) || volumeFmt != null || detectFormatByMagic(f) != null)) {
            if (prefs.getInt("work_mode", 0) == 1) {
                toast(getString(R.string.msg_compress_mode_block))
                return
            }
            tab.selectedFile = f
            val vols = when {
                volumeFmt == "rar" || ext == "rar" -> resolveRarVolumes(f)
                volumeFmt == "7z" -> resolveSevenZVolumes(f)
                volumeFmt == "zip" -> resolveZipVolumes(f)
                else -> listOf(f)
            }
            val label = if (vols.size > 1) getString(R.string.msg_multivolume, vols.size) else ""
            tab.tvSelected.text = "${f.name}  |  ${fmt(fileSize(f))}" + if (label.isNotEmpty()) "  |  $label" else ""
            tab.fabExtract.visibility = View.VISIBLE
            tab.fabExtract.setOnClickListener {
                val src = tab.selectedFile ?: return@setOnClickListener
                val fmt = volumeFmt ?: detectFormat(src) ?: detectFormatByMagic(src)
                if (fmt != null) previewArchive(src, fmt) else extract(tab)
            }
            return
        }

        // APK → show FAB; tapping it hands the file to the system installer
        // (same interaction as archives). APKs are never unpacked here.
        if (isApk) {
            tab.selectedFile = f
            tab.tvSelected.text = "${f.name}  |  ${fmt(fileSize(f))}"
            tab.fabExtract.visibility = View.VISIBLE
            tab.fabExtract.setOnClickListener {
                val src = tab.selectedFile ?: return@setOnClickListener
                installApk(src)
            }
            return
        }

        // CSO (PSP compressed ISO) → convert back to ISO.
        if (ext == "cso" || ext == "ciso") {
            tab.selectedFile = f
            tab.tvSelected.text = "${f.name}  |  ${fmt(fileSize(f))}"
            tab.fabExtract.visibility = View.VISIBLE
            tab.fabExtract.setOnClickListener {
                val src = tab.selectedFile ?: return@setOnClickListener
                convertIso(src, toCso = false)
            }
            return
        }

        // Compress mode: any non-archive single file → show compress FAB at bottom-right
        if (prefs.getInt("work_mode", 0) == 1) {
            tab.selectedFile = f
            tab.tvSelected.text = getString(R.string.file_selected, f.name, fmt(fileSize(f)))
            tab.bottomBar.visibility = View.GONE
            if (activeTab === tab) tab.btnFolderNext?.visibility = View.GONE
            tab.fabExtract.visibility = View.VISIBLE
            tab.fabExtract.setOnClickListener { showCompressFormatPicker(this, f, prefs, tab.currentDir, tab) { navTab(tab, tab.currentDir) } }
            return
        }

        // Previewable non-archive files → show preview dialog. An unknown
        // extension is sniffed first: when the head decodes as text the file is
        // previewable too (previewLocalFile falls through to the text viewer for
        // anything that is not an image/audio/video extension).
        // The sniff runs on the UI thread here (the tap is what triggers it), so
        // it is bounded to a small head sample — enough for every encoding
        // heuristic in `looksLikeText`, and a single short read on flash.
        if (ext in PREVIEW_EXTS || looksLikeTextFile(f, maxBytes = 8 * 1024)) {
            // A previously selected archive's FAB would otherwise stay visible
            // and act on the old file — reset the selection state.
            tab.selectedFile = null
            tab.fabExtract.visibility = View.GONE
            com.usefulunpacker.UuDialogBuilder(this)
                .setTitle(f.name)
                .setItems(arrayOf(getString(R.string.preview), getString(R.string.action_file_info), getString(R.string.binary_analysis_menu))) { _, w ->
                    when (w) {
                        0 -> previewLocalFile(this, f)
                        1 -> showFileInfoDialog(f)
                        2 -> showBinaryAnalysis(f)
                    }
                }.setNegativeButton(R.string.action_cancel, null).show().also { it.keepTabsTappable() }
            return
        }

        // Android 的 `MediaPlayer` **没有** WMV/ASF 解码器 —— 我们自己能转出 `.wmv`，
        // 却放不了它（`.mp4` 能预览是因为 Android 自带 H.264）。点它时给一句明确的话，
        // 别让用户以为文件坏了。凡是「能当转换源、但 Android 放不了」的视频扩展名都走这里。
        if (ext in VIDEO_SOURCE_EXTS && ext !in PREVIEW_EXTS) {
            tab.selectedFile = null
            tab.fabExtract.visibility = View.GONE
            com.usefulunpacker.UuDialogBuilder(this)
                .setTitle(f.name)
                .setMessage(getString(R.string.media_no_preview_ext, ext.uppercase()))
                .setPositiveButton(android.R.string.ok, null)
                .show().also { it.keepTabsTappable() }
            return
        }

        // Neither archive nor previewable — just show info
        tab.selectedFile = null
        tab.fabExtract.visibility = View.GONE
        showFileInfoDialog(f)
    }

internal fun MainActivity.showExtractOptions(src: File, format: String) {
        val parent = src.parentFile ?: return
        val outDir = uniqueFile(parent, src.nameWithoutExtension)

        val items = mutableListOf(getString(R.string.action_preview), getString(R.string.action_extract))
        if (format == "iso") items.add(getString(R.string.action_convert_cso))
        com.usefulunpacker.UuDialogBuilder(this)
            .setTitle(getString(R.string.title_preview_archive, src.name, format.uppercase()))
            .setItems(items.toTypedArray()) { _, w ->
                when (w) {
                    0 -> previewArchive(src, format)
                    1 -> showDirectExtractDialog(src, format, parent, outDir)
                    2 -> convertIso(src, toCso = true)
                }
            }.setNegativeButton(R.string.action_cancel, null).show().also { it.keepTabsTappable() }
    }

internal fun MainActivity.showDirectExtractDialog(src: File, format: String, parent: File, outDir: File) {
        com.usefulunpacker.UuDialogBuilder(this)
            .setTitle(getString(R.string.title_extract_to))
            .setItems(arrayOf(getString(R.string.extract_new_folder, getString(R.string.title_new_folder), outDir.name), getString(R.string.action_extract), getString(R.string.action_choose_dir))) { _, w ->
                when (w) {
                    0 -> extractAll(outDir, src, format)
                    1 -> extractAll(parent, src, format)
                    2 -> showFolderPicker(this, parent) { picked ->
                        extractAll(picked, src, format)
                    }
                }
            }.setNegativeButton(R.string.action_cancel, null)
            .show().also { it.keepTabsTappable() }
    }

/**
 * Hand the APK to the system installer. Primary path is ACTION_VIEW via a
 * content:// URI with the read grant attached to BOTH the intent and its
 * clipData (EMUI/HarmonyOS refuses installs when the grant only rides on the
 * intent). If the ROM has no working ACTION_VIEW handler for package archives,
 * fall back to streaming the bytes straight into the system PackageInstaller,
 * which works on every Android version regardless of ROM quirks.
 */
internal fun MainActivity.installApk(f: File) {
    // Honor/EMUI system installers may delete the source APK after a
    // successful install — let the user choose to keep a copy first.
    // Options live in a custom view body instead of setItems / positive+neutral
    // buttons: on some EMUI builds those get hidden and only the negative
    // (cancel) button stays visible.
    fun optionRow(text: String, color: Int, onClick: () -> Unit) = UuActionRow(this).apply {
        bind(text, onClick = onClick)
        setTextColor(color)
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(C["surface"]!!)
        addView(TextView(this@installApk).apply {
            text = getString(R.string.install_warn_delete)
            setTextColor(C["secondary"]!!)
            textSize = 13f
            setPadding(24, 16, 24, 12)
        })
        addView(optionRow(getString(R.string.install_keep_copy), C["accent"]!!) { doInstallApk(f, keepCopy = true) })
        addView(View(this@installApk).apply {
            setBackgroundColor(C["divider_subtle"]!!)
            layoutParams = LinearLayout.LayoutParams(MATCH, 1).apply { setMargins(24, 0, 24, 0) }
        })
        addView(optionRow(getString(R.string.install_now), C["primary"]!!) { doInstallApk(f, keepCopy = false) })
    }
    com.usefulunpacker.UuDialogBuilder(this)
        .setTitle(f.name)
        .setView(body)
        .setNegativeButton(R.string.action_cancel, null)
        .show().also { it.keepTabsTappable() }
}

private fun MainActivity.doInstallApk(f: File, keepCopy: Boolean) {
    var backup: File? = null
    if (keepCopy) {
        // Back up next to the original APK (not app-private cache under
        // Android/data, which the file browser can't show). uniqueFile gives
        // "app (1).apk" when the name already exists.
        val parent = f.parentFile
        if (parent != null) {
            val b = uniqueFile(parent, f.name)
            try {
                f.copyTo(b, overwrite = false)
                backup = b
            } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("FileBrowser", failureCause); backup = null }
        }
    }
    toast(getString(R.string.msg_installing))
    val launched = try {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        true
    } catch (failureCause: Exception) { com.usefulunpacker.AppDiagnostics.failure("FileBrowser", failureCause);
        false
    }
    if (backup != null) toast(getString(R.string.install_backup_done, backup.path))
    if (!launched) installViaPackageInstaller(f)
}

/** Streams the APK into the system PackageInstaller — no content:// grant, no
 *  ROM ACTION_VIEW handler needed. The byte copy runs on a worker thread so a
 *  large APK can't ANR the UI thread. */
private fun MainActivity.installViaPackageInstaller(f: File) {
    val pd = com.usefulunpacker.UuProgressDialog(this).apply {
        setTitle(getString(R.string.msg_installing))
        setProgressStyle(ProgressDialog.STYLE_SPINNER)
        setCancelable(false)
        show()
    }
    pd.keepTabsTappable()
    thread {
        try {
            val pm = packageManager
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val session = pm.packageInstaller.openSession(pm.packageInstaller.createSession(params))
            try {
                // Writing and then closing the stream signals the session that the
                // bytes are complete; commit() then shows the system install screen.
                FileInputStream(f).use { input ->
                    session.openWrite("install", 0, f.length()).use { out ->
                        input.copyTo(out, 1 shl 20)
                    }
                }
                val pending = PendingIntent.getBroadcast(this, 0,
                    Intent("com.usefulunpacker.INSTALL_RESULT"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                session.commit(pending.intentSender)
            } finally {
                session.close()
            }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
            }
        } catch (e: SecurityException) {
            // REQUEST_INSTALL_PACKAGES not granted — guide the user to settings.
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
                com.usefulunpacker.UuDialogBuilder(this)
                    .setTitle(getString(R.string.title_install_failed))
                    .setMessage(getString(R.string.msg_install_unknown))
                    .setPositiveButton(getString(R.string.action_confirm)) { _, _ ->
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:$packageName")))
                        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("FileBrowser", e); android.util.Log.e("FileBrowser", "APK backup failed", e) }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show().also { it.keepTabsTappable() }
            }
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("FileBrowser", e);
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
                com.usefulunpacker.UuDialogBuilder(this)
                    .setTitle(getString(R.string.title_install_failed))
                    .setMessage(getString(R.string.err_install_apk, e.message ?: ""))
                    .setPositiveButton(getString(R.string.action_confirm), null)
                    .show().also { it.keepTabsTappable() }
            }
        }
    }
}
