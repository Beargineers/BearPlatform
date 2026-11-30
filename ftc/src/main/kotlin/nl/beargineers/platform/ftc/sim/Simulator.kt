package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.Disabled
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import nl.beargineers.platform.ftc.ConfigFiles
import nl.beargineers.platform.ftc.FtcHost
import nl.beargineers.platform.ftc.RobotConfig
import nl.beargineers.platform.ftc.RobotEnvironment
import nl.beargineers.platform.geometry.Pose
import java.io.File
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.jar.JarFile
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a season module's opmodes on a laptop instead of the Control Hub, on a simulated robot: the opmodes' own code,
 * unchanged. The Gradle plugin's `simulate` task starts it: `./gradlew :TeamCode:simulate --opmode=Auto`.
 *
 * Every device the robot's code asks for is there (see [SimulatedHardwareMap]); a mecanum drive moves the robot, and
 * the Pinpoint reports where it is (see [SimulatedRobot]). The robot's config is the module's [config], and settings
 * the robot keeps between runs, like the remembered choices, go to [settings].
 */
class Simulator(
    /** The module's config file, `src/main/res/raw/config.properties` */
    private val config: File,
    /** Where the simulated robot keeps settings between runs, as the Control Hub does in `FIRST/settings` */
    private val settings: File,
    /** The robot configuration picked on the Driver Station, for robots chosen by it and the config's sections */
    private val robotConfiguration: String? = null,
    /** Where it reports what happens */
    private val output: (String) -> Unit = ::println,
) {
    private val started = System.nanoTime()

    /**
     * Runs [opMode]: INIT, then START after [initFor], then STOP after [runFor]. Reports the log, which has the Driver
     * Station's lines every second, the lines before START and after STOP, and where the robot ended, on the field,
     * which it returns.
     */
    fun run(opMode: Class<out LinearOpMode>, initFor: Duration, runFor: Duration): Pose {
        val robot = SimulatedRobot()
        val previous = RobotEnvironment.current
        RobotEnvironment.current = Laptop()
        try {
            val screen = DriverStationScreen()
            val instance = opMode.getDeclaredConstructor().newInstance()
            val hardware = SimulatedHardwareMap(robot)
            val run = OpModeRun(instance, hardware, screen)

            // The robot's parts move the simulated robot. They are all there, with their config, once the opmode loops
            // in INIT, and updates the Driver Station.
            var attached = false
            fun attach() {
                if (attached || screen.updates == 0) return
                (instance as? FtcHost)?.runner?.robot?.let {
                    robot.attach(it, hardware)
                    attached = true
                }
            }

            output("INIT")
            run.init()
            if (wait(initFor, run, ::attach)) {
                showScreen(screen)
                output("START")
                run.start()
                wait(runFor, run, ::attach)
                output("STOP")
            }
            run.stop()
            showScreen(screen)
            run.failure?.let { output("The opmode failed: ${it.stackTraceToString().lines().take(12).joinToString("\n")}") }
            return robot.pose.also { output("The robot ended at $it") }
        } finally {
            RobotEnvironment.current = previous
        }
    }

    /** Waits [time], doing [each] every few milliseconds; false if the opmode ended meanwhile */
    private fun wait(time: Duration, run: OpModeRun, each: () -> Unit): Boolean {
        val end = System.nanoTime() + time.inWholeNanoseconds
        while (System.nanoTime() < end) {
            each()
            if (!run.isRunning) return false
            Thread.sleep(5)
        }
        return true
    }

    private fun showScreen(screen: DriverStationScreen) {
        for (line in screen.lines) output("  | $line")
    }

    /** The laptop in the Control Hub's place */
    private inner class Laptop : RobotEnvironment {
        override val settings: File get() = this@Simulator.settings
        override val robotConfiguration: String? get() = this@Simulator.robotConfiguration
        override val settingsElsewhere = emptySet<String>()
        override val config = RobotConfig(
            // Edits made while simulating last until the module's config file changes, as on the robot until the next install
            ConfigFiles(File(settings, "BearPlatformConfig"), this@Simulator.config.lastModified().toString()) {
                if (this@Simulator.config.isFile) this@Simulator.config.readText() else ""
            },
        ) { this@Simulator.robotConfiguration }

        override fun info(message: String) = output(String.format(Locale.US, "[%6.2f s] %s", seconds(), message))

        override fun warn(message: String) = output(String.format(Locale.US, "[%6.2f s] ⚠ %s", seconds(), message))

        private fun seconds() = (System.nanoTime() - started) / 1e9
    }

    /** An opmode the Driver Station would list */
    class OpModeEntry(val name: String, val type: Class<out LinearOpMode>, val autonomous: Boolean) {
        override fun toString() = "$name (${if (autonomous) "Autonomous" else "TeleOp"})"
    }

    companion object {
        /**
         * The opmodes among the classes in [places], folders or jars, as the Driver Station lists them: annotated
         * `@TeleOp` or `@Autonomous`, and not `@Disabled`. Only `LinearOpMode`s, like every `CoroutineOpMode`, can be
         * simulated.
         */
        fun opModes(places: List<File>): List<OpModeEntry> = places.flatMap(::classNames).mapNotNull(::opMode).sortedBy { it.name }

        private fun classNames(place: File): List<String> = when {
            place.isDirectory -> place.walk().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(place).path.removeSuffix(".class").replace(File.separatorChar, '.') }.toList()
            place.isFile && place.name.endsWith(".jar") -> JarFile(place).use { jar ->
                jar.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }
                    .map { it.removeSuffix(".class").replace('/', '.') }.toList()
            }
            else -> emptyList()
        }

        private fun opMode(className: String): OpModeEntry? {
            val type = runCatching { Class.forName(className, false, Simulator::class.java.classLoader) }.getOrNull()
                ?.takeIf { LinearOpMode::class.java.isAssignableFrom(it) && !Modifier.isAbstract(it.modifiers) }
                ?.takeIf { !it.isAnnotationPresent(Disabled::class.java) }
                ?: return null
            @Suppress("UNCHECKED_CAST")
            type as Class<out LinearOpMode>
            type.getAnnotation(TeleOp::class.java)?.let { return OpModeEntry(it.name.ifBlank { type.simpleName }, type, false) }
            type.getAnnotation(Autonomous::class.java)?.let { return OpModeEntry(it.name.ifBlank { type.simpleName }, type, true) }
            return null
        }

        /**
         * Runs an opmode from the command line, as the `simulate` task does: `--opmode=Auto`, the opmode's name on the
         * Driver Station; `--robot=betaDecode`, the robot configuration; `--seconds=30`, how long it runs after START
         * (30 for an autonomous, 10 for a TeleOp); `--config=` the module's config file; `--settings=` where the
         * simulated robot keeps its settings; `--opmodes=` the folders and jars with the opmodes, separated like a
         * classpath, by default the whole classpath. Without `--opmode`, lists the opmodes.
         */
        @JvmStatic
        fun main(args: Array<String>) {
            val options = args.mapNotNull { arg ->
                arg.removePrefix("--").split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
            }.toMap()
            val places = options["opmodes"] ?: System.getProperty("java.class.path").orEmpty()
            val opModes = opModes(places.split(File.pathSeparator).filter { it.isNotEmpty() }.map(::File))
            val wanted = options["opmode"]
            if (wanted == null) {
                println(if (opModes.isEmpty()) "No opmodes found" else "Opmodes:\n" + opModes.joinToString("\n") { "  $it" })
                println("Pick one with --opmode=\"name\"")
                exitProcess(0)
            }
            val entry = opModes.firstOrNull { it.name == wanted } ?: opModes.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
            if (entry == null) {
                println("No opmode called \"$wanted\". The opmodes are:\n" + opModes.joinToString("\n") { "  $it" })
                exitProcess(1)
            }
            val simulator = Simulator(
                config = File(options["config"] ?: "src/main/res/raw/config.properties"),
                settings = File(options["settings"] ?: "build/simulator/settings"),
                robotConfiguration = options["robot"],
            )
            println("Simulating $entry" + (options["robot"]?.let { ", robot configuration $it" } ?: ""))
            val runFor = options["seconds"]?.toDouble()?.seconds ?: if (entry.autonomous) 30.seconds else 10.seconds
            simulator.run(entry.type, initFor = 1.seconds, runFor = runFor)
            exitProcess(0)
        }
    }
}
