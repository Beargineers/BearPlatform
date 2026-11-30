package nl.beargineers.platform.ftc.sim

import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotSize
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.Flywheel
import nl.beargineers.platform.ftc.MecanumDrive
import nl.beargineers.platform.ftc.Motor
import nl.beargineers.platform.ftc.ServoAxis
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.localization.Localizer
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.inch
import nl.beargineers.platform.units.radians
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.time.DurationUnit

/**
 * The robot in the simulator: where it is on the field and how it moves, by the numbers in its [settings].
 *
 * Its [MecanumDrive] moves it by the powers the platform sends the wheels, ignoring the motors' directions, as if the
 * robot were wired and configured right: up to a top speed each way, from a power it takes to start moving, with a lag
 * before it reaches a new speed. The walls stop it, as big as `robotSize` says it is. Until it first moves, it stands wherever its code tells the
 * localizer it is, as the drivers put it down there. The Pinpoint reports how it moved since.
 *
 * Its moves are worked out whenever something reads it, for the time since the last read, so it needs no thread of
 * its own.
 */
internal class SimulatedRobot(val clock: () -> Long = System::nanoTime) {
    /** How it moves, from the robot's config */
    val settings = SimulationSettings()

    /** How big it is, for the walls */
    private val size = RobotSize()

    /** In odometry: where it is and how it moves from where it started, as the Pinpoint sees it: cm, radians, per second */
    data class State(val x: Double, val y: Double, val heading: Double, val velocityX: Double, val velocityY: Double, val turning: Double)

    val batteryVoltage: Double get() = settings.battery

    // Where it is from where it started
    private var x = 0.0
    private var y = 0.0
    private var heading = 0.0

    // How it moves, in its own frame: forward, to its left, and turning counterclockwise
    private var forward = 0.0
    private var left = 0.0
    private var turning = 0.0

    // Where it started, on the field
    private var startX = 0.0
    private var startY = 0.0
    private var startHeading = 0.0
    private var moved = false

    private var last: Long? = null
    private var wheels: List<Motor>? = null
    private var localizer: Localizer? = null

    /**
     * Ties the simulation to the parts of [robot], once INIT has created them: its drive moves the robot, its
     * localizer says where the robot starts, its flywheels' motors spin up as a flywheel does, and its servo axes'
     * encoders follow their servos. For each opmode's robot: until it moves, it stands where that opmode's code says.
     */
    fun attach(robot: Robot, hardware: SimulatedHardwareMap) {
        for (flywheel in robot.partsOf<Flywheel>()) {
            for (motor in flywheel.motors) (hardware.simulated(motor.device) as? SimulatedMotor)?.isFlywheel = true
        }
        for (axis in robot.partsOf<ServoAxis>()) {
            val encoder = axis.encoder ?: continue
            val servo = hardware.simulated(axis.servo.device) as? SimulatedServo ?: continue
            val input = hardware.simulated(encoder.device) as? SimulatedAnalogInput ?: continue
            input.source = { encoder.voltageAt(axis.encoderAngleAt(servo.actualPosition())) }
        }
        val drive = robot.partsOf<MecanumDrive>().firstOrNull()
        synchronized(this) {
            advance()
            wheels = drive?.let { listOf(it.leftFront, it.rightFront, it.leftBack, it.rightBack) }
            localizer = robot.partsOf<Localizer>().firstOrNull()
            moved = false
        }
    }

    /** Where it is and how it moves now, from where it started */
    @Synchronized
    fun state(): State {
        advance()
        val cos = cos(heading)
        val sin = sin(heading)
        return State(x, y, heading, forward * cos - left * sin, forward * sin + left * cos, turning)
    }

    /** Where it is now, on the field */
    val pose: Pose
        @Synchronized get() {
            advance()
            val (fieldX, fieldY) = onField(x, y)
            return Pose(fieldX.cm, fieldY.cm, (startHeading + heading).radians)
        }

    private fun advance() {
        val now = clock()
        var seconds = (now - (last ?: now)) / 1e9
        last = now
        if (!moved) putDownWhereTheCodeSays()
        while (seconds > 0) {
            val step = min(seconds, MAX_STEP)
            move(step)
            seconds -= step
        }
    }

    // Where the localizer says it is, it is: where it started is that, before the moves since
    private fun putDownWhereTheCodeSays() {
        val pose = localizer?.pose ?: return
        startHeading = pose.heading.inRadians - heading
        val cos = cos(startHeading)
        val sin = sin(startHeading)
        startX = pose.x.inCm - (x * cos - y * sin)
        startY = pose.y.inCm - (x * sin + y * cos)
    }

    private fun move(seconds: Double) {
        val (leftFront, rightFront, leftBack, rightBack) = wheels?.map { it.sentPower } ?: listOf(0.0, 0.0, 0.0, 0.0)
        // The other way round from mixing the drive's powers (see MecanumPowers)
        val forwardPower = (leftFront + rightFront + leftBack + rightBack) / 4
        val rightPower = (leftFront - rightFront - leftBack + rightBack) / 4
        val turnPower = (-leftFront + rightFront - leftBack + rightBack) / 4

        val volts = batteryVoltage / NOMINAL_VOLTAGE
        val forwardTarget = moving(forwardPower, settings.frictionPower) * settings.topSpeed.inCmPerSecond * volts
        val leftTarget = -moving(rightPower, settings.frictionStrafePower) * settings.topStrafeSpeed.inCmPerSecond * volts
        val turnTarget = moving(turnPower, settings.frictionTurnPower) * settings.topTurnSpeed.inRadiansPerSecond * volts

        val lag = settings.lag.toDouble(DurationUnit.SECONDS)
        val share = if (lag <= 0) 1.0 else 1 - exp(-seconds / lag)
        forward = slowing(forward + (forwardTarget - forward) * share, forwardTarget)
        left = slowing(left + (leftTarget - left) * share, leftTarget)
        turning = slowing(turning + (turnTarget - turning) * share, turnTarget)
        // Its wheels move it, not what is left of the last opmode's speed
        if (forwardTarget != 0.0 || leftTarget != 0.0 || turnTarget != 0.0) moved = true

        val middle = heading + turning * seconds / 2
        x += (forward * cos(middle) - left * sin(middle)) * seconds
        y += (forward * sin(middle) + left * cos(middle)) * seconds
        heading += turning * seconds
        stopAtTheWalls()
    }

    /** [speed], or none once it nearly died out with nothing pushing: slowing down by a share at a time never ends */
    private fun slowing(speed: Double, target: Double): Double = if (target == 0.0 && abs(speed) < RESTING) 0.0 else speed

    /** The share of top speed that [power] reaches: none until it overcomes [friction], all at full power */
    private fun moving(power: Double, friction: Double): Double =
        if (abs(power) <= friction) 0.0 else sign(power) * (abs(power) - friction) / (1 - friction)

    // No part of the robot gets past a wall, and it doesn't keep moving into one
    private fun stopAtTheWalls() {
        val wall = (Config.field?.halfSize ?: DEFAULT_HALF_FIELD).inCm
        val fieldHeading = startHeading + heading
        val halfLength = size.length.inCm / 2
        val halfWidth = size.width.inCm / 2
        val limitX = wall - (halfLength * abs(cos(fieldHeading)) + halfWidth * abs(sin(fieldHeading)))
        val limitY = wall - (halfLength * abs(sin(fieldHeading)) + halfWidth * abs(cos(fieldHeading)))
        if (limitX < 0 || limitY < 0) return
        val (fieldX, fieldY) = onField(x, y)
        if (abs(fieldX) <= limitX && abs(fieldY) <= limitY) return

        val cos = cos(fieldHeading)
        val sin = sin(fieldHeading)
        var velocityX = forward * cos - left * sin
        var velocityY = forward * sin + left * cos
        if (abs(fieldX) > limitX && sign(velocityX) == sign(fieldX)) velocityX = 0.0
        if (abs(fieldY) > limitY && sign(velocityY) == sign(fieldY)) velocityY = 0.0
        forward = velocityX * cos + velocityY * sin
        left = -velocityX * sin + velocityY * cos

        val (backX, backY) = fromField(fieldX.coerceIn(-limitX, limitX), fieldY.coerceIn(-limitY, limitY))
        x = backX
        y = backY
    }

    private fun onField(odometryX: Double, odometryY: Double): Pair<Double, Double> {
        val cos = cos(startHeading)
        val sin = sin(startHeading)
        return Pair(startX + odometryX * cos - odometryY * sin, startY + odometryX * sin + odometryY * cos)
    }

    private fun fromField(fieldX: Double, fieldY: Double): Pair<Double, Double> {
        val cos = cos(startHeading)
        val sin = sin(startHeading)
        val dx = fieldX - startX
        val dy = fieldY - startY
        return Pair(dx * cos + dy * sin, -dx * sin + dy * cos)
    }

    private companion object {
        /** Seconds the model moves at most in one step */
        const val MAX_STEP = 0.002

        /** A speed below this, in cm or radians per second, is standing still */
        const val RESTING = 0.001
        const val NOMINAL_VOLTAGE = 12.0
        /** From the center of an FTC field to its walls: three tiles of 24 inches, when the season sets no field */
        val DEFAULT_HALF_FIELD = 72.inch
    }
}
