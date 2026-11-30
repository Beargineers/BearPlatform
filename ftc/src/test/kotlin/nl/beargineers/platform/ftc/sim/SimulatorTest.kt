package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.Disabled
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import kotlinx.coroutines.CoroutineScope
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.drive.PathFollower
import com.qualcomm.robotcore.hardware.DcMotorSimple.Direction
import nl.beargineers.platform.ftc.CoroutineOpMode
import nl.beargineers.platform.ftc.Flywheel
import nl.beargineers.platform.ftc.LiveTelemetry
import nl.beargineers.platform.ftc.MecanumDrive
import nl.beargineers.platform.ftc.PinpointLocalizer
import nl.beargineers.platform.ftc.RobotChoice
import nl.beargineers.platform.ftc.ServoAxis
import nl.beargineers.platform.geometry.Alliance
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.runtime.everyTick
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.rpm
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SimulatedSquareRobot(host: RobotHost) : Robot(host) {
    val localizer = PinpointLocalizer(this)
    val drive = MecanumDrive(this)
    val follower = PathFollower(this, drive, localizer)
}

@Autonomous(name = "Forward and left")
class ForwardAndLeft : CoroutineOpMode() {
    private val robot by robot(::SimulatedSquareRobot)
    private val alliance by choice(Alliance.RED, Alliance.BLUE)

    override suspend fun CoroutineScope.onInit() {
        everyTick { show("Waiting for START") }
    }

    override suspend fun CoroutineScope.onStart() {
        robot.localizer.pose = Pose.ZERO
        log("Driving for $alliance")
        robot.follower.driveTo(Pose(60.cm, 0.cm, 0.degrees))
        robot.follower.driveTo(Pose(60.cm, 40.cm, 90.degrees))
        log("Arrived")
    }
}

class SimulatedShooterRobot(host: RobotHost) : Robot(host) {
    val flywheel = Flywheel(
        this, "flywheel", ticksPerTurn = 28.0,
        motors = mapOf("fly1" to Direction.FORWARD, "fly2" to Direction.REVERSE),
    )
    val table = ServoAxis(this, "table", device = "tableServo", encoder = "tableAngle", gearRatio = 20.0 / 48)
}

@TeleOp(name = "Shoot")
class Shoot : CoroutineOpMode() {
    private val robot by robot(::SimulatedShooterRobot)

    override suspend fun CoroutineScope.onStart() {
        robot.flywheel.target = 3000.rpm
        log("Flywheel ready: ${robot.flywheel.awaitReady(2.seconds)}")
        log("Table arrived: ${robot.table.moveTo(90.degrees)}, at ${robot.table.angle}")
    }
}

@TeleOp(name = "Broken")
class Broken : CoroutineOpMode() {
    private val robot by robot(::SimulatedSquareRobot)

    override suspend fun CoroutineScope.onStart() {
        error("Something went wrong")
    }
}

@Disabled
@TeleOp(name = "Not listed")
class NotListed : CoroutineOpMode() {
    override suspend fun CoroutineScope.onStart() {}
}

object SimulatedRobots : RobotChoice<Robot>("simulatedBeta" to ::SimulatedSquareRobot)

@TeleOp(name = "Either robot")
class EitherRobot : CoroutineOpMode() {
    private val robot by robot(SimulatedRobots)

    override suspend fun CoroutineScope.onStart() {}
}

class SimulatorTest {
    private val directory = Files.createTempDirectory("bear-simulator").toFile()
    private val config = File(directory, "config.properties").apply {
        writeText("drive.nominalVoltage = 12\nlocalizer.forwardPodLeft = 0\nlocalizer.strafePodForward = 0\n")
    }
    private val settings = File(directory, "settings")
    private val output = mutableListOf<String>()
    private val simulator = Simulator(config, settings, output = { synchronized(output) { output += it } })

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun anOpModeDrivesTheSimulatedRobotWhereItsCodeSays() {
        // Picked in an earlier run: the simulator keeps picks in its own settings, as the robot does
        settings.mkdirs()
        File(settings, "BearPlatformChoices.properties").writeText("alliance = BLUE\n")

        val end = simulator.run(ForwardAndLeft::class.java, initFor = 300.milliseconds, runFor = 3.seconds)

        assertTrue(abs(end.x.inCm - 60) < 2 && abs(end.y.inCm - 40) < 2, "ended at $end\n${output.joinToString("\n")}")
        assertTrue(abs(end.heading.inDegrees - 90) < 2, "ended at $end")
        val text = output.joinToString("\n")
        // The Driver Station's lines before START, from HTML back to text: the choices menu first
        val beforeStart = text.substringAfter("INIT Forward and left\n").substringBefore("\nSTART\n").lines().filter { it.startsWith("  |") }
        assertEquals("  |  ▸ Alliance: ◂ BLUE ▸", beforeStart.firstOrNull(), text)
        assertContains(beforeStart, "  | Waiting for START")
        assertContains(text, "Driving for BLUE")
        assertContains(text, "Arrived")
        assertContains(text, "\nSTOP\n")

        // The graphs page's field view drew the robot where it ended, as big as robotSize says, and it drives nowhere
        val drawn = LiveTelemetry.current!!.field!!
        assertTrue(drawn.robot!!.pose.distanceTo(end) < 2.cm, "drawn at ${drawn.robot!!.pose}, ended at $end")
        assertEquals(18 * 2.54, drawn.robot!!.length.inCm, 1e-9)
        assertEquals(emptyList(), drawn.path)
    }

    @Test
    fun aFlywheelSpinsUpAndATableTurnsWhereItsEncoderSays() {
        simulator.run(Shoot::class.java, initFor = 300.milliseconds, runFor = 2.5.seconds)

        val text = output.joinToString("\n")
        assertContains(text, "Flywheel ready: true")
        // Arrived within the axis's tolerance of 2°
        val angle = Regex("Table arrived: true, at (-?\\d+\\.\\d)°").find(text)?.groupValues?.get(1)?.toDouble()
        assertTrue(angle != null && abs(angle - 90) <= 2, text)
        // The motors' encoders move, so the platform doesn't stop them as stuck
        assertTrue("Stopped" !in text, text)
    }

    @Test
    fun theRobotConfigurationsAreTheOnesTheAppHasRobotsFor() {
        val classes = File(SimulatedRobots::class.java.protectionDomain!!.codeSource.location.toURI())

        assertContains(Simulator.robotConfigurations(listOf(classes)), "simulatedBeta")
    }

    @Test
    fun withoutARobotConfigurationTheOpModeSaysHowToPickOne() {
        simulator.run(EitherRobot::class.java, initFor = 100.milliseconds, runFor = 1.seconds)

        assertContains(output.joinToString("\n"), "No robot configuration is active. Pick one with --robot: simulatedBeta")
    }

    @Test
    fun aFailingOpModeEndsTheRunWithWhatItThrew() {
        simulator.run(Broken::class.java, initFor = 100.milliseconds, runFor = 2.seconds)

        val text = output.joinToString("\n")
        assertContains(text, "The opmode failed: java.lang.IllegalStateException: Something went wrong")
    }

    @Test
    fun theOpModesAreTheOnesTheDriverStationLists() {
        val classes = File(ForwardAndLeft::class.java.protectionDomain!!.codeSource.location.toURI())

        val names = Simulator.opModes(listOf(classes)).map { it.toString() }

        assertTrue("Forward and left (Autonomous)" in names, names.toString())
        assertTrue("Broken (TeleOp)" in names, names.toString())
        assertTrue(names.none { it.startsWith("Not listed") }, names.toString())
    }

    @Test
    fun devicesAreThereWhenAsked() {
        val hardware = SimulatedHardwareMap(SimulatedRobot())

        val motor = hardware.get(com.qualcomm.robotcore.hardware.DcMotorEx::class.java, "arm")

        assertTrue(motor === hardware.get(com.qualcomm.robotcore.hardware.DcMotorEx::class.java, "arm"))
        assertEquals(12.5, hardware.voltageSensor.single().voltage)
    }
}
