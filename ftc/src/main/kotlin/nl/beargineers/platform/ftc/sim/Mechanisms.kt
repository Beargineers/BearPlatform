package nl.beargineers.platform.ftc.sim

import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.ftc.Flywheel
import nl.beargineers.platform.ftc.Motor
import nl.beargineers.platform.ftc.PositionServo
import nl.beargineers.platform.ftc.ServoAxis
import nl.beargineers.platform.geometry.FieldShape
import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.units.Angle
import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.LinearVelocity
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.rpm
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * How a robot's mechanisms handle balls in the simulator, for robots of [type], described from the robot's parts. An
 * object in the season module's `src/sim`, which only the simulator builds:
 * ```
 * object A2Simulation : RobotSimulation<A2Robot>(A2Robot::class.java) {
 *     override fun Mechanisms.describe(robot: A2Robot) {
 *         val table = turntable("table", center = Point(0.cm, 7.cm), radius = 11.cm, pockets = 4, height = 6.cm) {
 *             angleOf(robot.table)
 *         }
 *         intake("front intake", robot.frontIntake, mouth = Point(23.cm, -16.cm) to Point(23.cm, 16.cm)) {
 *             table.emptyFacing(0.degrees)
 *         }
 *     }
 * }
 * ```
 * Points and angles are in the robot's frame: from its center, x forward and y to its left, angles counterclockwise
 * from forward. The robot's body is a box as big as its `robotSize` says, which pushes balls out of its way.
 */
abstract class RobotSimulation<R : Robot>(val type: Class<R>) {
    abstract fun Mechanisms.describe(robot: R)

    internal fun build(robot: Robot, mechanisms: Mechanisms) = mechanisms.describe(type.cast(robot))
}

/**
 * A robot's mechanisms in the simulator, as its [RobotSimulation] describes them, and what the simulated hardware is
 * doing, to describe them with: [angleOf] a servo axis, [positionOf] a servo, [speedOf] a flywheel.
 */
class Mechanisms internal constructor(private val arena: Arena, private val hardware: SimulatedHardwareMap) {
    internal val places = mutableListOf<Place>()
    internal val intakes = mutableListOf<Intake>()
    internal val turntables = mutableListOf<Turntable>()
    internal val shooters = mutableListOf<Shooter>()
    private val sensors = mutableMapOf<String, Sensor>()
    internal val preloads = mutableListOf<Pair<Place, BallKind>>()

    /** Where [axis] really is: where its servo has turned to, on its way to where it was sent */
    fun angleOf(axis: ServoAxis): Angle {
        val servo = hardware.simulated(axis.servo.device) as? SimulatedServo ?: return axis.minAngle
        return axis.minAngle + axis.range * servo.actualPosition() / axis.gearRatio
    }

    /** Where [servo] really is, from 0 to 1: on its way to the position it was sent */
    fun positionOf(servo: PositionServo): Double =
        (hardware.simulated(servo.device) as? SimulatedServo)?.actualPosition() ?: 0.0

    /** How fast [flywheel] really spins: its motors' speed, on average */
    fun speedOf(flywheel: Flywheel): AngularVelocity = flywheel.motors.map { motor ->
        val ticksPerSecond = (hardware.simulated(motor.device) as? SimulatedMotor)?.speedNow() ?: 0.0
        ticksPerSecond / (motor.ticksPerTurn ?: SHOOTER_TICKS_PER_TURN) * 60 / motor.gearRatio
    }.average().rpm

    /** A spot in the robot that holds one ball, the ball sitting [height] above the tiles, at [at] */
    fun place(name: String, height: Distance, at: () -> Point): Place =
        Place(name, arena, height.inCm, at).also { places += it }

    /**
     * A table that turns, like a sorter or a spindexer, around [center], its angle [angle]: [pockets] places at
     * [radius] from the center, evenly apart, the first at the table's angle 0, ball sitting [height] above the tiles.
     * Balls leave it at its exits (see [Turntable.exit]).
     */
    fun turntable(name: String, center: Point, radius: Distance, pockets: Int, height: Distance, angle: () -> Angle): Turntable =
        Turntable(name, this, center, radius.inCm, height, pockets, angle).also { turntables += it }

    /**
     * An intake whose [motor] takes balls in while its power is positive, through a mouth along the robot's side,
     * from [mouth]'s first point to its second: a ball touching the robot there, or [reach] from it, is in. It holds
     * one ball, which goes [into] the place that function gives, once [transit] has passed and it gives one; until
     * then, more balls at the mouth are pushed away. Running backward, the intake pushes its ball back out. [takes]
     * says which balls it takes, like a FLOWER's only with a scoop down.
     */
    fun intake(
        name: String,
        motor: Motor,
        mouth: Pair<Point, Point>,
        transit: Duration = 300.milliseconds,
        reach: Distance = 3.cm,
        takes: (Ball) -> Boolean = { true },
        into: () -> Place?,
    ): Intake = Intake(name, arena, motor, mouth.first, mouth.second, transit.toDouble(DurationUnit.SECONDS), reach.inCm, takes, into)
        .also { intakes += it }

    /**
     * A shooter: balls handed to it, like by a turntable's exit, roll down its lane for [lane], then leave from [at],
     * [height] above the tiles, toward [facing], [elevation] up from level. They leave at a speed in proportion to the
     * [flywheel]'s, as [launches] says, like `3500.rpm to 6.3.meters.perSecond`, and each shot takes [slowdown] of the
     * flywheel's speed.
     */
    fun shooter(
        name: String,
        flywheel: Flywheel,
        at: Point,
        height: Distance,
        facing: Angle,
        elevation: Angle,
        launches: Pair<AngularVelocity, LinearVelocity>,
        slowdown: Double = 0.05,
        lane: Duration = 50.milliseconds,
    ): Shooter = Shooter(
        name, this, arena, flywheel, at, height.inCm, facing.inRadians, elevation.inRadians,
        launches.second.inCmPerSecond / launches.first.inRpm, slowdown, lane.toDouble(DurationUnit.SECONDS),
    ).also { shooters += it }

    /**
     * A distance sensor called [device] in the robot configuration, at [at], [height] above the tiles, looking toward
     * [facing]: it sees the nearest ball that crosses its line of sight at its height, within [range]. A color sensor
     * by that name sees the ball's color too.
     */
    fun distanceSensor(device: String, at: Point, facing: Angle, height: Distance = 10.cm, range: Distance = 100.cm) {
        sensors[device] = Sensor(at.x.inCm, at.y.inCm, facing.inRadians, height.inCm, range.inCm)
    }

    /** Balls of [kind] in [places] at the start of a match, like a season's preloads */
    fun preload(kind: BallKind, places: List<Place>) {
        preloads += places.map { it to kind }
    }

    /**
     * Draws [shapes] on the robot in the field view, as they are at the moment, like a scoop that is down: in the
     * robot's frame, so they move with it, over the mechanisms, under the balls it holds.
     *
     * The mechanisms draw themselves: a turntable its pockets, the first one's spoke and its exits; an intake its mouth,
     * green while it takes balls in and red while it pushes them out; a shooter its barrel, pointing where it shoots,
     * grey while the flywheel stands, orange while it gets up to speed, green at speed; a distance sensor a
     * dot, and its line of sight to the ball it sees.
     */
    fun drawing(shapes: () -> List<FieldShape>) {
        drawings += shapes
    }

    private val drawings = mutableListOf<() -> List<FieldShape>>()

    /** What the field view draws on the robot, in its frame */
    internal fun shapes(motion: SimulatedRobot.Motion): List<FieldShape> =
        turntables.flatMap { it.shapes() } + intakes.flatMap { it.shapes() } + shooters.flatMap { it.shapes() } +
            sensors.flatMap { (device, sensor) -> sensor.shapes(seen(device, motion)?.first) } + drawings.flatMap { it() }

    internal fun slowDown(flywheel: Flywheel, share: Double) {
        for (motor in flywheel.motors) (hardware.simulated(motor.device) as? SimulatedMotor)?.slowDown(share)
    }

    /** What holds balls in the robot by [name] */
    internal fun holder(name: String): Any? = places.firstOrNull { it.name == name } ?: intakes.firstOrNull { it.name == name }

    internal fun step(seconds: Double, motion: SimulatedRobot.Motion) {
        for (table in turntables) table.step(arena.time)
        for (intake in intakes) intake.step(arena.time, motion)
        for (shooter in shooters) shooter.step(arena.time, motion)
    }

    /** Whether an intake takes [ball] in, from where it is now */
    internal fun takeIn(ball: Ball, motion: SimulatedRobot.Motion): Boolean {
        val (u, v) = motion.inRobot(ball.x, ball.y)
        return intakes.any { it.take(ball, u, v, arena.time) }
    }

    /** Puts the balls the robot holds where the robot holds them */
    internal fun layOut(motion: SimulatedRobot.Motion) {
        for (place in places) place.ball?.let { ball ->
            val at = place.at()
            val (x, y) = motion.onField(at.x.inCm, at.y.inCm)
            ball.moveTo(x, y, place.height + ball.kind.radius)
        }
        for (intake in intakes) intake.ball?.let { intake.layOut(it, motion) }
        for (shooter in shooters) shooter.layOut(motion)
    }

    /** The nearest ball sensor [device] sees, and how far, in cm */
    internal fun seen(device: String, motion: SimulatedRobot.Motion): Pair<Double, Ball>? {
        val sensor = sensors[device] ?: return null
        val dx = cos(sensor.facing)
        val dy = sin(sensor.facing)
        var nearest: Pair<Double, Ball>? = null
        for (ball in arena.balls) {
            val r = ball.kind.radius
            if (abs(ball.z - sensor.height) > r) continue
            val (u, v) = motion.inRobot(ball.x, ball.y)
            // Along the line of sight, and across it
            val along = (u - sensor.u) * dx + (v - sensor.v) * dy
            val across = abs(-(u - sensor.u) * dy + (v - sensor.v) * dx)
            if (across > r) continue
            val distance = max(0.0, along - sqrt(r * r - across * across))
            if (along < 0 && distance == 0.0 && hypot(u - sensor.u, v - sensor.v) > r) continue
            if (distance <= sensor.range && (nearest == null || distance < nearest.first)) nearest = distance to ball
        }
        return nearest
    }

    private class Sensor(val u: Double, val v: Double, val facing: Double, val height: Double, val range: Double) {
        /** A dot, and a line to what it sees [distance] away */
        fun shapes(distance: Double?): List<FieldShape> {
            val at = Point(u.cm, v.cm)
            val dot = FieldShape.circle(at, 1.5.cm, fill = Look.SENSOR)
            if (distance == null) return listOf(dot)
            val seen = Point((u + distance * cos(facing)).cm, (v + distance * sin(facing)).cm)
            return listOf(FieldShape.line(at, seen, Look.SENSOR, width = 1.5), dot)
        }
    }

    private companion object {
        /** A goBILDA 6000 RPM motor's encoder, at its output shaft: a flywheel's motor that doesn't say */
        const val SHOOTER_TICKS_PER_TURN = 28.0
    }
}

/** How the field view draws mechanisms */
internal object Look {
    const val PART = "#495057"
    const val STILL = "#868e96"
    const val GOING = "#f08c00"
    const val ON = "#2f9e44"
    const val BACKWARD = "#e03131"
    const val SENSOR = "#1098ad"
}

/** [point] plus [length] cm toward [direction], in radians */
private fun toward(point: Point, direction: Double, length: Double) =
    Point(point.x + (length * cos(direction)).cm, point.y + (length * sin(direction)).cm)

/** A spot in the robot that holds one ball, like a table's pocket: see [Mechanisms.place] */
class Place internal constructor(
    val name: String,
    private val arena: Arena,
    internal val height: Double,
    internal val at: () -> Point,
) {
    /** The ball it holds */
    val ball: Ball? get() = arena.robotBalls[name]

    val isEmpty: Boolean get() = ball == null

    internal fun put(ball: Ball) {
        ball.holder = this
        arena.robotBalls[name] = ball
    }

    internal fun take(): Ball? = arena.robotBalls.remove(name)

    override fun toString() = name
}

/** A table that turns, with pockets: see [Mechanisms.turntable] */
class Turntable internal constructor(
    val name: String,
    mechanisms: Mechanisms,
    private val center: Point,
    private val radius: Double,
    height: Distance,
    count: Int,
    private val angle: () -> Angle,
) {
    private val spacing = 360.0 / count

    /** Its pockets, the first at its angle 0, then counterclockwise */
    val pockets: List<Place> = (0 until count).map { i ->
        mechanisms.place("$name pocket ${i + 1}", height) {
            val degrees = Math.toRadians(angle().inDegrees + spacing * i)
            center + Point((radius * cos(degrees)).cm, (radius * sin(degrees)).cm)
        }
    }

    private class Exit(val at: Double, val into: Shooter, val open: (Ball) -> Boolean)

    private val exits = mutableListOf<Exit>()

    /** The table's angle at the last step, in degrees */
    private var last: Double? = null

    /** The empty pocket whose middle is within [within] of [direction], seen from the table's center; null if none */
    fun emptyFacing(direction: Angle, within: Angle = 10.degrees): Place? {
        val now = angle().inDegrees
        return pockets.indices.firstOrNull { i ->
            pockets[i].isEmpty && abs(((now + spacing * i - direction.inDegrees) % 360 + 540) % 360 - 180) <= within.inDegrees
        }?.let { pockets[it] }
    }

    /**
     * Where balls leave the table for [into]: a pocket's ball turned counterclockwise past [at], seen from the table's
     * center, leaves, if [open] says so for it. Turned clockwise, balls pass, as under a flap.
     */
    fun exit(at: Angle, into: Shooter, open: (Ball) -> Boolean = { true }) {
        exits += Exit(at.inDegrees, into, open)
    }

    internal fun step(time: Double) {
        val now = angle().inDegrees
        val before = last
        last = now
        if (before == null || now <= before) return
        for (i in pockets.indices) {
            val ball = pockets[i].ball ?: continue
            val from = before + spacing * i
            val to = now + spacing * i
            val exit = exits.firstOrNull { exit ->
                // The exit's first angle past where the pocket was, a whole turn on if need be
                val passed = exit.at + 360 * (floor((from - exit.at) / 360) + 1)
                passed <= to && exit.open(ball)
            } ?: continue
            pockets[i].take()
            exit.into.take(ball, time)
        }
    }

    /** Its pockets as rings, which their balls cover, a spoke to the first, as it turns, and a tick at each exit */
    internal fun shapes(): List<FieldShape> {
        val now = angle().inDegrees
        val ring = min(radius * sin(PI / pockets.size) * 0.7, MAX_RING)
        val rings = pockets.indices.map { i ->
            FieldShape.circle(toward(center, Math.toRadians(now + spacing * i), radius), ring.cm, line = Look.PART)
        }
        val spoke = FieldShape.line(center, toward(center, Math.toRadians(now), radius - ring), Look.PART, width = 1.5)
        val ticks = exits.map { exit ->
            val direction = Math.toRadians(exit.at)
            FieldShape.line(toward(center, direction, radius + ring), toward(center, direction, radius + ring + 4), Look.PART, width = 3.0)
        }
        return rings + spoke + ticks
    }

    override fun toString() = name

    private companion object {
        /** The biggest a pocket's ring is drawn, cm */
        const val MAX_RING = 5.0
    }
}

/** An intake: see [Mechanisms.intake] */
class Intake internal constructor(
    val name: String,
    private val arena: Arena,
    private val motor: Motor,
    from: Point,
    to: Point,
    private val transit: Double,
    private val reach: Double,
    private val takes: (Ball) -> Boolean,
    private val into: () -> Place?,
) {
    // The mouth: from one end, along it, and out of the robot, in cm in the robot's frame
    private val fromU = from.x.inCm
    private val fromV = from.y.inCm
    private val length = hypot(to.x.inCm - fromU, to.y.inCm - fromV)
    private val alongU = (to.x.inCm - fromU) / length
    private val alongV = (to.y.inCm - fromV) / length
    private val outU: Double
    private val outV: Double

    init {
        // The side of the mouth away from the robot's center
        val middleU = fromU + alongU * length / 2
        val middleV = fromV + alongV * length / 2
        val sign = if (-alongV * middleU + alongU * middleV >= 0) 1.0 else -1.0
        outU = -alongV * sign
        outV = alongU * sign
    }

    /** When, in the arena's seconds, it took its ball in */
    private var tookAt = 0.0

    /** The ball it took in, on its way or waiting for room */
    val ball: Ball? get() = arena.robotBalls[name]

    private val pulling: Boolean get() = motor.sentPower > RUNNING
    private val pushing: Boolean get() = motor.sentPower < -RUNNING

    /** Takes [ball], at [u], [v] in the robot's frame, in, if it is at the mouth and the intake can take it */
    internal fun take(ball: Ball, u: Double, v: Double, time: Double): Boolean {
        if (!pulling || this.ball != null || !takes(ball)) return false
        val along = (u - fromU) * alongU + (v - fromV) * alongV
        val out = (u - fromU) * outU + (v - fromV) * outV
        val r = ball.kind.radius
        if (along < 0 || along > length || out < -r || out > r + reach) return false
        ball.holder = this
        arena.robotBalls[name] = ball
        tookAt = time
        return true
    }

    internal fun step(time: Double, motion: SimulatedRobot.Motion) {
        val ball = ball ?: return
        if (pushing) {
            pushOut(ball, motion)
        } else if (time - tookAt >= transit) {
            val place = into() ?: return
            arena.robotBalls.remove(name)
            place.put(ball)
        }
    }

    // Back out of the middle of the mouth, rolling away from the robot
    private fun pushOut(ball: Ball, motion: SimulatedRobot.Motion) {
        arena.robotBalls.remove(name)
        ball.holder = null
        val r = ball.kind.radius
        val (x, y) = motion.onField(fromU + alongU * length / 2 + outU * (r + 1), fromV + alongV * length / 2 + outV * (r + 1))
        val (outX, outY) = motion.direction(outU, outV)
        ball.x = x
        ball.y = y
        ball.z = r
        ball.vx = motion.vx + outX * PUSH_OUT_SPEED
        ball.vy = motion.vy + outY * PUSH_OUT_SPEED
        ball.vz = 0.0
        ball.throughRobotUntil = arena.time + Arena.LEAVING_TIME
    }

    // In the middle of the mouth, just inside the robot
    internal fun layOut(ball: Ball, motion: SimulatedRobot.Motion) {
        val r = ball.kind.radius
        val (x, y) = motion.onField(fromU + alongU * length / 2 - outU * r, fromV + alongV * length / 2 - outV * r)
        ball.moveTo(x, y, r)
    }

    /** Its mouth, green while it takes balls in, red while it pushes them out */
    internal fun shapes(): List<FieldShape> {
        val color = when {
            pulling -> Look.ON
            pushing -> Look.BACKWARD
            else -> Look.STILL
        }
        val to = Point((fromU + alongU * length).cm, (fromV + alongV * length).cm)
        return listOf(FieldShape.line(Point(fromU.cm, fromV.cm), to, color, width = 4.0))
    }

    override fun toString() = name

    private companion object {
        /** Power past which a motor runs an intake */
        const val RUNNING = 0.1

        /** How fast it pushes a ball back out, cm/s */
        const val PUSH_OUT_SPEED = 80.0
    }
}

/** A shooter: see [Mechanisms.shooter] */
class Shooter internal constructor(
    val name: String,
    private val mechanisms: Mechanisms,
    private val arena: Arena,
    private val flywheel: Flywheel,
    private val at: Point,
    private val height: Double,
    private val facing: Double,
    private val elevation: Double,
    /** Launch speed per rpm of the flywheel, cm/s */
    private val speedPerRpm: Double,
    private val slowdown: Double,
    private val lane: Double,
) {
    // Balls on their way to the flywheel, with when they leave
    private val waiting = ArrayDeque<Pair<Ball, Double>>()

    /** How many shots it took */
    var shots = 0
        private set

    internal fun take(ball: Ball, time: Double) {
        ball.holder = this
        waiting.addLast(ball to time + lane)
    }

    internal fun step(time: Double, motion: SimulatedRobot.Motion) {
        while (waiting.isNotEmpty() && waiting.first().second <= time) launch(waiting.removeFirst().first, motion)
    }

    private fun launch(ball: Ball, motion: SimulatedRobot.Motion) {
        val speed = max(0.0, mechanisms.speedOf(flywheel).inRpm) * speedPerRpm
        val (x, y) = motion.onField(at.x.inCm, at.y.inCm)
        val (forwardX, forwardY) = motion.direction(cos(facing), sin(facing))
        val level = speed * cos(elevation)
        // With the robot's own speed at the shooter
        val (robotX, robotY) = motion.velocityAt(x, y)
        ball.holder = null
        ball.x = x
        ball.y = y
        ball.z = height
        ball.vx = robotX + forwardX * level
        ball.vy = robotY + forwardY * level
        ball.vz = speed * sin(elevation)
        ball.throughRobotUntil = arena.time + Arena.LEAVING_TIME
        ball.shotBy = name
        ball.miss = null
        ball.missedBy = Double.MAX_VALUE
        mechanisms.slowDown(flywheel, slowdown)
        shots++
    }

    internal fun layOut(motion: SimulatedRobot.Motion) {
        val (x, y) = motion.onField(at.x.inCm, at.y.inCm)
        for ((ball, _) in waiting) ball.moveTo(x, y, height)
    }

    /**
     * Its barrel, its head where balls leave, pointing where they go: grey while the flywheel stands, orange on its way
     * to its target speed, green within the flywheel's `readyWithin` of it
     */
    internal fun shapes(): List<FieldShape> {
        val speed = abs(mechanisms.speedOf(flywheel).inRpm)
        val target = flywheel.target?.inRpm?.let(::abs)
        val color = when {
            speed < STANDING_RPM -> Look.STILL
            target != null && target > 0 && abs(speed - target) <= target * flywheel.readyWithin -> Look.ON
            else -> Look.GOING
        }
        val across = facing + PI / 2
        val tip = toward(at, facing, HEAD)
        val head = FieldShape.polygon(listOf(tip, toward(at, across, HEAD * 0.7), toward(at, across, -HEAD * 0.7)), fill = color)
        val barrel = FieldShape.line(toward(at, facing, -BARREL), at, color, width = 5.0)
        return listOf(barrel, head)
    }

    override fun toString() = name

    private companion object {
        /** Slower than this, its flywheel stands, rpm */
        const val STANDING_RPM = 50.0

        /** How long its barrel is drawn, and its head, cm */
        const val BARREL = 10.0
        const val HEAD = 4.0
    }
}
