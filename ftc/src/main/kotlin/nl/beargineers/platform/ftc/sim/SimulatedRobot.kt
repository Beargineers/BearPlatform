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
import kotlin.math.hypot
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
 * its own. Its [arena], the field with the balls and the robot's mechanisms, moves along with it.
 */
internal class SimulatedRobot(val clock: () -> Long = System::nanoTime) {
    /** How it moves, from the robot's config */
    val settings = SimulationSettings()

    /** How big it is, for the walls */
    private val size = RobotSize()

    /** Half its length and width, in cm: its body, for the walls, the obstacles and the balls it pushes */
    internal val halfLength: Double get() = size.length.inCm / 2
    internal val halfWidth: Double get() = size.width.inCm / 2

    /** The field it is on, with what moves there besides it */
    val arena = Arena(this)

    /**
     * Where it is on the field and how it moves, in cm, radians and per second: its center, its heading, its velocity
     * and how fast it turns, counterclockwise
     */
    internal class Motion(val x: Double, val y: Double, val heading: Double, val vx: Double, val vy: Double, val turning: Double) {
        private val cos = cos(heading)
        private val sin = sin(heading)

        /** A point on the field in the robot's frame: forward and to its left of its center */
        fun inRobot(fieldX: Double, fieldY: Double): Pair<Double, Double> {
            val dx = fieldX - x
            val dy = fieldY - y
            return Pair(dx * cos + dy * sin, -dx * sin + dy * cos)
        }

        /** A point in the robot's frame on the field */
        fun onField(forward: Double, left: Double): Pair<Double, Double> = Pair(x + forward * cos - left * sin, y + forward * sin + left * cos)

        /** A direction in the robot's frame on the field */
        fun direction(forward: Double, left: Double): Pair<Double, Double> = Pair(forward * cos - left * sin, forward * sin + left * cos)

        /** How fast the robot's point at [fieldX], [fieldY] moves: the robot's speed and its turning */
        fun velocityAt(fieldX: Double, fieldY: Double): Pair<Double, Double> = Pair(vx - turning * (fieldY - y), vy + turning * (fieldX - x))
    }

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
            arena.attach(robot, hardware)
        }
    }

    /** Where it is and how it moves now, on the field: for the [arena], which moves with it */
    internal fun motion(): Motion {
        val fieldHeading = startHeading + heading
        val (fieldX, fieldY) = onField(x, y)
        val cos = cos(fieldHeading)
        val sin = sin(fieldHeading)
        return Motion(fieldX, fieldY, fieldHeading, forward * cos - left * sin, forward * sin + left * cos, turning)
    }

    /** Runs [block] with everything moved on to now: the robot, and its arena */
    @Synchronized
    internal fun <T> now(block: () -> T): T {
        advance()
        return block()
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
            arena.step(step)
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
        stopAtTheObstacles()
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

    // No part of the robot gets into an obstacle, like a field element's legs, and it doesn't keep moving into one
    private fun stopAtTheObstacles() {
        if (arena.obstacles.isEmpty()) return
        val fieldHeading = startHeading + heading
        val cos = cos(fieldHeading)
        val sin = sin(fieldHeading)
        var (fieldX, fieldY) = onField(x, y)
        var velocityX = forward * cos - left * sin
        var velocityY = forward * sin + left * cos
        var pushed = false
        for (obstacle in arena.obstacles) {
            // The obstacle's point nearest the robot, in the robot's frame, and the robot's point closest to it
            val (obstacleX, obstacleY) = nearestToBody(obstacle, fieldX, fieldY, cos, sin)
            val dx = obstacleX - fieldX
            val dy = obstacleY - fieldY
            val u = dx * cos + dy * sin
            val v = -dx * sin + dy * cos
            val nearU = u.coerceIn(-halfLength, halfLength)
            val nearV = v.coerceIn(-halfWidth, halfWidth)
            val gapU = u - nearU
            val gapV = v - nearV
            val gap = hypot(gapU, gapV)
            if (gap >= obstacle.radius) continue
            // Toward the obstacle, in the robot's frame: from the closest point, or out of the nearest side when inside
            val (towardU, towardV, depth) = if (gap > 0) {
                Triple(gapU / gap, gapV / gap, obstacle.radius - gap)
            } else {
                listOf(
                    Triple(1.0, 0.0, halfLength - u), Triple(-1.0, 0.0, halfLength + u),
                    Triple(0.0, 1.0, halfWidth - v), Triple(0.0, -1.0, halfWidth + v),
                ).minBy { it.third }.let { Triple(it.first, it.second, it.third + obstacle.radius) }
            }
            val towardX = towardU * cos - towardV * sin
            val towardY = towardU * sin + towardV * cos
            fieldX -= towardX * depth
            fieldY -= towardY * depth
            val into = velocityX * towardX + velocityY * towardY
            if (into > 0) {
                velocityX -= into * towardX
                velocityY -= into * towardY
            }
            pushed = true
        }
        if (!pushed) return
        forward = velocityX * cos + velocityY * sin
        left = -velocityX * sin + velocityY * cos
        val (backX, backY) = fromField(fieldX, fieldY)
        x = backX
        y = backY
    }

    /**
     * The point of [obstacle]'s line nearest the robot's body, the robot at [fieldX], [fieldY] facing [cos], [sin]; a
     * circle's center. Along the line, the distance to the body only falls, then rises: narrowing in finds the least.
     */
    private fun nearestToBody(obstacle: Arena.Obstacle, fieldX: Double, fieldY: Double, cos: Double, sin: Double): Pair<Double, Double> {
        if (obstacle.isCircle) return obstacle.x to obstacle.y
        fun gap(share: Double): Double {
            val (pointX, pointY) = obstacle.at(share)
            val u = (pointX - fieldX) * cos + (pointY - fieldY) * sin
            val v = -(pointX - fieldX) * sin + (pointY - fieldY) * cos
            return hypot(u - u.coerceIn(-halfLength, halfLength), v - v.coerceIn(-halfWidth, halfWidth))
        }
        var low = 0.0
        var high = 1.0
        repeat(NARROWING_STEPS) {
            val first = low + (high - low) / 3
            val second = high - (high - low) / 3
            if (gap(first) <= gap(second)) high = second else low = first
        }
        return obstacle.at((low + high) / 2)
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

        /** Each takes a third off the stretch of a wall where its point nearest the robot is: 40 leave a millionth */
        const val NARROWING_STEPS = 40

        /** A speed below this, in cm or radians per second, is standing still */
        const val RESTING = 0.001
        const val NOMINAL_VOLTAGE = 12.0
        /** From the center of an FTC field to its walls: three tiles of 24 inches, when the season sets no field */
        val DEFAULT_HALF_FIELD = 72.inch
    }
}
