package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotorSimple.Direction
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.config.ConfigScope
import nl.beargineers.platform.config.config
import nl.beargineers.platform.config.optionalConfig
import nl.beargineers.platform.control.PidfGains
import nl.beargineers.platform.runtime.waitUntil
import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.rpm
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A wheel that spins at a speed, like a shooter's, as a part of [parent]. Driven by one motor:
 * `val nectar = Flywheel(this, "nectar", device = "nectarShooter", ticksPerTurn = 28.0)`; by more, each with the way
 * it turns to spin the wheel forward: `Flywheel(this, "shooter", ticksPerTurn = 28.0, motors = mapOf("fly1" to
 * Direction.REVERSE, "fly2" to Direction.FORWARD))`.
 *
 * Every motor needs its encoder plugged in: the hub holds each one at the [target] speed itself (see
 * [Motor.targetVelocity]), so they share the work, also when a shot takes speed away, and the robot only sends a new
 * target when it changes. The wheel's speed is what their encoders measure, on average. Tune the hub's gains as
 * `<name>.hubVelocityGains`, for all its motors. With no target it coasts.
 *
 * ```
 * shooter.target = speeds[robot.distanceToGoal]   // a SpeedTable from config
 * shooter.awaitReady()
 * ```
 *
 * For a burst, with a feeder pushing balls in as long as the wheel is ready, [shooting] reads the speed every tick,
 * so a ball's dip ends [isReady] as soon as the hub's measurement shows it:
 * ```
 * shooter.shooting {
 *     while (balls > 0) {
 *         feeder.power = if (shooter.isReady) 1.0 else 0.0
 *         nextTick()
 *     }
 * }
 * ```
 *
 * Its settings are config settings (`nectar.readyWithin = 0.02`); the constructor arguments are the defaults.
 */
class Flywheel private constructor(
    parent: Component,
    name: String,
    ticksPerTurn: Double,
    gearRatio: Double,
    // Each motor's name as a part, its name in the robot configuration, and its direction
    motorSpecs: List<Triple<String, String, Direction>>,
) : Component(parent, name) {
    /** A wheel driven by one motor, a part called `motor`: its settings are `<name>.motor.<setting>` */
    constructor(
        parent: Component,
        name: String,
        /** Name of the motor in the robot configuration, if it differs from [name] */
        device: String = name,
        /** Encoder ticks per turn of the motor's output shaft: 28 for a goBILDA 6000 RPM */
        ticksPerTurn: Double,
        direction: Direction = Direction.FORWARD,
        /** Turns of the motor per turn of the wheel, for belts or gears between them */
        gearRatio: Double = 1.0,
    ) : this(parent, name, ticksPerTurn, gearRatio, listOf(Triple("motor", device, direction)))

    /** A wheel driven by several motors, each a part called by its name in the robot configuration */
    constructor(
        parent: Component,
        name: String,
        /** Encoder ticks per turn of each motor's output shaft: 28 for a goBILDA 6000 RPM */
        ticksPerTurn: Double,
        /** The motors, by their names in the robot configuration, each with the way it turns to spin the wheel forward */
        motors: Map<String, Direction>,
        /** Turns of each motor per turn of the wheel, for belts or gears between them */
        gearRatio: Double = 1.0,
    ) : this(parent, name, ticksPerTurn, gearRatio, motors.map { (device, direction) -> Triple(device, device, direction) })

    /**
     * Gains of the hub's speed control for all the wheel's motors (see [Motor.hubVelocityGains]); a motor's own setting
     * goes first
     */
    val hubVelocityGains by optionalConfig<PidfGains>()

    /** The motors, for anything this class doesn't cover. They coast at zero power, so stopping doesn't jolt the wheel. */
    val motors: List<Motor> = motorSpecs.map { (part, device, direction) ->
        Motor(this, part, device, direction, brake = false, ticksPerTurn = ticksPerTurn, gearRatio = gearRatio).also {
            it.ownerGains = { hubVelocityGains }
            it.ownerGainsKey = "$configScope.hubVelocityGains"
        }
    }

    /** The first motor, the only one of a wheel driven by one */
    val motor: Motor get() = motors.first()

    init {
        require(motors.isNotEmpty()) { "${describe()} needs at least one motor" }
    }

    private val tuningSettings = object : ConfigScope {
        override val configScope = "${this@Flywheel.configScope}.tuning"

        /** The speed to find gains at: about where the wheel shoots */
        val speed by config(3000.rpm)
    }

    init {
        tuning(
            "find gains",
            needs = { "the wheel free to spin, with nothing in it" },
            settings = listOf(tuningSetting("tuning.speed", *(1..12).map { "${it * 500}rpm" }.toTypedArray())),
        ) {
            FlywheelGains(this@Flywheel, tuningSettings.speed).run(this)
        }
    }

    /**
     * The wheel is ready once within this share of the target, like 0.03 for 3%. Once ready, any dip this far below
     * the target ends it, like a shot's, while it may run up to twice as far above before it does: readings that wobble
     * above the target don't make it flicker.
     */
    val readyWithin by config(0.03)

    /** ... and stayed within it this long, so a speed passing through on its way up or down doesn't count */
    val steadyFor by config(100.milliseconds)

    /**
     * How often the speed is read, except while [shooting]. Each read can be a bulk read of the motor's hub, which
     * takes longer the busier the hubs' connection is, and the hub measures the speed over 50 ms anyway.
     */
    val readInterval by config(50.milliseconds)

    /**
     * The speed the wheel holds, at the wheel; null while it coasts. Setting it sends the hub a new target if needed.
     * A target the wheel is far from ends [isReady] right away; a small change, like following a distance, keeps it.
     */
    var target: AngularVelocity?
        get() = motor.targetVelocity
        set(value) {
            for (motor in motors) {
                if (value == null) {
                    motor.power = 0.0
                } else {
                    motor.targetVelocity = value
                }
            }
            if (!near(value, readyWithin * if (ready) 2 else 1)) {
                ready = false
                inBandSince = null
            }
        }

    /** Lets the wheel coast down */
    fun coast() {
        target = null
    }

    /** The wheel's speed, as last read: see [readInterval] */
    var speed: AngularVelocity = 0.rpm
        private set

    private var lastRead: Duration? = null
    private var inBandSince: Duration? = null
    private var ready = false
    private var ignoreReadingsUntil: Duration? = null

    private var shootingBlocks = 0

    /**
     * Runs [block] with the speed read every tick instead of every [readInterval]: for a burst, so a ball's dip ends
     * [isReady] as soon as the hub's measurement shows it. Reading only every [readInterval] can step over a short dip
     * altogether. On Beta, a 30 ms hit ended readiness 75 to 95 ms after it began, every time; with reads 50 ms apart,
     * after 120 to 140 ms, and one hit in three not at all. Each tick then reads the motor's hub: on Beta, half a
     * millisecond more per loop on average, up to 5 ms, with nothing else busy on the hubs.
     */
    suspend fun <T> shooting(block: suspend () -> T): T {
        shootingBlocks++
        try {
            return block()
        } finally {
            shootingBlocks--
        }
    }

    /** Whether the speed is read every tick: see [shooting] */
    val isShooting: Boolean get() = shootingBlocks > 0

    /**
     * Tells the wheel a ball just went into it: it isn't ready until its speed is back. Call it where the code that
     * feeds balls knows one went in, like right after a kicker pushes one, if it reaches the wheel within a tenth of a
     * second, or when a sensor at the wheel sees one go by.
     *
     * Readings show a shot only a while after it: the hub measures the speed over 50 ms, and the wheel reads it every
     * [readInterval]. So without this, waiting for readiness right after a shot would end at once, on readings from
     * before it. A feeder that pushes balls in as long as the wheel is ready, without knowing when each one goes in,
     * uses [shooting] instead: there the dip itself ends readiness.
     */
    fun shotFired() {
        ready = false
        inBandSince = null
        ignoreReadingsUntil = runtime.elapsed + readInterval + HUB_MEASURING_TIME
    }

    /**
     * Whether the wheel has been within [readyWithin] of its [target] for [steadyFor], and not twice as far since;
     * never while it coasts
     */
    val isReady: Boolean get() = ready

    /** Whether the speed is within [share] of [target] */
    private fun near(target: AngularVelocity?, share: Double): Boolean =
        target != null && target.inRpm > 0 && abs(speed.inRpm - target.inRpm) <= share * target.inRpm

    /** Waits until the wheel [isReady] */
    suspend fun awaitReady() = waitUntil { isReady }

    /** Waits until the wheel [isReady], at most [timeout]; returns whether it got ready */
    suspend fun awaitReady(timeout: Duration): Boolean = waitUntil(timeout) { isReady }

    override fun update() {
        val now = runtime.elapsed
        val last = lastRead
        if (last == null || isShooting || now - last >= readInterval) {
            lastRead = now
            speed = if (motors.size == 1) motor.velocity else readMotors()
            graph("$path rpm", speed.inRpm)
        }
        val target = target
        val ignoreUntil = ignoreReadingsUntil
        if (ignoreUntil != null) {
            if (now < ignoreUntil) {
                graph("$path target rpm", target?.inRpm ?: 0.0)
                return
            }
            ignoreReadingsUntil = null
        }
        if (ready) {
            // Below the target, as after a shot, the band is as narrow as for getting ready; above it, twice as wide
            ready = target != null && target.inRpm > 0 &&
                speed.inRpm >= target.inRpm * (1 - readyWithin) && speed.inRpm <= target.inRpm * (1 + 2 * readyWithin)
            if (!ready) inBandSince = null
        } else {
            inBandSince = if (near(target, readyWithin)) inBandSince ?: now else null
            ready = inBandSince.let { it != null && now - it >= steadyFor }
        }
        graph("$path target rpm", target?.inRpm ?: 0.0)
    }

    private var disagreement: String? = null

    /**
     * The motors' average speed. They turn the same wheel, so one measuring far less than the others has a problem:
     * its encoder unplugged or in another motor's port, or its belt slipping. Says so, as the average would hide it.
     */
    private fun readMotors(): AngularVelocity {
        val speeds = DoubleArray(motors.size) { motors[it].velocity.inRpm }
        var fastest = 0.0
        for (i in motors.indices) {
            graph("${motors[i].path} rpm", speeds[i])
            fastest = maxOf(fastest, abs(speeds[i]))
        }
        if (fastest >= DISAGREEMENT_CHECKED_ABOVE) {
            val slow = motors.indices.firstOrNull { abs(speeds[it]) < fastest * 0.5 }
            if (slow != null && disagreement == null) {
                disagreement = String.format(
                    java.util.Locale.US,
                    "%s measures %.0f rpm while another of the wheel's motors measures %.0f: is its encoder plugged into " +
                        "the port of its own motor, and does its belt grip?",
                    motors[slow].name, speeds[slow], fastest,
                )
                log(disagreement!!)
            }
        }
        disagreement?.let { show(path, it) }
        return (speeds.sum() / speeds.size).rpm
    }

    private companion object {
        /** Below this, readings are too coarse to compare: one encoder count in the hub's 50 ms is 43 rpm at 28 ticks */
        const val DISAGREEMENT_CHECKED_ABOVE = 300.0

        /** The hub measures a motor's speed from its encoder counts over this long */
        val HUB_MEASURING_TIME = 50.milliseconds
    }
}
