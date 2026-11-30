package nl.beargineers.platform.ftc

import org.firstinspires.ftc.robotcore.internal.system.AppUtil
import java.io.File

/**
 * What the opmodes' INIT menus picked, kept on the robot for the next run, through restarts and power cycles: a line
 * `name = option` for each remembered choice, of every opmode. See [CoroutineOpMode.choice].
 */
class RememberedChoices(private val file: File) {
    /** The remembered picks, by choice name; none before anything was picked */
    fun read(): Map<String, String> {
        if (!file.exists()) return emptyMap()
        return file.readLines().mapNotNull { line ->
            val text = line.trim()
            val equals = text.indexOf('=')
            if (text.startsWith("#") || equals < 0) null else text.substring(0, equals).trim() to text.substring(equals + 1).trim()
        }.toMap()
    }

    /** Remembers [picks], keeping what other opmodes' choices picked */
    fun remember(picks: Map<String, String>) {
        val all = read() + picks
        val directory = file.absoluteFile.parentFile
        directory.mkdirs()
        // Write a separate file and swap it in, so losing power halfway can't leave half the picks behind
        val temporary = File(directory, file.name + ".tmp")
        temporary.writeText("# What the INIT menus picked, for the next run\n" + all.entries.joinToString("") { "${it.key} = ${it.value}\n" })
        check(temporary.renameTo(file)) { "Couldn't save the picks to $file" }
    }

    companion object {
        /** The picks on this Control Hub, in `FIRST/settings/BearPlatformChoices.properties` */
        fun onRobot(): RememberedChoices = RememberedChoices(File(AppUtil.ROBOT_SETTINGS, "BearPlatformChoices.properties"))
    }
}
