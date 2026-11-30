package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import kotlinx.coroutines.CoroutineScope
import nl.beargineers.platform.ftc.CoroutineOpMode
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.runtime.everyTick
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@TeleOp(name = "Drive with sticks")
class DriveWithSticks : CoroutineOpMode() {
    private val robot by robot(::SimulatedSquareRobot)

    override suspend fun CoroutineScope.onStart() {
        robot.localizer.pose = Pose.ZERO
        everyTick { robot.drive.driveWith(controller1.leftStick, controller1.rightStick.x) }
    }
}

@Autonomous(name = "Short auto", preselectTeleOp = "Drive with sticks")
class ShortAuto : CoroutineOpMode() {
    private val robot by robot(::SimulatedSquareRobot)

    override suspend fun CoroutineScope.onStart() {}
}

class DriverStationTest {
    private val directory = Files.createTempDirectory("bear-driver-station").toFile()
    private val config = File(directory, "config.properties").apply {
        writeText("localizer.forwardPodLeft = 0\nlocalizer.strafePodForward = 0\n")
    }
    private val teleOp = Simulator.entry(DriveWithSticks::class.java)
    private val auto = Simulator.entry(ShortAuto::class.java)
    private var simulator: Simulator? = null

    private fun simulator(port: Int? = null) = Simulator(
        config, File(directory, "settings"), output = {}, port = port,
        opModes = listOf(teleOp, auto), robotConfigurations = setOf("simulatedBeta"),
        autonomousTime = 1.seconds, gamepadTimeout = 300.milliseconds,
    ).also { simulator = it }

    @AfterTest
    fun cleanUp() {
        simulator?.close()
        directory.deleteRecursively()
    }

    // The left stick pushed forward, sent as the page sends it, several times a second
    private fun pushForward(simulator: Simulator, seconds: Double) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (System.nanoTime() < end) {
            simulator.updateGamepad(0, { false }, listOf(0f, -1f, 0f, 0f, 0f, 0f))
            Thread.sleep(100)
        }
    }

    @Test
    fun aGamepadDrivesTheRobotThroughTheOpModesOwnCode() {
        val simulator = simulator()
        simulator.open()

        assertTrue(simulator.init(teleOp))
        assertFalse(simulator.init(teleOp), "another INIT while one is in INIT")
        Thread.sleep(300)
        assertTrue(simulator.start())
        assertEquals(Simulator.State.RUNNING, simulator.status().state)
        pushForward(simulator, 1.0)
        simulator.stop()

        assertEquals(Simulator.State.STOPPED, simulator.status().state)
        assertTrue(simulator.pose.x.inCm > 50, "pushed forward for a second, the robot got to ${simulator.pose}")
    }

    @Test
    fun anAutonomousStopsAfterItsTimeAndQueuesItsTeleOp() {
        val simulator = simulator()
        simulator.open()

        simulator.init(auto)
        Thread.sleep(200)
        simulator.start()
        assertNotNull(simulator.status().remaining)
        Thread.sleep(1500)

        assertEquals(Simulator.State.STOPPED, simulator.status().state)
        assertEquals("Drive with sticks", simulator.selected?.name)
    }

    @Test
    fun withThePageInUseTheOutputLeavesTheLinesToIt() {
        val output = mutableListOf<String>()
        val simulator = Simulator(
            config, File(directory, "settings"), output = { synchronized(output) { output += it } },
            opModes = listOf(teleOp), linesInOutput = false,
        ).also { simulator = it }
        simulator.open()

        simulator.init(teleOp)
        Thread.sleep(300)
        simulator.start()
        // Longer than the log's second between copies of the lines
        Thread.sleep(1300)
        simulator.stop()

        val text = synchronized(output) { output.joinToString("\n") }
        assertContains(text, "INIT Drive with sticks")
        assertContains(text, "\nSTART\n")
        assertContains(text, "\nSTOP\n")
        assertTrue(text.lines().none { "Telemetry:" in it || it.startsWith("  |") }, text)
    }

    @Test
    fun gamepadsComeToRestWhenThePageStopsSendingThem() {
        val simulator = simulator()
        simulator.open()

        simulator.updateGamepad(0, { it == 0 || it == 12 }, listOf(0.5f, -1f, 0f, 0f, 0f, 0.8f))
        val pad = simulator.gamepads[0]
        assertTrue(pad.a && pad.cross && pad.dpad_up && pad.right_trigger_pressed)
        assertEquals(-1f, pad.left_stick_y)
        Thread.sleep(500)

        assertFalse(pad.a || pad.dpad_up)
        assertEquals(0f, pad.left_stick_y)
    }

    @Test
    fun thePageStartsOpModesAndTellsTheirState() {
        val taken = ServerSocket(0)
        val port = taken.localPort.also { taken.close() }
        val simulator = simulator(port)
        val served = assertNotNull(simulator.open())

        fun request(path: String, method: String = "GET"): Pair<Int, String> {
            val connection = URI("http://localhost:$served$path").toURL().openConnection() as HttpURLConnection
            connection.requestMethod = method
            val status = connection.responseCode
            return status to ((if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty())
        }

        val (_, page) = request(DriverStationPage.PATH)
        assertContains(page, "<title>Driver Station</title>")
        assertContains(page, "function drawField(")
        val (_, stopped) = request(DriverStationPage.STATE_PATH)
        assertContains(stopped, """"state":"STOPPED"""")
        assertContains(stopped, """"opmodes":[{"name":"Drive with sticks","autonomous":false},{"name":"Short auto","autonomous":true}]""")
        assertContains(stopped, """"robots":["simulatedBeta"]""")

        assertEquals(200, request(DriverStationPage.INIT_PATH + "?opmode=Drive+with+sticks&robot=simulatedBeta", "POST").first)
        assertEquals("simulatedBeta", simulator.robotConfiguration)
        assertEquals(409, request(DriverStationPage.INIT_PATH + "?opmode=Short+auto", "POST").first)
        assertEquals(200, request(DriverStationPage.GAMEPAD_PATH + "?n=2&b=00010&a=0,0,0.25", "POST").first)
        assertTrue(simulator.gamepads[1].y)
        assertEquals(0.25f, simulator.gamepads[1].right_stick_x)
        Thread.sleep(300)
        assertEquals(200, request(DriverStationPage.START_PATH, "POST").first)
        assertContains(request(DriverStationPage.STATE_PATH).second, """"state":"RUNNING","opmode":"Drive with sticks"""")
        assertEquals(200, request(DriverStationPage.STOP_PATH, "POST").first)
        assertContains(request(DriverStationPage.STATE_PATH).second, """"state":"STOPPED"""")
        // The other pages link to it
        assertContains(request("/bear/graphs").second, """<a href="${DriverStationPage.PATH}">Driver Station</a>""")
        assertNull(simulator.status().failure)
    }
}
