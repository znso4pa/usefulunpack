package com.usefulunpacker

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView

/** Pure predicate shared by the preview list adapter and its stats line. */
internal fun previewEntryMatches(entry: ArchiveEntry, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return true
    return entry.path.lowercase().contains(q) || entry.name.lowercase().contains(q)
}

class PreviewAdapter(
    context: Context,
    private val entries: List<ArchiveEntry>,
    private val selectedPaths: MutableSet<String>,
    private val expandedPaths: MutableSet<String>,
    private val onFileClick: (ArchiveEntry) -> Unit = {},
    private val onSelectionChanged: () -> Unit = {}
) : BaseAdapter() {
    private val inflater = LayoutInflater.from(context)
    private val density = context.resources.displayMetrics.density

    var searchQuery: String = ""
        set(value) {
            field = value; rebuildVisible(); notifyDataSetChanged()
        }

    private var visible: List<ArchiveEntry> = entries.filter { isVisible(it) }

    private fun isVisible(e: ArchiveEntry): Boolean {
        if (searchQuery.isNotBlank()) return previewEntryMatches(e, searchQuery)
        val parts = e.path.split('/')
        for (i in 1 until parts.size) {
            val dirPath = parts.take(i).joinToString("/")
            if (dirPath.isNotEmpty() && !expandedPaths.contains(dirPath)) {
                return false
            }
        }
        return true
    }

    private fun rebuildVisible() {
        visible = entries.filter { isVisible(it) }
    }

    override fun notifyDataSetChanged() {
        rebuildVisible()
        super.notifyDataSetChanged()
    }

    override fun getCount() = visible.size

    override fun getItem(pos: Int) = visible.getOrNull(pos)
    override fun getItemId(pos: Int) = pos.toLong()

    override fun getView(pos: Int, v: View?, p: ViewGroup?): View {
        val view = v ?: inflater.inflate(R.layout.item_preview, p, false)
        val entry = visible[pos]
        val checkbox = view.findViewById<CheckBox>(R.id.checkbox)
        val icon = view.findViewById<ImageView>(R.id.icon)
        val label = view.findViewById<TextView>(R.id.label)
        val size = view.findViewById<TextView>(R.id.info_size)

        val indentPx = (minOf(entry.depth, 10) * 24 * density).toInt()
        val baseStart = (4 * density).toInt()
        view.setPadding(baseStart + indentPx, 0, (8 * density).toInt(), 0)

        checkbox.setOnCheckedChangeListener(null)
        if (entry.isDirectory) {
            checkbox.isClickable = true
            checkbox.isFocusable = true
            checkbox.isChecked = selectedPaths.contains(entry.path)
            checkbox.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedPaths.add(entry.path)
                else selectedPaths.remove(entry.path)
                val prefix = "${entry.path}/"
                for (e in entries) {
                    if (e.path.startsWith(prefix)) {
                        if (checked) selectedPaths.add(e.path) else selectedPaths.remove(e.path)
                    }
                }
                onSelectionChanged(); notifyDataSetChanged()
            }
        } else {
            checkbox.isClickable = true
            checkbox.isFocusable = true
            checkbox.isChecked = selectedPaths.contains(entry.path)
            checkbox.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedPaths.add(entry.path) else selectedPaths.remove(entry.path)
                onSelectionChanged(); notifyDataSetChanged()
            }
        }

        if (entry.isDirectory) {
            icon.setImageResource(R.drawable.ic_folder)
            icon.setColorFilter(C["warning"]!!)
            // 这个图标是可点的（与名字同一动作：展开 / 折叠），必须有描述，
            // 否则 TalkBack 只会念「按钮」。
            icon.contentDescription = view.context.getString(R.string.a11y_type_folder)
            val toggle = View.OnClickListener {
                if (expandedPaths.contains(entry.path)) expandedPaths.remove(entry.path)
                else expandedPaths.add(entry.path)
                notifyDataSetChanged()
            }
            icon.setOnClickListener(toggle)
            label.setOnClickListener(toggle)
            val arrow = if (expandedPaths.contains(entry.path)) "▼ " else "▶ "
            label.text = "$arrow${entry.name}"
        } else {
            val fmt = formatOfName(entry.path)
            icon.setImageResource(if (fmt != null) R.drawable.ic_archive else R.drawable.ic_file)
            icon.setColorFilter(iconTintForName(entry.path))
            icon.contentDescription = view.context.getString(
                if (fmt != null) R.string.a11y_type_archive else R.string.a11y_type_file,
            )
            label.text = entry.name
            val click = View.OnClickListener { onFileClick(entry) }
            icon.setOnClickListener(click)
            label.setOnClickListener(click)
        }

        size.text = if (entry.isDirectory) "" else fmt(entry.size)
        if (entry.isEncrypted) {
            size.text = "🔒 ${size.text}"
        }

        return view
    }
}
