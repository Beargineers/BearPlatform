package nl.beargineers.platform.tuning

import nl.beargineers.platform.component.Component
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.config.ConfigType
import nl.beargineers.platform.config.Declaration
import nl.beargineers.platform.telemetry.formatValue

/**
 * A procedure a component offers for measuring itself on the real robot and suggesting settings, like driving a few
 * meters to see how fast the robot goes. A component offers one with [tuning][Component.tuning]; the `Tune` opmode
 * lists every tuning of the robot's parts on the Driver Station, and offers them on the graphs page and to scripts.
 */
class Tuning internal constructor(
    /** The component that offers it */
    val owner: Component,
    /** What it does, like `characterize forward` */
    val name: String,
    private val needsText: () -> String?,
    /** Settings it uses, which the Driver Station offers to change before it runs */
    val settings: List<TuningSetting>,
    internal val action: suspend TuningRun.() -> Unit,
) {
    /** Its owner's path and its name, like `follower: characterize forward`: what the menu and the commands call it */
    val title: String = "${owner.path.ifEmpty { "robot" }}: $name"

    /** What it needs before it starts, like room to drive; shown before it runs */
    val needs: String? get() = needsText()

    override fun toString(): String = title
}

/**
 * A config setting a tuning uses, by its [key], with values the Driver Station offers to pick from: `◂ 200cm ▸`. The
 * value it has is offered too, when it isn't one of them.
 */
class TuningSetting(val key: String, val choices: List<String>)

/**
 * What a running tuning reports: what it measured, and settings it suggests. The Driver Station and the graphs page show
 * them when it ends, the log keeps them, and applying the tuning sets the suggested settings.
 */
class TuningRun internal constructor(val tuning: Tuning) {
    private val reported = mutableListOf<Measurement>()
    private val suggested = LinkedHashMap<String, Suggestion>()

    internal val measurements: List<Measurement> get() = reported.toList()
    internal val suggestions: List<Suggestion> get() = suggested.values.toList()

    /** Reports a measurement, like `measured("top speed", "165 cm/s forward")` */
    fun measured(label: String, value: Any?) {
        reported += Measurement(label, formatValue(value))
    }

    /** Reports a remark that isn't a measurement, like why something couldn't be measured */
    fun note(text: String) {
        reported += Measurement(text, null)
    }

    /**
     * Suggests [value] for the setting [key], like `suggest("follower.frictionPower", 0.11)`, written the way the
     * setting's config type writes it. Suggesting a key again replaces the earlier suggestion.
     */
    fun <T : Any> suggest(key: String, value: T) {
        val declaration = declarationOf(key)
            ?: throw IllegalArgumentException("$key is no setting the robot's code declares, so it can't be suggested")
        @Suppress("UNCHECKED_CAST")
        val text = try {
            (declaration.type as ConfigType<T>).format(value)
        } catch (e: ClassCastException) {
            throw IllegalArgumentException("$key is a ${declaration.type.name}, not $value", e)
        }
        suggested[key] = Suggestion(key, text, currentText(key))
    }
}

/** Something a tuning measured: "label: value", or a remark of its own when [value] is null */
class Measurement(val label: String, val value: String?) {
    override fun toString(): String = if (value == null) label else "$label: $value"
}

/** A setting a tuning suggests: [key] = [value], where the config has [current] */
class Suggestion(val key: String, val value: String, val current: String?) {
    override fun toString(): String = "$key = $value" + (current?.let { " (now $it)" } ?: "")
}

/** How a tuning's run ended */
enum class TuningOutcome(val text: String) {
    FINISHED("finished"),

    /** Stopped before it finished, from the Driver Station or by another action taking over */
    STOPPED("stopped"),

    /** It threw an exception: [TuningResult.problem] says what went wrong */
    FAILED("failed"),
}

/** What a tuning's latest run reported. [applied] once its suggestions were set. */
class TuningResult internal constructor(
    val tuning: Tuning,
    val outcome: TuningOutcome,
    /** Why it stopped or failed, when known */
    val problem: String?,
    val measurements: List<Measurement>,
    val suggestions: List<Suggestion>,
    val applied: Boolean,
) {
    internal fun asApplied() = TuningResult(tuning, outcome, problem, measurements, suggestions, applied = true)

    /** "finished", or "failed: <why>" */
    val summary: String get() = outcome.text + (problem?.let { ": $it" } ?: "")
}

internal fun declarationOf(key: String): Declaration<*>? = Config.declarations().firstOrNull { it.key == key }

/** The value [key] has: as the config text writes it, or its default */
internal fun currentText(key: String): String? = Config.valueText(key) ?: declarationOf(key)?.defaultText
