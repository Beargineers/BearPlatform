package nl.beargineers.platform.ftc.sim

import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.GraphsPage
import nl.beargineers.platform.geometry.Field
import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.units.Angle
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.LinearVelocity
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.cos
import nl.beargineers.platform.units.inch
import nl.beargineers.platform.units.sin
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * A season's field in the simulator: its [field], and what is on it at the start of a match, set up in [setUp] with
 * the [Arena]'s functions. An object in the season module's `src/sim`, which only the simulator builds:
 * ```
 * object Biobuzz : SimulatedSeason(BiobuzzField) {
 *     val pollen = BallKind("pollen", 7.1.cm, grams = 25.0, color = "#f5c518")
 *
 *     override fun Arena.setUp() {
 *         ball(pollen, Point(170.cm, -170.cm))
 *     }
 * }
 * ```
 * [setUp] runs whenever the field is reset, on a fresh arena: keep what changes during a match, like which way a
 * target is tipped, in objects it creates, not in the season's object.
 */
abstract class SimulatedSeason(val field: Field) {
    abstract fun Arena.setUp()
}

/**
 * A kind of ball the simulator moves around, as big and as heavy as it is, drawn in [color] on the field view:
 * `val pollen = BallKind("pollen", 7.1.cm, grams = 25.0, color = "#f5c518")`
 */
class BallKind(
    val name: String,
    val diameter: Distance,
    /** How heavy it is, in grams */
    val grams: Double,
    /** Its color on the field view, as CSS has it, like `#f5c518` */
    val color: String,
) {
    internal val radius = diameter.inCm / 2

    /**
     * How much the air slows it, in cm/s² per (cm/s)² of its speed: half the air's density times a sphere's drag and
     * its cross-section, over its mass
     */
    internal val drag = 0.5 * AIR_DENSITY * SPHERE_DRAG * PI * (radius / 100).pow(2) / (grams / 1000) / 100

    override fun toString() = name

    private companion object {
        /** kg/m³ */
        const val AIR_DENSITY = 1.2
        const val SPHERE_DRAG = 0.47
    }
}

/**
 * A ball in the simulator: its [kind], where it is, and what holds it, if anything: a place in the robot, a stack like
 * a FLOWER, or a [Container] like a HIVE cell
 */
class Ball internal constructor(val kind: BallKind) {
    // Where its center is on the field, and how high, in cm; how it moves, in cm/s
    internal var x = 0.0
    internal var y = 0.0
    internal var z = 0.0
    internal var vx = 0.0
    internal var vy = 0.0
    internal var vz = 0.0

    /** What holds it: a place, intake or shooter of the robot, a stack or a container; null while it is free */
    internal var holder: Any? = null

    /** Until when, in the arena's seconds, the robot's body lets it through: it is leaving the robot through its side */
    internal var throughRobotUntil = 0.0

    /** The shooter that shot it, until the arena reports where the shot went */
    internal var shotBy: String? = null

    /** How the shot missed the nearest opening it passed, and by how many cm */
    internal var miss: String? = null
    internal var missedBy = Double.MAX_VALUE

    /** Where it is on the field */
    val position: Point get() = Point(x.cm, y.cm)

    /** How high its center is above the tiles */
    val height: Distance get() = z.cm

    /** Whether it is at the bottom of a stack, like a FLOWER's, where taking it lets the next one down */
    val isStacked: Boolean get() = holder is BallStack

    /** Whether nothing holds it: it is on the tiles or in the air */
    val isFree: Boolean get() = holder == null

    internal fun moveTo(x: Double, y: Double, z: Double) {
        this.x = x
        this.y = y
        this.z = z
        vx = 0.0
        vy = 0.0
        vz = 0.0
    }

    override fun toString() = String.format(Locale.US, "%s at (%.1f, %.1f), %.1f cm high", kind, x, y, z)
}

/** A point above the field: [point] on it, [height] above the tiles */
data class Spot(val point: Point, val height: Distance)

/**
 * Where balls get into a [Container]: a [width] by [tall] rectangle around [center], facing [facing] on the field and
 * tilted up by [tilt]: 0° stands upright, facing sideways; 90° lies flat, facing up. A ball that passes through it
 * from the side it faces lands in the container.
 *
 * With a [depth], the container is a box that deep behind its opening, open only there: balls that miss the opening
 * bounce off the box's outside, as off a HIVE cell's walls.
 */
class Opening(
    val center: Spot,
    val facing: Angle,
    val tilt: Angle,
    val width: Distance,
    val tall: Distance,
    val depth: Distance? = null,
) {
    // Unit vectors: out of the opening; across it, level, to the right of someone looking into it; and up it
    private val nx = cos(tilt) * cos(facing)
    private val ny = cos(tilt) * sin(facing)
    private val nz = sin(tilt)
    private val wx = -sin(facing)
    private val wy = cos(facing)
    private val hx = -sin(tilt) * cos(facing)
    private val hy = -sin(tilt) * sin(facing)
    private val hz = cos(tilt)
    private val cx = center.point.x.inCm
    private val cy = center.point.y.inCm
    private val cz = center.height.inCm

    /** How far a point is out of the opening's plane, on the side it faces; negative behind it */
    internal fun outside(x: Double, y: Double, z: Double) = (x - cx) * nx + (y - cy) * ny + (z - cz) * nz

    /** A point from the opening's center: out of it, across it, and up it */
    internal fun local(x: Double, y: Double, z: Double): Triple<Double, Double, Double> {
        val dx = x - cx
        val dy = y - cy
        val dz = z - cz
        return Triple(dx * nx + dy * ny + dz * nz, dx * wx + dy * wy, dx * hx + dy * hy + dz * hz)
    }

    /** A direction given out of the opening, across it and up it, on the field */
    internal fun direction(out: Double, across: Double, up: Double): Triple<Double, Double, Double> =
        Triple(out * nx + across * wx + up * hx, out * ny + across * wy + up * hy, out * nz + up * hz)

    /** Whether a point in the opening's plane is within it */
    internal fun within(x: Double, y: Double, z: Double): Boolean {
        val across = (x - cx) * wx + (y - cy) * wy
        val up = (x - cx) * hx + (y - cy) * hy + (z - cz) * hz
        return abs(across) <= width.inCm / 2 && abs(up) <= tall.inCm / 2
    }
}

/**
 * Something on the field that holds balls, like a HIVE cell: balls get in through its [opening], or are put in with
 * [add], and lie at its spots, the first ball at the first spot; more than it has spots lie at the last one. What it
 * does with them, like tipping, is the season's: [onCatch] tells it each ball that got in.
 */
class Container internal constructor(val name: String, private val arena: Arena, opening: Opening?, private val spots: List<Spot>) {
    init {
        require(spots.isNotEmpty()) { "Container $name needs a spot to hold balls at" }
    }

    /** Where balls get in; none takes none in, like a HIVE cell that is down or swinging over */
    var opening: Opening? = opening

    /**
     * Where its walls are: the box behind this opening, as deep as it says, open only there. Balls that don't come in
     * through the opening bounce off it. It can stay put while [opening] is none, like a HIVE cell's while it tips.
     */
    var walls: Opening? = opening

    private val held = mutableListOf<Ball>()

    /** The balls it holds, the first in first */
    val balls: List<Ball> get() = held.toList()

    /** What it holds, in grams */
    val grams: Double get() = held.sumOf { it.kind.grams }

    /** Told each ball that got in through the opening, once it is in [balls] */
    var onCatch: (Ball) -> Unit = {}

    /** Puts a ball of [kind] in, as at the start of a match */
    fun add(kind: BallKind): Ball = arena.newBall(kind).also { hold(it) }

    /**
     * Lets all its balls go, from [from], flying off toward [toward] at [speed], a little apart: like balls falling out
     * of a HIVE cell as it tips over
     */
    fun releaseAll(from: Spot, toward: Angle, speed: LinearVelocity) {
        val leaving = held.toList()
        held.clear()
        leaving.forEachIndexed { i, ball ->
            // Spread across the way they go, so they don't land on each other, and some faster than others
            val across = (i - (leaving.size - 1) / 2.0) * ball.kind.radius * 2.2
            val share = 1 - 0.25 * (i % 3)
            ball.holder = null
            ball.x = from.point.x.inCm - sin(toward) * across
            ball.y = from.point.y.inCm + cos(toward) * across
            ball.z = from.height.inCm
            ball.vx = cos(toward) * speed.inCmPerSecond * share
            ball.vy = sin(toward) * speed.inCmPerSecond * share
            ball.vz = 0.0
        }
    }

    internal fun catch(ball: Ball) {
        hold(ball)
        onCatch(ball)
    }

    private fun hold(ball: Ball) {
        ball.holder = this
        held += ball
        layOut()
    }

    internal fun layOut() {
        held.forEachIndexed { i, ball ->
            val spot = spots[min(i, spots.size - 1)]
            ball.moveTo(spot.point.x.inCm, spot.point.y.inCm, spot.height.inCm)
        }
    }

    override fun toString() = name
}

/**
 * Balls stacked over a spot on the tiles, like a FLOWER's pollen: only the bottom one can be taken, by a robot's
 * intake, and the next drops into its place a moment later. Robots and balls bump into the stack as into an obstacle
 * of its radius.
 */
class BallStack internal constructor(val at: Point, val radius: Distance, private val drop: Duration) {
    private val stacked = ArrayDeque<Ball>()

    /** When the bottom ball was taken, in the arena's seconds; null while it is there */
    private var bottomTakenAt: Double? = null

    /** How many balls it holds */
    val count: Int get() = stacked.size

    internal fun push(ball: Ball) {
        ball.holder = this
        stacked.addLast(ball)
        layOut()
    }

    /** The ball at the bottom, where it can be taken; null while the next one drops */
    internal val bottom: Ball? get() = if (bottomTakenAt == null) stacked.firstOrNull() else null

    /** [bottom] was taken at [time] */
    internal fun taken(ball: Ball, time: Double) {
        stacked.remove(ball)
        bottomTakenAt = time
    }

    internal fun step(time: Double) {
        val taken = bottomTakenAt ?: return
        if (time - taken >= drop.toDouble(DurationUnit.SECONDS)) {
            bottomTakenAt = null
            layOut()
        }
    }

    private fun layOut() {
        var z = 0.0
        for (ball in stacked) {
            ball.moveTo(at.x.inCm, at.y.inCm, z + ball.kind.radius)
            z += 2 * ball.kind.radius
        }
    }
}

/** Where a point of a shape goes on the field, in cm: as it is for the field's shapes, by the robot's pose for its own */
internal typealias Placing = (x: Double, y: Double) -> Pair<Double, Double>

/**
 * Something drawn on the field view, like a zone or a field element: see [Arena.draw]. A robot's own shapes are in its
 * frame, and move with it: see [Mechanisms.drawing]. Colors as CSS has them, like `#e03131` or
 * `rgba(224, 49, 49, 0.2)`.
 */
class FieldShape private constructor(private val write: (Placing) -> String) {
    /** As JSON for the field view, where it is on the field */
    internal val json: String get() = write { x, y -> x to y }

    /** As JSON for the field view, its points placed by [place] */
    internal fun json(place: Placing): String = write(place)

    companion object {
        /** A shape with corners at [points], filled with [fill] and outlined in [line], dashed or not */
        fun polygon(points: List<Point>, fill: String? = null, line: String? = null, dashed: Boolean = false) = FieldShape { place ->
            "{\"k\":\"poly\",\"p\":[" + points.joinToString(",") { at(place, it) } + "]" + colors(fill, line) + ",\"d\":$dashed}"
        }

        /** A circle around [center] */
        fun circle(center: Point, radius: Distance, fill: String? = null, line: String? = null, dashed: Boolean = false) = FieldShape { place ->
            val (x, y) = place(center.x.inCm, center.y.inCm)
            "{\"k\":\"circle\",\"x\":${tenths(x)},\"y\":${tenths(y)},\"r\":${tenths(radius.inCm)}" + colors(fill, line) + ",\"d\":$dashed}"
        }

        /** A line from [from] to [to], [width] pixels wide */
        fun line(from: Point, to: Point, color: String, width: Double = 2.0) = FieldShape { place ->
            "{\"k\":\"poly\",\"p\":[${at(place, from)},${at(place, to)}]" + colors(null, color) + ",\"w\":$width,\"open\":true}"
        }

        /** [text] at [at] */
        fun label(at: Point, text: String, color: String = "#868e96") = FieldShape { place ->
            val (x, y) = place(at.x.inCm, at.y.inCm)
            "{\"k\":\"text\",\"x\":${tenths(x)},\"y\":${tenths(y)},\"t\":${GraphsPage.json(text)},\"c\":${GraphsPage.json(color)}}"
        }

        private fun at(place: Placing, point: Point): String {
            val (x, y) = place(point.x.inCm, point.y.inCm)
            return "[${tenths(x)},${tenths(y)}]"
        }

        private fun colors(fill: String?, line: String?) =
            ",\"f\":" + (fill?.let(GraphsPage::json) ?: "null") + ",\"s\":" + (line?.let(GraphsPage::json) ?: "null")

        private fun tenths(cm: Double) = String.format(Locale.US, "%.1f", cm)
    }
}

/**
 * The field in the simulator, and what moves on it besides the robot: balls on the tiles and in the air, the field's
 * elements, and the robot's mechanisms (see [RobotSimulation]). A [SimulatedSeason] sets it up with the functions here.
 *
 * Balls roll on the tiles until the tiles stop them, fly with gravity and the air slowing them, bounce off the
 * walls, obstacles and each other, and get pushed by the robot, except into an intake that takes them in. Positions
 * are on the field, as the season's field has them.
 */
class Arena internal constructor(private val robot: SimulatedRobot) {
    internal val balls = mutableListOf<Ball>()
    internal val obstacles = mutableListOf<Obstacle>()
    private val stacks = mutableListOf<BallStack>()
    private val containers = mutableListOf<Container>()
    private val shapes = mutableListOf<FieldShape>()
    private val drawings = mutableListOf<() -> List<FieldShape>>()
    private val timers = mutableListOf<Pair<Double, () -> Unit>>()
    private var statusText: (() -> String)? = null

    /** The season whose field this is; none has an empty field */
    internal var season: SimulatedSeason? = null

    /** How robots of each type handle balls */
    internal var simulations: List<RobotSimulation<*>> = emptyList()

    /** The attached robot's mechanisms, if its type has a [RobotSimulation] */
    internal var mechanisms: Mechanisms? = null
        private set

    /** Balls the robot holds, by the name of what holds them, so the next opmode's robot holds them too */
    internal val robotBalls = mutableMapOf<String, Ball>()

    /** Whether the robot's preloads are still to be put in, after the field was reset */
    private var preloadPending = true

    /** Seconds since the field was set up */
    var time = 0.0
        private set

    /** Told where each shot went: into a container, against one, or onto the tiles, and how it missed an opening */
    internal var onShot: (String) -> Unit = {}

    /** Where the last shot went */
    internal var lastShot: String? = null
        private set

    /**
     * What robots and balls bump into, [top] cm high: everything within [radius] of the line from ([x], [y]) to
     * ([toX], [toY]), or of the point ([x], [y]) for a circle
     */
    internal class Obstacle(
        val x: Double,
        val y: Double,
        val radius: Double,
        val top: Double,
        val toX: Double = x,
        val toY: Double = y,
    ) {
        val isCircle: Boolean get() = toX == x && toY == y

        /** The point of its line nearest to ([pointX], [pointY]); its center, for a circle */
        fun nearestTo(pointX: Double, pointY: Double): Pair<Double, Double> = at(along(pointX, pointY))

        /** Its line's point [share] of the way from its start to its end */
        fun at(share: Double): Pair<Double, Double> = Pair(x + (toX - x) * share, y + (toY - y) * share)

        private fun along(pointX: Double, pointY: Double): Double {
            val dx = toX - x
            val dy = toY - y
            val lengthSquared = dx * dx + dy * dy
            if (lengthSquared == 0.0) return 0.0
            return (((pointX - x) * dx + (pointY - y) * dy) / lengthSquared).coerceIn(0.0, 1.0)
        }
    }

    /** A ball of [kind] on the tiles at [at], or in the air [height] above them */
    fun ball(kind: BallKind, at: Point, height: Distance? = null): Ball = newBall(kind).apply {
        x = at.x.inCm
        y = at.y.inCm
        z = height?.inCm ?: kind.radius
    }

    /** Something robots and balls bump into: a circle of [radius] around [at], [height] high */
    fun obstacle(at: Point, radius: Distance, height: Distance = 100.cm) {
        obstacles += Obstacle(at.x.inCm, at.y.inCm, radius.inCm, height.inCm)
    }

    /**
     * Something robots and balls bump into along a line, like a field element's side: from [from] to [to], [thickness]
     * thick, [height] high. It isn't drawn: draw it with the field's other shapes.
     */
    fun wall(from: Point, to: Point, thickness: Distance = 5.cm, height: Distance = 100.cm) {
        obstacles += Obstacle(from.x.inCm, from.y.inCm, thickness.inCm / 2, height.inCm, to.x.inCm, to.y.inCm)
    }

    /**
     * [balls] stacked over [at], the first at the bottom, like a FLOWER's pollen: an obstacle of [radius] whose bottom
     * ball a robot's intake can take, the next dropping in [drop] later
     */
    fun stack(at: Point, radius: Distance, balls: List<BallKind>, drop: Duration = 300.milliseconds): BallStack {
        val stack = BallStack(at, radius, drop)
        for (kind in balls) stack.push(newBall(kind))
        stacks += stack
        obstacle(at, radius)
        return stack
    }

    /** Something that holds balls at [spots], taking in those through its [opening], like a HIVE cell */
    fun container(name: String, opening: Opening?, spots: List<Spot>): Container =
        Container(name, this, opening, spots).also { containers += it }

    /** [shapes] drawn on the field view, under everything else */
    fun draw(vararg shapes: FieldShape) {
        this.shapes += shapes
    }

    /** Shapes drawn on the field view as they are at the moment, like a HIVE tipped one way or the other */
    fun drawing(shapes: () -> List<FieldShape>) {
        drawings += shapes
    }

    /** Runs [action] [delay] from now, as the field's time goes */
    fun after(delay: Duration, action: () -> Unit) {
        timers += (time + delay.toDouble(DurationUnit.SECONDS)) to action
    }

    /** What the Driver Station page shows about the field, like the score */
    fun status(text: () -> String) {
        statusText = text
    }

    internal fun newBall(kind: BallKind): Ball = Ball(kind).also { balls += it }

    /** Back to the start of a match: the season's field as it sets it up, and the robot's preloads in it */
    internal fun reset() {
        balls.clear()
        obstacles.clear()
        stacks.clear()
        containers.clear()
        shapes.clear()
        drawings.clear()
        timers.clear()
        statusText = null
        lastShot = null
        robotBalls.clear()
        time = 0.0
        season?.run { setUp() }
        preloadPending = true
        mechanisms?.let(::preload)
    }

    /** [robot]'s mechanisms handle balls from now on, by its type's [RobotSimulation]; it holds what the last one held */
    internal fun attach(robot: Robot, hardware: SimulatedHardwareMap) {
        val simulation = simulations.firstOrNull { it.type.isInstance(robot) }
        val mechanisms = simulation?.let { Mechanisms(this, hardware).also { mechanisms -> it.build(robot, mechanisms) } }
        this.mechanisms = mechanisms
        // What the robot held goes where the same names hold it; what nothing holds now drops next to the robot
        val motion = this.robot.motion()
        for ((name, ball) in robotBalls.entries.toList()) {
            val holder = mechanisms?.holder(name)
            if (holder != null) {
                ball.holder = holder
            } else {
                robotBalls.remove(name)
                drop(ball, motion)
            }
        }
        if (mechanisms != null) preload(mechanisms)
    }

    private fun preload(mechanisms: Mechanisms) {
        if (!preloadPending) return
        preloadPending = false
        for ((place, kind) in mechanisms.preloads) {
            if (place.isEmpty) place.put(newBall(kind))
        }
        mechanisms.layOut(robot.motion())
    }

    // A ball the robot no longer holds: on the tiles beside it
    private fun drop(ball: Ball, motion: SimulatedRobot.Motion) {
        ball.holder = null
        ball.z = ball.kind.radius
        ball.vx = motion.vx
        ball.vy = motion.vy
        ball.vz = 0.0
        ball.throughRobotUntil = time + LEAVING_TIME
    }

    /** Moves everything on by [seconds], with the robot as it moves now */
    internal fun step(seconds: Double) {
        time += seconds
        runTimers()
        val motion = robot.motion()
        mechanisms?.step(seconds, motion)
        for (stack in stacks) {
            stack.step(time)
            val bottom = stack.bottom ?: continue
            if (mechanisms?.takeIn(bottom, motion) == true) stack.taken(bottom, time)
        }
        for (ball in balls) if (ball.holder == null) move(ball, seconds, motion)
        collide()
        mechanisms?.layOut(motion)
    }

    private fun runTimers() {
        if (timers.none { it.first <= time }) return
        val due = timers.filter { it.first <= time }
        timers.removeAll(due)
        for ((_, action) in due) action()
    }

    private val halfField: Double get() = ((Config.field ?: season?.field)?.halfSize ?: DEFAULT_HALF_FIELD).inCm

    private fun move(ball: Ball, dt: Double, motion: SimulatedRobot.Motion) {
        val r = ball.kind.radius
        val fromX = ball.x
        val fromY = ball.y
        val fromZ = ball.z
        if (ball.z > r + AT_REST || ball.vz != 0.0) {
            // In the air, or on its way down to the tiles from just above them: gravity and the air slow it
            val speed = sqrt(ball.vx * ball.vx + ball.vy * ball.vy + ball.vz * ball.vz)
            val drag = ball.kind.drag * speed
            ball.vx -= drag * ball.vx * dt
            ball.vy -= drag * ball.vy * dt
            ball.vz -= (GRAVITY + drag * ball.vz) * dt
            ball.x += ball.vx * dt
            ball.y += ball.vy * dt
            ball.z += ball.vz * dt
            if (ball.z <= r) {
                ball.z = r
                reportShot(ball, String.format(Locale.US, "landed at (%.0f, %.0f)", ball.x, ball.y))
                if (ball.vz < -BOUNCING_SPEED) {
                    ball.vz = -ball.vz * FLOOR_BOUNCE
                    ball.vx *= FLOOR_GRIP
                    ball.vy *= FLOOR_GRIP
                } else {
                    ball.vz = 0.0
                }
            }
        } else {
            // On the tiles: rolling until they stop it
            val speed = hypot(ball.vx, ball.vy)
            if (speed > 0) {
                val slower = speed - ROLLING_SLOWDOWN * dt
                if (slower < AT_REST) {
                    ball.vx = 0.0
                    ball.vy = 0.0
                } else {
                    ball.vx *= slower / speed
                    ball.vy *= slower / speed
                }
            }
            ball.x += ball.vx * dt
            ball.y += ball.vy * dt
        }

        // Through a container's opening from outside: in it. Past it, a shot missed it.
        for (container in containers) {
            val opening = container.opening ?: continue
            if (opening.outside(fromX, fromY, fromZ) > 0 && opening.outside(ball.x, ball.y, ball.z) <= 0) {
                if (opening.within(ball.x, ball.y, ball.z)) {
                    ball.miss = null
                    reportShot(ball, "into the $container")
                    container.catch(ball)
                    return
                }
                if (ball.shotBy != null) noteMiss(ball, container, opening)
            }
        }
        for (container in containers) {
            val walls = container.walls ?: continue
            if (bounceOffWalls(ball, walls)) reportShot(ball, "hit the outside of the $container")
        }

        val wall = halfField
        if (ball.x > wall - r) bounceOffWall(ball, wall - r, 1.0, 0.0)
        if (ball.x < -wall + r) bounceOffWall(ball, -wall + r, -1.0, 0.0)
        if (ball.y > wall - r) bounceOffWall(ball, wall - r, 0.0, 1.0)
        if (ball.y < -wall + r) bounceOffWall(ball, -wall + r, 0.0, -1.0)

        for (obstacle in obstacles) {
            if (ball.z - r > obstacle.top) continue
            val (nearX, nearY) = obstacle.nearestTo(ball.x, ball.y)
            val dx = ball.x - nearX
            val dy = ball.y - nearY
            val distance = hypot(dx, dy)
            val least = obstacle.radius + r
            if (distance >= least || distance == 0.0) continue
            val nx = dx / distance
            val ny = dy / distance
            ball.x = nearX + nx * least
            ball.y = nearY + ny * least
            val into = ball.vx * nx + ball.vy * ny
            if (into < 0) {
                ball.vx -= (1 + WALL_BOUNCE) * into * nx
                ball.vy -= (1 + WALL_BOUNCE) * into * ny
            }
        }

        if (ball.z - r < ROBOT_HEIGHT && time >= ball.throughRobotUntil) {
            if (mechanisms?.takeIn(ball, motion) != true) pushedByRobot(ball, motion)
        }
    }

    // Off a container's walls: the box behind its opening, open there
    private fun bounceOffWalls(ball: Ball, walls: Opening): Boolean {
        val depth = walls.depth?.inCm ?: return false
        val r = ball.kind.radius
        val halfWidth = walls.width.inCm / 2
        val halfTall = walls.tall.inCm / 2
        val (out, across, up) = walls.local(ball.x, ball.y, ball.z)
        if (out > r || out < -depth - r || abs(across) > halfWidth + r || abs(up) > halfTall + r) return false
        // In front of the opening, on its way in
        if (out > 0 && abs(across) <= halfWidth && abs(up) <= halfTall) return false
        val nearOut = out.coerceIn(-depth, 0.0)
        val nearAcross = across.coerceIn(-halfWidth, halfWidth)
        val nearUp = up.coerceIn(-halfTall, halfTall)
        val (normal, push) = if (nearOut == out && nearAcross == across && nearUp == up) {
            // Inside without coming in through the opening, like let go of: out through the opening
            Triple(1.0, 0.0, 0.0) to (r - out)
        } else {
            val distance = sqrt((out - nearOut).pow(2) + (across - nearAcross).pow(2) + (up - nearUp).pow(2))
            if (distance >= r) return false
            Triple((out - nearOut) / distance, (across - nearAcross) / distance, (up - nearUp) / distance) to (r - distance)
        }
        val (nx, ny, nz) = walls.direction(normal.first, normal.second, normal.third)
        ball.x += nx * push
        ball.y += ny * push
        ball.z += nz * push
        val into = ball.vx * nx + ball.vy * ny + ball.vz * nz
        if (into < 0) {
            ball.vx -= (1 + WALL_BOUNCE) * into * nx
            ball.vy -= (1 + WALL_BOUNCE) * into * ny
            ball.vz -= (1 + WALL_BOUNCE) * into * nz
        }
        return true
    }

    // A shot passed [opening]'s plane beside it: how far, if nearer than any opening it passed before
    private fun noteMiss(ball: Ball, container: Container, opening: Opening) {
        val (_, across, up) = opening.local(ball.x, ball.y, ball.z)
        val beside = abs(across) - opening.width.inCm / 2
        val over = abs(up) - opening.tall.inCm / 2
        val by = max(beside, over)
        if (by > NEAR_MISS || by >= ball.missedBy) return
        ball.missedBy = by
        val where = when {
            over >= beside -> if (up > 0) "over" else "under"
            // As the shooter sees the opening
            across > 0 -> "right of"
            else -> "left of"
        }
        ball.miss = String.format(Locale.US, "%.0f cm %s the %s's opening", by, where, container)
    }

    // Where a shot went, the first time it goes somewhere
    private fun reportShot(ball: Ball, what: String) {
        val shooter = ball.shotBy ?: return
        ball.shotBy = null
        val text = "$shooter: ${ball.kind} $what" + (ball.miss?.let { ", $it" } ?: "")
        ball.miss = null
        ball.missedBy = Double.MAX_VALUE
        lastShot = text
        onShot(text)
    }

    // Off a wall whose normal, out of the field, is (nx, ny): back in, slower
    private fun bounceOffWall(ball: Ball, at: Double, nx: Double, ny: Double) {
        if (nx != 0.0) ball.x = at else ball.y = at
        val out = ball.vx * nx + ball.vy * ny
        if (out > 0) {
            ball.vx -= (1 + WALL_BOUNCE) * out * nx
            ball.vy -= (1 + WALL_BOUNCE) * out * ny
        }
    }

    // Out of the robot's way: out of its body, at least as fast as its side moves there
    private fun pushedByRobot(ball: Ball, motion: SimulatedRobot.Motion) {
        val r = ball.kind.radius
        val a = robot.halfLength
        val b = robot.halfWidth
        val cos = kotlin.math.cos(motion.heading)
        val sin = kotlin.math.sin(motion.heading)
        val dx = ball.x - motion.x
        val dy = ball.y - motion.y
        // In the robot's frame: forward and to its left
        val u = dx * cos + dy * sin
        val v = -dx * sin + dy * cos
        if (abs(u) >= a + r || abs(v) >= b + r) return
        val cu = u.coerceIn(-a, a)
        val cv = v.coerceIn(-b, b)
        val nu: Double
        val nv: Double
        val depth: Double
        if (cu == u && cv == v) {
            // Its center is inside: out the nearest side
            val sides = listOf(a - u to (1.0 to 0.0), a + u to (-1.0 to 0.0), b - v to (0.0 to 1.0), b + v to (0.0 to -1.0))
            val (gap, normal) = sides.minBy { it.first }
            nu = normal.first
            nv = normal.second
            depth = gap + r
        } else {
            val du = u - cu
            val dv = v - cv
            val distance = hypot(du, dv)
            if (distance >= r) return
            nu = du / distance
            nv = dv / distance
            depth = r - distance
        }
        val nx = nu * cos - nv * sin
        val ny = nu * sin + nv * cos
        ball.x += nx * depth
        ball.y += ny * depth
        // The robot's side where it touches the ball: its own speed and its turning
        val touchX = motion.x + cu * cos - cv * sin
        val touchY = motion.y + cu * sin + cv * cos
        val sideX = motion.vx - motion.turning * (touchY - motion.y)
        val sideY = motion.vy + motion.turning * (touchX - motion.x)
        val side = sideX * nx + sideY * ny
        val closing = ball.vx * nx + ball.vy * ny - side
        if (closing < 0) {
            ball.vx -= (1 + PUSH_BOUNCE) * closing * nx
            ball.vy -= (1 + PUSH_BOUNCE) * closing * ny
        }
    }

    // Free balls bounce off each other
    private fun collide() {
        val free = balls.filter { it.holder == null }
        for (i in free.indices) {
            val one = free[i]
            for (j in i + 1 until free.size) {
                val other = free[j]
                val least = one.kind.radius + other.kind.radius
                val dx = other.x - one.x
                if (dx > least || dx < -least) continue
                val dy = other.y - one.y
                if (dy > least || dy < -least) continue
                val dz = other.z - one.z
                val distanceSquared = dx * dx + dy * dy + dz * dz
                if (distanceSquared >= least * least || distanceSquared == 0.0) continue
                val distance = sqrt(distanceSquared)
                val nx = dx / distance
                val ny = dy / distance
                val nz = dz / distance
                val oneShare = other.kind.grams / (one.kind.grams + other.kind.grams)
                val overlap = least - distance
                one.x -= nx * overlap * oneShare
                one.y -= ny * overlap * oneShare
                other.x += nx * overlap * (1 - oneShare)
                other.y += ny * overlap * (1 - oneShare)
                if (nz != 0.0) {
                    // Only the one higher up moves up: the tiles hold the other
                    if (dz > 0) other.z += nz * overlap else one.z -= nz * overlap
                }
                val closing = (other.vx - one.vx) * nx + (other.vy - one.vy) * ny + (other.vz - one.vz) * nz
                if (closing < 0) {
                    val impulse = -(1 + BALL_BOUNCE) * closing / (1 / one.kind.grams + 1 / other.kind.grams)
                    one.vx -= impulse / one.kind.grams * nx
                    one.vy -= impulse / one.kind.grams * ny
                    one.vz -= impulse / one.kind.grams * nz
                    other.vx += impulse / other.kind.grams * nx
                    other.vy += impulse / other.kind.grams * ny
                    other.vz += impulse / other.kind.grams * nz
                }
            }
        }
        // Pushed into the tiles by a ball on top: back on them
        for (ball in free) if (ball.z < ball.kind.radius) ball.z = ball.kind.radius
    }

    /**
     * How far a distance sensor called [device] sees a ball, in cm, ignoring heights: the nearest along its line of
     * sight, in the robot or on the field; null when none is in range, or no such sensor is on the robot
     */
    internal fun distanceSeen(device: String): Double? = mechanisms?.seen(device, robot.motion())?.first

    /** The ball a sensor called [device] sees, if any */
    internal fun ballSeen(device: String): Ball? = mechanisms?.seen(device, robot.motion())?.second

    /**
     * The field view's drawing of the field: its shapes, the balls, and where the simulated robot really is, with what
     * its mechanisms draw on it, placed on the field
     */
    internal fun sceneJson(): String = buildString {
        val motion = robot.motion()
        append("{\"shapes\":[")
        (shapes + drawings.flatMap { it() }).joinTo(this, ",") { it.json }
        append("],\"balls\":[")
        balls.joinTo(this, ",") { ball ->
            // Free, in the robot, or held by the field, like in a stack or a container
            val where = when (ball.holder) {
                null -> 0
                is Place, is Intake, is Shooter -> 1
                else -> 2
            }
            String.format(Locale.US, "[%.1f,%.1f,%.2f,%s,%.1f,%d]", ball.x, ball.y, ball.kind.radius, GraphsPage.json(ball.kind.color), ball.z, where)
        }
        append("],\"robot\":")
        append(String.format(Locale.US, "{\"x\":%.1f,\"y\":%.1f,\"h\":%.1f,\"length\":%.1f,\"width\":%.1f",
            motion.x, motion.y, Math.toDegrees(motion.heading), 2 * robot.halfLength, 2 * robot.halfWidth))
        append(",\"shapes\":[")
        mechanisms?.shapes(motion).orEmpty().joinTo(this, ",") { it.json(motion::onField) }
        append("]}}")
    }

    /** What the season says about the field, like the score */
    internal fun status(): String? = statusText?.invoke()

    internal companion object {
        const val GRAVITY = 981.0

        /** Below this, in cm or cm/s, a ball rests */
        const val AT_REST = 0.05

        /** How much the tiles slow a rolling ball, cm/s²: from 1 m/s, it rolls about 1.2 m */
        const val ROLLING_SLOWDOWN = 40.0

        /** Landing faster than this, cm/s, a ball bounces */
        const val BOUNCING_SPEED = 60.0
        const val FLOOR_BOUNCE = 0.35

        /** The share of its speed along the tiles a bouncing ball keeps */
        const val FLOOR_GRIP = 0.8
        const val WALL_BOUNCE = 0.4
        const val BALL_BOUNCE = 0.5

        /** How much faster than the robot's side a ball it pushes rolls away */
        const val PUSH_BOUNCE = 0.3

        /** How high a robot is, for the balls it pushes: above, they pass over it */
        const val ROBOT_HEIGHT = 35.0

        /** How long a ball that leaves the robot through its side has to get clear of it, s */
        const val LEAVING_TIME = 0.3

        /** A shot passing an opening farther than this, in cm, didn't miss it: it went elsewhere */
        const val NEAR_MISS = 60.0

        val DEFAULT_HALF_FIELD = 72.inch
    }
}
