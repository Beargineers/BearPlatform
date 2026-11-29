package nl.beargineers.platform.ftc

import kotlinx.coroutines.CoroutineScope
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.config.ConfigText
import nl.beargineers.platform.drive.OmniDrivetrain
import nl.beargineers.platform.drive.TankDrivetrain
import nl.beargineers.platform.runtime.everyTick
import nl.beargineers.platform.tuning.MenuKeys
import nl.beargineers.platform.tuning.TuningMenu
import nl.beargineers.platform.tuning.TuningSession

/**
 * The opmode for tuning the robot: every tuning its parts offer, on the Driver Station and the graphs page, like
 * characterizing the drive or finding a flywheel's gains. Add it to the season's code once, for the robot or for a
 * [RobotChoice]:
 * ```
 * @TeleOp(name = "Tune")
 * class Tune : TuningOpMode(::MyRobot)
 * ```
 * After START, gamepad 1's dpad picks a tuning and A runs it (see [TuningMenu]); its sticks drive the robot in between,
 * and pushed far they stop a tuning that drives. The graphs page has a button for each tuning, a Stop button, and their
 * results, with a button to apply what they suggest; scripts start them as commands (`robotCommand`).
 *
 * Applied results and settings changed on the Driver Station are kept on the robot like edits on the settings page,
 * until the next install: `pullConfig` brings them into the project.
 */
open class TuningOpMode(create: (FtcHost) -> Robot) : CoroutineOpMode() {
    private val robot by robot(create)

    override suspend fun CoroutineScope.onInit() {
        everyTick { show("Press START, then pick a tuning with the dpad") }
    }

    override suspend fun CoroutineScope.onStart() {
        val config = RobotConfig.onRobot(hardwareMap.appContext)
        val session = TuningSession(robot) { values ->
            config.edit(ConfigText.withValues(config.text, values, Config.robotConfiguration))
        }
        LiveTelemetry.tunings = session
        for (tuning in session.tunings) command(tuning.title) { session.run(tuning) }
        command(STOP) { session.stop() }

        val omni = robot.partsOf<OmniDrivetrain>().firstOrNull()
        val tank = robot.partsOf<TankDrivetrain>().firstOrNull()
        when {
            omni != null -> everyTick { omni.driveWith(controller1.leftStick, controller1.rightStick.x) }
            tank != null -> everyTick { tank.driveWith(controller1.leftStick.y, controller1.rightStick.y) }
        }

        val keys = with(controller1) { MenuKeys(dpadUp, dpadDown, dpadLeft, dpadRight, a, b, x, y) }
        TuningMenu(session, keys).run()
    }

    private companion object {
        const val STOP = "stop tuning"
    }
}
