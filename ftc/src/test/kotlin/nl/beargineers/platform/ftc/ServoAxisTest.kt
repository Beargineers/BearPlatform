package nl.beargineers.platform.ftc

import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.perSecond
import nl.beargineers.platform.units.rotations
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private class SorterRobot(host: RobotHost) : Robot(host) {
    // An Axon whose 48-tooth gear turns the table's 20-tooth one: the table turns 2.4 times per servo turn
    val table = ServoAxis(this, "table", device = "tableServo", encoder = "tableAngle", gearRatio = 20.0 / 48)
}

private class BlindRobot(host: RobotHost) : Robot(host) {
    val table = ServoAxis(this, "table", device = "tableServo", gearRatio = 20.0 / 48)
}

class ServoAxisTest {
    private val logged = mutableListOf<String>()
    private val host = TestFtcHost(log = { logged += it })
    private val servo = FakeServo()
    private val feedback = FakeAnalogInput()

    /** Whether the servo gets where it is sent, as a free one does; false: it stays, as a jammed one */
    private var follows = true
    private var servoDegrees = 100.0

    @BeforeTest
    fun setUp() {
        Config.load("table.encoderAtStart = 2deg")
        host.hardware.add("tableServo", servo.device)
        host.hardware.add("tableAngle", feedback.device)
    }

    private fun tick() {
        if (follows && !servo.position.isNaN()) servoDegrees = servo.position * 355
        // The encoder reads the servo's own angle, 2° on from where the servo's position 0 is
        feedback.voltage = ((servoDegrees + 2).mod(360.0)) / 360 * 3.3
        host.time += 10.milliseconds
        host.runner.tick()
    }

    private fun <T> run(action: suspend () -> T): Pair<T, Duration> {
        var result: Result<T>? = null
        val start = host.time.markNow()
        host.runner.start { result = runCatching { action() } }
        repeat(500) { if (result == null) tick() }
        return (result ?: error("still moving after 5 s")).getOrThrow() to start.elapsedNow()
    }

    @Test
    fun anglesAreOfWhatItTurnsThroughTheGears() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        tick()
        assertEquals(240.0, table.angle!!.inDegrees, 1e-6, "the servo at 100° is the table at 240°")
        assertEquals(0.0, table.minAngle.inDegrees)
        assertEquals(355 * 2.4, table.maxAngle.inDegrees, 1e-6)

        val (arrived, _) = run { table.moveTo(450.degrees) }
        assertTrue(arrived)
        assertEquals(450.0 / 2.4 / 355, servo.position, 1e-9)
        assertEquals(500.0, servo.pwmRange.usPulseLower, "an Axon's pulse widths")
        assertEquals(2500.0, servo.pwmRange.usPulseUpper)
    }

    @Test
    fun aMoveAtASpeedTakesItsTime() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        tick()
        run { table.moveTo(400.degrees) }
        val (arrived, took) = run { table.moveBy((-1).rotations, speed = 2.5.rotations.perSecond) }
        assertTrue(arrived)
        assertEquals(40.0, table.angle!!.inDegrees, 1e-6)
        assertTrue(took >= 400.milliseconds && took <= 450.milliseconds, "a turn at 2.5 turns a second: $took")
        assertTrue(servo.positionWrites > 30, "the target moved along, a write per loop: ${servo.positionWrites}")
        assertFalse(table.isJammed)
    }

    @Test
    fun aJamStopsTheMoveWithoutPushingOn() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        tick()
        run { table.moveTo(400.degrees) }
        follows = false   // a ball wedges the table
        val (arrived, took) = run { table.moveBy((-1).rotations, speed = 2.5.rotations.perSecond) }
        assertFalse(arrived)
        assertTrue(table.isJammed)
        assertTrue(took < 200.milliseconds, "stopped once 45° behind: $took")
        assertEquals(400.0, table.target!!.inDegrees, 1e-6, "told to stand where it is")
        assertTrue(logged.any { "Stuck" in it }, "$logged")
    }

    @Test
    fun notArrivingInTimeIsAJamToo() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        tick()
        follows = false
        val (arrived, took) = run { table.moveTo(300.degrees) }
        assertFalse(arrived)
        assertTrue(table.isJammed)
        assertTrue(took >= 300.milliseconds && took < 350.milliseconds, "$took")
    }

    @Test
    fun theFeedbacksBlindSpotSplitsBetweenTheEnds() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        servoDegrees = 357.0          // 2° past the end of the 355° range
        tick()
        assertEquals(357 * 2.4, table.angle!!.inDegrees, 1e-6, "just past the end")
        servoDegrees = 359.0          // 1° before the start, with the encoder at 1°... wrapped
        tick()
        assertEquals(-1 * 2.4, table.angle!!.inDegrees, 1e-6, "just before the start")
    }

    @Test
    fun beyondItsReachItGoesToTheEnd() {
        val table = SorterRobot(host).also { host.runner.init() }.table
        tick()
        run { table.moveTo(2000.degrees) }
        assertEquals(1.0, servo.position, 1e-9)
        assertTrue(logged.any { "beyond what it can reach" in it }, "$logged")
    }

    @Test
    fun withoutFeedbackItTrustsTheServo() {
        val table = BlindRobot(host).also { host.runner.init() }.table
        assertNull(table.angle)
        val (arrived, took) = run { table.moveTo(240.degrees) }
        assertTrue(arrived)
        assertTrue(took < 50.milliseconds, "$took")
        assertTrue(table.isAtTarget)
    }
}
