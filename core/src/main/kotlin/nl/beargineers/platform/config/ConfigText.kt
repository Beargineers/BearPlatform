package nl.beargineers.platform.config

/**
 * Changes values in config text, keeping everything else as written: comments, order, blank lines and the other
 * values. Applying what a tuning measured goes through it, and so do settings changed on the Driver Station.
 */
object ConfigText {
    /**
     * [text] with [values] set, by key, for the robot configuration [robotConfiguration] (see [Config] for sections).
     *
     * A value is changed where it comes from now, so the change takes effect. When it comes from the settings every
     * robot shares and the text has a section for this robot, it goes into that section instead, so the other robots
     * keep theirs. A key the text doesn't set goes at the end of this robot's last section, or else of the settings
     * every robot shares, at the top.
     */
    fun withValues(text: String, values: Map<String, String>, robotConfiguration: String? = null): String {
        var result = text
        for ((key, value) in values) result = withValue(result, key, value, robotConfiguration)
        return result
    }

    private fun withValue(text: String, key: String, value: String, robotConfiguration: String?): String {
        if (text.isBlank()) return escapeKey(key) + " = " + escapeValue(value) + "\n"
        val lines = text.split('\n').toMutableList()
        val ending = if (text.contains("\r\n")) "\r" else ""
        val newLine = escapeKey(key) + " = " + escapeValue(value) + ending
        val parts = partsOf(lines)
        val applying = parts.filter { it.names == null || (robotConfiguration != null && robotConfiguration in it.names) }
        val robotSections = applying.filter { it.names != null }
        // Later parts override earlier ones, as when loading
        val current = applying.flatMap { part -> part.entries.filter { it.key == key } }.maxByOrNull { it.first }

        val lastRobotSection = robotSections.lastOrNull()
        when {
            current != null && (lastRobotSection == null || current.part.names != null || current.first > lastRobotSection.last) -> {
                // Where the value comes from now: a robot section, the shared settings when there is no robot
                // section, or shared settings after this robot's sections (`[*]`), which would override it there
                val indent = lines[current.first].takeWhile { it == ' ' || it == '\t' }
                for (i in current.last downTo current.first + 1) lines.removeAt(i)
                lines[current.first] = indent + newLine
            }
            lastRobotSection != null -> lines.add(insertionPoint(lines, lastRobotSection), newLine)
            else -> {
                val top = parts.firstOrNull()?.takeIf { it.names == null }
                if (top != null) {
                    lines.add(insertionPoint(lines, top), newLine)
                } else {
                    // The text starts with a section: a shared setting goes first
                    lines.add(0, newLine)
                    lines.add(1, ending)
                }
            }
        }
        return lines.joinToString("\n")
    }

    /** After the part's last line that isn't blank, or after its header */
    private fun insertionPoint(lines: List<String>, part: Part): Int {
        var last = part.last
        while (last > part.first && lines[last].isBlank()) last--
        return last + 1
    }

    /** Lines [first] to [last] of the text, with a section's names, or null for the settings every robot shares */
    private class Part(val names: Set<String>?, val first: Int, var last: Int) {
        val entries = mutableListOf<Entry>()
    }

    /** A key's lines, [first] to [last] when the value continues on the next lines */
    private class Entry(val key: String, val first: Int, val last: Int, val part: Part)

    private val sectionHeader = Regex("""^\s*\[(.*)]\s*$""")

    private fun partsOf(lines: List<String>): List<Part> {
        val parts = mutableListOf<Part>()
        var part = Part(null, 0, -1)
        var i = 0
        while (i < lines.size) {
            val line = lines[i].removeSuffix("\r")
            val header = sectionHeader.matchEntire(line)
            if (header != null) {
                if (part.last >= part.first) parts += part
                val listed = header.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
                part = Part(if (listed == listOf("*")) null else listed.toSet(), i, i)
                i++
                continue
            }
            var end = i
            while (end < lines.size - 1 && continues(lines[end].removeSuffix("\r"))) end++
            val trimmed = line.trimStart()
            if (trimmed.isNotEmpty() && trimmed[0] != '#' && trimmed[0] != '!') {
                part.entries += Entry(keyOf(trimmed), i, end, part)
            }
            part.last = end
            i = end + 1
        }
        if (part.last >= part.first) parts += part
        return parts
    }

    /** Whether a line goes on in the next one: it ends with an odd number of backslashes */
    private fun continues(line: String): Boolean = line.takeLastWhile { it == '\\' }.length % 2 == 1

    /** The key of a property line, as the properties format reads it: up to an unescaped `=`, `:` or space */
    private fun keyOf(line: String): String {
        val key = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length) {
                key.append(line[i + 1])
                i += 2
                continue
            }
            if (c == '=' || c == ':' || c == ' ' || c == '\t' || c == '\u000c') break
            key.append(c)
            i++
        }
        return key.toString()
    }

    private fun escapeKey(key: String): String = buildString {
        for (c in key) {
            if (c == '\\' || c == '=' || c == ':' || c == ' ' || c == '#' || c == '!') append('\\')
            append(c)
        }
    }

    private fun escapeValue(value: String): String = buildString {
        value.forEachIndexed { i, c ->
            when {
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                i == 0 && (c == ' ' || c == '\t') -> append('\\').append(c)
                else -> append(c)
            }
        }
    }
}
