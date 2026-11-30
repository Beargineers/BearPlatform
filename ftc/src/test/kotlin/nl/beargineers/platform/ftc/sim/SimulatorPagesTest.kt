package nl.beargineers.platform.ftc.sim

import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.ConfigFiles
import nl.beargineers.platform.ftc.RobotConfig
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SimulatorPagesTest {
    private val directory = Files.createTempDirectory("bear-pages").toFile()
    private val pages = SimulatorPages(RobotConfig(ConfigFiles(directory, "1") { "sim.topSpeed = 120cm/s\n" })) {}

    // A port taken by another program, and the one after it, free for the pages
    private val taken = ServerSocket(0)

    @AfterTest
    fun cleanUp() {
        pages.stop()
        taken.close()
        directory.deleteRecursively()
    }

    private fun get(port: Int, path: String): Pair<Int, String> {
        val connection = URI("http://localhost:$port$path").toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        val status = connection.responseCode
        val body = (if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty()
        return status to body
    }

    @Test
    fun theRobotsPagesAreOnTheNextFreePort() {
        Config.load("")
        SimulationSettings()

        val port = assertNotNull(pages.start(taken.localPort))

        assertEquals(taken.localPort + 1, port)
        val (status, graphs) = get(port, "/bear/graphs")
        assertEquals(200, status)
        assertContains(graphs, "Robot graphs")
        val (_, settings) = get(port, "/bear/config")
        assertContains(settings, "sim.topSpeed = 120cm/s")
        assertEquals(303, get(port, "/").first)
        val (missing, answer) = get(port, "/nothing")
        assertEquals(404, missing)
        assertContains(answer, "/bear/graphs")
    }
}
