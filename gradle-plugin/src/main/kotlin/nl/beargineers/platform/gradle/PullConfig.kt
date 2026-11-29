package nl.beargineers.platform.gradle

import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.io.StringReader
import java.util.Properties

/**
 * Brings the robot's config into the project: settings changed on the robot, on its settings page, by applying a
 * tuning, or on the Driver Station, go into the module's `config.properties`. There they are kept in git, and in the
 * next install, which otherwise starts from the file as it was. Says which settings changed.
 */
abstract class PullConfig : RobotTask() {
    /** The file it writes: always run, as the robot's config can change at any time */
    @get:Internal
    abstract val file: RegularFileProperty

    @TaskAction
    fun pull() {
        val target = file.get().asFile
        val response = Connection().get("/bear/config.properties")
        if (!response.ok) throw GradleException("The robot didn't send its config:\n${response.text}")
        val robot = response.body.toString(Charsets.UTF_8).replace("\r\n", "\n")
        val local = if (target.isFile) target.readText() else ""
        if (robot == local.replace("\r\n", "\n")) {
            logger.lifecycle("${target.name} is the robot's config already")
            return
        }
        val changes = changes(local, robot)
        target.parentFile?.mkdirs()
        // The line endings the file had, as git may have made them on Windows
        target.writeText(if ("\r\n" in local) robot.replace("\n", "\r\n") else robot)
        logger.lifecycle(
            "Wrote the robot's config into ${target.name}" +
                if (changes.isEmpty()) ", which only differed in comments or layout" else ":\n" + changes.joinToString("\n") { "  $it" }
        )
    }

    internal companion object {
        /** The settings that differ between [before] and [after], one line each, like `arm.power: 0.7 -> 0.8` */
        fun changes(before: String, after: String): List<String> {
            val old = settingsOf(before)
            val new = settingsOf(after)
            return (old.keys + new.keys).distinct().mapNotNull { key ->
                val was = old[key]
                val now = new[key]
                when {
                    was == now -> null
                    was == null -> "$key = $now (new)"
                    now == null -> "$key removed (was $was)"
                    else -> "$key: $was -> $now"
                }
            }
        }

        private val sectionHeader = Regex("""^\s*\[(.*)]\s*$""")

        /** Settings by key, with the section they are in first, like `[betaDecode] arm.power`, as the robot reads them */
        private fun settingsOf(text: String): Map<String, String> {
            val settings = LinkedHashMap<String, String>()
            var section = ""
            val part = StringBuilder()
            fun finish() {
                val properties = Properties().apply { load(StringReader(part.toString())) }
                for (key in properties.stringPropertyNames().sorted()) settings[section + key] = properties.getProperty(key).trim()
                part.clear()
            }
            for (line in text.lineSequence()) {
                val header = sectionHeader.matchEntire(line)
                if (header == null) {
                    part.append(line).append('\n')
                    continue
                }
                finish()
                val names = header.groupValues[1].trim()
                section = if (names == "*") "" else "[$names] "
            }
            finish()
            return settings
        }
    }
}
