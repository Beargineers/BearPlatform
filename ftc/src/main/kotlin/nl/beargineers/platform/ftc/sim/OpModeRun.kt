package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode
import com.qualcomm.robotcore.hardware.Gamepad
import com.qualcomm.robotcore.hardware.HardwareMap
import org.firstinspires.ftc.robotcore.external.Telemetry

/**
 * Runs [opMode] the way the Robot Controller app does: its code on a thread of its own, from [init], with [start] and
 * [stop] pressed from outside. Those set the flags the SDK's own [LinearOpMode] checks, as the app does. It reads
 * [gamepads] 1 and 2.
 */
internal class OpModeRun(
    private val opMode: LinearOpMode,
    private val hardware: HardwareMap,
    private val screen: DriverStationScreen,
    private val gamepads: List<Gamepad> = listOf(Gamepad(), Gamepad()),
) {
    private val thread = Thread(::run, "opmode")

    /** What the opmode threw, if it failed */
    @Volatile
    var failure: Throwable? = null
        private set

    /** Whether the opmode's code still runs: it ends after [stop], or when it fails */
    val isRunning: Boolean get() = thread.isAlive

    /** Presses INIT */
    fun init() {
        opMode.hardwareMap = hardware
        opMode.telemetry = screen.telemetry
        opMode.gamepad1 = gamepads[0]
        opMode.gamepad2 = gamepads[1]
        thread.start()
    }

    /** Presses START */
    fun start() = press("isStarted")

    /** Presses STOP, and waits for the opmode to end; one still running after [waitMillis] is interrupted */
    fun stop(waitMillis: Long = 5000) {
        press("stopRequested")
        thread.join(waitMillis)
        if (thread.isAlive) {
            thread.interrupt()
            thread.join(waitMillis)
        }
    }

    private fun run() {
        try {
            opMode.runOpMode()
        } catch (e: InterruptedException) {
            // Stopped
        } catch (e: Throwable) {
            failure = e
        }
    }

    private fun press(flag: String) {
        val field = Class.forName("com.qualcomm.robotcore.eventloop.opmode.OpModeInternal").getDeclaredField(flag)
        field.isAccessible = true
        field.setBoolean(opMode, true)
        // Wakes an opmode waiting in waitForStart()
        val notifier = LinearOpMode::class.java.getDeclaredField("runningNotifier").apply { isAccessible = true }.get(opMode) as Object
        synchronized(notifier) { notifier.notifyAll() }
    }
}

/** The Driver Station's screen: the lines the opmode last sent, as plain text */
internal class DriverStationScreen {
    @Volatile
    var lines: List<String> = emptyList()
        private set

    /** How many times the opmode sent its lines */
    @Volatile
    var updates = 0
        private set

    private val pending = mutableListOf<String>()
    private var html = false

    val telemetry: Telemetry = fake { method, args ->
        synchronized(pending) {
            when (method) {
                "addLine" -> {
                    if (args.isNotEmpty()) pending += args[0].toString()
                    Unanswered
                }
                "addData" -> {
                    val value = if (args.size > 2) String.format(args[1].toString(), *(args[2] as Array<*>)) else args[1].toString()
                    pending += "${args[0]}: $value"
                    Unanswered
                }
                "update" -> {
                    lines = pending.flatMap { if (html) fromHtml(it) else it.split('\n') }
                    pending.clear()
                    updates++
                    true
                }
                "clear", "clearAll" -> pending.clear()
                "setDisplayFormat" -> html = args[0] == Telemetry.DisplayFormat.HTML
                else -> Unanswered
            }
        }
    }

    private fun fromHtml(text: String): List<String> = text.split("<br>").map { line ->
        line.replace(TAG, "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
    }

    private companion object {
        val TAG = Regex("<[^>]*>")
    }
}
