package nl.beargineers.platform.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

/**
 * Runs the module's opmodes on this computer, on a simulated robot: a Driver Station in the browser, at
 * http://localhost:8080/bear/driverstation, until the task is stopped; or with `--opmode="Auto"`, its name on the
 * Driver Station, that one opmode, and ends. The opmodes' own code runs, outside Android, the way the module's unit
 * tests do; BearPlatform's simulator stands in for the robot (see `nl.beargineers.platform.ftc.sim.Simulator`). The
 * robot's graphs and settings pages are there too.
 *
 * Code only the simulator runs, like the season's field with its balls and how the robot's mechanisms handle them, goes
 * in the module's `src/sim/kotlin`: it is built with the unit tests, so it stays out of the robot's app.
 */
abstract class Simulate : DefaultTask() {
    @get:Input
    @get:Optional
    @get:Option(option = "opmode", description = "The opmode to run, by its name on the Driver Station; without it, a Driver Station in the browser")
    abstract val opMode: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "robot", description = "The robot configuration, as picked on the Driver Station, like betaDecode; by default the only one the app has robots for")
    abstract val robotConfiguration: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "seconds", description = "How long the opmode runs after START: an autonomous 30, a TeleOp until you stop the task")
    abstract val seconds: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "port", description = "Where the robot's web pages are served: http://localhost:8080, or the next free port")
    abstract val port: Property<String>

    /** The module's classes and everything they need, as its unit tests run them */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The module's config */
    @get:Internal
    abstract val config: RegularFileProperty

    /** Where the simulated robot keeps settings between runs, like the remembered choices */
    @get:Internal
    abstract val settings: DirectoryProperty

    /** The project's folder: the opmodes are among the classes built there, as the Driver Station lists them */
    @get:Internal
    abstract val projectRoot: DirectoryProperty

    @get:Inject
    protected abstract val exec: ExecOperations

    init {
        // It runs the robot, which is never up to date
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun simulate() {
        val root = projectRoot.get().asFile
        // The module's own classes and the FtcRobotController module's; not the libraries', which are many
        val opModes = classpath.files.filter { it.startsWith(root) }
        exec.javaexec { spec ->
            spec.classpath = classpath
            spec.mainClass.set(MAIN_CLASS)
            spec.args(
                listOfNotNull(
                    opMode.orNull?.let { "--opmode=$it" },
                    robotConfiguration.orNull?.let { "--robot=$it" },
                    seconds.orNull?.let { "--seconds=$it" },
                    port.orNull?.let { "--port=$it" },
                    "--config=${config.get().asFile}",
                    "--settings=${settings.get().asFile}",
                    "--opmodes=${opModes.joinToString(File.pathSeparator)}",
                ),
            )
        }
    }

    internal companion object {
        const val MAIN_CLASS = "nl.beargineers.platform.ftc.sim.Simulator"

        /**
         * Sets the module up for simulating: the simulator runs the module's classes the way its unit tests do, with
         * Android's own methods doing nothing and answering zero, false or null, as they can't run on a computer. The
         * Android Gradle plugin calls this `unitTests.returnDefaultValues`; it is set by reflection, as this plugin
         * doesn't depend on that one.
         */
        fun letAndroidMethodsDoNothing(project: Project) {
            val android = project.extensions.getByName("android")
            val testOptions = android.javaClass.getMethod("getTestOptions").invoke(android)
            val unitTests = testOptions.javaClass.getMethod("getUnitTests").invoke(testOptions)
            unitTests.javaClass.getMethod("setReturnDefaultValues", Boolean::class.javaPrimitiveType).invoke(unitTests, true)
        }

        /**
         * Adds the module's `src/sim` to the sources of its unit tests, on whose classpath the simulator runs: code only
         * the simulator runs, kept out of the robot's app. By reflection, like [letAndroidMethodsDoNothing].
         */
        fun addSimulatorSources(project: Project) {
            val android = project.extensions.getByName("android")
            val sourceSets = android.javaClass.getMethod("getSourceSets").invoke(android) as NamedDomainObjectContainer<*>
            val test = sourceSets.getByName("test")
            val java = test.javaClass.getMethod("getJava").invoke(test)
            val srcDir = java.javaClass.getMethod("srcDir", Any::class.java)
            for (folder in SIMULATOR_SOURCES) srcDir.invoke(java, folder)
        }

        /** Where a module's simulator-only code is: Kotlin, and Java too */
        val SIMULATOR_SOURCES = listOf("src/sim/kotlin", "src/sim/java")
    }
}
