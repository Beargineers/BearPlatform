package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.PwmControl
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.config.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import nl.beargineers.platform.units.rpm

private class TurretRobot(host: RobotHost) : Robot(host) {
    val turret = Motor(this, "turret", ticksPerTurn = 384.5, keepZero = true)
}

private class FlywheelRobot(host: RobotHost) : Robot(host) {
    val flywheel = Motor(this, "flywheel", velocityControl = true)
}

private class ShooterRobot(host: RobotHost) : Robot(host) {
    // goBILDA 6000 RPM: 28 ticks per turn of the output shaft
    val shooter = Motor(this, "flywheel", ticksPerTurn = 28.0, brake = false)
}

private class GearedRobot(host: RobotHost) : Robot(host) {
    val table = Motor(this, "flywheel", ticksPerTurn = 28.0, gearRatio = 2.4)
}

private class LatchRobot(host: RobotHost) : Robot(host) {
    val latch = PositionServo(this, "latch")
}

class MotorAndServoTest {
    private val motor = FakeMotor()
    private val servo = FakeServo()

    @BeforeTest
    fun setUp() {
        Config.load("")
        Motor.KeptZeros.forget()
    }

    /** A new opmode: a new host and robot, on the same devices */
    private fun <R : Robot> opMode(robot: (RobotHost) -> R): Pair<TestFtcHost, R> {
        val host = TestFtcHost()
        host.hardware.add("turret", motor.device)
        host.hardware.add("flywheel", motor.device)
        host.hardware.add("latch", servo.device)
        return host to robot(host).also { host.runner.init() }
    }

    private fun TestFtcHost.run(time: Duration) {
        repeat((time / 10.milliseconds).toInt()) {
            this.time += 10.milliseconds
            runner.tick()
        }
    }

    @Test
    fun keepZeroSharesTheZeroWithTheNextOpModes() {
        motor.position = 1000
        val (_, auto) = opMode(::TurretRobot)
        assertEquals(0, auto.turret.ticks)
        motor.position = 1100

        val (_, teleOp) = opMode(::TurretRobot)
        assertEquals(100, teleOp.turret.ticks, "the zero from the first INIT")

        teleOp.turret.resetPosition()
        val (_, next) = opMode(::TurretRobot)
        assertEquals(0, next.turret.ticks, "a new zero, for the following opmodes too")
    }

    @Test
    fun withoutKeepZeroEveryOpModeStartsFromZero() {
        motor.position = 1000
        opMode(::TurretRobot)
        motor.position = 1100
        Config.load("turret.keepZero = no")
        val (_, next) = opMode(::TurretRobot)
        assertEquals(0, next.turret.ticks)
    }

    @Test
    fun velocityControlStopsAMotorWhoseEncoderDoesNotMove() {
        val (host, robot) = opMode(::FlywheelRobot)
        robot.flywheel.power = 0.5
        host.run(300.milliseconds)
        assertEquals(0.5, motor.power, "not yet")

        host.run(400.milliseconds)
        assertEquals(0.0, motor.power)
        robot.flywheel.power = 0.8
        assertEquals(0.0, motor.power, "stays stopped")

        val telemetry = host.runner.telemetry
        host.time += 100.milliseconds
        telemetry.startLoop()
        host.runner.tick()
        assertTrue(telemetry.finishLoop()!!.any { it.startsWith("flywheel: stopped: its encoder doesn't move") })
    }

    @Test
    fun velocityControlLeavesAMovingMotorAlone() {
        val (host, robot) = opMode(::FlywheelRobot)
        robot.flywheel.power = 0.5
        repeat(100) {
            motor.position += 10
            host.run(10.milliseconds)
        }
        assertEquals(0.5, motor.power)
    }

    @Test
    fun theHubHoldsATargetVelocityInRealUnits() {
        val (_, robot) = opMode(::ShooterRobot)
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, motor.mode)
        assertEquals(null, robot.shooter.targetVelocity)

        robot.shooter.targetVelocity = 3600.rpm
        assertEquals(DcMotor.RunMode.RUN_USING_ENCODER, motor.mode)
        assertEquals(1680.0, motor.targetTicksPerSecond!!, 1e-9, "3600 rpm at 28 ticks per turn")
        assertEquals(3600.0, robot.shooter.targetVelocity!!.inRpm, 1e-9)
    }

    @Test
    fun aTargetVelocityIsSentOnlyWhenItChangesEnough() {
        val (_, robot) = opMode(::ShooterRobot)
        robot.shooter.targetVelocity = 3600.rpm
        robot.shooter.targetVelocity = 3610.rpm
        robot.shooter.targetVelocity = 3590.rpm
        assertEquals(1, motor.velocityWrites, "within half a percent: nothing sent")
        assertEquals(3590.0, robot.shooter.targetVelocity!!.inRpm, 1e-9, "the target is still what was asked for")
        robot.shooter.targetVelocity = 3700.rpm
        assertEquals(2, motor.velocityWrites)
        robot.shooter.targetVelocity = 0.rpm
        assertEquals(0.0, motor.targetTicksPerSecond)
        assertEquals(DcMotor.RunMode.RUN_USING_ENCODER, motor.mode, "zero is held, by the hub's speed control")
    }

    @Test
    fun powerTakesTheMotorBackFromTheHubsSpeedControl() {
        val (host, robot) = opMode(::ShooterRobot)
        robot.shooter.targetVelocity = 3600.rpm
        robot.shooter.power = 0.0
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, motor.mode)
        assertEquals(0.0, motor.power)
        assertEquals(null, robot.shooter.targetVelocity)

        robot.shooter.targetVelocity = 3600.rpm
        host.runner.stop()
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, motor.mode, "stopping coasts, without the hub's speed control")
        assertEquals(0.0, motor.power)
    }

    @Test
    fun withVelocityControlPowerStillReplacesATarget() {
        Config.load("flywheel.velocityControl = yes")
        val (_, robot) = opMode(::ShooterRobot)
        robot.shooter.power = 0.4
        robot.shooter.targetVelocity = 3600.rpm
        val writes = motor.powerWrites
        robot.shooter.power = 0.4
        assertEquals(writes + 1, motor.powerWrites, "the same power as before, sent again to replace the target")
        assertEquals(DcMotor.RunMode.RUN_USING_ENCODER, motor.mode)
    }

    @Test
    fun targetVelocityIsAtTheOutputAfterTheGears() {
        val (_, robot) = opMode(::GearedRobot)
        robot.table.targetVelocity = 60.rpm
        assertEquals(60.0 / 60 * 28 * 2.4, motor.targetTicksPerSecond!!, 1e-9)
    }

    @Test
    fun aTargetVelocityNeedsTheEncodersResolution() {
        val (_, robot) = opMode(::FlywheelRobot)
        val thrown = assertFailsWith<IllegalStateException> { robot.flywheel.targetVelocity = 3600.rpm }
        assertTrue("flywheel.ticksPerTurn" in thrown.message!!, thrown.message)
        assertTrue("28 for goBILDA 6000 RPM" in thrown.message!!, thrown.message)
    }

    @Test
    fun theHubsGainsComeFromConfig() {
        Config.load("flywheel.hubVelocityGains = p=12, i=1.2, d=0, f=11.7")
        val (host, _) = opMode(::ShooterRobot)
        val gains = motor.velocityGains!!
        assertEquals(listOf(12.0, 1.2, 0.0, 11.7), listOf(gains.p, gains.i, gains.d, gains.f))
        host.run(100.milliseconds)
        assertEquals(1, motor.gainWrites, "sent once")

        Config.load("flywheel.hubVelocityGains = 14, 1.4, 0, 11.7")
        host.run(10.milliseconds)
        assertEquals(14.0, motor.velocityGains!!.p)
        assertEquals(2, motor.gainWrites)
    }

    @Test
    fun withoutGainsTheHubKeepsItsOwnAndTheFirstTargetLogsThem() {
        val logged = mutableListOf<String>()
        val host = TestFtcHost(log = { logged += it })
        host.hardware.add("flywheel", motor.device)
        val robot = ShooterRobot(host).also { host.runner.init() }
        assertEquals(0, motor.gainWrites)

        robot.shooter.targetVelocity = 3600.rpm
        robot.shooter.targetVelocity = 4000.rpm
        val reports = logged.filter { "speed control has gains" in it }
        assertEquals(1, reports.size, "$logged")
        assertTrue("p=10.0, i=3.0, d=0.0, f=0.0, left from before. Set flywheel.hubVelocityGains" in reports[0], reports[0])
    }

    @Test
    fun aTargetVelocityWithAnEncoderThatDoesNotMoveIsStopped() {
        val (host, robot) = opMode(::ShooterRobot)
        robot.shooter.targetVelocity = 3600.rpm
        host.run(1.seconds)
        assertEquals(3600.0, robot.shooter.targetVelocity!!.inRpm, 1e-9, "the hub raises the power gradually: still starting")
        host.run(1.seconds)
        assertEquals(DcMotor.RunMode.RUN_WITHOUT_ENCODER, motor.mode)
        assertEquals(0.0, motor.power)
        assertEquals(null, robot.shooter.targetVelocity)
        robot.shooter.targetVelocity = 3600.rpm
        assertEquals(null, robot.shooter.targetVelocity, "stays stopped")
    }

    @Test
    fun aTargetVelocityWithAMovingEncoderKeepsGoing() {
        val (host, robot) = opMode(::ShooterRobot)
        robot.shooter.targetVelocity = 3600.rpm
        repeat(100) {
            motor.position += 17
            host.run(10.milliseconds)
        }
        assertEquals(3600.0, robot.shooter.targetVelocity!!.inRpm, 1e-9)
        assertEquals(1, motor.velocityWrites)
    }

    @Test
    fun pulseWidthsFromConfig() {
        val (host, _) = opMode(::LatchRobot)
        assertEquals(PwmControl.PwmRange.defaultRange.usPulseLower, servo.pwmRange.usPulseLower)
        Config.load("latch.pwmMin = 500\nlatch.pwmMax = 2500")
        host.run(10.milliseconds)
        assertEquals(500.0, servo.pwmRange.usPulseLower)
        assertEquals(2500.0, servo.pwmRange.usPulseUpper)
    }
}
