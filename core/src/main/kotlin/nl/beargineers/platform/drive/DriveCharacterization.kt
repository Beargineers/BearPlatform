package nl.beargineers.platform.drive

import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.geometry.RobotOffset
import nl.beargineers.platform.localization.Localizer
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.tuning.TuningRun
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.Heading
import nl.beargineers.platform.units.cos
import nl.beargineers.platform.units.sin
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/** A way a drive moves, measured on its own */
internal enum class DriveAxis(val label: String, val positive: String, val negative: String, val frictionSetting: String) {
    FORWARD("forward", "forward", "back", "frictionPower"),
    STRAFE("strafe", "right", "left", "frictionStrafePower"),
    TURN("turn", "counterclockwise", "clockwise", "frictionTurnPower"),
}

/**
 * Measures how the robot moves along one [axis], like WPILib's SysId: a slow ramp of power in each direction finds the
 * power that starts it moving, and steps of power find the speed each holds, how fast it gets there, and how far it
 * takes to stop. The steps go one way and back, so the robot ends about where it started, and stop before running out
 * of [room] ahead (or to the right), or 30 cm behind where it started.
 *
 * A drive on power alone wanders, so small corrections keep the robot on the line it started on, and on its heading;
 * turning, where it started. If it goes off them anyway, or slows down suddenly with the power on, it hit something:
 * the characterization stops, and fails saying where.
 */
internal class DriveCharacterization(
    private val follower: PathFollower,
    private val drive: OmniDrivetrain,
    private val localizer: Localizer,
    private val axis: DriveAxis,
    room: Distance,
) {
    private val linear = axis != DriveAxis.TURN
    private val perSecond = if (linear) " cm/s" else "°/s"
    private val roomAhead = room.inCm

    /** Below this speed the robot stands still, above [movingSpeed] it moves: cm/s, or °/s */
    private val stillSpeed = if (linear) 2.0 else 4.0
    private val movingSpeed = if (linear) 3.0 else 6.0

    /** A speed this close to the one a moment before is held, as well as the localizer tells: cm/s, or °/s */
    private val steadyWithin = if (linear) 1.5 else 3.0

    /** Once the robot got this far it started moving, and this far it's moving: cm, or degrees */
    private val startedMoving = if (linear) 0.2 else 0.4
    private val movedEnough = if (linear) 1.0 else 2.0

    /** Once a step got this fast, losing most of the speed with the power on means something stopped the robot */
    private val hitSpeed = if (linear) 20.0 else 40.0

    /**
     * How fast it slows down at zero power, cm/s² or °/s²: a cautious guess until a stop measures it, then from the stop
     * from the highest speed. Slowing down isn't even: from a low speed it takes longer, for the speed it had.
     */
    private var braking = if (linear) 150.0 else 300.0
    private var brakingFrom = 0.0

    private lateinit var start: Pose
    private var turned = 0.0
    private var lastHeading = Heading.ZERO

    /** The share of the power that went along the axis last, after the drive scaled it down for the corrections */
    private var applied = 0.0

    /** How far off its line it went, and the most the corrections took, while it drove */
    private var furthestOff = 0.0
    private var mostOffHeading = 0.0
    private var mostSideways = 0.0
    private var mostTurning = 0.0

    private class Step(val power: Double, val direction: Int) {
        val samples = mutableListOf<Pair<Double, Double>>()
        val powers = mutableListOf<Pair<Double, Double>>()

        /** The power along the axis while it held the speed: less than [power] when corrections took a share */
        var applied = power
        var steady: Double? = null
        var top = 0.0
        var cutBy = "time"
        var acceleration = 0.0
        var riseTime: Double? = null
        var stopFrom = 0.0
        var stopDistance = 0.0
        var stopTime = 0.0
    }

    suspend fun run(report: TuningRun) = drive.takeOver("characterize ${axis.label}") {
        try {
            measure(report)
            // Facing where it did, so the room it was given is in front of it again
            if (axis == DriveAxis.TURN) turnBack()
        } finally {
            drive.stopMoving()
        }
    }

    private suspend fun measure(report: TuningRun) {
        start = localizer.pose
        lastHeading = start.heading
        turned = 0.0

        val frictions = listOf(1, -1).map { direction -> direction to breakaway(direction) }
        val found = frictions.mapNotNull { it.second }
        report.measured(
            "friction power",
            frictions.joinToString(", ") { (direction, power) ->
                (power?.let { fmt(it, 2) } ?: "didn't move") + " " + name(direction)
            },
        )
        if (found.isEmpty()) {
            report.note("It didn't move below power $MAX_RAMP_POWER: is the localizer on, and the robot on the floor?")
            return
        }
        val friction = found.average()
        if (found.size == 2 && abs(found[0] - found[1]) >= 0.03) {
            val easier = name(if (found[0] < found[1]) 1 else -1)
            report.note(
                (if (linear) "It starts moving more easily $easier: a floor that slopes, or a drive that pulls that way"
                else "It starts turning more easily $easier: a drive that pulls that way") +
                    ". The follower takes the average, as both directions need it",
            )
        }
        report.suggest("${follower.configScope}.${axis.frictionSetting}", Math.round(friction * 100) / 100.0)

        // Powers that barely move the robot would only wait for a speed that never comes
        val steps = STEP_POWERS.filter { it == 1.0 || it > friction + 0.1 }.flatMap { power -> listOf(step(power, 1), step(power, -1)) }

        for (direction in listOf(1, -1)) {
            val mine = steps.filter { it.direction == direction }
            report.measured(
                "speeds ${name(direction)}",
                mine.joinToString(", ") { speedText(it) } + "$perSecond at " + mine.joinToString(", ") { fmt(it.power, 1) },
            )
        }

        // Speed for power is about a line: its slope, and the power where it starts
        val points = steps.mapNotNull { step -> step.steady?.takeIf { it > movingSpeed }?.let { step.applied to it } }
        if (points.map { it.first }.distinct().size >= 2) {
            val (slope, intercept) = fitLine(points)
            val full = steps.filter { it.power == 1.0 }
            val measured = full.mapNotNull { it.steady }
            val each = full.joinToString(", ") { "${speedText(it)}$perSecond ${name(it.direction)}" }
            report.measured(
                "top speed",
                if (measured.size == full.size) {
                    "$each at full power"
                } else {
                    val estimate = slope + intercept
                    val reached = full.maxOfOrNull { it.top } ?: 0.0
                    "$each at full power: the room ran out before it held a speed" +
                        if (estimate > reached) ", the slower steps make it ${fmt(estimate, 0)}$perSecond" else ""
                },
            )
            report.measured("speed per power", "${fmt(slope, 0)}$perSecond for each 1.0 of power above ${fmt(-intercept / slope, 2)}")
        } else {
            report.note("Too few steps held a speed to tell the speed per power: give it more room?")
        }

        val full = steps.filter { it.power == 1.0 }
        report.measured(
            "acceleration",
            full.joinToString(", ") { "${fmt(it.acceleration, 0)}$perSecond² ${name(it.direction)}" } + " at full power",
        )
        steps.filter { it.power == 0.6 }.mapNotNull { it.riseTime }.takeIf { it.isNotEmpty() }?.let {
            report.measured("to 63% of the speed", "${fmt(it.average(), 2)} s at power 0.6")
        }
        full.maxByOrNull { it.stopFrom }?.let {
            val distance = if (linear) " cm" else "°"
            report.measured("stopping", "${fmt(it.stopDistance, 0)}$distance from ${fmt(it.stopFrom, 0)}$perSecond, in ${fmt(it.stopTime, 2)} s")
        }
        // How much it wanders: a drive that needs a lot to keep straight has a wheel or a side that's off
        report.measured(
            "holding its line",
            if (linear) {
                "off it at most ${fmt(furthestOff, 0)} cm and ${fmt(mostOffHeading, 0)}°, " +
                    "correcting with up to ${fmt(mostSideways, 2)} power sideways and ${fmt(mostTurning, 2)} turning"
            } else {
                "moved at most ${fmt(furthestOff, 0)} cm from where it turned, correcting with up to ${fmt(mostSideways, 2)} power"
            },
        )
    }

    /**
     * The power at which the robot starts moving, raising it slowly; null if it didn't move. It goes by how far the
     * robot got, not its speed: the speed a localizer measures jumps about, standing still or creeping along.
     */
    private suspend fun breakaway(direction: Int): Double? {
        awaitStill()
        val begin = follower.runtime.elapsed
        val from = position()
        var power = 0.0
        var startedAt = 0.0
        while (true) {
            track()
            val speed = speed() * direction
            val t = seconds(follower.runtime.elapsed - begin)
            val moved = (position() - from) * direction
            // The power when it last hadn't started yet, once it got far enough to be moving
            if (moved < startedMoving) startedAt = power
            if (moved >= movedEnough) break
            if (linear && position() * direction + 5 >= limit(direction)) return stop(null)
            checkOnLine()
            if (RAMP_RATE * t > MAX_RAMP_POWER + 0.05) return stop(null)
            power = minOf(MAX_RAMP_POWER, RAMP_RATE * t)
            showProgress("finding the friction power ${name(direction)}", power, speed)
            push(direction * power)
            nextTick()
        }
        return stop(startedAt)
    }

    private fun <T> stop(value: T): T {
        drive.stopMoving()
        return value
    }

    /** Drives at [power] in [direction] until the speed holds, the room runs out, or time is up; then stops */
    private suspend fun step(power: Double, direction: Int): Step {
        awaitStill()
        val step = Step(power, direction)
        val begin = follower.runtime.elapsed
        var steadySince: Double? = null
        while (true) {
            track()
            val t = seconds(follower.runtime.elapsed - begin)
            val speed = speed() * direction
            step.samples += t to speed
            if (t > 0) step.powers += t to applied
            step.top = max(step.top, speed)
            showProgress("${name(direction)} at power ${fmt(power, 1)}", power, speed)

            checkOnLine()
            // Slowing down hard with the power on: something stopped it
            check(step.top < hitSpeed || speed >= 0.4 * step.top) {
                "Stopped: the robot slowed from ${fmt(step.top, 0)} to ${fmt(speed, 0)}$perSecond with the power on, " +
                    "${where()}: did it hit something?"
            }
            // Steps are well above the friction power: not moving is something in the way
            check(t < 1.0 || step.top >= movingSpeed) {
                "Stopped: the robot didn't move ${name(direction)} at power ${fmt(power, 1)}, ${where()}: is something in the way?"
            }
            if (linear && position() * direction + stoppingDistance(speed) >= limit(direction)) {
                step.cutBy = "room"
                break
            }
            if (t >= MAX_STEP_SECONDS) break
            // It holds a speed once it's no faster than a moment before: the speed a localizer measures jumps about
            if (t >= 2 * STEADY_WINDOW) {
                val last = step.samples.filter { it.first > t - STEADY_WINDOW }.map { it.second }.average()
                val before = step.samples.filter { it.first > t - 2 * STEADY_WINDOW && it.first <= t - STEADY_WINDOW }
                    .map { it.second }.average()
                if (last > movingSpeed && abs(last - before) <= max(STEADY_SHARE * last, steadyWithin)) {
                    val since = steadySince ?: t.also { steadySince = it }
                    if (t - since >= 0.1) {
                        step.steady = step.samples.filter { it.first > t - 0.3 }.map { it.second }.average()
                        step.applied = step.powers.filter { it.first > t - 0.3 }.map { it.second }.average()
                        step.cutBy = "steady"
                        break
                    }
                } else {
                    steadySince = null
                }
            }
            push(direction * power)
            nextTick()
        }

        // Stopping: how far it goes, and how long it takes, with no power along the axis, still held on its line
        val cutAt = follower.runtime.elapsed
        val cutPosition = position()
        step.stopFrom = step.samples.last().second
        val stillAt = awaitStill(straighten = false)
        step.stopDistance = abs(position() - cutPosition)
        step.stopTime = seconds(stillAt - cutAt)
        if (step.stopFrom > 20 && step.stopDistance > 0.5 && step.stopFrom >= brakingFrom) {
            braking = (step.stopFrom * step.stopFrom / (2 * step.stopDistance)).coerceIn(50.0, 2000.0)
            brakingFrom = step.stopFrom
        }

        step.acceleration = acceleration(step.samples)
        step.riseTime = step.steady?.let { steady -> step.samples.firstOrNull { it.second >= 0.63 * steady }?.first }
        return step
    }

    /** Turns back to the heading it started with, holding where it is, at most 5 s */
    private suspend fun turnBack() {
        val begin = follower.runtime.elapsed
        var settledSince: Duration? = null
        var nudge = 0.0
        var last = begin
        while (follower.runtime.elapsed - begin < 5000.milliseconds) {
            track()
            checkOnLine()
            val now = follower.runtime.elapsed
            val off = (localizer.pose.heading - start.heading).inDegrees
            val still = abs(speed()) < stillSpeed
            if (still && abs(off) <= STRAIGHT) {
                val since = settledSince ?: now.also { settledSince = it }
                if (now - since >= 150.milliseconds) break
            } else {
                settledSince = null
            }
            nudge = if (still && abs(off) > STRAIGHT) min(MAX_NUDGE, nudge + NUDGE_RATE * seconds(now - last)) else 0.0
            last = now
            follower.show("Characterizing ${axis.label}") { "turning back to where it started: ${fmt(off, 0)}° off" }
            push((-TURN_BACK_GAIN * off).coerceIn(-MAX_TURN_BACK, MAX_TURN_BACK) - sign(off) * nudge)
            nextTick()
        }
        drive.stopMoving()
    }

    /** The fastest the speed rose over 100 ms */
    private fun acceleration(samples: List<Pair<Double, Double>>): Double {
        var best = 0.0
        var j = 0
        for (i in samples.indices) {
            while (j < i && samples[i].first - samples[j + 1].first >= 0.1) j++
            val dt = samples[i].first - samples[j].first
            if (dt >= 0.1) best = max(best, (samples[i].second - samples[j].second) / dt)
        }
        return best
    }

    /**
     * Waits until the robot stands still, at most 3 s, holding it on its line: a robot braking hard can swing round.
     * With [straighten], also until it's back on its heading, so the next step starts straight. Returns when it stopped.
     */
    private suspend fun awaitStill(straighten: Boolean = true): Duration {
        val begin = follower.runtime.elapsed
        var stillSince: Duration? = null
        // Standing still, a small correction doesn't overcome friction: it grows until the robot turns
        var nudge = 0.0
        var last = begin
        while (true) {
            track()
            checkOnLine()
            val now = follower.runtime.elapsed
            if (now - begin >= 3000.milliseconds) break
            val still = abs(speed()) < stillSpeed
            val straight = !straighten || abs(offHeading()) <= STRAIGHT
            if (still && straight) {
                val since = stillSince ?: now.also { stillSince = it }
                if (now - since >= 150.milliseconds) break
            } else {
                stillSince = null
            }
            nudge = if (still && !straight) min(MAX_NUDGE, nudge + NUDGE_RATE * seconds(now - last)) else 0.0
            last = now
            push(0.0, extraTurn = -sign(offHeading()) * nudge)
            nextTick()
        }
        drive.stopMoving()
        return stillSince ?: follower.runtime.elapsed
    }

    /**
     * Drives with [power] along the axis, and corrections back onto the line it started on and to its heading, or,
     * turning, to where it started. The drive scales all powers down when a wheel would need more than full power, so
     * the share along the axis is kept in [applied].
     */
    private fun push(power: Double, extraTurn: Double = 0.0) {
        val pose = localizer.pose
        val toLine = lineTarget().point.relativeTo(pose)
        var forward = (SIDEWAYS_GAIN * toLine.forward.inCm).coerceIn(-MAX_SIDEWAYS, MAX_SIDEWAYS)
        var right = (SIDEWAYS_GAIN * toLine.right.inCm).coerceIn(-MAX_SIDEWAYS, MAX_SIDEWAYS)
        var turn = (-HEADING_GAIN * offHeading()).coerceIn(-MAX_TURNING, MAX_TURNING) + extraTurn
        when (axis) {
            DriveAxis.FORWARD -> forward = power
            DriveAxis.STRAFE -> right = power
            DriveAxis.TURN -> turn = power
        }
        drive.drive(forward, right, turn)
        applied = abs(power) / max(1.0, abs(forward) + abs(right) + abs(turn))
        val sideways = when (axis) {
            DriveAxis.FORWARD -> abs(right)
            DriveAxis.STRAFE -> abs(forward)
            DriveAxis.TURN -> hypot(forward, right)
        }
        mostSideways = max(mostSideways, sideways)
        if (linear) mostTurning = max(mostTurning, abs(turn))
    }

    /** Where the robot should be: on the line it started on, level with where it is now, or where it started, turning */
    private fun lineTarget(): Pose {
        val moved = localizer.pose.relativeTo(start)
        return when (axis) {
            DriveAxis.FORWARD -> start + RobotOffset(forward = moved.forward)
            DriveAxis.STRAFE -> start + RobotOffset(right = moved.right)
            DriveAxis.TURN -> start
        }
    }

    /** Degrees counterclockwise of the heading it started with; turning, nothing to hold */
    private fun offHeading(): Double = if (linear) (localizer.pose.heading - start.heading).inDegrees else 0.0

    /** Fails when the robot went off its line, or its heading, further than corrections leave it: it hit something */
    private fun checkOnLine() {
        val off = localizer.pose.point.distanceTo(lineTarget().point).inCm
        furthestOff = max(furthestOff, off)
        mostOffHeading = max(mostOffHeading, abs(offHeading()))
        check(off <= MAX_OFF_LINE) {
            "Stopped: the robot went ${fmt(off, 0)} cm off " + (if (linear) "its line" else "where it turned") +
                ", ${where()}: did it hit something, or a wheel slip?"
        }
        check(abs(offHeading()) <= MAX_OFF_HEADING) {
            "Stopped: the robot turned ${fmt(abs(offHeading()), 0)}° off its heading, ${where()}: did it hit something?"
        }
    }

    /** Where the robot is from where it started, for saying where it stopped */
    private fun where(): String {
        val moved = localizer.pose.relativeTo(start)
        val forward = moved.forward.inCm
        val right = moved.right.inCm
        return "${fmt(abs(forward), 0)} cm " + (if (forward >= 0) "ahead" else "behind") +
            " and ${fmt(abs(right), 0)} cm to the " + (if (right >= 0) "right" else "left") + " of where it started"
    }

    /** Keeps count of the turning, which goes past half a turn */
    private fun track() {
        val heading = localizer.pose.heading
        turned += (heading - lastHeading).inDegrees
        lastHeading = heading
    }

    /** How far along the axis the robot is from where it started: cm, or degrees turned */
    private fun position(): Double {
        val moved = localizer.pose.relativeTo(start)
        return when (axis) {
            DriveAxis.FORWARD -> moved.forward.inCm
            DriveAxis.STRAFE -> moved.right.inCm
            DriveAxis.TURN -> turned
        }
    }

    /** The speed along the axis, relative to the robot: cm/s, or °/s counterclockwise */
    private fun speed(): Double {
        val velocity = localizer.velocity
        val heading = localizer.pose.heading
        val vx = velocity.x.inCmPerSecond
        val vy = velocity.y.inCmPerSecond
        return when (axis) {
            DriveAxis.FORWARD -> vx * cos(heading) + vy * sin(heading)
            DriveAxis.STRAFE -> vx * sin(heading) - vy * cos(heading)
            DriveAxis.TURN -> velocity.turn.inDegreesPerSecond
        }
    }

    /** How far the robot may go from where it started: the room ahead, or a little behind */
    private fun limit(direction: Int): Double = if (direction > 0) roomAhead else ROOM_BEHIND

    /** How far the robot goes before it stops from [speed], with the power off a loop later */
    private fun stoppingDistance(speed: Double): Double = if (speed <= 0) 0.0 else speed * speed / (2 * braking) + speed * 0.05

    private fun showProgress(what: String, power: Double, speed: Double) {
        follower.show("Characterizing ${axis.label}") { "$what: ${fmt(speed, 0)}$perSecond" }
        follower.graph("characterize power", power)
        follower.graph("characterize speed", speed)
    }

    private fun speedText(step: Step): String = step.steady?.let { fmt(it, 0) } ?: "≥${fmt(step.top, 0)}"

    private fun name(direction: Int) = if (direction > 0) axis.positive else axis.negative

    private companion object {
        /** Power per second of the ramp that finds the friction power */
        const val RAMP_RATE = 0.05
        const val MAX_RAMP_POWER = 0.4
        val STEP_POWERS = listOf(0.3, 0.6, 1.0)
        const val MAX_STEP_SECONDS = 4.0

        /** It holds a speed when the average speed over this long, in seconds, is within this share of the one before */
        const val STEADY_WINDOW = 0.2
        const val STEADY_SHARE = 0.025

        /** How far behind where it started the robot may go, in cm */
        const val ROOM_BEHIND = 30.0

        /** Power for each cm off the line, and for each degree off the heading, and the most each takes */
        const val SIDEWAYS_GAIN = 0.01
        const val MAX_SIDEWAYS = 0.15
        const val HEADING_GAIN = 0.025
        const val MAX_TURNING = 0.4

        /** Turning back to where it started: power for each degree, and the most */
        const val TURN_BACK_GAIN = 0.01
        const val MAX_TURN_BACK = 0.4

        /** Degrees off its heading a step starts with at most */
        const val STRAIGHT = 2.0

        /** How fast the nudge that straightens a robot standing still grows, power per second, and the most it gets */
        const val NUDGE_RATE = 0.3
        const val MAX_NUDGE = 0.4

        /** Further off than this, in cm and degrees, something pushed it there */
        const val MAX_OFF_LINE = 25.0
        const val MAX_OFF_HEADING = 30.0

        fun seconds(time: Duration) = time.toDouble(DurationUnit.SECONDS)

        fun fmt(value: Double, decimals: Int): String =
            if (decimals == 0) value.roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", value)

        /** Least squares: slope and intercept of the line through [points] */
        fun fitLine(points: List<Pair<Double, Double>>): Pair<Double, Double> {
            val n = points.size
            val mx = points.sumOf { it.first } / n
            val my = points.sumOf { it.second } / n
            val sxx = points.sumOf { (it.first - mx) * (it.first - mx) }
            val sxy = points.sumOf { (it.first - mx) * (it.second - my) }
            val slope = sxy / sxx
            return slope to my - slope * mx
        }
    }
}
