package com.usefulunpacker

/** Small CSV/TSV codec shared by translation exchange UI (quoted fields, CRLF/LF). */
internal object CsvTable {
    fun encode(rows: List<List<String>>, delimiter: Char = ','): String {
        val out = StringBuilder()
        for (row in rows) {
            if (out.isNotEmpty()) out.append('\n')
            row.forEachIndexed { index, value ->
                if (index > 0) out.append(delimiter)
                out.append(quote(value, delimiter))
            }
        }
        return out.toString()
    }

    fun quote(value: String, delimiter: Char = ','): String {
        if (value.none { it == delimiter || it == '"' || it == '\r' || it == '\n' }) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun parse(text: String, delimiter: Char = ','): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    }
                    inQuotes = false
                    i++
                    continue
                }
                field.append(c)
                i++
                continue
            }
            when (c) {
                '"' -> {
                    if (field.isEmpty()) inQuotes = true else field.append(c)
                    i++
                }
                delimiter -> {
                    row.add(field.toString())
                    field.setLength(0)
                    i++
                }
                '\r' -> {
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(field.toString())
                    field.setLength(0)
                    rows.add(row)
                    row = ArrayList()
                    i++
                }
                '\n' -> {
                    row.add(field.toString())
                    field.setLength(0)
                    rows.add(row)
                    row = ArrayList()
                    i++
                }
                else -> {
                    field.append(c)
                    i++
                }
            }
        }
        if (inQuotes) throw IllegalArgumentException("Unclosed quote")
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            rows.add(row)
        }
        return rows
    }

    fun detectDelimiter(text: String): Char {
        val first = text.removePrefix("\uFEFF").lineSequence().firstOrNull { it.isNotBlank() } ?: return ','
        return if (first.contains('\t')) '\t' else ','
    }
}
