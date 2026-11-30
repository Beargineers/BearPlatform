package nl.beargineers.platform.telemetry

import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.Heading

/** What the graphs page's field view draws, as of one loop: see [RobotTelemetry.drawRobot] */
class FieldDrawing(
    /** The robot, where it thinks it is; null when nothing knows */
    val robot: RobotOnField?,
    /** Where the robot is driving to, the next pose first */
    val path: List<Pose>,
    /** Points code marked, like a goal: see [RobotTelemetry.mark] */
    val marks: List<FieldMark>,
)

/** The robot at [pose], [length] front to back and [width] side to side */
class RobotOnField(val pose: Pose, val length: Distance, val width: Distance)

/** A point marked on the field view, with the way it faces when it is a pose */
class FieldMark(val label: String, val point: Point, val heading: Heading? = null)
