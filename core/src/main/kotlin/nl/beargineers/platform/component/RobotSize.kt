package nl.beargineers.platform.component

import nl.beargineers.platform.config.ConfigScope
import nl.beargineers.platform.config.config
import nl.beargineers.platform.units.inch

/**
 * The robot's size, in config as `robotSize.length = 45cm` and `robotSize.width = 40cm`: the graphs page's field view
 * draws the robot this big, and the simulator's walls stop it there. By default the largest an FTC robot starts at.
 */
class RobotSize : ConfigScope {
    override val configScope = "robotSize"

    /** Front to back */
    val length by config(18.inch)

    /** Side to side */
    val width by config(18.inch)
}
