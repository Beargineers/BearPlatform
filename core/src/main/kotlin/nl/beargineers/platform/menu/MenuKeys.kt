package nl.beargineers.platform.menu

import nl.beargineers.platform.input.Button
import nl.beargineers.platform.telemetry.Styled
import nl.beargineers.platform.telemetry.Styled.Companion.bold
import nl.beargineers.platform.telemetry.Styled.Companion.plain

/**
 * The keys the Driver Station's menus read: on an FTC gamepad, the dpad, A, B, X and Y. The INIT menu of choices
 * ([ChoiceMenu]) reads only the dpad; the tuning menu all of them.
 */
class MenuKeys(
    val up: Button,
    val down: Button,
    val left: Button,
    val right: Button,
    /** Opens a tuning, and runs it: A */
    val select: Button,
    /** Goes back, and stops a running tuning: B */
    val back: Button,
    /** Sets what a tuning suggests: X */
    val apply: Button,
    /** Shows a tuning's last results: Y */
    val results: Button,
) {
    internal fun anyPressed() = listOf(up, down, left, right, select, back, apply, results).any { it.wasPressed }
}

/**
 * Lines of named values on the Driver Station, one of them chosen: ▲▼ chooses a line, ◂▸ changes its value. How
 * menus show a tuning's settings and an opmode's choices.
 */
internal class ValueLines {
    /** The chosen line */
    var cursor = 0
        private set

    /**
     * Moves the cursor over [count] lines with up and down, wrapping around, and calls [change] with the chosen line and
     * -1 or +1 for left and right
     */
    fun react(keys: MenuKeys, count: Int, change: (line: Int, by: Int) -> Unit) {
        if (count == 0) return
        cursor = cursor.coerceIn(0, count - 1)
        when {
            keys.up.wasPressed -> cursor = (cursor - 1 + count) % count
            keys.down.wasPressed -> cursor = (cursor + 1) % count
            keys.left.wasPressed -> change(cursor, -1)
            keys.right.wasPressed -> change(cursor, 1)
        }
    }

    /** Chooses the first line again */
    fun reset() {
        cursor = 0
    }

    /** The line "label: value", marked on the chosen line, whose label is bold: ` ▸ label: ◂ value ▸` */
    fun line(index: Int, label: String, value: String): Styled = line(index, label, plain(value))

    /** The line "label: value", with the value's own colors, like an alliance's */
    fun line(index: Int, label: String, value: Styled): Styled =
        if (index == cursor) plain(" ▸ ") + bold(label) + ": ◂ " + value + " ▸" else plain("    $label: ") + value
}
