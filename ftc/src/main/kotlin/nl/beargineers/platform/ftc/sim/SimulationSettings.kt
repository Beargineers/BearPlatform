package nl.beargineers.platform.ftc.sim

import nl.beargineers.platform.config.ConfigScope
import nl.beargineers.platform.config.config
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.inch
import nl.beargineers.platform.units.perSecond
import kotlin.time.Duration.Companion.milliseconds

/**
 * How the simulated robot moves: settings in the robot's config, `sim.topSpeed = 150cm/s`, which only the simulator
 * reads. The defaults are Beta's, a 12 kg mecanum robot on 435 rpm motors, as the Tune opmode measured it; a team's
 * robot moves like itself in the simulator once its own numbers are here, from its drive's characterization.
 */
internal class SimulationSettings : ConfigScope {
    override val configScope = SCOPE

    /** How fast the robot drives forward at full power on a 12 V battery */
    val topSpeed by config(150.cm.perSecond)

    /** How fast it drives sideways at full power on a 12 V battery: slower than forward, as mecanum rollers slip */
    val topStrafeSpeed by config(125.cm.perSecond)

    /** How fast it turns at full power on a 12 V battery */
    val topTurnSpeed by config(330.degrees.perSecond)

    /** The power it takes to start the robot moving forward: less, and it stands still */
    val frictionPower by config(0.08)

    /** The power it takes to start it moving sideways */
    val frictionStrafePower by config(0.15)

    /** The power it takes to start it turning */
    val frictionTurnPower by config(0.07)

    /** How long the robot takes to get two thirds of the way to a new speed */
    val lag by config(150.milliseconds)

    /** The robot's size front to back, for where it meets the walls */
    val length by config(18.inch)

    /** The robot's size side to side */
    val width by config(18.inch)

    /** The battery's voltage, steady */
    val battery by config(12.5)

    /**
     * How fast a motor's encoder counts at full power on a 12 V battery, in ticks per second: 6000 rpm of 28 ticks,
     * the motor's own shaft in goBILDA's and REV's HD Hex motors whatever their gearbox. A motor's speed at its output
     * follows from its `ticksPerTurn`.
     */
    val motorSpeed by config(2800.0)

    /** How long a motor takes to get two thirds of the way to a new speed; coasting down, five times as long */
    val motorLag by config(100.milliseconds)

    /** The same for the motors of a flywheel, which takes longer to spin up */
    val flywheelLag by config(300.milliseconds)

    /** How long a servo takes to turn from position 0 to 1: an Axon MAX about 600 ms over 355° */
    val servoTravel by config(600.milliseconds)

    companion object {
        /** The settings' scope, which only the simulator uses: the robot's config doesn't report them unused */
        const val SCOPE = "sim"
    }
}
