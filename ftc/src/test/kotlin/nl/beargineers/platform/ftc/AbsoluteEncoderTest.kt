package nl.beargineers.platform.ftc

import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.config.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

private class TableRobot(host: RobotHost) : Robot(host) {
    // A 48-tooth gear on the servo drives the table's 20-tooth one: 20/48 servo turns per table turn
    val table = AbsoluteEncoder(this, "table", device = "tableAngle", gearRatio = 20.0 / 48)
}

class AbsoluteEncoderTest {
    private val host = TestFtcHost()
    private val input = FakeAnalogInput()
    private lateinit var robot: TableRobot

    @BeforeTest
    fun setUp() {
        Config.load("")
        host.hardware.add("tableAngle", input.device)
    }

    private fun start() {
        robot = TableRobot(host)
        host.runner.init()
    }

    /** Sets the encoder to [turnFraction] of its turn, with the default 0 to 3.3 V, and runs a loop */
    private fun at(turnFraction: Double) {
        input.voltage = turnFraction * 3.3
        host.time += 10.milliseconds
        host.runner.tick()
    }

    @Test
    fun knowsWhereItIsWithinATurnFromTheStart() {
        start()
        at(0.25)
        assertEquals(90.0, robot.table.angle.inDegrees, 1e-6)
        assertEquals(90.0 * 2.4, robot.table.position.inDegrees, 1e-6, "the table turns 2.4 times per servo turn")
    }

    @Test
    fun countsTurnsAcrossTheWrapBothWays() {
        start()
        at(0.9)
        // Forward in steps of a tenth of a turn, past the wrap twice
        var f = 0.9
        repeat(12) {
            f = (f + 0.1) % 1.0
            at(f)
        }
        assertEquals(2.1 / (20.0 / 48) * 360, robot.table.position.inDegrees, 1e-6, "two turns forward and a bit")
        // And back, past the wrap once
        repeat(5) {
            f = (f - 0.1 + 1.0) % 1.0
            at(f)
        }
        assertEquals(1.6 / (20.0 / 48) * 360, robot.table.position.inDegrees, 1e-6)
        assertEquals(0, robot.table.glitches)
    }

    @Test
    fun calibratedVoltagesDirectionAndZero() {
        Config.load("table.minVoltage = 0.17\ntable.maxVoltage = 3.14\ntable.direction = R\ntable.zero = 30deg")
        start()
        input.voltage = 3.14 - 0.25 * (3.14 - 0.17)   // a quarter turn, with the voltage falling as it turns
        host.time += 10.milliseconds
        host.runner.tick()
        assertEquals(60.0, robot.table.angle.inDegrees, 1e-6, "90° less the 30° zero")
    }

    @Test
    fun aSingleGlitchIsSetAsideButARealJumpIsTaken() {
        start()
        at(0.2)
        at(0.21)
        at(0.7)       // the voltage caught halfway on its way somewhere
        at(0.22)
        assertEquals(0.22 * 360, robot.table.angle.inDegrees, 1e-6)
        assertEquals(1, robot.table.glitches)

        // A real jump, as after a long pause between loops: the next reading agrees, so it is where the encoder is
        at(0.5)
        at(0.51)
        assertEquals(0.51 * 360, robot.table.angle.inDegrees, 1e-6)
    }
}
