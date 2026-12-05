package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.Disabled
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import com.qualcomm.robotcore.hardware.Gamepad
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.ConfigFiles
import nl.beargineers.platform.ftc.FtcHost
import nl.beargineers.platform.ftc.RobotChoice
import nl.beargineers.platform.ftc.RobotConfig
import nl.beargineers.platform.ftc.RobotEnvironment
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.telemetry.RobotTelemetry
import java.io.File
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.jar.JarFile
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a season module's opmodes on a laptop instead of the Control Hub, on a simulated robot: the opmodes' own code,
 * unchanged. The Gradle plugin's `simulate` task starts it: `./gradlew :TeamCode:simulate` opens a Driver Station in
 * the browser; `--opmode=Auto` runs one opmode and ends.
 *
 * Every device the robot's code asks for is there (see [SimulatedHardwareMap]); a mecanum drive moves the robot, and
 * the Pinpoint reports where it is (see [SimulatedRobot]). One simulated robot stays on the field from one opmode to the
 * next, as a real one does. With a [season], the field has the season's balls and field elements on it, and with
 * [robotSimulations], the robot's mechanisms handle the balls (see [Arena]). The robot's config is the module's [config], and settings the robot keeps between runs,
 * like the remembered choices, go to [settings]. With [port], the robot's web pages are served on this computer while
 * it is [open], with a Driver Station page (see [SimulatorPages] and [DriverStationPage]).
 *
 * The Driver Station's buttons are [init], [start] and [stop], from the page or from code, like [run]'s.
 */
class Simulator(
    /** The module's config file, `src/main/res/raw/config.properties` */
    private val config: File,
    /** Where the simulated robot keeps settings between runs, as the Control Hub does in `FIRST/settings` */
    private val settings: File,
    /** The robot configuration picked on the Driver Station, for robots chosen by it and the config's sections */
    robotConfiguration: String? = null,
    /** Where it reports what happens */
    private val output: (String) -> Unit = ::println,
    /** The port to serve the robot's web pages on, like the Control Hub's 8080, or the next free one; none without */
    private val port: Int? = null,
    /** The opmodes the Driver Station lists */
    val opModes: List<OpModeEntry> = emptyList(),
    /** The robot configurations the Driver Station offers to pick from */
    val robotConfigurations: Set<String> = emptySet(),
    /** How long an autonomous runs before the Driver Station stops it, as in a match */
    private val autonomousTime: Duration = 30.seconds,
    /** How long the gamepads keep what they were last sent; the Driver Station page sends them several times a second */
    private val gamepadTimeout: Duration = 1.seconds,
    /**
     * Whether the Driver Station's lines go to [output] too, as the log has them every second and as they are before
     * START and after STOP: where nothing else shows them, but not with the Driver Station page open
     */
    private val linesInOutput: Boolean = true,
    /** The season's field, with its balls and field elements; none has an empty field */
    private val season: SimulatedSeason? = null,
    /** How robots' mechanisms handle balls, by the robot's type */
    robotSimulations: List<RobotSimulation<*>> = emptyList(),
) {
    private val started = System.nanoTime()
    private val robot = SimulatedRobot().apply {
        arena.season = season
        arena.simulations = robotSimulations
    }
    private val laptop = Laptop()
    private val hardware = SimulatedHardwareMap(robot)

    /** Gamepads 1 and 2, as every opmode reads them; the Driver Station page sets them, see [updateGamepad] */
    internal val gamepads = listOf(Gamepad(), Gamepad())

    @Volatile
    private var gamepadsUpdated: Long? = null

    /** The robot configuration picked, for the next INIT */
    @Volatile
    var robotConfiguration: String? = robotConfiguration
        private set

    private var previous: RobotEnvironment? = null
    private var pages: SimulatorPages? = null
    private var supervisor: Thread? = null

    // The opmode run now, or the last one
    private var run: Run? = null

    /** The opmode the Driver Station has selected for the next INIT: the last one, or the TeleOp an autonomous queued */
    @Volatile
    var selected: OpModeEntry? = null
        private set

    /** What the Driver Station shows: whether an opmode is in INIT or running, and how long it has been */
    enum class State { STOPPED, INIT, RUNNING }

    /** The Driver Station's state: [opMode] the one in INIT, running, or that ran last; [seconds] since INIT or START */
    class Status(val state: State, val opMode: OpModeEntry?, val seconds: Double, val remaining: Double?, val failure: String?)

    /** Whether it is open: in the Control Hub's place, its pages served */
    val isOpen: Boolean @Synchronized get() = supervisor != null

    /** Where the simulated robot is, on the field */
    val pose: Pose get() = robot.pose

    /**
     * Takes the Control Hub's place, serves the pages on [port] if it has one, and starts watching the opmodes. Returns
     * the port the pages are served on, or null.
     */
    @Synchronized
    fun open(): Int? {
        check(supervisor == null) { "The simulator is open already" }
        previous = RobotEnvironment.current
        RobotEnvironment.current = laptop
        robot.arena.onShot = { laptop.info("Shot: $it") }
        // The field view draws the season's field before the robot's code says which it is
        season?.let { Config.field = it.field }
        resetField()
        val served = port?.let { first ->
            val pages = SimulatorPages(laptop.config, laptop::info).also { this.pages = it }
            DriverStationPage.register(pages, this)
            pages.start(first).also { served ->
                output(served?.let { "Driver Station: http://localhost:$it${DriverStationPage.PATH}" } ?: "No port from $first on was free for the robot's pages")
            }
        }
        supervisor = Thread(::supervise, "simulator").apply {
            isDaemon = true
            start()
        }
        return served
    }

    /** Stops the opmode, if one runs, and gives the Control Hub's place back */
    fun close() {
        stop()
        synchronized(this) {
            supervisor?.interrupt()
            supervisor = null
            pages?.stop()
            pages = null
            previous?.let { RobotEnvironment.current = it }
            previous = null
        }
    }

    /** Puts the field back as it is at the start of a match: the season's balls where they start, the robot's preloads in it */
    fun resetField() {
        robot.now { robot.arena.reset() }
    }

    /**
     * What the season says about the field, like the score, and where the last shot went; null without a season, or
     * when it says nothing
     */
    val fieldStatus: String?
        get() = robot.now {
            listOfNotNull(robot.arena.status(), robot.arena.lastShot?.let { "Last shot: $it" }).joinToString("\n").ifEmpty { null }
        }

    /** Whether the field has a season's balls and elements on it */
    val hasSeason: Boolean get() = season != null

    /** Picks [configuration] for the next INIT */
    fun pickRobotConfiguration(configuration: String?) {
        robotConfiguration = configuration
    }

    /** Presses INIT for [opMode]; false while another is in INIT or running */
    @Synchronized
    fun init(opMode: OpModeEntry): Boolean {
        check(supervisor != null) { "Open the simulator first" }
        if (run?.let { it.state != State.STOPPED } == true) return false
        selected = opMode
        val instance = opMode.type.getDeclaredConstructor().newInstance()
        val screen = DriverStationScreen()
        val opModeRun = OpModeRun(instance, hardware, screen, gamepads)
        run = Run(opMode, instance, opModeRun, screen)
        output("INIT ${opMode.name}" + (robotConfiguration?.let { ", robot configuration $it" } ?: ""))
        opModeRun.init()
        return true
    }

    /** Presses START; false unless an opmode is in INIT */
    @Synchronized
    fun start(): Boolean {
        val run = run?.takeIf { it.state == State.INIT } ?: return false
        showScreen(run.screen)
        output("START")
        run.state = State.RUNNING
        run.since = System.nanoTime()
        run.opModeRun.start()
        return true
    }

    /** Presses STOP, if an opmode is in INIT or running, and waits for it to end */
    @Synchronized
    fun stop() {
        val run = run?.takeIf { it.state != State.STOPPED } ?: return
        output("STOP")
        end(run)
    }

    // The opmode ended: stopped, timed out, or by itself, as when it failed
    private fun end(run: Run) {
        run.opModeRun.stop()
        run.state = State.STOPPED
        run.since = System.nanoTime()
        showScreen(run.screen)
        run.opModeRun.failure?.let { output("The opmode failed: ${it.stackTraceToString().lines().take(12).joinToString("\n")}") }
        output("The robot is at ${robot.pose}")
        fieldStatus?.let { output("The field: $it") }
        // An autonomous queues its TeleOp, as on the Driver Station
        val next = run.opMode.preselectTeleOp?.let { name -> opModes.firstOrNull { it.name == name } }
        if (next != null) selected = next
    }

    /** What the Driver Station shows now */
    @Synchronized
    fun status(): Status {
        val run = run ?: return Status(State.STOPPED, null, 0.0, null, null)
        val seconds = (System.nanoTime() - run.since) / 1e9
        val remaining = if (run.state == State.RUNNING && run.opMode.autonomous) {
            (autonomousTime.inWholeMilliseconds / 1000.0 - seconds).coerceAtLeast(0.0)
        } else null
        val failure = run.opModeRun.failure?.let { it.toString().lines().first() }
        return Status(run.state, run.opMode, seconds, remaining, failure)
    }

    /**
     * Sets gamepad [index], 0 or 1, as a browser reads a controller in its standard layout: [pressed] tells whether
     * each of its buttons is (A, B, X, Y, bumpers, triggers, back, start, stick buttons, dpad up, down, left, right,
     * guide), and [axes] are its sticks, left x and y, right x and y, then its triggers, from 0 to 1. Up on a stick is
     * negative, as the SDK has it.
     */
    fun updateGamepad(index: Int, pressed: (Int) -> Boolean, axes: List<Float>) {
        val pad = gamepads[index]
        pad.a = pressed(0)
        pad.b = pressed(1)
        pad.x = pressed(2)
        pad.y = pressed(3)
        pad.left_bumper = pressed(4)
        pad.right_bumper = pressed(5)
        pad.back = pressed(8)
        pad.start = pressed(9)
        pad.left_stick_button = pressed(10)
        pad.right_stick_button = pressed(11)
        pad.dpad_up = pressed(12)
        pad.dpad_down = pressed(13)
        pad.dpad_left = pressed(14)
        pad.dpad_right = pressed(15)
        pad.guide = pressed(16)
        val axis = { i: Int -> axes.getOrElse(i) { 0f } }
        pad.left_stick_x = axis(0)
        pad.left_stick_y = axis(1)
        pad.right_stick_x = axis(2)
        pad.right_stick_y = axis(3)
        pad.left_trigger = axis(4)
        pad.right_trigger = axis(5)
        // The same buttons by their PlayStation names
        pad.cross = pad.a
        pad.circle = pad.b
        pad.square = pad.x
        pad.triangle = pad.y
        pad.share = pad.back
        pad.options = pad.start
        pad.ps = pad.guide
        pad.left_trigger_pressed = pad.left_trigger > TRIGGER_PRESSED
        pad.right_trigger_pressed = pad.right_trigger > TRIGGER_PRESSED
        gamepadsUpdated = System.nanoTime()
    }

    /**
     * Runs [opMode]: INIT, then START after [initFor], then STOP after [runFor], or never without it; an autonomous
     * stops by itself after its 30 s. Reports the log, which has the Driver Station's lines every second, the lines
     * before START and after STOP, and where the robot ended, on the field, which it returns.
     */
    fun run(opMode: Class<out LinearOpMode>, initFor: Duration, runFor: Duration?): Pose {
        val opening = !isOpen
        if (opening) open()
        try {
            init(entry(opMode))
            if (waitWhileActive(initFor)) {
                start()
                waitWhileActive(runFor)
            }
            stop()
            return robot.pose
        } finally {
            if (opening) close()
        }
    }

    /** Waits [time], or for good without it; false if the opmode ended meanwhile */
    private fun waitWhileActive(time: Duration?): Boolean {
        val end = time?.let { System.nanoTime() + it.inWholeNanoseconds }
        while (end == null || System.nanoTime() < end) {
            if (status().state == State.STOPPED) return false
            Thread.sleep(5)
        }
        return true
    }

    // Ties each opmode's robot to the simulation, ends an autonomous after its time, notices an opmode that ended by
    // itself, and lets the gamepads go when the Driver Station page stops sending them
    private fun supervise() {
        try {
            while (true) {
                synchronized(this) {
                    run?.let { run ->
                        if (run.state != State.STOPPED) run.attachIfReady()
                        val seconds = (System.nanoTime() - run.since) / 1e9
                        when {
                            run.state != State.STOPPED && !run.opModeRun.isRunning -> end(run)
                            run.state == State.RUNNING && run.opMode.autonomous && seconds >= autonomousTime.inWholeMilliseconds / 1000.0 -> {
                                output("STOP, autonomous over after ${autonomousTime.inWholeSeconds} s")
                                end(run)
                            }
                        }
                    }
                }
                val updated = gamepadsUpdated
                if (updated != null && System.nanoTime() - updated > gamepadTimeout.inWholeNanoseconds) {
                    gamepadsUpdated = null
                    for (i in gamepads.indices) updateGamepad(i, { false }, emptyList())
                    gamepadsUpdated = null
                }
                Thread.sleep(5)
            }
        } catch (e: InterruptedException) {
            // Closed
        }
    }

    private fun showScreen(screen: DriverStationScreen) {
        if (linesInOutput) for (line in screen.lines) output("  | $line")
    }

    /** One opmode's run, from INIT */
    private inner class Run(val opMode: OpModeEntry, val instance: LinearOpMode, val opModeRun: OpModeRun, val screen: DriverStationScreen) {
        var state = State.INIT

        /** When the state last changed, from [System.nanoTime] */
        var since = System.nanoTime()

        private var attached = false

        // The robot's parts move the simulated robot. They are all there, with their config, once the opmode loops in
        // INIT, and updates the Driver Station.
        fun attachIfReady() {
            if (attached || screen.updates == 0) return
            (instance as? FtcHost)?.runner?.robot?.let {
                robot.attach(it, hardware)
                attached = true
            }
        }
    }

    /** The laptop in the Control Hub's place */
    private inner class Laptop : RobotEnvironment {
        override val settings: File get() = this@Simulator.settings
        override val robotConfiguration: String? get() = this@Simulator.robotConfiguration
        override fun howToPick(configuration: String) =
            "Pick $configuration with --robot" + if (port != null) ", or on the Driver Station page" else ""
        override val settingsElsewhere = emptySet<String>()
        override val driverStationPage: String? get() = if (port != null) DriverStationPage.PATH else null
        override val scene: String get() = robot.now { robot.arena.sceneJson() }
        override val config = RobotConfig(
            // Edits made while simulating last until the module's config file changes, as on the robot until the next install
            ConfigFiles(File(settings, "BearPlatformConfig"), this@Simulator.config.lastModified().toString()) {
                if (this@Simulator.config.isFile) this@Simulator.config.readText() else ""
            },
        ) { this@Simulator.robotConfiguration }

        override fun info(message: String) {
            if (linesInOutput || !message.startsWith(RobotTelemetry.LINES_LOGGED)) {
                output(String.format(Locale.US, "[%6.2f s] %s", seconds(), message))
            }
        }

        override fun warn(message: String) = output(String.format(Locale.US, "[%6.2f s] ⚠ %s", seconds(), message))

        private fun seconds() = (System.nanoTime() - started) / 1e9
    }

    /** An opmode the Driver Station would list, with the TeleOp an autonomous queues for after it */
    class OpModeEntry(
        val name: String,
        val type: Class<out LinearOpMode>,
        val autonomous: Boolean,
        val preselectTeleOp: String? = null,
    ) {
        override fun toString() = "$name (${if (autonomous) "Autonomous" else "TeleOp"})"
    }

    companion object {
        /** How far a trigger goes before it counts as pressed */
        private const val TRIGGER_PRESSED = 0.5f

        /**
         * The opmodes among the classes in [places], folders or jars, as the Driver Station lists them: annotated
         * `@TeleOp` or `@Autonomous`, and not `@Disabled`. Only `LinearOpMode`s, like every `CoroutineOpMode`, can be
         * simulated.
         */
        fun opModes(places: List<File>): List<OpModeEntry> = places.flatMap(::classNames).mapNotNull(::opMode).sortedBy { it.name }

        /**
         * The robot configurations the [RobotChoice] objects among the classes in [places] have robots for, as
         * `object DecodeRobots : RobotChoice<DecodeRobot>("betaDecode" to ::BetaRobot)` has for `betaDecode`
         */
        fun robotConfigurations(places: List<File>): Set<String> = places.flatMap(::classNames).flatMap { className ->
            val type = runCatching { Class.forName(className, false, Simulator::class.java.classLoader) }.getOrNull()
                ?.takeIf { RobotChoice::class.java.isAssignableFrom(it) }
            // A Kotlin object's one instance
            val choice = runCatching { type?.getField("INSTANCE")?.get(null) as? RobotChoice<*> }.getOrNull()
            choice?.configurations.orEmpty()
        }.toSortedSet()

        /** The seasons whose fields are among the classes in [places]: objects of [SimulatedSeason] in a module's `src/sim` */
        fun seasons(places: List<File>): List<SimulatedSeason> = objectsOf(places, SimulatedSeason::class.java)

        /** The robots' simulations among the classes in [places]: objects of [RobotSimulation] in a module's `src/sim` */
        fun robotSimulations(places: List<File>): List<RobotSimulation<*>> = objectsOf(places, RobotSimulation::class.java)

        // The Kotlin objects of [type] among the classes in [places]
        private fun <T> objectsOf(places: List<File>, type: Class<T>): List<T> = places.flatMap(::classNames).mapNotNull { className ->
            val found = runCatching { Class.forName(className, false, Simulator::class.java.classLoader) }.getOrNull()
                ?.takeIf { type.isAssignableFrom(it) && !Modifier.isAbstract(it.modifiers) } ?: return@mapNotNull null
            runCatching { type.cast(found.getField("INSTANCE").get(null)) }.getOrNull()
        }

        /** [type] as the Driver Station lists it, by its annotation, or by its class name without one */
        fun entry(type: Class<out LinearOpMode>): OpModeEntry {
            type.getAnnotation(TeleOp::class.java)?.let { return OpModeEntry(it.name.ifBlank { type.simpleName }, type, false) }
            type.getAnnotation(Autonomous::class.java)?.let {
                return OpModeEntry(it.name.ifBlank { type.simpleName }, type, true, it.preselectTeleOp.ifBlank { null })
            }
            return OpModeEntry(type.simpleName, type, false)
        }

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
                ?.takeIf { it.isAnnotationPresent(TeleOp::class.java) || it.isAnnotationPresent(Autonomous::class.java) }
                ?: return null
            @Suppress("UNCHECKED_CAST")
            return entry(type as Class<out LinearOpMode>)
        }

        /**
         * Runs the simulator from the command line, as the `simulate` task does. Without `--opmode`, it opens a Driver
         * Station in the browser, and runs until stopped. With `--opmode=Auto`, the opmode's name on the Driver
         * Station, it runs that one and ends: `--seconds=30` is how long it runs after START (an autonomous 30, a TeleOp
         * until the program is stopped).
         *
         * `--robot=betaDecode` is the robot configuration, by default the only one the app's [RobotChoice] objects
         * know, if there is one; `--port=8080`, where the robot's pages are, or the next free port; `--config=` the
         * module's config file; `--settings=` where the simulated robot keeps its settings; `--opmodes=` the folders and
         * jars with the opmodes, separated like a classpath, by default the whole classpath.
         */
        @JvmStatic
        fun main(args: Array<String>) {
            val options = args.mapNotNull { arg ->
                arg.removePrefix("--").split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
            }.toMap()
            val places = (options["opmodes"] ?: System.getProperty("java.class.path").orEmpty())
                .split(File.pathSeparator).filter { it.isNotEmpty() }.map(::File)
            val opModes = opModes(places)
            // Without one picked, the only robot configuration the app has robots for, as there is no other to pick
            val known = robotConfigurations(places)
            val robot = options["robot"] ?: known.singleOrNull()
            val season = seasons(places).firstOrNull()
            val simulations = robotSimulations(places)
            season?.let { println("Field: ${it.javaClass.simpleName}" + if (simulations.isEmpty()) "" else ", with " + simulations.joinToString { s -> s.javaClass.simpleName }) }
            val simulator = Simulator(
                config = File(options["config"] ?: "src/main/res/raw/config.properties"),
                settings = File(options["settings"] ?: "build/simulator/settings"),
                robotConfiguration = robot,
                port = options["port"]?.toInt() ?: 8080,
                opModes = opModes,
                robotConfigurations = known,
                // The Driver Station page shows the lines; one opmode on its own has only the output to show them
                linesInOutput = options["opmode"] != null,
                season = season,
                robotSimulations = simulations,
            )
            val wanted = options["opmode"]
            if (wanted == null) {
                println(if (opModes.isEmpty()) "No opmodes found" else "Opmodes: " + opModes.joinToString())
                simulator.open() ?: exitProcess(1)
                println("It runs until you stop it")
                Thread.currentThread().join()
            }
            val entry = opModes.firstOrNull { it.name == wanted } ?: opModes.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
            if (entry == null) {
                println("No opmode called \"$wanted\". The opmodes are:\n" + opModes.joinToString("\n") { "  $it" })
                exitProcess(1)
            }
            println(
                "Simulating $entry" + when {
                    options["robot"] != null -> ", robot configuration $robot"
                    robot != null -> ", robot configuration $robot, the only one the app has robots for"
                    known.isNotEmpty() -> ". The app has robots for ${known.joinToString()}: pick one with --robot"
                    else -> ""
                },
            )
            val runFor = options["seconds"]?.toDouble()?.seconds ?: if (entry.autonomous) 30.seconds else null
            if (runFor == null) println("It runs until you stop it")
            val end = simulator.run(entry.type, initFor = 1.seconds, runFor = runFor)
            println("The robot ended at $end")
            exitProcess(0)
        }
    }
}
