package nl.beargineers.platform.drive

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.geometry.RobotOffset
import nl.beargineers.platform.localization.Localizer
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.tuning.TuningRun
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.degrees
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.time.DurationUnit

/**
 * Drives the follower through moves its gains have to handle, each there and back: forward, sideways, a quarter turn
 * and a diagonal, [distance] long. Reports how long each took, how far it overshot, and how close it ended, for tuning
 * the gains by hand while watching the graphs. A move that stalls stops them all: the robot likely ran into something,
 * and stays where it is.
 */
internal class TestMoves(
    private val follower: PathFollower,
    private val localizer: Localizer,
    private val distance: Distance,
) {
    suspend fun run(report: TuningRun) {
        val start = localizer.pose
        val d = distance
        val length = "${d.inCm.roundToInt()} cm"
        val moves = listOf(
            "forward $length" to start + RobotOffset(forward = d),
            "right $length" to start + RobotOffset(right = d),
            "quarter turn" to start.turnBy(90.degrees),
            "diagonal" to start + RobotOffset(forward = d, right = d),
        )
        for ((name, target) in moves) {
            move(report, name, name, target)
            move(report, "  back", "back from $name", start)
        }
    }

    /** Drives to [target] and reports how it went, as [label]; fails when it stalled */
    private suspend fun move(report: TuningRun, label: String, name: String, target: Pose) {
        val (text, arrived) = drive(name, target)
        report.measured(label, text)
        check(arrived) {
            "Stopped: the robot stalled on the way ${name.removePrefix("back ")}, " +
                "${fmt(localizer.pose.distanceTo(target).inCm)} cm short: did it hit something?"
        }
    }

    /** Drives to [target]; says how it went, and whether it got there */
    private suspend fun drive(name: String, target: Pose): Pair<String, Boolean> = coroutineScope {
        val from = localizer.pose
        val begin = follower.runtime.elapsed
        val path = target.point - from.point
        val length = path.length.inCm
        val turn = (target.heading - from.heading).inDegrees
        var furthest = 0.0
        var turnedFurthest = 0.0
        val watch = launch {
            while (true) {
                val now = localizer.pose
                if (length > 0.5) {
                    val moved = now.point - from.point
                    furthest = max(furthest, (moved.x.inCm * path.x.inCm + moved.y.inCm * path.y.inCm) / length)
                }
                if (abs(turn) > 0.5) turnedFurthest = max(turnedFurthest, (now.heading - from.heading).inDegrees * sign(turn))
                follower.show("Test move") { name }
                nextTick()
            }
        }
        val arrived = follower.driveTo(target)
        watch.cancel()
        val seconds = (follower.runtime.elapsed - begin).toDouble(DurationUnit.SECONDS)
        val end = localizer.pose
        val off = "${fmt(end.distanceTo(target).inCm)} cm and ${fmt(abs((end.heading - target.heading).inDegrees))}° off"
        // What the move is about: a turn, or getting somewhere
        val overshoot = when {
            abs(turn) >= 10 -> "overshot ${fmt(max(0.0, turnedFurthest - abs(turn)))}°"
            else -> "overshot ${fmt(max(0.0, furthest - length))} cm"
        }
        val text = if (arrived) {
            String.format(Locale.US, "%.2f s, %s, %s", seconds, overshoot, off)
        } else {
            String.format(Locale.US, "stalled after %.2f s, %s", seconds, off)
        }
        text to arrived
    }

    private fun fmt(value: Double) = String.format(Locale.US, "%.1f", value)
}
