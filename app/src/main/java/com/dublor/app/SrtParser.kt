package com.dublor.app

data class SrtEntry(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SrtParser {
    private val timeRegex = Regex(
        """(\d{1,2}:\d{2}:\d{2}[,\.]\d{3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}[,\.]\d{3})"""
    )
    private val htmlTagRegex = Regex("""<[^>]+>""")

    private fun timeToMs(timeStr: String): Long {
        val clean = timeStr.trim().replace('.', ',')
        val parts = clean.split(":")
        val h = parts[0].toLong()
        val m = parts[1].toLong()
        val sMs = parts[2].split(",")
        val s = sMs[0].toLong()
        val ms = sMs[1].toLong()
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }

    fun parse(rawContent: String): List<SrtEntry> {
        val content = rawContent
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()

        if (content.isEmpty()) return emptyList()

        val blocks = content.split(Regex("""\n\s*\n"""))
        val entries = mutableListOf<SrtEntry>()

        for (block in blocks) {
            val lines = block.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size < 2) continue

            var timeIdx = -1
            var match: MatchResult? = null
            for (i in lines.indices) {
                val m = timeRegex.find(lines[i])
                if (m != null) {
                    timeIdx = i
                    match = m
                    break
                }
            }

            if (timeIdx == -1 || match == null || timeIdx + 1 >= lines.size) continue

            val startMs = timeToMs(match.groupValues[1])
            val endMs = timeToMs(match.groupValues[2])
            val text = lines.subList(timeIdx + 1, lines.size)
                .joinToString(" ")
                .replace(htmlTagRegex, "")
                .trim()

            if (text.isNotEmpty()) {
                entries.add(SrtEntry(entries.size + 1, startMs, endMs, text))
            }
        }

        return entries.sortedBy { it.startMs }
    }
}
