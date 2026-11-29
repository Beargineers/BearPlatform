package nl.beargineers.platform.tuning

import kotlinx.coroutines.CancellationException
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.config.ConfigText
import nl.beargineers.platform.runtime.ExclusiveResource
import nl.beargineers.platform.runtime.Preempted
import nl.beargineers.platform.telemetry.RobotTelemetry

/**
 * The tunings of a robot's parts, run one at a time, with the latest results of each: what the `Tune` opmode's menu,
 * its commands and the graphs page share.
 *
 * [writeSettings] changes settings when a tuning's suggestions are applied, or a setting is picked on the Driver
 * Station. On the robot, the opmode keeps them like the settings page does, until the next install; by default they
 * only change in memory.
 */
class TuningSession(
    robot: Robot,
    private val writeSettings: (Map<String, String>) -> Unit = ::changeInMemory,
) {
    /** Every tuning the robot's parts offer, in the order the parts update */
    val tunings: List<Tuning> = robot.components().flatMap { it.tunings }

    internal val telemetry: RobotTelemetry = robot.host.runner.telemetry

    private val resource = ExclusiveResource("tuning")
    private val lock = Any()

    /** The tuning running now, if any. Any thread. */
    @Volatile
    var running: Tuning? = null
        private set

    /** The latest result of each tuning that ran, the newest first. Any thread. */
    @Volatile
    var results: List<TuningResult> = emptyList()
        private set

    /** How many runs have ended, so a menu can tell a new result */
    @Volatile
    var finishedRuns = 0
        private set

    /** The latest result of [tuning], if it ran */
    fun resultOf(tuning: Tuning): TuningResult? = results.firstOrNull { it.tuning === tuning }

    /** The tuning called [title], like `follower: characterize forward` */
    fun find(title: String): Tuning? = tunings.firstOrNull { it.title == title }

    /**
     * Runs [tuning], stopping the one running before, and returns its result. Stopping it, or another action taking
     * over what it drives, ends it with a cancellation, after keeping what it reported so far. A tuning that fails
     * doesn't fail the opmode: its result says what went wrong.
     */
    suspend fun run(tuning: Tuning): TuningResult = resource.takeOver(tuning.title) {
        val run = TuningRun(tuning)
        running = tuning
        log("${tuning.title}: started")
        try {
            tuning.action(run)
            record(run, TuningOutcome.FINISHED, null)
        } catch (e: CancellationException) {
            record(run, TuningOutcome.STOPPED, (e as? Preempted)?.by?.let { "taken over by $it" })
            throw e
        } catch (e: Exception) {
            record(run, TuningOutcome.FAILED, e.message ?: e.toString())
        } finally {
            if (running === tuning) running = null
        }
    }

    /** Stops the running tuning, if any */
    fun stop() = resource.cancel()

    /**
     * Sets the settings [tuning]'s latest run suggests. Any thread. Throws [IllegalStateException] when there are none,
     * and whatever writing the settings throws, like a [ConfigException][nl.beargineers.platform.config.ConfigException]
     * for a value the config can't read.
     */
    fun apply(tuning: Tuning): TuningResult = synchronized(lock) {
        val result = resultOf(tuning) ?: throw IllegalStateException("${tuning.title} hasn't run yet")
        check(result.suggestions.isNotEmpty()) { "${tuning.title} suggests no settings" }
        writeSettings(result.suggestions.associate { it.key to it.value })
        log("${tuning.title}: applied " + result.suggestions.joinToString("; ") { "${it.key} = ${it.value}" })
        result.asApplied().also { applied -> results = results.map { if (it === result) applied else it } }
    }

    /** Sets [setting] to [value], one of its choices. Throws what writing the settings throws. */
    fun change(setting: TuningSetting, value: String) {
        writeSettings(mapOf(setting.key to value))
        log("${setting.key} = $value")
    }

    /** The value [setting] has now, as the config writes it */
    fun valueOf(setting: TuningSetting): String = currentText(setting.key) ?: "not set"

    /**
     * The values to pick [setting] from: its choices, with the value it has now first when it isn't one of them.
     * Values compare as the setting's type reads them, so `3000rpm` is the same as `18000deg/s`.
     */
    fun choicesOf(setting: TuningSetting): List<String> {
        val current = valueOf(setting)
        return if (indexOfCurrent(setting, setting.choices) >= 0) setting.choices else listOf(current) + setting.choices
    }

    /** Where the value [setting] has now is among [choices], or -1 */
    fun indexOfCurrent(setting: TuningSetting, choices: List<String>): Int {
        val current = valueOf(setting)
        val type = declarationOf(setting.key)?.type
        val parsed = type?.let { runCatching { it.parse(current) }.getOrNull() }
        return choices.indexOfFirst { choice ->
            choice == current || (parsed != null && runCatching { type.parse(choice) }.getOrNull() == parsed)
        }
    }

    private fun record(run: TuningRun, outcome: TuningOutcome, problem: String?): TuningResult = synchronized(lock) {
        val result = TuningResult(run.tuning, outcome, problem, run.measurements, run.suggestions, applied = false)
        results = listOf(result) + results.filter { it.tuning !== run.tuning }
        finishedRuns++
        val reported = result.measurements.joinToString("; ")
        val suggested = result.suggestions.joinToString("; ")
        log(
            "${run.tuning.title}: ${result.summary}" +
                (if (reported.isNotEmpty()) ". $reported" else "") +
                (if (suggested.isNotEmpty()) ". Suggests $suggested" else "")
        )
        result
    }

    private fun log(message: String) = telemetry.log("Tuning $message")
}

/** Changes settings in memory only, as tests and robots without stored config do */
private fun changeInMemory(values: Map<String, String>) {
    val robot = Config.robotConfiguration
    Config.load(ConfigText.withValues(Config.text, values, robot), robot)
}
