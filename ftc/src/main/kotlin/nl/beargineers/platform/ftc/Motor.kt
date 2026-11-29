package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.DcMotorSimple.Direction
import com.qualcomm.robotcore.hardware.PIDFCoefficients
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.config.config
import nl.beargineers.platform.config.optionalConfig
import nl.beargineers.platform.control.PidfGains
import nl.beargineers.platform.units.Angle
import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.perSecond
import nl.beargineers.platform.units.rotations
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * A DC motor from the robot configuration, as a part of [parent]: `val fly1 = Motor(this, "fly1")`.
 *
 * Its direction, braking, speed control, encoder resolution and gearing are config settings, so they can be fixed
 * without rebuilding: `shooter.fly1.direction = R`. The constructor arguments are the defaults.
 *
 * Position and velocity are measured at the output, after [gearRatio], using [ticksPerTurn].
 *
 * It is driven by [power], or held at a speed by the hub: `flywheel.targetVelocity = 3800.rpm`. Then the hub's own
 * speed control, running inside the hub, keeps the speed whatever the load or the battery, and the robot only sends a
 * new target when it changes.
 */
class Motor(
    parent: Component,
    name: String,
    /** Name in the robot configuration, if it differs from [name] */
    device: String = name,
    direction: Direction = Direction.FORWARD,
    brake: Boolean = true,
    velocityControl: Boolean = false,
    ticksPerTurn: Double? = null,
    gearRatio: Double = 1.0,
    keepZero: Boolean = false,
) : Component(parent, name) {
    private val deviceName = device

    val direction by config(direction)

    /** Whether the motor holds its position at zero power, instead of coasting */
    val brake by config(brake)

    /**
     * Whether the hub holds the motor's speed using its encoder: [power] then asks for a fraction of the motor's top
     * speed, which the motor keeps whatever the load, friction or battery, even at low powers that wouldn't move it
     * otherwise. The top speed comes from the motor type in the robot configuration; for goBILDA and REV motors it is
     * right whatever the gearbox. For a speed in real units, like a flywheel's, use [targetVelocity] instead.
     *
     * Needs the encoder plugged in. Without it the hub never sees the motor move, so it keeps raising the power as long
     * as any speed is asked for, up to full: the motor overshoots, and a small stick push ends at full speed. So when
     * the encoder doesn't move for half a second under power, the motor is stopped and the Driver Station says why.
     */
    val velocityControl by config(velocityControl)

    /**
     * Keeps the position's zero from the first INIT after the robot app started, instead of taking a new one at every
     * INIT, so autonomous and TeleOp share it: for a turret or an arm set to a known position once, before the match.
     * [resetPosition] still sets a new zero. A hub that lost power counts from 0 again, which this can't tell.
     */
    val keepZero by config(keepZero)

    /**
     * Encoder ticks per turn of the motor's own output shaft: the encoder resolution "at the output shaft" from the
     * motor's product page, like 1425.1 for a goBILDA 117 RPM. [position] and [velocity] need it; a motor whose encoder
     * isn't used doesn't.
     *
     * The motor type in the robot configuration isn't used for it, as it is wrong for most current motors: the SDK's
     * goBILDA type has the 60 RPM model's numbers, and its REV UltraPlanetary type assumes a 20:1 gearbox.
     */
    val ticksPerTurn by optionalConfig(ticksPerTurn)

    /**
     * Turns of the motor's output shaft per turn of what it drives, for gears after the motor, like 121.0 / 16 for
     * a 16-tooth gear driving a 121-tooth one
     */
    val gearRatio by config(gearRatio)

    /**
     * Gains of the hub's own speed control, used by [targetVelocity] and [velocityControl], in the units the hub takes:
     * `p=300, i=0, d=0, f=31`. Unset, the hub keeps the gains it has, which are whatever was set last, by any app:
     * they last across opmodes and app restarts. So the first target logs them.
     *
     * f gives power in proportion to the target: f = power * 32767 / speed in encoder ticks per second. Calibrate it
     * from the mechanism: run it at a power near where it will work, and use the speed it settles at; friction makes
     * that far lower than the motor's own top speed. p corrects what f misses: raise it as long as the speed stays
     * steady. i takes out what remains, but winds up during a long spin-up and overshoots afterwards; with a good f, a
     * flywheel holds its speed without it. Beta's flywheel, one 6000 RPM motor on a heavy wheel: p=300, i=0, d=0, f=31.
     */
    val hubVelocityGains by optionalConfig<PidfGains>()

    /**
     * Gains the motor's owner gives it when its own [hubVelocityGains] isn't set, like a flywheel's for all its motors,
     * with the setting's key for messages
     */
    internal var ownerGains: (() -> PidfGains?)? = null
    internal var ownerGainsKey: String? = null

    /** Gains a tuning is trying out, going before all others while it does */
    internal var trialGains: PidfGains? = null

    private val gains: PidfGains? get() = trialGains ?: hubVelocityGains ?: ownerGains?.invoke()

    /** The gains the hub's speed control gets: tried by a tuning, set in config, or none */
    internal val effectiveGains: PidfGains? get() = gains

    /**
     * A new [targetVelocity] is sent to the hub only once it differs from the target the hub has by at least this share
     * of it: a target that follows something changing, like the distance to a goal, would otherwise be sent every loop.
     * Stopping is always sent exactly.
     */
    val velocityTolerance by config(0.005)

    /** The SDK motor, for anything this class doesn't cover */
    val device: DcMotorEx by hardware(device)

    private var appliedDirection: Direction? = null
    private var appliedBrake: Boolean? = null
    private var appliedMode: DcMotor.RunMode? = null
    private var appliedGains: PidfGains? = null
    private var zeroTicks = 0

    /**
     * A new [power] is sent to the hub only once it differs from the power last sent by at least this much: each write
     * takes about 1.6 ms of the hubs' one connection, which all motors and sensors share, and code like a PID changes
     * the power a little every loop. Small changes add up until they reach it, so the motor follows within this much.
     * Stopping and full power are always sent exactly.
     */
    val powerTolerance by config(0.005)

    /**
     * Power from -1.0 to 1.0, or with [velocityControl] the fraction of top speed. Values outside are clamped. The hub
     * is sent it when it differs enough from what it has: see [powerTolerance]. Setting it ends a [targetVelocity].
     */
    var power: Double = 0.0
        set(value) {
            val clamped = value.coerceIn(-1.0, 1.0)
            field = clamped
            if (encoderStuck) return
            if (velocityTarget != null) {
                // From a target velocity back to power. With velocityControl the hub stays in its speed mode, so
                // the power has to replace the target even when the mode doesn't change.
                velocityTarget = null
                sentTicksPerSecond = null
                if (!applyMode()) send(clamped)
                return
            }
            if (clamped == sentPower) return
            val exact = clamped == 0.0 || clamped == 1.0 || clamped == -1.0
            if (!exact && abs(clamped - sentPower) < powerTolerance) return
            send(clamped)
        }

    /** The power the hub has: [power], give or take [powerTolerance]; while a [targetVelocity] is held, the last power */
    var sentPower: Double = 0.0
        private set

    private fun send(value: Double) {
        sentPower = value
        // Each write is a command to the hub, which waits for the hub's answer
        timed("motor writes", counted = true) { device.power = value }
    }

    private var velocityTarget: AngularVelocity? = null
    private var sentTicksPerSecond: Double? = null

    /**
     * The speed the hub holds the output at, after [gearRatio], with its own speed control: `targetVelocity = 3800.rpm`.
     * The hub adjusts the power on its own, many times faster than the robot's loop, and the robot sends a new target
     * only when it differs enough (see [velocityTolerance]). Needs [ticksPerTurn] and the encoder plugged in; the hub's
     * gains are [hubVelocityGains]. Setting [power] ends it, and so does setting it to null, with zero power. Null while
     * the motor is driven by power.
     */
    var targetVelocity: AngularVelocity?
        get() = velocityTarget
        set(value) {
            if (value == null) {
                power = 0.0
                return
            }
            if (encoderStuck) return
            val ticksPerSecond = value.inRpm / 60.0 * ticksPerOutputTurn()
            velocityTarget = value
            val sent = sentTicksPerSecond
            if (sent != null) {
                if (ticksPerSecond == sent) return
                if (ticksPerSecond != 0.0 && abs(ticksPerSecond - sent) < velocityTolerance * abs(ticksPerSecond)) return
            }
            applyMode()
            sendVelocity(ticksPerSecond)
        }

    private var gainsReported = false

    private fun sendVelocity(ticksPerSecond: Double) {
        if (!gainsReported && gains == null) {
            gainsReported = true
            // One read of the hub, the first time: its gains are left from whoever set them last
            runCatching { device.getPIDFCoefficients(DcMotor.RunMode.RUN_USING_ENCODER) }.getOrNull()?.let { gains ->
                log(
                    "the hub's speed control has gains p=${gains.p}, i=${gains.i}, d=${gains.d}, f=${gains.f}, left from " +
                        "before. Set ${ownerGainsKey ?: "$configScope.hubVelocityGains"} to be sure which."
                )
            }
        }
        sentTicksPerSecond = ticksPerSecond
        timed("motor writes", counted = true) { device.velocity = ticksPerSecond }
    }

    /** Encoder ticks since the start or the last [resetPosition] */
    val ticks: Int get() = device.currentPosition - zeroTicks

    /** How far the output turned since the start or the last [resetPosition] */
    val position: Angle get() = outputTurns(ticks.toDouble()).rotations

    val velocity: AngularVelocity get() = outputTurns(device.velocity).rotations.perSecond

    /** Makes the current position the new zero; with [keepZero], for the following opmodes too */
    fun resetPosition() {
        zeroTicks = device.currentPosition
        if (keepZero) keptZeros[deviceName] = zeroTicks
    }

    override fun init() {
        applySettings()
        zeroTicks = if (keepZero) keptZeros.getOrPut(deviceName) { device.currentPosition } else device.currentPosition
        device.power = 0.0
    }

    override fun update() {
        applySettings()
        if (velocityTarget != null || velocityControl) checkEncoder()
        if (encoderStuck) show(path, "stopped: its encoder doesn't move under velocity control. Is it plugged in?")
    }

    // Speed control without an encoder signal runs the motor up to full power: stop it instead
    private var encoderStuck = false
    private var lastCheck = Duration.ZERO
    private var lastCheckedTicks = 0
    private var stillSince: Duration? = null

    private fun checkEncoder() {
        val now = runtime.elapsed
        // Reading the encoder may take a bulk read; a few times a second is enough
        if (encoderStuck || now - lastCheck < ENCODER_CHECK_EVERY) return
        lastCheck = now
        val current = device.currentPosition
        // Too slow a target, or too low a power, may rightly not move the encoder for a while
        val target = sentTicksPerSecond
        val pushing = if (target != null) abs(target) >= MIN_CHECKED_TICKS_PER_SECOND else abs(sentPower) >= 0.2
        if (!pushing || current != lastCheckedTicks) {
            lastCheckedTicks = current
            stillSince = null
            return
        }
        val since = stillSince ?: now.also { stillSince = it }
        // The hub raises the power for a target gradually, and a mechanism with friction may take a while to start
        val patience = if (target != null) TARGET_STUCK_AFTER else ENCODER_STUCK_AFTER
        if (now - since >= patience) {
            val asked = velocityTarget?.let { String.format(Locale.US, "the target was %.0f rpm", it.inRpm) }
                ?: String.format(Locale.US, "the power was %.2f", sentPower)
            // Ends a target velocity too, and sends zero
            power = 0.0
            encoderStuck = true
            log(
                "Stopped: the hub controls its speed, $asked, and the encoder didn't move. Is the encoder plugged in, " +
                    "is the mechanism stuck, or are hubVelocityGains too weak to start it?"
            )
        }
    }

    override fun stop() {
        power = 0.0
    }

    private fun applySettings() {
        if (appliedDirection != direction) {
            device.direction = direction
            appliedDirection = direction
        }
        if (appliedBrake != brake) {
            device.zeroPowerBehavior = if (brake) DcMotor.ZeroPowerBehavior.BRAKE else DcMotor.ZeroPowerBehavior.FLOAT
            appliedBrake = brake
        }
        applyMode()
        val gains = gains
        if (gains != appliedGains) {
            if (gains != null) {
                timed("motor writes", counted = true) {
                    device.setPIDFCoefficients(DcMotor.RunMode.RUN_USING_ENCODER, PIDFCoefficients(gains.p, gains.i, gains.d, gains.f))
                }
            }
            appliedGains = gains
        }
    }

    /**
     * Puts the hub in the mode the motor needs: its speed control for a target velocity or [velocityControl], plain
     * power otherwise. Driven by power, the power means something else in the new mode, so it is sent again. Returns
     * whether it sent the power.
     */
    private fun applyMode(): Boolean {
        val mode = if (velocityTarget != null || velocityControl) DcMotor.RunMode.RUN_USING_ENCODER else DcMotor.RunMode.RUN_WITHOUT_ENCODER
        if (appliedMode == mode) return false
        val first = appliedMode == null
        device.mode = mode
        appliedMode = mode
        if (first || velocityTarget != null) return false
        send(power)
        return true
    }

    private fun outputTurns(ticks: Double): Double = ticks / ticksPerOutputTurn()

    /** Encoder ticks per second of the motor at [speed] of the output, as the hub's speed control counts them */
    internal fun ticksPerSecondAt(speed: AngularVelocity): Double = speed.inRpm / 60.0 * ticksPerOutputTurn()

    private fun ticksPerOutputTurn(): Double {
        val ticksPerTurn = ticksPerTurn?.takeIf { it > 0 } ?: error(
            "Motor ${describe()} needs its encoder resolution to measure position or velocity, or to hold a speed. " +
                "Set $configScope.ticksPerTurn to the resolution at the output shaft from the motor's product page, " +
                "like 1425.1 for goBILDA 117 RPM, 384.5 for goBILDA 435 RPM, 28 for goBILDA 6000 RPM or 288 for REV Core Hex."
        )
        return ticksPerTurn * gearRatio
    }

    private companion object {
        val ENCODER_CHECK_EVERY = 100.milliseconds
        val ENCODER_STUCK_AFTER = 500.milliseconds
        val TARGET_STUCK_AFTER = 1500.milliseconds

        /** A target this fast moves any encoder by 25 ticks in the half second the check waits */
        const val MIN_CHECKED_TICKS_PER_SECOND = 50.0

        /** Zeros kept for the app's run, by device name in the robot configuration (see [keepZero]) */
        val keptZeros = ConcurrentHashMap<String, Int>()
    }

    internal object KeptZeros {
        /** For tests: as if the robot app had just started */
        fun forget() = keptZeros.clear()
    }
}
