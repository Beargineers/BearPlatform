package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotorSimple.Direction
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.config.config
import nl.beargineers.platform.units.Angle
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.rotations
import kotlin.math.abs
import com.qualcomm.robotcore.hardware.AnalogInput as SdkAnalogInput

/**
 * An absolute encoder that answers with a voltage on an analog port, like an Axon servo's fourth wire, as a part of
 * [parent]: `val tableAngle = AbsoluteEncoder(this, "tableAngle", gearRatio = 20.0 / 48)`.
 *
 * Within one turn of the encoder it knows where it is, from the start: [minVoltage] at one end of the turn, [maxVoltage]
 * at the other, in between in proportion. Over more turns, it counts them as the voltage jumps from one end to the
 * other, which needs a reading at least every half turn: it reads at the start of every loop, from the hub's bulk read.
 *
 * Calibrate it on the robot, as encoders differ: turn it slowly through a whole turn and watch `<name> volts` on the
 * graphs page for the lowest and highest voltage, and the way it goes; then set [zero] where the mechanism's zero is.
 * Axon servos give about 0 to 3.3 V over a turn, falling as the servo turns forward, as teams found.
 *
 * Its settings are config settings (`table.angle.zero = 45deg`); the constructor arguments are the defaults.
 */
class AbsoluteEncoder(
    parent: Component,
    name: String,
    /** Name of the analog input in the robot configuration, if it differs from [name] */
    device: String = name,
    /** Turns of the encoder per turn of what it measures, like 20.0 / 48 for a 48-tooth gear driving a 20-tooth one */
    gearRatio: Double = 1.0,
    direction: Direction = Direction.FORWARD,
) : Component(parent, name) {
    /** The voltage at the start of a turn */
    val minVoltage by config(0.0)

    /** The voltage at the end of a turn: just before it jumps back to [minVoltage] */
    val maxVoltage by config(3.3)

    /** FORWARD: the angle grows with the voltage; REVERSE: it falls as the voltage grows */
    val direction by config(direction)

    /** The encoder angle that counts as zero, as read with [direction] applied */
    val zero by config(0.degrees)

    /** Turns of the encoder per turn of what it measures */
    val gearRatio by config(gearRatio)

    /**
     * A reading this much further than the last one, either way, is a glitch, unless the next reading agrees with it:
     * a voltage caught on its way from one end of the range to the other gives one reading anywhere in between
     */
    val maxChangePerRead by config(90.degrees)

    /** The SDK input, for anything this class doesn't cover */
    val device: SdkAnalogInput by hardware(device)

    /** The last voltage read, as it came */
    var voltage: Double = 0.0
        private set

    // The encoder's own angle within its turn, 0 to 1 of a turn, and its turns counted since INIT
    private var turnFraction: Double? = null
    private var turns = 0
    private var suspect: Double? = null

    /** Readings rejected as glitches since INIT */
    var glitches = 0
        private set

    init {
        robot.host.runner.readEveryTick { read() }
    }

    /** Where the encoder is within its own turn, from 0 to 360°, after [zero] and [direction] */
    val angle: Angle get() = (turnFraction ?: 0.0).rotations

    /**
     * How far what the encoder measures turned, through [gearRatio], counting whole turns since INIT: at INIT, the
     * encoder's [angle] in what it measures. A turret or a table geared to the encoder knows its absolute position at
     * INIT within one turn of the encoder.
     */
    val position: Angle get() = ((turns + (turnFraction ?: 0.0)) / gearRatio).rotations

    /** The voltage the encoder gives where its [angle] is [angle]: reading the other way round, for the simulator */
    internal fun voltageAt(angle: Angle): Double {
        var fraction = ((angle.inDegrees + zero.inDegrees) / 360).mod(1.0)
        if (direction == Direction.REVERSE) fraction = 1 - fraction
        return minVoltage + fraction * (maxVoltage - minVoltage)
    }

    private fun read() {
        val volts = device.voltage
        voltage = volts
        graph("$path volts", volts)
        val span = maxVoltage - minVoltage
        if (span <= 0) return
        var fraction = ((volts - minVoltage) / span).coerceIn(0.0, 1.0)
        if (direction == Direction.REVERSE) fraction = 1 - fraction
        fraction = (fraction - zero.inDegrees / 360).mod(1.0)

        val last = turnFraction
        if (last == null) {
            turnFraction = fraction
            return
        }
        // The shortest way from the last reading, so a jump from one end of the turn to the other counts a turn
        var change = fraction - last
        if (change > 0.5) change -= 1.0 else if (change < -0.5) change += 1.0

        if (abs(change) * 360 > maxChangePerRead.inDegrees) {
            val previous = suspect
            // Two readings in a row that far away, and close to each other, are where the encoder really is
            if (previous == null || abs(shortest(fraction - previous)) * 360 > maxChangePerRead.inDegrees) {
                suspect = fraction
                glitches++
                return
            }
        }
        suspect = null
        if (last + change >= 1.0) turns++ else if (last + change < 0.0) turns--
        turnFraction = fraction
    }

    private fun shortest(change: Double): Double = when {
        change > 0.5 -> change - 1.0
        change < -0.5 -> change + 1.0
        else -> change
    }
}
