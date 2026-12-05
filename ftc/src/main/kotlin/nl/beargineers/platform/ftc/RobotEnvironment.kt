package nl.beargineers.platform.ftc

import com.qualcomm.ftccommon.configuration.RobotConfigFileManager
import com.qualcomm.robotcore.util.RobotLog
import nl.beargineers.platform.ftc.sim.SimulationSettings
import org.firstinspires.ftc.robotcore.internal.system.AppUtil
import java.io.File

/**
 * What the platform gets from the Control Hub it runs on: a folder for its files, the robot configuration picked on the
 * Driver Station, and the log. The simulator puts a laptop's in its place: see [nl.beargineers.platform.ftc.sim.Simulator].
 */
internal interface RobotEnvironment {
    /** Where settings are kept between runs, like the remembered choices: `FIRST/settings` on the Control Hub */
    val settings: File

    /** The name of the robot configuration picked on the Driver Station; null when none is */
    val robotConfiguration: String?

    /** How the drivers pick [configuration] here, like "Pick one on the Driver Station", for messages */
    fun howToPick(configuration: String): String

    /** The robot's config, when it isn't the app's on the Control Hub (see [RobotConfig.onRobot]) */
    val config: RobotConfig? get() = null

    /** Scopes of settings that only code running elsewhere uses, which config doesn't report as unused here */
    val settingsElsewhere: Set<String>

    /** Where a Driver Station page is, among the robot's pages: the simulator's; null on the Control Hub */
    val driverStationPage: String? get() = null

    /**
     * What the field view draws of the field, besides what the robot's code draws: the simulator's balls, field
     * elements and robot, as JSON; null on the Control Hub
     */
    val scene: String? get() = null

    fun info(message: String)

    fun warn(message: String)

    companion object {
        /** The Control Hub's, unless the simulator runs */
        @Volatile
        var current: RobotEnvironment = ControlHub
    }
}

private object ControlHub : RobotEnvironment {
    override val settings: File get() = AppUtil.ROBOT_SETTINGS

    override val robotConfiguration: String?
        get() = runCatching { RobotConfigFileManager().activeConfig.name }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun howToPick(configuration: String) = "Pick $configuration on the Driver Station"

    // The simulator's settings, for the robot on a laptop
    override val settingsElsewhere = setOf(SimulationSettings.SCOPE)

    override fun info(message: String) {
        RobotLog.ii(LOG_TAG, "%s", message)
    }

    override fun warn(message: String) {
        RobotLog.ww(LOG_TAG, "%s", message)
    }
}
