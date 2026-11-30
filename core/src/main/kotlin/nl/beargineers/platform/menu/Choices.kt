package nl.beargineers.platform.menu

import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.telemetry.RobotTelemetry
import nl.beargineers.platform.telemetry.Styled
import nl.beargineers.platform.telemetry.formatValue
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty

/**
 * One of a few named values, picked on the Driver Station before START, like the alliance or the autonomous routine.
 * Opmodes declare choices as properties: see [Choices].
 */
class Choice<T> internal constructor(
    /** The name of its property, which it is remembered by */
    val name: String,
    /** The options, each a name and its value */
    val options: List<Pair<String, T>>,
    /** Whether the pick is remembered for the next run */
    val remember: Boolean,
) {
    init {
        require(options.isNotEmpty()) { "The choice $name needs options to pick from" }
        val repeated = options.groupBy { it.first }.filterValues { it.size > 1 }.keys
        require(repeated.isEmpty()) { "The choice $name has more than one option called ${repeated.joinToString()}" }
    }

    /** What the menu calls it: its name in words, like "Alliance" for `alliance` and "Start pose" for `startPose` */
    val label: String = name.split(WORD_START).mapIndexed { i, word ->
        when {
            i == 0 -> word.replaceFirstChar { it.uppercaseChar() }
            // An abbreviation, like PPG, stays as it is
            word.drop(1).any { it.isUpperCase() } -> word
            else -> word.lowercase()
        }
    }.joinToString(" ")

    /** Which option is picked: the first, until the menu or a remembered pick changes it */
    var index = 0
        internal set

    /** The picked option's value */
    val value: T get() = options[index].second

    /** The picked option's name */
    val picked: String get() = options[index].first

    override fun toString(): String = "$name: $picked"

    private companion object {
        val WORD_START = Regex("(?<=[a-z0-9])(?=[A-Z])")
    }
}

/**
 * An opmode's choices, picked on the Driver Station during INIT and remembered for the next run. Each is a property
 * whose value is the picked option's:
 * ```
 * val alliance by choices.choice(Alliance.RED, Alliance.BLUE)
 * val start by choices.choice("near goal" to NEAR_GOAL, "far" to FAR)
 * ```
 * Opmodes declare them with `CoroutineOpMode.choice`, which shows them in INIT with a [ChoiceMenu].
 *
 * Picks are remembered by the choice's name, so opmodes with a choice of the same name share it: TeleOp's `alliance`
 * starts as autonomous picked it. A remembered pick that is no option of the choice is left out, and the choice starts
 * at its first option.
 */
class Choices {
    private val declared = mutableListOf<Choice<*>>()

    /** The choices, in the order they were declared */
    val all: List<Choice<*>> get() = declared

    /**
     * A choice of named options: `choice("near goal" to NEAR_GOAL, "far" to FAR)`. The first is picked until the
     * drivers or a remembered pick change it. With [remember] off, it starts at the first every run, like TeleOp's
     * starting pose, which should be "where autonomous ended" unless the drivers say otherwise.
     */
    fun <T> choice(vararg options: Pair<String, T>, remember: Boolean = true): PropertyDelegateProvider<Any?, ReadOnlyProperty<Any?, T>> =
        declare(options.toList(), remember)

    /** A choice of values named the way the Driver Station shows them: `choice(Alliance.RED, Alliance.BLUE)` */
    fun <T> choice(vararg options: T, remember: Boolean = true): PropertyDelegateProvider<Any?, ReadOnlyProperty<Any?, T>> =
        declare(options.map { formatValue(it) to it }, remember)

    private fun <T> declare(options: List<Pair<String, T>>, remember: Boolean) =
        PropertyDelegateProvider<Any?, ReadOnlyProperty<Any?, T>> { _, property ->
            val choice = Choice(property.name, options, remember)
            check(declared.none { it.name == choice.name }) { "There is a choice called ${choice.name} already" }
            declared += choice
            ReadOnlyProperty { _, _ -> choice.value }
        }

    /** Picks what [remembered] says, by choice name, for the choices that are remembered */
    fun recall(remembered: Map<String, String>) {
        for (choice in declared) {
            if (!choice.remember) continue
            val pick = remembered[choice.name] ?: continue
            val index = choice.options.indexOfFirst { it.first == pick }
            if (index >= 0) choice.index = index
        }
    }

    /** What to remember: the picked option's name of each remembered choice, by the choice's name */
    fun toRemember(): Map<String, String> = declared.filter { it.remember }.associate { it.name to it.picked }

    /** The picks, like "alliance RED, start near goal", for the log */
    override fun toString(): String = declared.joinToString { "${it.name} ${it.picked}" }
}

/**
 * The Driver Station's menu of an opmode's [Choices] during INIT: a line for each, above all other lines, so it stays in
 * its place. The dpad's up and down choose a line, marked ▸, and left and right change it, as the ◂ ▸ around its option
 * show. It reads only the dpad, so the opmode's own INIT buttons can be A, B, X and Y. Changes go to [changed], to be
 * remembered.
 *
 * Nothing needs confirming: START takes what is picked, and a choice nobody touched has its first or remembered option.
 */
class ChoiceMenu(
    private val choices: Choices,
    private val keys: MenuKeys,
    private val telemetry: RobotTelemetry,
    private val changed: (Choice<*>) -> Unit = {},
) {
    private val lines = ValueLines()

    /** Shows the choices and reacts to the dpad, every loop, until cancelled */
    suspend fun run(): Nothing {
        while (true) {
            step()
            nextTick()
        }
    }

    private fun step() {
        val all = choices.all
        if (all.isEmpty()) return
        lines.react(keys, all.size) { line, by -> change(all[line], by) }
        all.forEachIndexed { i, choice ->
            // The picked option's name, in its value's color if it has one, like an alliance's
            telemetry.showAtTop(lines.line(i, choice.label, Styled.value(choice.value, choice.picked)))
        }
    }

    /** Picks the option [by] steps from the picked one; the first and the last stay as they are */
    private fun change(choice: Choice<*>, by: Int) {
        val next = (choice.index + by).coerceIn(0, choice.options.lastIndex)
        if (next == choice.index) return
        choice.index = next
        changed(choice)
    }
}
