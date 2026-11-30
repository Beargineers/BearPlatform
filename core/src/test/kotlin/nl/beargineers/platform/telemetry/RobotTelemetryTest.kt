package nl.beargineers.platform.telemetry

import nl.beargineers.platform.component.Component
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.geometry.Alliance
import nl.beargineers.platform.geometry.Point
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private class Turret(parent: Component) : Component(parent) {
    override fun update() {
        show("Angle", 90.degrees)
        graph("turret error", 1.5)
    }

    fun reachedTarget() = log("reached target")
}

private class TestRobot(host: RobotHost) : Robot(host) {
    val turret = Turret(this)
}

private class Writer(parent: Component) : Component(parent) {
    override fun update() {
        repeat(2) { timed("writes", counted = true) {} }
    }
}

private class ProfiledRobot(host: RobotHost) : Robot(host) {
    val turret = Turret(this)
    val writer = Writer(this)
}

class RobotTelemetryTest {
    private val time = TestTimeSource()
    private val start = time.markNow()
    private val logged = mutableListOf<String>()
    private val telemetry = RobotTelemetry({ start.elapsedNow() }) { logged += it }

    @BeforeTest
    fun emptyConfig() {
        Config.load("")
    }

    @Test
    fun linesOfOneLoop() {
        telemetry.startLoop()
        telemetry.show("Power", 0.5)
        telemetry.show("Ready")
        assertEquals(listOf("Power: 0.5", "Ready"), telemetry.finishLoop())
        assertEquals(listOf("Power: 0.5", "Ready"), telemetry.lines)

        time += 100.milliseconds
        telemetry.startLoop()
        assertEquals(emptyList(), telemetry.finishLoop())
    }

    @Test
    fun theFieldViewDrawsWhatLoopsThatCollectLinesDraw() {
        telemetry.startLoop()
        assertEquals(emptyList(), telemetry.finishLoop())
        assertNull(telemetry.field, "nothing drawn")

        time += 100.milliseconds
        telemetry.startLoop()
        telemetry.drawRobot(Pose(10.cm, 20.cm, 90.degrees), 45.cm, 40.cm)
        telemetry.drawPath(listOf(Pose(60.cm, 0.cm, 0.degrees)))
        telemetry.mark("goal", Point(150.cm, 150.cm))
        telemetry.finishLoop()
        val field = telemetry.field!!
        assertEquals(Pose(10.cm, 20.cm, 90.degrees), field.robot!!.pose)
        assertEquals(40.cm, field.robot!!.width)
        assertEquals(listOf(Pose(60.cm, 0.cm, 0.degrees)), field.path)
        assertEquals(listOf("goal" to Point(150.cm, 150.cm)), field.marks.map { it.label to it.point })

        // A loop that doesn't collect lines draws nothing, and the drawing stays
        time += 10.milliseconds
        telemetry.startLoop()
        telemetry.mark("aim", Point(0.cm, 0.cm))
        telemetry.finishLoop()
        assertEquals(listOf("goal"), telemetry.field!!.marks.map { it.label })

        // The next that collects starts over
        time += 100.milliseconds
        telemetry.startLoop()
        telemetry.mark("aim", Point(0.cm, 0.cm))
        telemetry.finishLoop()
        assertNull(telemetry.field!!.robot)
        assertEquals(listOf("aim"), telemetry.field!!.marks.map { it.label })
    }

    @Test
    fun linesAtTheTopStayAboveTheOthers() {
        telemetry.startLoop()
        telemetry.show("Battery", "12.6 V")
        telemetry.showAtTop("Alliance: RED")
        telemetry.show("Pose", "(0, 0)")
        telemetry.showAtTop("Start: far")
        assertEquals(listOf("Alliance: RED", "Start: far", "Battery: 12.6 V", "Pose: (0, 0)"), telemetry.finishLoop())

        time += 100.milliseconds
        telemetry.startLoop()
        telemetry.show("Battery", "12.5 V")
        telemetry.showAtTop("Alliance: BLUE")
        assertEquals(listOf("Alliance: BLUE", "Battery: 12.5 V"), telemetry.finishLoop())
    }

    @Test
    fun styledLinesAreHtmlOnlyForTheDriverStation() {
        telemetry.startLoop()
        telemetry.show(Styled.colored("⚠ Battery at 11.8 V: charge or swap it", Styled.WARNING))
        telemetry.showAtTop(Styled.plain(" ▸ ") + Styled.bold("Alliance") + ": ◂ RED ▸")
        telemetry.show("Gap", "<1 cm & closing")
        telemetry.show("    indented")
        telemetry.show("Our alliance", Alliance.BLUE)
        assertEquals(
            listOf(
                "&nbsp;▸ <b>Alliance</b>: ◂ RED ▸",
                "<font color=\"#FFC107\">⚠ Battery at 11.8 V: charge or swap it</font>",
                "Gap: &lt;1 cm &amp; closing",
                "&nbsp;&nbsp;&nbsp; indented",
                "Our alliance: <font color=\"#448AFF\">BLUE</font>",
            ),
            telemetry.finishLoop(html = true),
        )
        // The log and the graphs page get the plain text
        assertEquals(
            listOf(
                " ▸ Alliance: ◂ RED ▸",
                "⚠ Battery at 11.8 V: charge or swap it",
                "Gap: <1 cm & closing",
                "    indented",
                "Our alliance: BLUE",
            ),
            telemetry.lines,
        )
        assertEquals("Telemetry: " + telemetry.lines.joinToString(" | "), logged.last())
    }

    @Test
    fun linesAreCollectedOncePerUpdateInterval() {
        var computed = 0
        val published = (0 until 25).map {
            telemetry.startLoop()
            telemetry.show("Loop", it)
            telemetry.show("Costly") { computed++ }
            telemetry.finishLoop().also { time += 10.milliseconds }
        }
        assertEquals(listOf(0, 10, 20), published.indices.filter { published[it] != null })
        assertEquals(listOf("Loop: 20", "Costly: 2"), telemetry.lines)
        assertEquals(3, computed)
    }

    private val timer = LoopTimer(telemetry)

    private fun loopsOf(vararg lengths: Int) {
        if (lengths.isEmpty()) timer.loopStarted(start.elapsedNow())
        for (ms in lengths) {
            time += ms.milliseconds
            timer.loopStarted(start.elapsedNow())
        }
    }

    @Test
    fun loopTimerShowsAverageAndLongest() {
        loopsOf()
        loopsOf(2, 3, 2)
        telemetry.startLoop()
        timer.report()
        assertEquals(listOf("Loop: 2.3 ms average, 3.0 ms longest"), telemetry.finishLoop())

        // Counting starts over after a report
        loopsOf(100)
        telemetry.startLoop()
        timer.report()
        assertEquals(listOf("Loop: 100.0 ms average, 100.0 ms longest"), telemetry.finishLoop())

        // Or when told to, like at START, so loops in INIT don't count
        loopsOf(100)
        timer.startOver()
        loopsOf(4)
        telemetry.startLoop()
        timer.report()
        assertEquals(listOf("Loop: 4.0 ms average, 4.0 ms longest"), telemetry.finishLoop())
    }

    @Test
    fun loopTimeIsGraphedEvery10msAndLongLoopsAlways() {
        loopsOf()
        loopsOf(3, 3, 3, 3, 15, 3, 3, 3, 3)
        assertEquals(listOf(3.0, 15.0, 3.0), telemetry.samplesSince(0).series.getValue("loop ms").map { it.value })
    }

    @Test
    fun numbersAreShownShort() {
        assertEquals("12", formatValue(12.0))
        assertEquals("0.333", formatValue(1.0 / 3))
        assertEquals("0.3", formatValue(0.1 + 0.2))
        assertEquals("0", formatValue(-0.0001))
        assertEquals("none", formatValue(null))
        assertEquals("90.0°", formatValue(90.degrees))
    }

    @Test
    fun linesGoToTheLogOncePerInterval() {
        repeat(25) {
            telemetry.startLoop()
            telemetry.show("Loop", it)
            telemetry.finishLoop()
            time += 100.milliseconds
        }
        assertEquals(listOf("Telemetry: Loop: 0", "Telemetry: Loop: 10", "Telemetry: Loop: 20"), logged)
    }

    @Test
    fun logIntervalZeroTurnsItOff() {
        Config.load("telemetry.logInterval = 0s")
        telemetry.startLoop()
        telemetry.show("Loop", 1)
        telemetry.finishLoop()
        assertEquals(emptyList(), logged)
    }

    @Test
    fun graphsKeepAtMostOneSamplePer10ms() {
        repeat(10) {
            telemetry.graph("error", it.toDouble())
            time += 2.milliseconds
        }
        time += 10.milliseconds
        telemetry.graph("error", 100.0)

        val samples = telemetry.samplesSince(0).series.getValue("error")
        assertEquals(listOf(0.0, 5.0, 100.0), samples.map { it.value })
    }

    @Test
    fun samplesSinceAskForWhatIsNew() {
        telemetry.graph("a", 1.0)
        time += 20.milliseconds
        telemetry.graph("b", 2.0)
        val first = telemetry.samplesSince(0)
        assertEquals(setOf("a", "b"), first.series.keys)

        time += 20.milliseconds
        telemetry.graph("b", 3.0)
        val next = telemetry.samplesSince(first.seq)
        assertEquals(mapOf("b" to listOf(3.0)), next.series.mapValues { (_, samples) -> samples.map { it.value } })
        assertEquals(0.04, next.lastTime!!, 1e-9)
    }

    @Test
    fun graphsForgetOldSamples() {
        repeat(3100) {
            telemetry.graph("error", it.toDouble())
            time += 10.milliseconds
        }
        val samples = telemetry.samplesSince(0).series.getValue("error")
        assertEquals(3000, samples.size)
        assertEquals(100.0, samples.first().value)
    }

    @Test
    fun graphsSkipValuesThatArentNumbers() {
        telemetry.graph("error", Double.NaN)
        assertTrue(telemetry.samplesSince(0).series.isEmpty())
        assertNull(telemetry.samplesSince(0).lastTime)
    }

    @Test
    fun profileGraphsWhereLoopsGo() {
        val time = TestTimeSource()
        val runner = RobotRunner(time)
        ProfiledRobot(runner)
        runner.init()
        fun loops() = repeat(30) {
            runner.telemetry.startLoop()
            runner.tick()
            runner.telemetry.finishLoop()
            time += 10.milliseconds
        }
        loops()
        assertTrue(runner.telemetry.samplesSince(0).series.keys.none { it.startsWith("time") }, "off by default")

        Config.load("telemetry.profile = yes")
        loops()
        val series = runner.telemetry.samplesSince(0).series
        for (name in listOf("time inputs ms", "time update turret ms", "time update writer ms", "time coroutines ms", "time writes ms")) {
            assertTrue(name in series, "$name in ${series.keys}")
        }
        assertEquals(2.0, series.getValue("writes per loop").last().value)

        // A counter that goes up by 100 bytes every time it is read: each timed part allocates 100 bytes
        var bytes = 0L
        runner.telemetry.allocationCounter = { bytes += 100; bytes }
        loops()
        val withAllocations = runner.telemetry.samplesSince(0).series
        assertEquals(200 / 1024.0, withAllocations.getValue("alloc writes KB").last().value, 1e-9)
    }

    @Test
    fun componentsShowGraphAndLog() {
        val logged = mutableListOf<String>()
        val runner = RobotRunner(TestTimeSource()) { logged += it }
        val robot = TestRobot(runner)
        runner.init()
        runner.telemetry.startLoop()
        runner.tick()
        assertEquals(listOf("Angle: 90.0°"), runner.telemetry.finishLoop())
        assertEquals(setOf("turret error"), runner.telemetry.samplesSince(0).series.keys)

        robot.turret.reachedTarget()
        assertTrue("turret: reached target" in logged, "$logged")
    }
}
