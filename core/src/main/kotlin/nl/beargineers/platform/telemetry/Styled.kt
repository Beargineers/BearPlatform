package nl.beargineers.platform.telemetry

import nl.beargineers.platform.geometry.Alliance

/**
 * A line, or part of one, with bold and colors for the Driver Station: `plain(" ▸ ") + bold("Alliance") + ": RED"`.
 * The Driver Station shows it as HTML, see `telemetry.html`; the log and the graphs page get its plain [text].
 * Text is always escaped, so a `<` in a value is never taken for HTML.
 */
class Styled private constructor(
    /** The text without bold or colors */
    val text: String,
    /** The text as the Driver Station's HTML */
    val html: String,
) {
    operator fun plus(other: Styled): Styled = Styled(text + other.text, html + other.html)

    operator fun plus(other: String): Styled = this + plain(other)

    override fun toString(): String = text

    companion object {
        /** Amber, for what needs attention */
        const val WARNING = "#FFC107"

        fun plain(text: String): Styled = Styled(text, escape(text))

        fun bold(text: String): Styled = Styled(text, "<b>${escape(text)}</b>")

        /** [text] in [color], like [WARNING] or `"#4CAF50"` */
        fun colored(text: String, color: String): Styled = Styled(text, "<font color=\"$color\">${escape(text)}</font>")

        /**
         * [value] as the Driver Station shows it, called [text]: an alliance in its color, light enough to read on the
         * Driver Station's dark background, so a wrong one stands out; anything else plain.
         */
        fun value(value: Any?, text: String = formatValue(value)): Styled = when (value) {
            Alliance.RED -> colored(text, "#FF5252")
            Alliance.BLUE -> colored(text, "#448AFF")
            else -> plain(text)
        }

        // Spaces that HTML would collapse: at the start, like a menu's indent, and all but the last of several
        private val COLLAPSING_SPACE = Regex("^ | (?= )")

        /** [text] as HTML that shows it as it is, with its spaces */
        fun escape(text: String): String =
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace(COLLAPSING_SPACE, "&nbsp;")
    }
}
