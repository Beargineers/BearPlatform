package nl.beargineers.platform.ftc

import com.qualcomm.robotcore.hardware.VoltageSensor
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.ftc.sim.Unanswered
import nl.beargineers.platform.ftc.sim.fake
import nl.beargineers.platform.geometry.Alliance
import nl.beargineers.platform.geometry.Field
import nl.beargineers.platform.geometry.FieldDirection
import nl.beargineers.platform.geometry.FieldShape
import nl.beargineers.platform.geometry.FieldSymmetry
import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.telemetry.RobotTelemetry
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class BatteryMonitorTest {
    private val time = TestTimeSource()
    private val start = time.markNow()
    private val logged = mutableListOf<String>()
    private val telemetry = RobotTelemetry({ start.elapsedNow() }) { logged += it }
    private var volts = listOf(12.6)
    private var reads = 0
    private val battery = BatteryMonitor({ volts.map(::sensor) }, telemetry, time)

    private fun sensor(value: Double): VoltageSensor = fake { method, _ ->
        if (method == "getVoltage") value.also { reads++ } else Unanswered
    }

    @BeforeTest
    fun emptyConfig() {
        Config.load("")
    }

    private fun loop(): List<String>? {
        telemetry.startLoop()
        battery.update()
        battery.report()
        return telemetry.finishLoop()
    }

    @Test
    fun showsTheVoltageAndTheLowest() {
        assertEquals(listOf("Battery: 12.6 V, lowest 12.6 V"), loop())
        volts = listOf(11.9)
        time += 250.milliseconds
        loop()
        volts = listOf(12.4)
        time += 250.milliseconds
        assertEquals(listOf("Battery: 12.4 V, lowest 11.9 V"), loop())
        assertEquals(listOf(12.6, 11.9, 12.4), telemetry.samplesSince(0).series.getValue("battery").map { it.value })
    }

    @Test
    fun readsOnlyFourTimesASecond() {
        repeat(100) {
            loop()
            time += 10.milliseconds
        }
        assertEquals(4, reads)
    }

    @Test
    fun theLowestHubCounts() {
        volts = listOf(12.8, 12.1)
        loop()
        assertEquals(12.1, battery.voltage)
    }

    @Test
    fun warnsWhenLowOrMissing() {
        loop()
        assertNull(battery.warning())

        Config.load("battery.low = 12.8")
        assertEquals("Battery at 12.6 V: charge or swap it", battery.warning())

        volts = listOf(0.0)
        time += 250.milliseconds
        assertEquals(listOf("Battery: no reading"), loop())
        assertEquals("Battery: no reading. Is it connected and on?", battery.warning())
    }

    @Test
    fun logsTheLowestAtTheEnd() {
        loop()
        battery.logLowest()
        assertEquals(listOf("Battery: lowest 12.6 V during the opmode"), logged.filter { it.startsWith("Battery") })
    }
}

class GraphsPageTest {
    private val time = TestTimeSource()
    private val start = time.markNow()
    private val telemetry = RobotTelemetry({ start.elapsedNow() }) {}

    @BeforeTest
    fun emptyConfig() {
        Config.load("")
    }

    @Test
    fun dataHasSamplesLinesAndTime() {
        time += 1500.milliseconds
        telemetry.graph("turn error", 12.5)
        telemetry.startLoop()
        telemetry.show("Action", "turn \"by\" 90°")
        telemetry.finishLoop()

        assertEquals(
            """{"run":3,"running":true,"seq":1,"time":1.5,"lines":["Action: turn \"by\" 90°"],""" +
                """"commands":[],"series":{"turn error":[[1.5,12.5]]}}""",
            GraphsPage.data(telemetry, run = 3, running = true, since = 0)
        )
    }

    @Test
    fun dataHasWhatTheFieldViewDraws() {
        val season = Config.field
        try {
            Config.field = null
            telemetry.startLoop()
            telemetry.drawRobot(Pose(10.cm, -20.cm, 90.degrees), 45.cm, 40.cm)
            telemetry.drawPath(listOf(Pose(60.cm, 0.cm, 0.degrees)))
            telemetry.mark("goal \"red\"", Point(150.cm, 150.cm))
            telemetry.mark("aim", Pose(0.cm, 0.cm, 45.degrees))
            telemetry.finishLoop()

            // Without a season's field: the standard size, x away from the audience
            assertTrue(
                """"field":{"half":182.9,"xAxis":"AWAY_FROM_AUDIENCE",""" +
                    """"robot":{"x":10.0,"y":-20.0,"h":90.0,"length":45.0,"width":40.0},""" +
                    """"path":[{"x":60.0,"y":0.0,"h":0.0}],""" +
                    """"marks":[{"label":"goal \"red\"","x":150.0,"y":150.0,"h":null},{"label":"aim","x":0.0,"y":0.0,"h":45.0}]}""" in
                    GraphsPage.data(telemetry, run = 1, running = true, since = 0),
            )
            Config.field = Field(xAxis = FieldDirection.TOWARD_AUDIENCE, symmetry = FieldSymmetry.FLIP_Y, tileSize = 60.cm)
            assertTrue(""""field":{"half":180.0,"xAxis":"TOWARD_AUDIENCE",""" in GraphsPage.data(telemetry, run = 1, running = true, since = 0))
            assertEquals("""{"shapes":[]}""", GraphsPage.layoutJson())
        } finally {
            Config.field = season
        }
    }

    @Test
    fun aSeasonsLayoutComesOnItsOwnOnceForEachField() {
        val season = Config.field
        try {
            val field = Field(xAxis = FieldDirection.AWAY_FROM_AUDIENCE, symmetry = FieldSymmetry.ROTATE_180) {
                // A zone of red's, and blue's, turned half a turn
                val red = listOf(Point(0.cm, 100.cm), Point(50.cm, 100.cm), Point(50.cm, 150.cm))
                listOf(
                    FieldShape.polygon(red, fill = "#e03131"),
                    FieldShape.polygon(red.map { forAlliance(it, Alliance.BLUE) }, line = "#1c7ed6", dashed = true),
                    FieldShape.label(Point(0.cm, 0.cm), "HIVE"),
                )
            }
            Config.field = field
            telemetry.startLoop()
            telemetry.drawRobot(Pose.ZERO, 45.cm, 45.cm)
            telemetry.finishLoop()

            // The data only says which field's layout to draw
            val data = GraphsPage.data(telemetry, run = 1, running = true, since = 0)
            assertTrue(""""xAxis":"AWAY_FROM_AUDIENCE","layout":${System.identityHashCode(field)},"robot":""" in data, data)
            assertEquals(
                """{"shapes":[""" +
                    """{"k":"poly","p":[[0.0,100.0],[50.0,100.0],[50.0,150.0]],"f":"#e03131","s":null,"d":false},""" +
                    """{"k":"poly","p":[[-0.0,-100.0],[-50.0,-100.0],[-50.0,-150.0]],"f":null,"s":"#1c7ed6","d":true},""" +
                    """{"k":"text","x":0.0,"y":0.0,"t":"HIVE","c":"#868e96"}]}""",
                GraphsPage.layoutJson(),
            )
        } finally {
            Config.field = season
        }
    }

    @Test
    fun onlyNewSamples() {
        telemetry.graph("a", 1.0)
        time += 20.milliseconds
        telemetry.graph("a", 2.0)
        val data = GraphsPage.data(telemetry, run = 1, running = true, since = 1)
        assertTrue(""""series":{"a":[[0.02,2.0]]}""" in data, data)
    }

    @Test
    fun afterTheOpModeTimeStopsAtTheLastSample() {
        telemetry.graph("a", 1.0)
        time += 5000.milliseconds
        assertTrue(""""time":0.0""" in GraphsPage.data(telemetry, run = 1, running = false, since = 0))
    }

    @Test
    fun beforeAnyOpMode() {
        assertEquals(
            """{"run":0,"running":false,"seq":0,"time":0.0,"lines":[],"commands":[],"series":{}}""",
            GraphsPage.data(null, run = 0, running = false, since = 0)
        )
    }

    @Test
    fun pageLinksToConfigAndPolls() {
        val html = GraphsPage.html()
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue("""<a href="/bear/config">Config</a> · <strong>Graphs</strong>""" in html, html)
        assertTrue("fetch('/bear/graphs/data?since=' + since" in html)
    }
}
