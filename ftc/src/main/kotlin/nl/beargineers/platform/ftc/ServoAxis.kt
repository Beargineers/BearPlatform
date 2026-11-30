package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.Servo.Direction
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.config.config
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.runtime.waitUntil
import nl.beargineers.platform.units.Angle
import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.degrees
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Something a servo turns to angles, like a sorter table or a turret, through gears, with the servo's own position
 * feedback when it has one, like an Axon's fourth wire on an analog port, as a part of [parent]:
 * ```
 * // An Axon MAX MK2 whose 48-tooth gear turns the table's 20-tooth one: 20/48 servo turns per table turn
 * val table = ServoAxis(this, "table", device = "tableServo", encoder = "tableAngle", gearRatio = 20.0 / 48)
 *
 * table.moveTo(45.degrees)                              // at full speed
 * table.moveBy((-1).rotations, speed = 2.5.rotations.perSecond)
 * ```
 * The servo holds the position itself, in its own servo mode, so nothing is sent while it stands still. Angles are of
 * what it turns, after [gearRatio], from [minAngle], where the servo's position is 0, to [maxAngle], where it is 1:
 * the servo's [range] through the gears.
 *
 * With the encoder, it knows where it really is: [angle]. A move then waits until it arrives, and stops when it can't:
 * jammed, it doesn't push on. Calibrate the encoder first (see [encoderAtStart]).
 *
 * Its settings are config settings (`table.speed = 900deg/s`); the constructor arguments are the defaults.
 */
class ServoAxis(
    parent: Component,
    name: String,
    /** Name of the servo in the robot configuration, if it differs from [name] */
    device: String = name,
    /** Name of the analog input the servo's position feedback is plugged into, if it has one */
    encoder: String? = null,
    /** Turns of the servo per turn of what it turns, like 20.0 / 48 for a 48-tooth gear driving a 20-tooth one */
    gearRatio: Double = 1.0,
    /** How far the servo turns from position 0 to 1, as it is programmed: an Axon MK2 up to 360° */
    range: Angle = 355.degrees,
    direction: Direction = Direction.FORWARD,
    /** Pulse widths for positions 0 and 1: an Axon takes 500 to 2500 µs */
    pwmMin: Double? = 500.0,
    pwmMax: Double? = 2500.0,
) : Component(parent, name) {
    /** The servo */
    val servo = PositionServo(this, "servo", device, direction, pwmMin, pwmMax)

    /** The servo's position feedback, measuring the servo's own shaft; null without one */
    val encoder: AbsoluteEncoder? = encoder?.let { AbsoluteEncoder(this, "encoder", it) }

    /** How far the servo turns from position 0 to 1 */
    val range by config(range)

    /** Turns of the servo per turn of what it turns */
    val gearRatio by config(gearRatio)

    /** The angle where the servo's position is 0: the start of the reachable angles */
    val zero by config(0.degrees)

    /**
     * The encoder's angle when the servo is at position 0. To find it: move to [minAngle] and read `<name>.encoder`'s
     * angle on the Driver Station or the graphs page.
     */
    val encoderAtStart by config(0.degrees)

    /** Moving within this of the target counts as there */
    val tolerance by config(2.degrees)

    /**
     * Once the target sent to the servo reaches the end of a move, the axis has this long to get there; longer means
     * it is stuck
     */
    val arriveWithin by config(300.milliseconds)

    /** Falling this far behind a moving target means it is stuck, and the move stops */
    val maxLag by config(45.degrees)

    /** The first angle it can reach, at the servo's position 0 */
    val minAngle: Angle get() = zero

    /** The last angle it can reach, at the servo's position 1 */
    val maxAngle: Angle get() = zero + range / gearRatio

    /** The angle last sent to the servo; null before the first */
    var target: Angle? = null
        private set

    /** Whether the last move ended stuck, with the axis short of where it was going */
    var isJammed = false
        private set

    /**
     * Where it really is, from the servo's position feedback; null without one. Within the 360° of a servo turn
     * that its range leaves out, half counts as before the start, half as after the end.
     */
    val angle: Angle?
        get() {
            val encoder = encoder ?: return null
            var servoDegrees = (encoder.angle - encoderAtStart).inDegrees.mod(360.0)
            if (servoDegrees > range.inDegrees + (360 - range.inDegrees) / 2) servoDegrees -= 360
            return zero + servoDegrees.degrees / gearRatio
        }

    /** The encoder's angle with the servo at [position], 0 to 1: [angle] the other way round, for the simulator */
    internal fun encoderAngleAt(position: Double): Angle = encoderAtStart + (range.inDegrees * position).degrees

    /** Whether it is within [tolerance] of its [target]; without position feedback, whether it has a target */
    val isAtTarget: Boolean
        get() {
            val target = target ?: return false
            val angle = angle ?: return true
            return abs((angle - target).inDegrees) <= tolerance.inDegrees
        }

    /**
     * Moves to [angle]: at the servo's full speed, or at [speed]. With position feedback, returns once it is there,
     * true, or false when it got stuck on the way, at once standing still where it is rather than pushing on. Without,
     * returns once the servo was sent the end of the move, true. Angles beyond the reachable ones are moved to the
     * nearest reachable, and logged.
     */
    suspend fun moveTo(angle: Angle, speed: AngularVelocity? = null): Boolean = takeOver("move to $angle") {
        val end = reachable(angle)
        isJammed = false
        if (speed != null) {
            val start = target ?: this@ServoAxis.angle ?: end
            val distance = (end - start).inDegrees
            val time = abs(distance) / abs(speed.inDegreesPerSecond)
            val began = runtime.elapsed
            while (true) {
                val share = ((runtime.elapsed - began).inSeconds() / time).coerceAtMost(1.0)
                val setpoint = if (time == 0.0 || share >= 1.0) end else start + (distance * share).degrees
                send(setpoint)
                if (fellBehind(setpoint)) return@takeOver false
                if (setpoint == end) break
                nextTick()
            }
        } else {
            send(end)
        }
        if (encoder == null) return@takeOver true
        val arrived = waitUntil(arriveWithin) { isAtTarget }
        if (!arrived) jammed("didn't get to $end in $arriveWithin: stuck at ${this@ServoAxis.angle}")
        arrived
    }

    /** Moves by [change] from its target, or where it is before the first: see [moveTo] */
    suspend fun moveBy(change: Angle, speed: AngularVelocity? = null): Boolean =
        moveTo((target ?: angle ?: minAngle) + change, speed)

    /** Stands still where the position feedback says it is, pushing no further; without feedback, at its target */
    fun holdHere() {
        angle?.let { send(it) }
    }

    private fun send(angle: Angle) {
        target = angle
        servo.position = (angle - zero).inDegrees * gearRatio / range.inDegrees
    }

    private fun reachable(angle: Angle): Angle {
        val clamped = angle.coerceIn(minAngle, maxAngle)
        if (clamped != angle) log("$angle is beyond what it can reach, from $minAngle to $maxAngle: moving to $clamped")
        return clamped
    }

    private fun fellBehind(setpoint: Angle): Boolean {
        val angle = angle ?: return false
        if (abs((angle - setpoint).inDegrees) <= maxLag.inDegrees) return false
        jammed("fell $maxLag behind on its way, at $angle")
        return true
    }

    private fun jammed(why: String) {
        isJammed = true
        log("Stuck: $why. Standing still there.")
        holdHere()
    }

    override fun update() {
        if (isJammed) show(path, "stuck: see the log")
        angle?.let { graph("$path deg", it.inDegrees) }
        target?.let { graph("$path target deg", it.inDegrees) }
    }

    private fun Duration.inSeconds(): Double = inWholeNanoseconds / 1e9
}
