package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.PIDFCoefficients
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.control.PidfGains
import nl.beargineers.platform.tuning.TuningOutcome
import nl.beargineers.platform.tuning.TuningResult
import nl.beargineers.platform.tuning.TuningSession
import kotlin.math.abs
import kotlin.math.sign
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A wheel on a goBILDA 6000 RPM motor (2800 ticks/s with no load), slowing down by friction, and the hub's speed
 * control as the REV hub runs it: every millisecond, on the speed it measures every 50 ms over the 50 ms before, in
 * steps of 20 ticks per second. That delay is what makes too large a p wobble.
 *
 * With a larger [lag] and [friction], the motor turns a heavier wheel; with smaller ones, it spins freely.
 */
private class SpunWheel(private val motor: FakeMotor, private val lag: Double = 0.3, private val friction: Double = 400.0) {
    var ticksPerSecond = 0.0
    private var position = 0.0
    private var clock = 0
    private var measured = 0.0
    private val window = ArrayDeque<Double>()

    fun run(milliseconds: Int) {
        repeat(milliseconds) {
            if (clock++ % 50 == 0 && window.isNotEmpty()) measured = Math.round(window.average() / 20) * 20.0
            val target = motor.targetTicksPerSecond
            val power = if (motor.mode == DcMotor.RunMode.RUN_USING_ENCODER && target != null) {
                val gains = motor.velocityGains ?: PIDFCoefficients(10.0, 3.0, 0.0, 0.0)
                ((gains.p * (target - measured) + gains.f * target) / 32767).coerceIn(-1.0, 1.0)
            } else {
                motor.power
            }
            val change = (power * 2800 - ticksPerSecond) / lag - friction * sign(ticksPerSecond)
            ticksPerSecond += change * 0.001
            if (power == 0.0 && abs(ticksPerSecond) < 1) ticksPerSecond = 0.0
            position += ticksPerSecond * 0.001
            window.addLast(ticksPerSecond)
            if (window.size > 50) window.removeFirst()
        }
        motor.ticksPerSecond = measured
        motor.position = position.toInt()
    }
}

private class GainsRobot(host: RobotHost) : Robot(host) {
    val shooter = Flywheel(this, "shooter", ticksPerTurn = 28.0)
}

class FlywheelGainsTest {
    private val host = TestFtcHost()
    private val motor = FakeMotor()
    private val wheel = SpunWheel(motor)
    private lateinit var robot: GainsRobot
    private lateinit var session: TuningSession

    @BeforeTest
    fun setUp() {
        Config.load("")
        host.hardware.add("shooter", motor.device)
        robot = GainsRobot(host)
        host.runner.init()
        session = TuningSession(robot)
    }

    private fun findGains(): TuningResult {
        var result: TuningResult? = null
        host.runner.start { result = session.run(session.find("shooter: find gains")!!) }
        var loops = 0
        while (result == null && loops++ < 10_000) {
            wheel.run(10)
            host.time += 10.milliseconds
            host.runner.tick()
        }
        return result ?: error("still finding gains after 100 s")
    }

    /** Gains as config writes them: p=300, i=0, d=0, f=31 */
    private fun parse(text: String): PidfGains {
        val numbers = Regex("([pidf])=([-0-9.]+)").findAll(text).associate { it.groupValues[1] to it.groupValues[2].toDouble() }
        return PidfGains(numbers.getValue("p"), numbers.getValue("i"), numbers.getValue("d"), numbers.getValue("f"))
    }

    @Test
    fun findsFFromThePowerThatHoldsTheSpeedAndTheLargestSteadyP() {
        val result = findGains()
        assertEquals(TuningOutcome.FINISHED, result.outcome, result.summary)
        // The sim holds 2800 * power - 120 ticks/s: at 3000 rpm, 1400 ticks/s, power 0.543, so f = 0.543 * 32767 / 1400
        val holds = result.measurements.first { it.label == "holds" }.value!!
        val (rpm, power) = Regex("([0-9]+) rpm at power ([0-9.]+)").find(holds)!!.destructured
        assertEquals((2800 * power.toDouble() - 120) * 60 / 28, rpm.toDouble(), 45.0, holds)
        assertEquals(3000.0, rpm.toDouble(), 90.0, "within 3% of the speed asked for: $holds")
        val gains = result.suggestions.single()
        assertEquals("shooter.hubVelocityGains", gains.key)
        val (p, i, d, f) = parse(gains.value)
        assertEquals(12.7, f, 0.3)
        assertEquals(0.0, i)
        assertEquals(0.0, d)
        // Larger p reacts faster, until the hub's delay makes it overshoot: a p it tried and didn't take
        val tried = result.measurements.filter { it.label.startsWith("p=") }
        assertTrue(tried.size >= 2, "${result.measurements}")
        assertTrue(tried.all { "overshoot" in it.value!! && "wobble" in it.value!! }, "$tried")
        assertTrue(tried.any { it.label == "p=${p.toInt()}" }, "$tried")
        assertTrue(tried.last().label != "p=${p.toInt()}", "a larger p was worse: $tried")

        // Done, it coasts, and the gains tried are gone: the hub gets what config says again
        assertNull(robot.shooter.target)
        assertEquals(0.0, motor.power)
        assertNull(robot.shooter.motor.trialGains)
    }

    @Test
    fun appliedTheWheelUsesThem() {
        val result = findGains()
        session.apply(result.tuning)
        robot.shooter.target = robot.shooter.target ?: nl.beargineers.platform.units.AngularVelocity.ZERO
        host.runner.tick()
        val written = motor.velocityGains!!
        assertEquals(parse(result.suggestions.single().value).p, written.p)
    }

    @Test
    fun aMotorNotConnectedToTheWheelIsFound() {
        // Two motors for one wheel, but the belt of "left" is off: it spins freely, and "right" turns the wheel alone
        Config.load("")
        val twoHost = TestFtcHost()
        val left = FakeMotor()
        val right = FakeMotor()
        twoHost.hardware.add("left", left.device)
        twoHost.hardware.add("right", right.device)
        val twoMotors = object : Robot(twoHost) {
            val shooter = Flywheel(
                this, "shooter", ticksPerTurn = 28.0,
                motors = mapOf("left" to com.qualcomm.robotcore.hardware.DcMotorSimple.Direction.FORWARD,
                    "right" to com.qualcomm.robotcore.hardware.DcMotorSimple.Direction.FORWARD),
            )
        }
        twoHost.runner.init()
        val twoSession = TuningSession(twoMotors)
        val free = SpunWheel(left, lag = 0.05, friction = 100.0)
        val loaded = SpunWheel(right, lag = 0.6, friction = 1500.0)
        var result: TuningResult? = null
        twoHost.runner.start { result = twoSession.run(twoSession.find("shooter: find gains")!!) }
        var loops = 0
        while (result == null && loops++ < 10_000) {
            free.run(10)
            loaded.run(10)
            twoHost.time += 10.milliseconds
            twoHost.runner.tick()
        }
        val found = result ?: error("still finding gains after 100 s")
        assertEquals(TuningOutcome.FAILED, found.outcome, found.summary)
        assertTrue("left spins at" in found.summary && "is left connected to it" in found.summary, found.summary)
        assertTrue(found.suggestions.isEmpty())
        assertEquals(0.0, left.power)
        assertEquals(0.0, right.power)
    }

    @Test
    fun aWheelThatDoesntSpinSaysWhy() {
        // An encoder that isn't plugged in: the speed reads zero whatever the power
        var result: TuningResult? = null
        host.runner.start { result = session.run(session.find("shooter: find gains")!!) }
        var loops = 0
        while (result == null && loops++ < 3000) {
            host.time += 10.milliseconds
            host.runner.tick()
        }
        assertEquals(TuningOutcome.FAILED, result!!.outcome)
        assertTrue("didn't spin at power 0.50" in result!!.problem!!, result!!.problem)
        assertEquals(0.0, motor.power, "stopped")
    }
}
