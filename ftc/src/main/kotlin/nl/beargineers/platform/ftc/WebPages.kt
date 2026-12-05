package nl.beargineers.platform.ftc

import android.content.Context
import com.qualcomm.robotcore.util.RobotLog
import com.qualcomm.robotcore.util.WebHandlerManager
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import nl.beargineers.platform.config.ConfigException
import nl.beargineers.platform.ftc.SettingsPage.Outcome
import org.firstinspires.ftc.ftccommon.external.WebHandlerRegistrar
import org.firstinspires.ftc.robotcore.internal.system.AppUtil
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pages served by the Control Hub's own web server, so they work whenever the robot is on, opmode or not:
 * - `http://192.168.43.1:8080/bear/config` edits the config; changes take effect right away.
 * - `/bear/config.properties` gets (GET) or replaces (POST, `text/plain`) the config text, for scripts.
 * - `/bear/graphs` draws live graphs of what code records with `graph(...)`, shows the Driver Station lines, and has
 *   buttons for the commands the opmode offers; `/bear/graphs/data` is the same as JSON, and `/bear/graphs/layout` the
 *   season's field layout its field view draws.
 * - `/bear/command?name=...` (POST) starts a command the opmode offers, for scripts.
 * - `/bear/tuning/apply?name=...` (POST) sets what a tuning of the `Tune` opmode suggests, like its page's button.
 * - `/bear/matchLogs` downloads the SDK's match logs as a zip, and deletes them from the robot.
 */
object WebPages {
    @WebHandlerRegistrar
    @JvmStatic
    fun register(context: Context, manager: WebHandlerManager) {
        val config = RobotConfig.onRobot(context)
        val log = { message: String -> RobotLog.ii(LOG_TAG, "%s", message) }
        registerPages(manager, config, log)
        manager.register(SettingsPage.MATCH_LOGS_PATH) { matchLogs() }
        log("Settings page ready at ${SettingsPage.PATH}; app installed ${config.appInstalledAt?.let(SettingsPage::installedAgo)}")
    }

    internal fun registerPages(manager: WebHandlerManager, config: RobotConfig, log: (String) -> Unit) {
        manager.register(SettingsPage.PATH) { session -> configPage(config, session, log) }
        manager.register(SettingsPage.RESET_PATH) { session -> resetConfig(config, session, log) }
        manager.register(SettingsPage.RAW_PATH) { session -> rawConfig(config, session, log) }
        manager.register(GraphsPage.PATH) { html(Status.OK, GraphsPage.html()) }
        manager.register(GraphsPage.DATA_PATH) { session -> graphsData(session) }
        manager.register(GraphsPage.LAYOUT_PATH) { json(Status.OK, GraphsPage.layoutJson()) }
        manager.register(GraphsPage.COMMAND_PATH) { session -> startCommand(session, log) }
        manager.register(GraphsPage.APPLY_PATH) { session -> applyTuning(session, log) }
    }

    private fun graphsData(session: IHTTPSession): Response {
        val since = session.parameters["since"]?.firstOrNull()?.toLongOrNull() ?: 0L
        val commands = LiveTelemetry.commands?.offered.orEmpty()
        val data = GraphsPage.data(LiveTelemetry.current, LiveTelemetry.run, LiveTelemetry.running, since, commands, LiveTelemetry.tunings)
        return json(Status.OK, data)
    }

    private fun applyTuning(session: IHTTPSession, log: (String) -> Unit): Response {
        if (session.method != NanoHTTPD.Method.POST) {
            return text(Status.METHOD_NOT_ALLOWED, "Apply a tuning's suggestions with POST ${GraphsPage.APPLY_PATH}?name=...\n")
        }
        val name = session.parameters["name"]?.firstOrNull()
            ?: return text(Status.BAD_REQUEST, "Which tuning? Add name=..., like name=follower: characterize forward\n")
        val tunings = LiveTelemetry.tunings?.takeIf { LiveTelemetry.running }
            ?: return text(Status.NOT_FOUND, "The Tune opmode isn't running\n")
        val tuning = tunings.find(name) ?: return text(Status.NOT_FOUND, "No tuning '$name'\n")
        return try {
            val result = tunings.apply(tuning)
            log("Tuning '$name' applied from the web")
            json(Status.OK, GraphsPage.tuningJson(tunings).let { "{\"applied\":${result.suggestions.size},\"tuning\":$it}" })
        } catch (e: ConfigException) {
            text(Status.BAD_REQUEST, "The config rejected it:\n" + e.problems.joinToString("\n", postfix = "\n"))
        } catch (e: IllegalStateException) {
            text(Status.CONFLICT, "${e.message}\n")
        } catch (e: Exception) {
            log("Tuning '$name' couldn't be applied: ${e.stackTraceToString()}")
            text(Status.INTERNAL_ERROR, "Not applied: $e\n")
        }
    }

    private fun startCommand(session: IHTTPSession, log: (String) -> Unit): Response {
        if (session.method != NanoHTTPD.Method.POST) {
            return text(Status.METHOD_NOT_ALLOWED, "Start a command with POST ${GraphsPage.COMMAND_PATH}?name=...\n")
        }
        val name = session.parameters["name"]?.firstOrNull()
            ?: run {
                session.parseBody(HashMap())
                session.parameters["name"]?.firstOrNull()
            }
            ?: return text(Status.BAD_REQUEST, "Which command? Add name=...\n")
        val run = LiveTelemetry.commands?.start(name)
            ?: return text(Status.NOT_FOUND, "No command '$name' is offered now; is the opmode running?\n")
        log("Command '$name' started from the web, run $run")
        return json(Status.OK, "{\"name\":${GraphsPage.json(name)},\"run\":$run}")
    }

    private fun configPage(config: RobotConfig, session: IHTTPSession, log: (String) -> Unit): Response {
        if (session.method != NanoHTTPD.Method.POST) {
            val outcome = when {
                SAVED in session.parameters -> Outcome.Saved
                RESET in session.parameters -> Outcome.Reset
                else -> null
            }
            return html(Status.OK, SettingsPage.html(config, outcome))
        }

        session.parseBody(HashMap())
        val text = session.parameters["settings"]?.firstOrNull() ?: ""
        return try {
            config.edit(text)
            log("Config saved from the settings page")
            // Answer with a redirect, so that reloading the page shows it again rather than sending this edit again
            redirect("${SettingsPage.PATH}?$SAVED")
        } catch (e: ConfigException) {
            log("Config from the settings page rejected: ${e.problems.joinToString("; ")}")
            html(Status.BAD_REQUEST, SettingsPage.html(config, Outcome.Rejected(e.problems), text))
        } catch (e: Exception) {
            log("Config from the settings page couldn't be saved: ${e.stackTraceToString()}")
            html(Status.INTERNAL_ERROR, SettingsPage.html(config, Outcome.Failed(e), text))
        }
    }

    private fun resetConfig(config: RobotConfig, session: IHTTPSession, log: (String) -> Unit): Response {
        if (session.method != NanoHTTPD.Method.POST) return redirect(SettingsPage.PATH)
        return try {
            config.discardEdits()
            log("Config back to the one bundled with the app")
            redirect("${SettingsPage.PATH}?$RESET")
        } catch (e: ConfigException) {
            log("Bundled config rejected: ${e.problems.joinToString("; ")}")
            html(Status.BAD_REQUEST, SettingsPage.html(config, Outcome.Rejected(e.problems)))
        } catch (e: Exception) {
            log("Config edits couldn't be thrown away: ${e.stackTraceToString()}")
            html(Status.INTERNAL_ERROR, SettingsPage.html(config, Outcome.Failed(e)))
        }
    }

    private fun rawConfig(config: RobotConfig, session: IHTTPSession, log: (String) -> Unit): Response {
        if (session.method != NanoHTTPD.Method.POST) return text(Status.OK, config.text)

        val body = HashMap<String, String>()
        session.parseBody(body)
        val newText = body["postData"]
            ?: return text(Status.BAD_REQUEST, "Send the config as the body, with Content-Type: text/plain\n")
        return try {
            config.edit(newText)
            log("Config saved from a script")
            text(Status.OK, "Saved\n")
        } catch (e: ConfigException) {
            log("Config from a script rejected: ${e.problems.joinToString("; ")}")
            text(Status.BAD_REQUEST, e.problems.joinToString("\n", postfix = "\n"))
        } catch (e: Exception) {
            log("Config from a script couldn't be saved: ${e.stackTraceToString()}")
            text(Status.INTERNAL_ERROR, "Not saved: $e\n")
        }
    }

    private fun matchLogs(): Response {
        val folder = AppUtil.MATCH_LOG_FOLDER
        val logs = folder.walkTopDown().filter { it.isFile }.toList()
        val zip = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                for (log in logs) {
                    zip.putNextEntry(ZipEntry(log.relativeTo(folder).invariantSeparatorsPath))
                    log.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }.toByteArray()

        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return NanoHTTPD.newFixedLengthResponse(Status.OK, "application/zip", DeleteWhenSent(zip, logs), zip.size.toLong())
            .apply {
                addHeader("Content-Disposition", "attachment; filename=\"match-logs-$timestamp.zip\"")
                addHeader("Cache-Control", "no-store")
            }
    }

    // The SDK's web server answers in UTF-8 whatever the charset, and logs a warning unless it is spelled exactly so
    private fun html(status: Status, html: String): Response =
        NanoHTTPD.newFixedLengthResponse(status, "text/html; charset=UTF-8", html)

    private fun json(status: Status, json: String): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=UTF-8", json)
            .apply { addHeader("Cache-Control", "no-store") }

    private fun text(status: Status, text: String): Response =
        NanoHTTPD.newFixedLengthResponse(status, "text/plain; charset=UTF-8", text)

    private fun redirect(location: String): Response =
        NanoHTTPD.newFixedLengthResponse(Status.REDIRECT_SEE_OTHER, "text/plain; charset=UTF-8", "")
            .apply { addHeader("Location", location) }

    private const val SAVED = "saved"
    private const val RESET = "reset"

    /** Deletes the zipped logs once the whole zip was sent, so an interrupted download loses nothing */
    private class DeleteWhenSent(bytes: ByteArray, private val files: List<File>) : ByteArrayInputStream(bytes) {
        private var deleted = false

        override fun read(): Int = super.read().also { deleteIfSent() }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { deleteIfSent() }

        private fun deleteIfSent() {
            if (available() == 0 && !deleted) {
                deleted = true
                files.forEach { it.delete() }
            }
        }
    }
}
