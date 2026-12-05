package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.hardware.DistanceSensor
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.Flywheel
import nl.beargineers.platform.ftc.FtcHost
import nl.beargineers.platform.ftc.MecanumDrive
import nl.beargineers.platform.ftc.Motor
import nl.beargineers.platform.ftc.PinpointLocalizer
import nl.beargineers.platform.ftc.ServoAxis
import nl.beargineers.platform.geometry.FieldShape
import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.perSecond
import nl.beargineers.platform.units.rpm
import org.firstinspires.ftc.robotcore.external.navigation.DistanceUnit
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/** A robot with a table of four pockets, loaded from the front, shooting to its right */
class BallRobot(host: RobotHost) : Robot(host) {
    val localizer = PinpointLocalizer(this)
    val drive = MecanumDrive(this)
    val intake = Motor(this, "intake")
    val table = ServoAxis(this, "table")
    val flywheel = Flywheel(this, "flywheel", ticksPerTurn = 28.0)
}

object BallRobotSimulation : RobotSimulation<BallRobot>(BallRobot::class.java) {
    override fun Mechanisms.describe(robot: BallRobot) {
        val table = turntable("table", center = Point(0.cm, 0.cm), radius = 10.cm, pockets = 4, height = 5.cm) { angleOf(robot.table) }
        val shooter = shooter(
            "shooter", robot.flywheel, at = Point(0.cm, (-20).cm), height = 20.cm, facing = (-90).degrees, elevation = 45.degrees,
            launches = 3000.rpm to 300.cm.perSecond,
        )
        // Balls leave on the robot's right, toward the shooter
        table.exit((-90).degrees, shooter)
        intake("intake", robot.intake, mouth = Point(22.86.cm, (-10).cm) to Point(22.86.cm, 10.cm)) { table.emptyFacing(0.degrees) }
        // Looking at the pocket facing the front, from the front
        distanceSensor("pocketSensor", at = Point(20.cm, 3.cm), facing = 180.degrees, height = 8.cm)
        drawing { listOf(FieldShape.label(Point(0.cm, 0.cm), "ball robot")) }
    }
}

val testBall = BallKind("test ball", 7.1.cm, grams = 25.0, color = "#f5c518")

object TestSeason : SimulatedSeason(nl.beargineers.platform.geometry.Field(
    xAxis = nl.beargineers.platform.geometry.FieldDirection.AWAY_FROM_AUDIENCE,
    symmetry = nl.beargineers.platform.geometry.FieldSymmetry.ROTATE_180,
)) {
    override fun Arena.setUp() {
        ball(testBall, Point(100.cm, 100.cm))
        draw(FieldShape.circle(Point(0.cm, 0.cm), 10.cm, fill = "#ffd43b"))
    }
}

private class BallHost(simulated: SimulatedRobot) : FtcHost {
    val hardware = SimulatedHardwareMap(simulated)
    override val runner = RobotRunner(TestTimeSource())
    override val opMode: OpMode = object : OpMode() {
        override fun init() {}
        override fun loop() {}
    }.also { it.hardwareMap = hardware }
}

class ArenaTest {
    private var now = 0L
    private val simulated = SimulatedRobot { now }
    private val arena = simulated.arena
    private val host = BallHost(simulated)

    @BeforeTest
    fun setUp() {
        Config.field = null
        Config.load("localizer.forwardPodLeft = 0\nlocalizer.strafePodForward = 0\nsim.lag = 0ms")
        arena.simulations = listOf(BallRobotSimulation)
    }

    private fun wait(seconds: Double) {
        // In steps, as a robot's loop reads its sensors
        repeat((seconds / 0.01).toInt()) {
            now += 10_000_000
            simulated.now {}
        }
    }

    private fun ballRobot(at: Pose = Pose.ZERO): BallRobot {
        val robot = BallRobot(host)
        host.runner.init()
        simulated.attach(robot, host.hardware)
        robot.localizer.pose = at
        host.runner.tick()
        return robot
    }

    @Test
    fun aBallRollsUntilTheTilesStopIt() {
        val ball = simulated.now { arena.ball(testBall, Point((-100).cm, 100.cm)).apply { vx = 100.0 } }

        wait(5.0)

        // From 1 m/s, slowing by 40 cm/s² on the tiles: 1.25 m
        assertEquals(25.0, ball.x, 1.0)
        assertEquals(100.0, ball.y, 1e-9)
        assertEquals(testBall.radius, ball.z, 1e-9)
    }

    @Test
    fun theRobotPushesABallOutOfItsWay() {
        val robot = ballRobot()
        val ball = simulated.now { arena.ball(testBall, Point(40.cm, 0.cm)) }

        robot.drive.drive(1.0, 0.0, 0.0)
        wait(0.6)

        val front = simulated.pose.x.inCm + 22.86
        assertTrue(front > 50, "the robot drove to ${simulated.pose}")
        assertTrue(ball.x >= front + testBall.radius - 0.5, "the ball at $ball, the robot's front at $front")
    }

    @Test
    fun theRobotStopsAtAnObstacle() {
        val robot = ballRobot()
        simulated.now { arena.obstacle(Point(60.cm, 5.cm), 5.cm) }

        robot.drive.drive(1.0, 0.0, 0.0)
        wait(2.0)

        assertEquals(60.0 - 22.86 - 5.0, simulated.pose.x.inCm, 0.5)
    }

    @Test
    fun aWallStopsTheRobotAnywhereAlongIt() {
        // Turned half a quarter, its front left corner reaches the wall first, far from the wall's ends
        val robot = ballRobot(Pose(0.cm, 0.cm, 45.degrees))
        simulated.now { arena.wall(Point(60.cm, (-150).cm), Point(60.cm, 150.cm)) }

        robot.drive.drive(1.0, 0.0, 0.0)
        wait(2.0)

        // The corner 22.86 cm forward and to the left: 32.3 cm further along x than the center, against the wall's side
        assertEquals(60.0 - 2.5 - 22.86 * kotlin.math.sqrt(2.0), simulated.pose.x.inCm, 0.5)
    }

    @Test
    fun aBallBouncesOffAWall() {
        val ball = simulated.now {
            arena.wall(Point(60.cm, (-100).cm), Point(60.cm, 100.cm))
            arena.ball(testBall, Point(0.cm, 50.cm)).apply { vx = 100.0 }
        }

        wait(1.0)

        val (x, vx) = simulated.now { ball.x to ball.vx }
        assertTrue(x < 60 - 2.5 - testBall.radius && vx < 0, "the ball at $ball")
    }

    @Test
    fun anIntakeTakesABallIntoThePocketFacingItAndASensorSeesItThere() {
        val robot = ballRobot()
        val ball = simulated.now { arena.ball(testBall, Point((22.86 + 3.55).cm, 0.cm)) }
        val pocket = simulated.now { arena.mechanisms!!.turntables.single().pockets.first() }

        // Not pulling, the robot doesn't take it in
        wait(0.5)
        assertTrue(ball.isFree)

        robot.intake.power = 1.0
        wait(0.5)

        assertSame(ball, pocket.ball)
        // The table's first pocket faces the front, 10 cm from its center, the ball on the table, 5 cm up
        assertEquals(10.0, ball.x, 1e-6)
        assertEquals(0.0, ball.y, 1e-6)
        assertEquals(5 + testBall.radius, ball.z, 1e-6)
        val sensor = host.hardware.get(DistanceSensor::class.java, "pocketSensor")
        // 10 cm from the sensor to the ball's center, 3 cm off the line of sight: the ball's side is 1.9 cm nearer
        assertEquals(10 - kotlin.math.sqrt(3.55 * 3.55 - 9), sensor.getDistance(DistanceUnit.CM), 0.01)
    }

    @Test
    fun aBallTurnedPastAnExitIsShotAtTheFlywheelsSpeed() {
        val robot = ballRobot()
        simulated.now { arena.ball(testBall, Point((22.86 + 3.55).cm, 0.cm)) }
        robot.intake.power = 1.0
        robot.flywheel.target = 3000.rpm
        wait(2.0)
        val ball = simulated.now { arena.mechanisms!!.turntables.single().pockets.first().ball!! }

        // Counterclockwise, the first pocket's ball reaches the exit on the robot's right at 270°
        robot.table.servo.position = 280.0 / 355
        val shooter = simulated.now { arena.mechanisms!!.shooters.single() }
        var waited = 0.0
        while (shooter.shots == 0 && waited < 1.0) {
            wait(0.01)
            waited += 0.01
        }

        assertEquals(1, shooter.shots)
        assertTrue(ball.isFree)
        // Off to the robot's right at 3 m/s, 45° up, from the shooter
        val (vx, vy, vz) = simulated.now { Triple(ball.vx, ball.vy, ball.vz) }
        assertEquals(0.0, vx, 1.0)
        assertEquals(-300 * kotlin.math.cos(Math.toRadians(45.0)), vy, 10.0)
        assertEquals(300 * kotlin.math.sin(Math.toRadians(45.0)), vz, 15.0)
        assertTrue(ball.y < -20 && ball.y > -30 && ball.z > 20, "the ball at $ball")
        // The shot took 5% of the flywheel's speed
        val speed = simulated.now { arena.mechanisms!!.speedOf(robot.flywheel).inRpm }
        assertEquals(2850.0, speed, 20.0)
    }

    @Test
    fun theMechanismsAreDrawnOnTheRobotWhereItIs() {
        val robot = ballRobot(Pose(100.cm, 50.cm, 90.degrees))

        val standing = simulated.now { arena.sceneJson() }

        // The robot faces the field's y, so the shooter on its right, facing right, faces the field's x
        assertContains(standing, "[[110.0,50.0],[120.0,50.0]],\"f\":null,\"s\":\"${Look.STILL}\"")
        assertContains(standing, "{\"k\":\"text\",\"x\":100.0,\"y\":50.0,\"t\":\"ball robot\"")

        robot.intake.power = 1.0
        robot.flywheel.target = 3000.rpm
        wait(2.0)
        val going = simulated.now { arena.sceneJson() }

        assertContains(going, "[[110.0,50.0],[120.0,50.0]],\"f\":null,\"s\":\"${Look.ON}\"")
        // The intake's mouth, across the robot's front
        assertContains(going, "[[110.0,72.9],[90.0,72.9]],\"f\":null,\"s\":\"${Look.ON}\"")
    }

    @Test
    fun aBallThroughAnOpeningLandsInItsContainer() {
        val caught = mutableListOf<Ball>()
        val container = simulated.now {
            arena.container(
                "cell",
                Opening(Spot(Point(100.cm, 100.cm), 50.cm), facing = 180.degrees, tilt = 0.degrees, width = 40.cm, tall = 40.cm),
                listOf(Spot(Point(110.cm, 100.cm), 45.cm)),
            ).apply { onCatch = { caught += it } }
        }
        val ball = simulated.now {
            arena.ball(testBall, Point(50.cm, 100.cm), height = 50.cm).apply {
                vx = 200.0
                vz = 122.0
            }
        }

        wait(0.5)

        assertEquals(listOf(ball), caught)
        assertEquals(listOf(ball), container.balls)
        assertEquals(110.0, ball.x, 1e-9)
        assertEquals(45.0, ball.z, 1e-9)
    }

    @Test
    fun aShotAtAContainersSideBouncesOffItsWalls() {
        val shots = mutableListOf<String>()
        arena.onShot = { shots += it }
        // Open toward -x; the box behind its opening reaches from x = 100 to 130, y = 80 to 120, 30 to 70 cm up
        val container = simulated.now { cellAt100(depth = 30.cm) }
        // At its side, level with its middle
        val ball = simulated.now {
            arena.ball(testBall, Point(115.cm, 40.cm), height = 50.cm).apply {
                vy = 200.0
                vz = 98.0
                shotBy = "test shooter"
            }
        }

        wait(0.5)

        assertEquals(emptyList(), container.balls)
        assertTrue(ball.y < 80 - testBall.radius + 0.1 && ball.vy < 0, "bounced back to $ball")
        assertEquals("test shooter: test ball hit the outside of the cell", shots.firstOrNull())
    }

    @Test
    fun aShotThatMissesAnOpeningSaysByHowMuch() {
        val shots = mutableListOf<String>()
        arena.onShot = { shots += it }
        simulated.now { cellAt100(depth = 30.cm) }
        // At the opening, just under it, the air bringing it a little lower: passing under the box, onto the tiles
        simulated.now {
            arena.ball(testBall, Point(50.cm, 100.cm), height = 25.cm).apply {
                vx = 200.0
                vz = 122.0
                shotBy = "test shooter"
            }
        }

        wait(1.0)

        val shot = shots.single()
        assertTrue(shot.startsWith("test shooter: test ball landed at ("), shot)
        assertTrue(shot.endsWith(", 6 cm under the cell's opening"), shot)
    }

    // A container open toward -x, its opening's center at (100, 100), 50 cm up, 40 by 40 cm
    private fun cellAt100(depth: nl.beargineers.platform.units.Distance? = null) = arena.container(
        "cell",
        Opening(Spot(Point(100.cm, 100.cm), 50.cm), facing = 180.degrees, tilt = 0.degrees, width = 40.cm, tall = 40.cm, depth = depth),
        listOf(Spot(Point(110.cm, 100.cm), 45.cm)),
    )

    @Test
    fun anIntakeTakesAStacksBottomBallAndTheNextDropsIn() {
        val stack = simulated.now { arena.stack(Point(0.cm, 150.cm), 6.cm, List(4) { testBall }) }
        // Its front against the stack
        val robot = ballRobot(Pose(0.cm, (150 - 6 - 22.86).cm, 90.degrees))

        robot.intake.power = 1.0
        wait(1.5)

        // One in the pocket facing the intake, the next in the intake, waiting for an empty pocket there
        assertEquals(2, stack.count)
        val intake = simulated.now { arena.mechanisms!!.intakes.single() }
        assertNotNull(simulated.now { arena.mechanisms!!.turntables.single().pockets.first().ball })
        assertNotNull(intake.ball)
    }

    @Test
    fun anIntakeWithNoRoomHoldsItsBallAndPushesItOutBackward() {
        val robot = ballRobot()
        val pocket = simulated.now { arena.mechanisms!!.turntables.single().pockets.first() }
        val intake = simulated.now { arena.mechanisms!!.intakes.single() }
        val first = simulated.now { arena.ball(testBall, Point((22.86 + 3.55).cm, 0.cm)) }
        robot.intake.power = 1.0
        wait(0.5)
        val second = simulated.now { arena.ball(testBall, Point((22.86 + 3.55).cm, 5.cm)) }
        wait(0.5)

        assertSame(first, pocket.ball)
        assertSame(second, intake.ball)

        robot.intake.power = -1.0
        wait(0.1)

        assertNull(intake.ball)
        assertTrue(second.isFree && second.x > 22.86 + 3.55 && second.vx > 0, "pushed out to $second")
        assertSame(first, pocket.ball)
    }

    @Test
    fun theSeasonSetsTheFieldUpAndItsBallsAreDrawn() {
        arena.season = TestSeason
        simulated.now { arena.reset() }
        val ball = simulated.now { arena.balls.single() }
        simulated.now { ball.vx = 50.0 }
        wait(1.0)

        simulated.now { arena.reset() }

        assertEquals(100.0, simulated.now { arena.balls.single().x })
        val scene = simulated.now { arena.sceneJson() }
        assertContains(scene, "\"k\":\"circle\"")
        assertContains(scene, "[100.0,100.0,3.55,\"#f5c518\",3.6,0]")
        assertContains(scene, "\"robot\":{\"x\":0.0,\"y\":0.0,\"h\":0.0,\"length\":45.7,\"width\":45.7,\"shapes\":[]}")
    }

    @Test
    fun theSimulatorFindsTheSeasonsAndTheRobotsSimulations() {
        val classes = File(TestSeason::class.java.protectionDomain!!.codeSource.location.toURI())

        assertContains(Simulator.seasons(listOf(classes)), TestSeason)
        assertContains(Simulator.robotSimulations(listOf(classes)), BallRobotSimulation)
    }
}
