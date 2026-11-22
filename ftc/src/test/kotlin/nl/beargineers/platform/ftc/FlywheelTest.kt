package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorSimple
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.units.rpm
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private class TwoMotorRobot(host: RobotHost) : Robot(host) {
    val shooter = Flywheel(
        this, "shooter", ticksPerTurn = 28.0,
        motors = mapOf("fly1" to DcMotorSimple.Direction.REVERSE, "fly2" to DcMotorSimple.Direction.FORWARD),
    )
}

private class ShootingRobot(host: RobotHost) : Robot(host) {
    // A goBILDA 6000 RPM: 28 ticks per turn, so 1 rpm is 28 / 60 ticks per second
    val nectar = Flywheel(this, "nectar", device = "nectarShooter", ticksPerTurn = 28.0)
}

class FlywheelTest {
    private val host = TestFtcHost()
    private val motor = FakeMotor()
    private lateinit var robot: ShootingRobot

    @BeforeTest
    fun setUp() {
        Config.load("")
        host.hardware.add("nectarShooter", motor.device)
        robot = ShootingRobot(host)
        host.runner.init()
    }

    private fun spinning(rpm: Double) {
        motor.ticksPerSecond = rpm * 28 / 60
    }

    private fun run(time: Duration) {
        repeat((time / 10.milliseconds).toInt()) {
            host.time += 10.milliseconds
            host.runner.tick()
        }
    }

    @Test
    fun theHubHoldsTheTargetAndTheWheelCoastsWithoutOne() {
        val nectar = robot.nectar
        assertNull(nectar.target)
        assertEquals(DcMotor.ZeroPowerBehavior.FLOAT, motor.zeroPowerBehavior)

        nectar.target = 3600.rpm
        assertEquals(1680.0, motor.targetTicksPerSecond!!, 1e-9)
        assertEquals(3600.0, nectar.target!!.inRpm, 1e-9)

        nectar.coast()
        assertNull(nectar.target)
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, motor.mode)
        assertEquals(0.0, motor.power)
    }

    @Test
    fun readyOnceSteadyNearTheTarget() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3000.0)
        run(200.milliseconds)
        assertFalse(nectar.isReady, "too slow")

        spinning(3550.0)
        run(50.milliseconds)
        assertFalse(nectar.isReady, "close, but not for long enough")
        run(100.milliseconds)
        assertTrue(nectar.isReady)

        // A shot takes speed away
        spinning(3300.0)
        run(60.milliseconds)
        assertFalse(nectar.isReady)
        spinning(3600.0)
        run(200.milliseconds)
        assertTrue(nectar.isReady)

        nectar.coast()
        run(10.milliseconds)
        assertFalse(nectar.isReady, "never ready while coasting")
    }

    @Test
    fun aNewTargetNeedsTheWheelToGetThereRightAway() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3600.0)
        run(200.milliseconds)
        assertTrue(nectar.isReady)
        nectar.target = 4100.rpm
        assertFalse(nectar.isReady, "not even until the next loop")
    }

    @Test
    fun aSmallChangeOfTargetKeepsItReady() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3600.0)
        run(200.milliseconds)
        nectar.target = 3650.rpm
        assertTrue(nectar.isReady, "following a distance doesn't make it wait")
    }

    @Test
    fun onceReadyAWobbleAtTheEdgeDoesNotFlicker() {
        val nectar = robot.nectar
        nectar.target = 2200.rpm
        spinning(2230.0)
        run(200.milliseconds)
        assertTrue(nectar.isReady)
        // Readings at the edge of 3%, one encoder count apart
        repeat(10) {
            spinning(if (it % 2 == 0) 2271.0 else 2229.0)
            run(50.milliseconds)
            assertTrue(nectar.isReady, "reading ${it + 1}")
        }
        // A shot's dip below the target ends it at the same band as for getting ready
        spinning(2120.0)
        run(50.milliseconds)
        assertFalse(nectar.isReady, "3.6% below")
    }

    @Test
    fun whileShootingTheSpeedIsReadEveryTick() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3600.0)
        run(200.milliseconds)
        assertTrue(nectar.isReady)
        assertFalse(nectar.isShooting)

        var shotDuring: Boolean? = null
        host.runner.start {
            nectar.shooting {
                shotDuring = nectar.isShooting
                // A 4% dip, as a ball takes
                spinning(3450.0)
                nextTick()
                nextTick()
                shotDuring = shotDuring!! && !nectar.isReady
            }
        }
        run(30.milliseconds)
        assertEquals(true, shotDuring, "read on the next tick, and ready no more")
        assertFalse(nectar.isShooting, "back to readInterval after the block")
    }

    @Test
    fun afterAShotReadingsFromBeforeItDoNotCount() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3600.0)
        run(200.milliseconds)
        assertTrue(nectar.isReady)

        nectar.shotFired()
        assertFalse(nectar.isReady, "right away")
        // The readings still show the speed from before the shot for a while
        run(90.milliseconds)
        assertFalse(nectar.isReady)
        spinning(3400.0)
        run(60.milliseconds)
        assertFalse(nectar.isReady, "the dip shows up")
        spinning(3600.0)
        run(90.milliseconds)
        assertFalse(nectar.isReady, "back, but not steady for long enough yet")
        run(60.milliseconds)
        assertTrue(nectar.isReady)
    }

    @Test
    fun theSpeedIsReadEveryReadInterval() {
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(1000.0)
        run(10.milliseconds)
        assertEquals(1000.0, nectar.speed.inRpm, 1e-6)
        spinning(2000.0)
        run(30.milliseconds)
        assertEquals(1000.0, nectar.speed.inRpm, 1e-6, "not read again yet")
        run(20.milliseconds)
        assertEquals(2000.0, nectar.speed.inRpm, 1e-6)
    }

    @Test
    fun readinessSettingsFromConfig() {
        Config.load("nectar.readyWithin = 0.01\nnectar.steadyFor = 0ms")
        val nectar = robot.nectar
        nectar.target = 3600.rpm
        spinning(3550.0)
        run(60.milliseconds)
        assertFalse(nectar.isReady, "1.4% off is too far now")
        spinning(3590.0)
        run(60.milliseconds)
        assertTrue(nectar.isReady)
    }

    @Test
    fun twoMotorsHoldTheSameTargetAndTheSpeedIsTheirAverage() {
        val fly1 = FakeMotor()
        val fly2 = FakeMotor()
        val host = TestFtcHost()
        host.hardware.add("fly1", fly1.device)
        host.hardware.add("fly2", fly2.device)
        Config.load("shooter.hubVelocityGains = p=300, f=31\nshooter.fly2.hubVelocityGains = p=250, f=31")
        val robot = TwoMotorRobot(host).also { host.runner.init() }
        val shooter = robot.shooter
        assertEquals(listOf("shooter.fly1", "shooter.fly2"), shooter.motors.map { it.path })
        assertEquals(DcMotorSimple.Direction.REVERSE, fly1.direction)
        assertEquals(DcMotorSimple.Direction.FORWARD, fly2.direction)
        assertEquals(300.0, fly1.velocityGains!!.p, "the wheel's gains")
        assertEquals(250.0, fly2.velocityGains!!.p, "a motor's own setting goes first")

        shooter.target = 3600.rpm
        assertEquals(1680.0, fly1.targetTicksPerSecond!!, 1e-9)
        assertEquals(1680.0, fly2.targetTicksPerSecond!!, 1e-9)

        fly1.ticksPerSecond = 3580.0 * 28 / 60
        fly2.ticksPerSecond = 3620.0 * 28 / 60
        host.time += 10.milliseconds
        host.runner.tick()
        assertEquals(3600.0, shooter.speed.inRpm, 1e-6)

        shooter.coast()
        assertEquals(0.0, fly1.power)
        assertEquals(0.0, fly2.power)
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, fly2.mode)
    }

    @Test
    fun aMotorWhoseEncoderMeasuresNothingIsReported() {
        val fly1 = FakeMotor()
        val fly2 = FakeMotor()
        val logged = mutableListOf<String>()
        val host = TestFtcHost(log = { logged += it })
        host.hardware.add("fly1", fly1.device)
        host.hardware.add("fly2", fly2.device)
        val robot = TwoMotorRobot(host).also { host.runner.init() }
        robot.shooter.target = 1500.rpm
        fly1.ticksPerSecond = 1500.0 * 28 / 60
        repeat(20) {
            host.time += 10.milliseconds
            host.runner.tick()
        }
        val reports = logged.filter { "measures" in it }
        assertEquals(1, reports.size, "once: $logged")
        assertTrue("fly2 measures 0 rpm while another of the wheel's motors measures 1500" in reports[0], reports[0])
    }
}
