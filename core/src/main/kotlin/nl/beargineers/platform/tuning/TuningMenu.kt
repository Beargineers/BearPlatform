package nl.beargineers.platform.tuning

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import nl.beargineers.platform.input.Button
import nl.beargineers.platform.runtime.nextTick

/** The keys a [TuningMenu] reads: on an FTC gamepad, the dpad, A, B, X and Y */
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
)

/**
 * The Driver Station's menu of a [TuningSession]: the robot's tunings by part, chosen with the dpad.
 * - The list: up and down choose a tuning, A opens it.
 * - A tuning: what it needs before it runs, and its settings, chosen with up and down and changed with left and right.
 *   A runs it, Y shows its last results, B goes back to the list.
 * - While a tuning runs, started here or from the graphs page, B stops it.
 * - When one ends: what it measured and suggests. X applies the suggestions, B goes back to the tuning.
 */
class TuningMenu(private val session: TuningSession, private val keys: MenuKeys) {
    private sealed interface Screen
    private object TuningList : Screen
    private class Opened(val tuning: Tuning) : Screen
    private class Results(val tuning: Tuning) : Screen

    private var screen: Screen = TuningList
    private var listCursor = 0
    private var settingCursor = 0
    private var message: String? = null
    private var seenRuns = session.finishedRuns

    // The list's lines, by part, and which line each tuning is on
    private val listLines = mutableListOf<String>()
    private val lineOfTuning = mutableListOf<Int>()

    init {
        var owner: Any? = null
        for (tuning in session.tunings) {
            if (tuning.owner !== owner) {
                owner = tuning.owner
                listLines += tuning.owner.path.ifEmpty { "robot" }
            }
            lineOfTuning += listLines.size
            listLines += tuning.name
        }
    }

    /** Shows the menu and reacts to the keys, every loop, until cancelled */
    suspend fun run(): Nothing {
        coroutineScope {
            while (true) {
                step(this)
                nextTick()
            }
        }
    }

    private fun step(scope: CoroutineScope) {
        if (keys.anyPressed()) message = null
        val running = session.running
        if (running != null) {
            if (keys.back.wasPressed) session.stop()
            show("Running ${running.title}")
            show("B: stop")
            return
        }
        if (session.finishedRuns != seenRuns) {
            seenRuns = session.finishedRuns
            session.results.firstOrNull()?.let { screen = Results(it.tuning) }
        } else {
            // A press acts on the screen it was made on; the next screen shows without reacting to it
            screen = when (val current = screen) {
                TuningList -> listKeys()
                is Opened -> openedKeys(current.tuning, scope)
                is Results -> resultKeys(current.tuning)
            }
        }
        when (val current = screen) {
            TuningList -> showList()
            is Opened -> showOpened(current.tuning)
            is Results -> showResults(current.tuning)
        }
        message?.let { show(it) }
    }

    private fun listKeys(): Screen {
        val tunings = session.tunings
        if (tunings.isEmpty()) return TuningList
        when {
            keys.up.wasPressed -> listCursor = (listCursor - 1 + tunings.size) % tunings.size
            keys.down.wasPressed -> listCursor = (listCursor + 1) % tunings.size
            keys.select.wasPressed -> {
                settingCursor = 0
                return Opened(tunings[listCursor])
            }
        }
        return TuningList
    }

    private fun showList() {
        if (session.tunings.isEmpty()) {
            show("No tunings: none of the robot's parts offers one")
            return
        }
        show("Tune: ▲▼ choose, A open")
        val cursorLine = lineOfTuning[listCursor]
        val first = (cursorLine - LIST_LINES / 2).coerceIn(0, maxOf(0, listLines.size - LIST_LINES))
        val last = minOf(listLines.size, first + LIST_LINES)
        if (first > 0) show("  …")
        for (line in first until last) {
            show(
                when {
                    line == cursorLine -> " ▸ ${listLines[line]}"
                    line in lineOfTuning -> "    ${listLines[line]}"
                    else -> listLines[line]
                }
            )
        }
        if (last < listLines.size) show("  …")
    }

    private fun openedKeys(tuning: Tuning, scope: CoroutineScope): Screen {
        val settings = tuning.settings
        when {
            keys.back.wasPressed -> return TuningList
            // It starts in the next loop, and the menu shows it running then
            keys.select.wasPressed -> scope.launch { session.run(tuning) }
            keys.results.wasPressed && session.resultOf(tuning) != null -> return Results(tuning)
            settings.isEmpty() -> {}
            keys.up.wasPressed -> settingCursor = (settingCursor - 1 + settings.size) % settings.size
            keys.down.wasPressed -> settingCursor = (settingCursor + 1) % settings.size
            keys.left.wasPressed -> change(settings[settingCursor], -1)
            keys.right.wasPressed -> change(settings[settingCursor], 1)
        }
        return Opened(tuning)
    }

    private fun showOpened(tuning: Tuning) {
        show(tuning.title)
        tuning.needs?.let { show("Needs: $it") }
        tuning.settings.forEachIndexed { i, setting ->
            val label = setting.key.removePrefix(tuning.owner.configScope + ".")
            val value = session.valueOf(setting)
            show(if (i == settingCursor) " ▸ $label: ◂ $value ▸" else "    $label: $value")
        }
        show(
            buildString {
                append("A: run, B: back")
                if (session.resultOf(tuning) != null) append(", Y: last results")
                if (tuning.settings.isNotEmpty()) append(", ◂▸ change")
            }
        )
    }

    /** Changes [setting] to the choice [by] steps from the value it has */
    private fun change(setting: TuningSetting, by: Int) {
        val choices = session.choicesOf(setting)
        val index = session.indexOfCurrent(setting, choices).coerceAtLeast(0)
        val next = (index + by).coerceIn(0, choices.lastIndex)
        if (next == index) return
        try {
            session.change(setting, choices[next])
        } catch (e: Exception) {
            message = "Couldn't change ${setting.key}: ${e.message}"
        }
    }

    private fun resultKeys(tuning: Tuning): Screen {
        val result = session.resultOf(tuning) ?: return Opened(tuning)
        when {
            keys.back.wasPressed || keys.select.wasPressed -> return Opened(tuning)
            keys.apply.wasPressed && result.suggestions.isNotEmpty() && !result.applied -> try {
                session.apply(tuning)
            } catch (e: Exception) {
                message = "Couldn't apply: ${e.message}"
            }
        }
        return Results(tuning)
    }

    private fun showResults(tuning: Tuning) {
        val result = session.resultOf(tuning) ?: return showOpened(tuning)
        show("${tuning.title}: ${result.summary}")
        result.measurements.forEach { show(it.toString()) }
        if (result.suggestions.isNotEmpty()) {
            show(if (result.applied) "Applied:" else "Suggests:")
            result.suggestions.forEach { show("  $it") }
        }
        show(if (result.suggestions.isNotEmpty() && !result.applied) "X: apply, B: back" else "B: back")
    }

    private fun show(line: String) = session.telemetry.show(line)

    private fun MenuKeys.anyPressed() = listOf(up, down, left, right, select, back, apply, results).any { it.wasPressed }

    private companion object {
        /** Lines of the list shown at once, around the chosen tuning */
        const val LIST_LINES = 12
    }
}
