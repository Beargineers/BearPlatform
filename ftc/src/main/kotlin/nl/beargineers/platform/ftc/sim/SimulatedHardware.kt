package nl.beargineers.platform.ftc.sim

import com.qualcomm.hardware.broadcom.BroadcomColorSensor
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.DeviceStatus
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.EncoderDirection
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.Register
import com.qualcomm.robotcore.hardware.AnalogInput
import com.qualcomm.robotcore.hardware.AnalogInputController
import com.qualcomm.robotcore.hardware.CRServo
import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.DcMotorSimple
import com.qualcomm.robotcore.hardware.DigitalChannel
import com.qualcomm.robotcore.hardware.DigitalChannelController
import com.qualcomm.robotcore.hardware.DistanceSensor
import com.qualcomm.robotcore.hardware.HardwareMap
import com.qualcomm.robotcore.hardware.I2cDeviceSynchSimple
import com.qualcomm.robotcore.hardware.LED
import com.qualcomm.robotcore.hardware.NormalizedColorSensor
import com.qualcomm.robotcore.hardware.NormalizedRGBA
import com.qualcomm.robotcore.hardware.PIDFCoefficients
import com.qualcomm.robotcore.hardware.PwmControl
import com.qualcomm.robotcore.hardware.Servo
import com.qualcomm.robotcore.hardware.VoltageSensor
import org.firstinspires.ftc.robotcore.external.navigation.AngleUnit
import org.firstinspires.ftc.robotcore.external.navigation.DistanceUnit
import org.firstinspires.ftc.robotcore.external.navigation.UnnormalizedAngleUnit
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.time.DurationUnit

/**
 * The robot configuration in the simulator: any device the robot's code asks for is there, created as it first asks.
 * Motors, servos, sensors and the Pinpoint are simulated; other devices that the SDK defines as interfaces answer
 * zero, false or null, and those it defines as classes are missing, so the robot's code reports them as it would on a
 * robot without them.
 */
internal class SimulatedHardwareMap(private val robot: SimulatedRobot) : HardwareMap(null, null) {
    private val devices = mutableMapOf<String, Any>()

    // What simulates each device, by the device
    private val simulations = IdentityHashMap<Any, Any>()

    init {
        voltageSensor.put("battery", fake<VoltageSensor> { method, _ ->
            when (method) {
                "getVoltage" -> robot.batteryVoltage
                "getDeviceName" -> "Simulated battery"
                else -> Unanswered
            }
        })
    }

    @Synchronized
    override fun <T> tryGet(classOrInterface: Class<out T>, deviceName: String): T? {
        val device = devices[deviceName]?.takeIf { classOrInterface.isInstance(it) }
            ?: create(classOrInterface, deviceName)?.also { devices[deviceName] = it }
        @Suppress("UNCHECKED_CAST")
        return device as T?
    }

    /** What simulates [device], like the [SimulatedMotor] of a motor; null for a device that is only a fake */
    @Synchronized
    fun simulated(device: Any): Any? = simulations[device]

    private fun create(type: Class<*>, name: String): Any? = when (type) {
        DcMotorEx::class.java, DcMotor::class.java, DcMotorSimple::class.java -> SimulatedMotor(robot).let { simulating(it.device, it) }
        Servo::class.java -> SimulatedServo(robot).let { simulating(it.device, it) }
        CRServo::class.java -> SimulatedCRServo().device
        GoBildaPinpointDriver::class.java -> SimulatedPinpoint(robot)
        AnalogInput::class.java -> SimulatedAnalogInput().let { simulating(it.device, it) }
        // A switch or beam break that isn't pressed or broken: its line high
        DigitalChannel::class.java -> fake<DigitalChannel> { method, _ -> if (method == "getState") true else Unanswered }
        LED::class.java -> LED(fake<DigitalChannelController> { _, _ -> Unanswered }, 0)
        // Seeing the balls in its line of sight, if the robot's simulation puts it on the robot; nothing otherwise
        DistanceSensor::class.java -> fake<DistanceSensor> { method, args ->
            if (method == "getDistance") distance(name, args[0] as DistanceUnit) else Unanswered
        }
        // REV's Color Sensor V3, as the SDK offers it, seeing a ball's color like the distance sensor sees the ball
        NormalizedColorSensor::class.java -> fakeOf<NormalizedColorSensor>(BroadcomColorSensor::class.java, DistanceSensor::class.java) { method, args ->
            when (method) {
                "getNormalizedColors" -> colors(name)
                "getDistance" -> distance(name, args[0] as DistanceUnit)
                "getParameters" -> BroadcomColorSensor.Parameters.createForAPDS9151()
                "initialize" -> true
                else -> Unanswered
            }
        }
        else -> if (type.isInterface) fakeOf<Any>(type) { _, _ -> Unanswered } else null
    }

    private fun simulating(device: Any, simulation: Any): Any = device.also { simulations[it] = simulation }

    private fun distance(device: String, unit: DistanceUnit): Double =
        robot.now { robot.arena.distanceSeen(device) }?.let(unit::fromCm) ?: DistanceSensor.distanceOutOfRange

    // The color of the ball the sensor sees, as REV's sensor reports it, from 0 to 1; dark without one
    private fun colors(device: String): NormalizedRGBA {
        val ball = robot.now { robot.arena.ballSeen(device) } ?: return NormalizedRGBA()
        val hex = ball.kind.color.removePrefix("#").takeIf { it.length == 6 && it.all(Char::isLetterOrDigit) } ?: return NormalizedRGBA()
        return NormalizedRGBA().apply {
            red = hex.substring(0, 2).toInt(16) / 255f
            green = hex.substring(2, 4).toInt(16) / 255f
            blue = hex.substring(4, 6).toInt(16) / 255f
            alpha = 1f
        }
    }
}

/**
 * A motor: its speed follows the power it is sent, or the speed the hub holds it at, with a lag (see
 * [SimulationSettings]), and its encoder counts. Its speed is in its own direction, whichever way it is set to turn, as
 * the SDK turns both the power and the encoder around.
 */
internal class SimulatedMotor(private val robot: SimulatedRobot) {
    /** Whether it spins a flywheel, which takes longer to change speed */
    @Volatile
    var isFlywheel = false

    private var power = 0.0
    private var targetTicksPerSecond: Double? = null
    private var direction = DcMotorSimple.Direction.FORWARD
    private var mode = DcMotor.RunMode.RUN_WITHOUT_ENCODER
    private var zeroPowerBehavior = DcMotor.ZeroPowerBehavior.BRAKE
    private var gains = PIDFCoefficients(10.0, 3.0, 0.0, 0.0)

    // Its encoder, in ticks, and its speed, in ticks per second
    private var position = 0.0
    private var speed = 0.0
    private var last: Long? = null

    val device: DcMotorEx = fake { method, args ->
        synchronized(this) {
            advance()
            when (method) {
                "setPower" -> {
                    power = args[0] as Double
                    targetTicksPerSecond = null
                }
                "getPower" -> power
                "setVelocity" -> if (args.size == 1) {
                    // Like the SDK: a target velocity puts the hub in its speed mode
                    targetTicksPerSecond = args[0] as Double
                    mode = DcMotor.RunMode.RUN_USING_ENCODER
                } else Unanswered
                "getVelocity" -> if (args.isEmpty()) speed else Unanswered
                "getCurrentPosition" -> position.roundToInt()
                "setMode" -> {
                    mode = args[0] as DcMotor.RunMode
                    if (mode == DcMotor.RunMode.STOP_AND_RESET_ENCODER) position = 0.0
                }
                "getMode" -> mode
                "setDirection" -> direction = args[0] as DcMotorSimple.Direction
                "getDirection" -> direction
                "setZeroPowerBehavior" -> zeroPowerBehavior = args[0] as DcMotor.ZeroPowerBehavior
                "getZeroPowerBehavior" -> zeroPowerBehavior
                "getPIDFCoefficients" -> gains
                "setPIDFCoefficients" -> gains = args[1] as PIDFCoefficients
                "getDeviceName" -> "Simulated motor"
                else -> Unanswered
            }
        }
    }

    /** Its speed now, in ticks per second */
    @Synchronized
    fun speedNow(): Double {
        advance()
        return speed
    }

    /** Takes [share] of its speed away, as a ball a flywheel shoots does */
    @Synchronized
    fun slowDown(share: Double) {
        advance()
        speed *= 1 - share
    }

    // How the speed and the encoder changed since the last call: towards the target speed, exactly, as the power stayed
    private fun advance() {
        val now = robot.clock()
        val seconds = (now - (last ?: now)) / 1e9
        last = now
        if (seconds <= 0) return
        val settings = robot.settings
        val top = settings.motorSpeed * robot.batteryVoltage / NOMINAL_VOLTAGE
        val holding = targetTicksPerSecond
        val target = holding?.coerceIn(-top, top) ?: (power * top)
        var lag = (if (isFlywheel) settings.flywheelLag else settings.motorLag).toDouble(DurationUnit.SECONDS)
        if (holding == null && power == 0.0 && zeroPowerBehavior == DcMotor.ZeroPowerBehavior.FLOAT) lag *= COASTING
        if (lag <= 0) {
            position += target * seconds
            speed = target
            return
        }
        val decay = exp(-seconds / lag)
        position += target * seconds + (speed - target) * lag * (1 - decay)
        speed = target + (speed - target) * decay
    }

    private companion object {
        const val NOMINAL_VOLTAGE = 12.0
        /** How many times as long a motor takes to coast down than to brake */
        const val COASTING = 5.0
    }
}

/**
 * A servo: turns to the position it is sent at a servo's speed (see [SimulationSettings.servoTravel]), from position
 * 0. Keeps the pulse widths it is set to, as the SDK's servos are [PwmControl] too.
 */
internal class SimulatedServo(private val robot: SimulatedRobot) {
    private var position = Double.NaN
    private var actual = 0.0
    private var last: Long? = null
    private var direction = Servo.Direction.FORWARD
    private var pwmRange = PwmControl.PwmRange.defaultRange

    val device: Servo = fakeOf(Servo::class.java, PwmControl::class.java) { method, args ->
        synchronized(this) {
            advance()
            when (method) {
                "setPosition" -> position = args[0] as Double
                "getPosition" -> position
                "setDirection" -> direction = args[0] as Servo.Direction
                "getDirection" -> direction
                "setPwmRange" -> pwmRange = args[0] as PwmControl.PwmRange
                "getPwmRange" -> pwmRange
                "getDeviceName" -> "Simulated servo"
                else -> Unanswered
            }
        }
    }

    /** Where the servo really is now, from 0 to 1: on its way to the position it was sent */
    @Synchronized
    fun actualPosition(): Double {
        advance()
        return actual
    }

    private fun advance() {
        val now = robot.clock()
        val seconds = (now - (last ?: now)) / 1e9
        last = now
        val target = position
        if (target.isNaN()) return
        val travel = robot.settings.servoTravel.toDouble(DurationUnit.SECONDS)
        val step = if (travel <= 0) 1.0 else seconds / travel
        actual = if (target > actual) min(target, actual + step) else max(target, actual - step)
    }
}

/** An analog input: its voltage comes from [source], like an encoder's from its servo; 0 V without one */
internal class SimulatedAnalogInput {
    @Volatile
    var source: (() -> Double)? = null

    val device = AnalogInput(fake<AnalogInputController> { method, _ ->
        when (method) {
            "getAnalogInputVoltage" -> source?.invoke() ?: 0.0
            "getMaxAnalogInputVoltage" -> 3.3
            else -> Unanswered
        }
    }, 0)
}

/** A continuous rotation servo: keeps the power it is sent */
internal class SimulatedCRServo {
    @Volatile var power = 0.0
    private var direction = DcMotorSimple.Direction.FORWARD
    private var pwmRange = PwmControl.PwmRange.defaultRange

    val device: CRServo = fakeOf(CRServo::class.java, PwmControl::class.java) { method, args ->
        when (method) {
            "setPower" -> power = args[0] as Double
            "getPower" -> power
            "setDirection" -> direction = args[0] as DcMotorSimple.Direction
            "getDirection" -> direction
            "setPwmRange" -> pwmRange = args[0] as PwmControl.PwmRange
            "getPwmRange" -> pwmRange
            "getDeviceName" -> "Simulated continuous servo"
            else -> Unanswered
        }
    }
}

/**
 * A goBILDA Pinpoint on the simulated robot: reports where the robot is, as the real one does, from where it was when
 * the Pinpoint was last reset, in its own frame. Its settings, like the pods' offsets, make no difference: it measures
 * the robot's center exactly.
 */
internal class SimulatedPinpoint(private val robot: SimulatedRobot) :
    GoBildaPinpointDriver(fake<I2cDeviceSynchSimple> { _, _ -> Unanswered }, true) {
    // Where the robot was at the last reset: cm, cm, radians
    private var originX = 0.0
    private var originY = 0.0
    private var originHeading = 0.0

    // The last reading, in the Pinpoint's frame: mm, mm, radians, and per second
    private var x = 0.0
    private var y = 0.0
    private var heading = 0.0
    private var velocityX = 0.0
    private var velocityY = 0.0
    private var turning = 0.0

    init {
        resetPosAndIMU()
    }

    @Synchronized
    override fun resetPosAndIMU() {
        val state = robot.state()
        originX = state.x
        originY = state.y
        originHeading = state.heading
        update()
    }

    @Synchronized
    override fun update() {
        val state = robot.state()
        val cos = cos(-originHeading)
        val sin = sin(-originHeading)
        val dx = state.x - originX
        val dy = state.y - originY
        x = (dx * cos - dy * sin) * 10
        y = (dx * sin + dy * cos) * 10
        heading = normalized(state.heading - originHeading)
        velocityX = (state.velocityX * cos - state.velocityY * sin) * 10
        velocityY = (state.velocityX * sin + state.velocityY * cos) * 10
        turning = state.turning
    }

    @Synchronized
    override fun getPosX(unit: DistanceUnit) = unit.fromMm(x)

    @Synchronized
    override fun getPosY(unit: DistanceUnit) = unit.fromMm(y)

    @Synchronized
    override fun getHeading(unit: AngleUnit) = unit.fromRadians(heading)

    @Synchronized
    override fun getVelX(unit: DistanceUnit) = unit.fromMm(velocityX)

    @Synchronized
    override fun getVelY(unit: DistanceUnit) = unit.fromMm(velocityY)

    @Synchronized
    override fun getHeadingVelocity(unit: UnnormalizedAngleUnit) = unit.fromRadians(turning)

    override fun getDeviceStatus() = DeviceStatus.READY
    override fun getDeviceVersion() = 3
    override fun getDeviceName() = "Simulated goBILDA Pinpoint"
    override fun setOffsets(xOffset: Double, yOffset: Double, unit: DistanceUnit) {}
    override fun setEncoderResolution(ticksPerUnit: Double, unit: DistanceUnit) {}
    override fun setEncoderDirections(xEncoder: EncoderDirection, yEncoder: EncoderDirection) {}
    override fun setYawScalar(yawOffset: Double) {}
    override fun setBulkReadScope(vararg registers: Register) {}

    private fun normalized(radians: Double): Double {
        var angle = radians % (2 * PI)
        if (angle > PI) angle -= 2 * PI
        if (angle <= -PI) angle += 2 * PI
        return angle
    }
}
