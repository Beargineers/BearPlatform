package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.Servo
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.FtcHost
import nl.beargineers.platform.ftc.MecanumDrive
import nl.beargineers.platform.ftc.PinpointLocalizer
import nl.beargineers.platform.ftc.ServoAxis
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import kotlin.math.exp
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TestTimeSource

/** A robot on the simulator's hardware, outside an opmode */
private class SimulatedHost(simulated: SimulatedRobot) : FtcHost {
    val hardware = SimulatedHardwareMap(simulated)
    override val runner = RobotRunner(TestTimeSource())
    override val opMode: OpMode = object : OpMode() {
        override fun init() {}
        override fun loop() {}
    }.also { it.hardwareMap = hardware }
}

private class DrivingRobot(host: RobotHost) : Robot(host) {
    val localizer = PinpointLocalizer(this)
    val drive = MecanumDrive(this)
}

private class TableRobot(host: RobotHost) : Robot(host) {
    val table = ServoAxis(this, "table", device = "tableServo", encoder = "tableAngle", gearRatio = 20.0 / 48)
}

class SimulatedRobotTest {
    private var now = 0L
    private val simulated = SimulatedRobot { now }
    private val host = SimulatedHost(simulated)

    @BeforeTest
    fun noConfig() {
        Config.load("localizer.forwardPodLeft = 0\nlocalizer.strafePodForward = 0")
    }

    private fun wait(seconds: Double) {
        now += (seconds * 1e9).toLong()
    }

    @Test
    fun aMotorsEncoderCountsAtTheSpeedItsPowerGives() {
        val motor = host.hardware.get(DcMotorEx::class.java, "intake")

        motor.power = 0.5
        wait(2.0)

        // Half of 2800 ticks a second, on 12.5 V rather than 12, after a lag of 100 ms
        val speed = 0.5 * 2800 * 12.5 / 12
        assertEquals(speed, motor.velocity, 1.0)
        assertEquals(speed * (2.0 - 0.1), motor.currentPosition.toDouble(), 2.0)

        motor.mode = DcMotor.RunMode.STOP_AND_RESET_ENCODER
        assertEquals(0, motor.currentPosition)
    }

    @Test
    fun aMotorHeldAtASpeedGetsThereAndCoastsDownSlowerThanItBrakes() {
        val braking = host.hardware.get(DcMotorEx::class.java, "braking")
        val coasting = host.hardware.get(DcMotorEx::class.java, "coasting")
        coasting.zeroPowerBehavior = DcMotor.ZeroPowerBehavior.FLOAT

        braking.velocity = 1000.0
        coasting.velocity = 1000.0
        wait(0.1)
        assertEquals(1000 * (1 - exp(-1.0)), braking.velocity, 1.0)
        wait(2.0)
        assertEquals(1000.0, coasting.velocity, 1.0)

        braking.power = 0.0
        coasting.power = 0.0
        wait(0.1)
        assertEquals(1000 * exp(-1.0), braking.velocity, 1.0)
        assertEquals(1000 * exp(-0.2), coasting.velocity, 1.0)
    }

    @Test
    fun aServoTurnsAtAServosSpeed() {
        val servo = host.hardware.get(Servo::class.java, "claw")
        val simulation = host.hardware.simulated(servo) as SimulatedServo

        servo.position = 1.0
        wait(0.3)
        assertEquals(0.5, simulation.actualPosition(), 1e-6)
        wait(1.0)
        assertEquals(1.0, simulation.actualPosition(), 1e-6)
        assertEquals(1.0, servo.position)
    }

    @Test
    fun aServoAxisEncoderReadsWhereItsServoIs() {
        // Calibrated the hard way: reversed, with zeros, as on a real table
        Config.load("table.encoder.direction = R\ntable.encoder.zero = 10deg\ntable.encoderAtStart = 40deg")
        val robot = TableRobot(host)
        host.runner.init()
        simulated.attach(robot, host.hardware)

        robot.table.servo.position = 0.25
        wait(1.0)
        host.runner.tick()

        // A quarter of the servo's 355°, through the 20:48 gears
        assertEquals(0.25 * 355 * 48 / 20, robot.table.angle!!.inDegrees, 0.5)
    }

    @Test
    fun theRobotStartsWhereItsCodeSaysAndTheWallsStopIt() {
        val robot = DrivingRobot(host)
        host.runner.init()
        simulated.attach(robot, host.hardware)

        robot.localizer.pose = Pose(100.cm, 50.cm, 90.degrees)
        // The localizer takes the pose with its next reading, in the next loop
        host.runner.tick()
        assertPose(100.0, 50.0, 90.0, simulated.pose)

        // Facing the left wall, at full speed for long enough to reach it: the robot's front stops at the wall
        robot.drive.drive(1.0, 0.0, 0.0)
        wait(3.0)
        val wall = 72 * 2.54 - 18 * 2.54 / 2
        assertPose(100.0, wall, 90.0, simulated.pose)

        // The localizer sees the same, through the Pinpoint
        host.runner.tick()
        assertPose(100.0, wall, 90.0, robot.localizer.pose)

        // Once it moved, the code saying it is elsewhere doesn't move it: the localizer is wrong then
        robot.drive.drive(0.0, 0.0, 0.0)
        robot.localizer.pose = Pose.ZERO
        wait(1.0)
        assertPose(100.0, wall, 90.0, simulated.pose)
    }

    @Test
    fun theNextOpModesCodePutsTheRobotDownAgain() {
        val robot = DrivingRobot(host)
        host.runner.init()
        simulated.attach(robot, host.hardware)
        robot.localizer.pose = Pose.ZERO
        host.runner.tick()
        robot.drive.drive(1.0, 0.0, 0.0)
        wait(0.5)
        robot.drive.drive(0.0, 0.0, 0.0)
        wait(2.0)

        // The next opmode, like a second run of an autonomous, starts from a pose of its own
        val next = SimulatedHost(simulated)
        val nextRobot = DrivingRobot(next)
        next.runner.init()
        simulated.attach(nextRobot, next.hardware)
        nextRobot.localizer.pose = Pose((-50).cm, 20.cm, 45.degrees)
        next.runner.tick()

        assertPose(-50.0, 20.0, 45.0, simulated.pose)
    }

    @Test
    fun theDriveMovesByItsSettings() {
        Config.load("localizer.forwardPodLeft = 0\nlocalizer.strafePodForward = 0\nsim.topSpeed = 100cm/s\nsim.lag = 0ms\nsim.battery = 12")
        val robot = DrivingRobot(host)
        host.runner.init()
        simulated.attach(robot, host.hardware)
        // Not where another test's robot ended, which the localizer carries over like from autonomous to TeleOp
        robot.localizer.pose = Pose.ZERO
        host.runner.tick()

        // Below the power it takes to start moving, it doesn't
        robot.drive.drive(0.05, 0.0, 0.0)
        wait(1.0)
        assertPose(0.0, 0.0, 0.0, simulated.pose)

        robot.drive.drive(1.0, 0.0, 0.0)
        wait(1.0)
        assertPose(100.0, 0.0, 0.0, simulated.pose)
    }

    private fun assertPose(x: Double, y: Double, degrees: Double, pose: Pose) {
        assertEquals(x, pose.x.inCm, 0.5, "x of $pose")
        assertEquals(y, pose.y.inCm, 0.5, "y of $pose")
        assertEquals(degrees, pose.heading.inDegrees, 0.5, "heading of $pose")
    }
}
