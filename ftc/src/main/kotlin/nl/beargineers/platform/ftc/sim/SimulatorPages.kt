package nl.beargineers.platform.ftc.sim

import com.qualcomm.robotcore.util.WebHandlerManager
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import nl.beargineers.platform.ftc.GraphsPage
import nl.beargineers.platform.ftc.RobotConfig
import nl.beargineers.platform.ftc.WebPages
import org.firstinspires.ftc.robotcore.internal.webserver.WebHandler
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * The robot's web pages, served on this computer while the simulator runs, as the Control Hub serves them: the graphs
 * page, with the Driver Station's lines and buttons for the opmode's commands, and the settings page, whose changes
 * apply right away (see [WebPages]).
 */
internal class SimulatorPages(config: RobotConfig, log: (String) -> Unit) {
    private val handlers = ConcurrentHashMap<String, WebHandler>()
    private var server: NanoHTTPD? = null

    init {
        val manager: WebHandlerManager = fake { method, args ->
            if (method == "register") handlers[args[0] as String] = args[1] as WebHandler else Unanswered
        }
        WebPages.registerPages(manager, config, log)
    }

    /** Serves [handler] at [path] too, like the simulator's Driver Station page */
    fun register(path: String, handler: WebHandler) {
        handlers[path] = handler
    }

    /** Serves the pages on the first free port from [port] on, of a few; returns the port, or null if none was free */
    fun start(port: Int): Int? {
        for (candidate in port until port + PORTS_TO_TRY) {
            // A program listening on all addresses doesn't keep the server from listening on localhost alone, where it
            // would then answer in that program's place
            if (answers(candidate)) continue
            val server = Server(candidate)
            try {
                server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
            } catch (e: IOException) {
                continue
            }
            this.server = server
            return candidate
        }
        return null
    }

    fun stop() {
        server?.stop()
        server = null
    }

    private fun answers(port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress("localhost", port), 200) } }.isSuccess

    // Only for this computer: the simulated robot is no one else's to drive
    private inner class Server(port: Int) : NanoHTTPD("localhost", port) {
        override fun serve(session: IHTTPSession): Response {
            if (session.uri == "/" || session.uri == "/bear") return redirect(GraphsPage.PATH)
            val handler = handlers[session.uri]
                ?: return newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "No page here. The graphs are at ${GraphsPage.PATH}\n")
            return try {
                handler.getResponse(session)
            } catch (e: Exception) {
                newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, "The page failed: $e\n")
            }
        }

        private fun redirect(path: String): Response =
            newFixedLengthResponse(Status.REDIRECT_SEE_OTHER, MIME_PLAINTEXT, "").apply { addHeader("Location", path) }
    }

    private companion object {
        /** Ports tried after the first, when another program already uses it */
        const val PORTS_TO_TRY = 10
    }
}
