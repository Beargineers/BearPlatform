package nl.beargineers.platform.tuning

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.config.ConfigScope
import nl.beargineers.platform.config.config
import nl.beargineers.platform.input.Controls
import nl.beargineers.platform.menu.MenuKeys
import nl.beargineers.platform.units.Distance
import nl.beargineers.platform.units.cm
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

private class Widget(parent: Component) : Component(parent, "widget") {
    val gain by config(0.1)

    private val tuningSettings = object : ConfigScope {
        override val configScope = "${this@Widget.configScope}.tuning"
        val room by config(200.cm)
    }

    var held = false
    var stoppedHolding = false

    init {
        tuning(
            "measure",
            needs = { "${tuningSettings.room.inCm.toInt()} cm of room" },
            settings = listOf(tuningSetting("tuning.room", "100cm", "200cm", "300cm")),
        ) {
            measured("room used", tuningSettings.room)
            note("all fine")
            suggest("widget.gain", 0.5)
        }
        tuning("hold") {
            held = true
            try {
                measured("started", true)
                awaitCancellation()
            } finally {
                stoppedHolding = true
            }
        }
        tuning("broken") { error("no encoder in port 2") }
        tuning("unknown setting") { suggest("widget.nothing", 1.0) }
    }

    val room: Distance get() = tuningSettings.room
}

private class Other(parent: Component) : Component(parent, "other") {
    init {
        tuning("check") { measured("ok", 1) }
    }
}

private class TuningRobot(host: RobotHost) : Robot(host) {
    val widget = Widget(this)
    val other = Other(this)
}

private class Keys(host: RobotHost) : Controls(host, "keys") {
    val down = mutableSetOf<String>()
    private fun key(name: String) = button { name in down }
    val keys = MenuKeys(key("up"), key("down"), key("left"), key("right"), key("a"), key("b"), key("x"), key("y"))
}

class TuningTest {
    private val time = TestTimeSource()
    private val logged = mutableListOf<String>()
    private val runner = RobotRunner(time) { logged += it }
    private val robot = TuningRobot(runner)
    private val pad = Keys(runner)
    private lateinit var session: TuningSession

    @BeforeTest
    fun setUp() {
        Config.load("telemetry.updateInterval = 0ms")
        runner.init()
        session = TuningSession(robot)
    }

    private var lines: List<String> = emptyList()

    private fun tick(times: Int = 1) {
        repeat(times) {
            time += 10.milliseconds
            runner.telemetry.startLoop()
            runner.tick()
            lines = runner.telemetry.finishLoop() ?: lines
        }
    }

    private fun tuning(title: String) = session.find(title) ?: error("no $title")

    private fun runToEnd(title: String): TuningResult {
        var result: TuningResult? = null
        runner.start { result = session.run(tuning(title)) }
        tick(3)
        return result ?: error("$title didn't finish")
    }

    @Test
    fun theSessionHasEveryPartsTuningsInOrder() {
        assertEquals(
            listOf("widget: measure", "widget: hold", "widget: broken", "widget: unknown setting", "other: check"),
            session.tunings.map { it.title },
        )
        assertEquals("200 cm of room", tuning("widget: measure").needs)
        assertFailsWith<IllegalStateException> {
            object : Component(robot, "twice") {
                init {
                    tuning("same") {}
                    tuning("same") {}
                }
            }
        }
    }

    @Test
    fun aRunReportsWhatItMeasuredAndSuggests() {
        val result = runToEnd("widget: measure")
        assertEquals(TuningOutcome.FINISHED, result.outcome)
        assertEquals(listOf("room used: 200.0cm", "all fine"), result.measurements.map { it.toString() })
        assertEquals(listOf("widget.gain = 0.5 (now 0.1)"), result.suggestions.map { it.toString() })
        assertSame(result, session.resultOf(tuning("widget: measure")))
        assertNull(session.running)
        assertTrue(logged.any { "Tuning widget: measure: finished. room used: 200.0cm; all fine. Suggests widget.gain = 0.5" in it }, "$logged")
    }

    @Test
    fun applyingSetsTheSuggestedSettings() {
        runToEnd("widget: measure")
        val applied = session.apply(tuning("widget: measure"))
        assertTrue(applied.applied)
        assertEquals(0.5, robot.widget.gain)
        assertTrue(session.resultOf(tuning("widget: measure"))!!.applied)
        assertTrue(logged.any { "applied widget.gain = 0.5" in it }, "$logged")

        runToEnd("other: check")
        assertFailsWith<IllegalStateException> { session.apply(tuning("other: check")) }
        assertFailsWith<IllegalStateException> { session.apply(tuning("widget: broken")) }
    }

    @Test
    fun aWrittenSettingTheConfigRejectsIsAnError() {
        val failing = TuningSession(robot) { throw IllegalArgumentException("no room on the robot") }
        var result: TuningResult? = null
        runner.start { result = failing.run(failing.find("widget: measure")!!) }
        tick(3)
        assertEquals(TuningOutcome.FINISHED, result!!.outcome)
        val e = assertFailsWith<IllegalArgumentException> { failing.apply(failing.find("widget: measure")!!) }
        assertEquals("no room on the robot", e.message)
        assertTrue(!failing.resultOf(failing.find("widget: measure")!!)!!.applied)
    }

    @Test
    fun aFailingTuningSaysWhyAndTheOpModeGoesOn() {
        val result = runToEnd("widget: broken")
        assertEquals(TuningOutcome.FAILED, result.outcome)
        assertEquals("failed: no encoder in port 2", result.summary)

        val unknown = runToEnd("widget: unknown setting")
        assertEquals(TuningOutcome.FAILED, unknown.outcome)
        assertTrue("widget.nothing is no setting" in unknown.problem!!, unknown.problem)
    }

    @Test
    fun stoppingKeepsWhatItReported() {
        runner.start { launch { session.run(tuning("widget: hold")) } }
        tick(2)
        assertSame(tuning("widget: hold"), session.running)
        session.stop()
        tick(2)
        assertNull(session.running)
        assertTrue(robot.widget.stoppedHolding)
        val result = session.resultOf(tuning("widget: hold"))!!
        assertEquals(TuningOutcome.STOPPED, result.outcome)
        assertEquals(listOf("started: true"), result.measurements.map { it.toString() })
    }

    @Test
    fun runningAnotherStopsTheOneRunning() {
        runner.start {
            launch { session.run(tuning("widget: hold")) }
            launch {
                kotlinx.coroutines.delay(50.milliseconds)
                session.run(tuning("other: check"))
            }
        }
        tick(10)
        assertEquals(TuningOutcome.STOPPED, session.resultOf(tuning("widget: hold"))!!.outcome)
        assertEquals("stopped: taken over by other: check", session.resultOf(tuning("widget: hold"))!!.summary)
        assertEquals(TuningOutcome.FINISHED, session.resultOf(tuning("other: check"))!!.outcome)
        assertEquals(listOf("other: check", "widget: hold"), session.results.map { it.tuning.title })
    }

    @Test
    fun settingsPickFromTheirChoicesComparingValues() {
        val setting = tuning("widget: measure").settings.single()
        assertEquals("widget.tuning.room", setting.key)
        assertEquals("200cm", session.valueOf(setting))
        assertEquals(listOf("100cm", "200cm", "300cm"), session.choicesOf(setting))
        assertEquals(1, session.indexOfCurrent(setting, session.choicesOf(setting)))

        // 2m is 200cm
        Config.load("widget.tuning.room = 2m")
        assertEquals(1, session.indexOfCurrent(setting, session.choicesOf(setting)))
        // A value that is no choice is offered first
        Config.load("widget.tuning.room = 250cm")
        assertEquals(listOf("250cm", "100cm", "200cm", "300cm"), session.choicesOf(setting))

        session.change(setting, "300cm")
        assertEquals(300.cm, robot.widget.room)
    }

    // The Driver Station menu

    private fun press(key: String) {
        pad.down += key
        tick()
        pad.down -= key
        tick()
    }

    private fun startMenu() {
        runner.start { TuningMenu(session, pad.keys).run() }
        tick()
    }

    @Test
    fun theMenuListsTuningsByPart() {
        startMenu()
        assertEquals(
            listOf("Tune: ▲▼ choose, A open", "widget", " ▸ measure", "    hold", "    broken", "    unknown setting", "other", "    check"),
            lines,
        )
        press("down")
        assertTrue(" ▸ hold" in lines, "$lines")
        press("up")
        press("up")
        assertTrue(" ▸ check" in lines, "wraps around: $lines")
    }

    @Test
    fun theMenuOpensATuningRunsItAndApplies() {
        startMenu()
        press("a")
        assertEquals(
            listOf("widget: measure", "Needs: 200 cm of room", " ▸ tuning.room: ◂ 200cm ▸", "A: run, B: back, ◂▸ change"),
            lines,
        )
        press("right")
        assertEquals(300.cm, robot.widget.room)
        assertTrue(" ▸ tuning.room: ◂ 300cm ▸" in lines, "$lines")
        press("right")
        assertEquals(300.cm, robot.widget.room, "the last choice stays")

        press("a")
        tick(2)
        assertEquals(
            listOf(
                "widget: measure: finished",
                "room used: 300.0cm",
                "all fine",
                "Suggests:",
                "  widget.gain = 0.5 (now 0.1)",
                "X: apply, B: back",
            ),
            lines,
        )
        press("x")
        assertEquals(0.5, robot.widget.gain)
        assertEquals("Applied:", lines[3])
        assertEquals("B: back", lines.last())

        press("b")
        assertEquals("A: run, B: back, Y: last results, ◂▸ change", lines.last())
        press("y")
        assertEquals("widget: measure: finished", lines.first())
        press("b")
        press("b")
        assertEquals("Tune: ▲▼ choose, A open", lines.first())
    }

    @Test
    fun theMenuStopsARunningTuningWithB() {
        startMenu()
        press("down")
        press("a")
        press("a")
        tick()
        assertEquals(listOf("Running widget: hold", "B: stop"), lines)
        press("b")
        tick()
        assertEquals("widget: hold: stopped", lines.first())
        assertTrue(robot.widget.stoppedHolding)
    }

    @Test
    fun theMenuShowsTheResultsOfARunStartedElsewhere() {
        runner.start {
            launch { TuningMenu(session, pad.keys).run() }
            kotlinx.coroutines.delay(30.milliseconds)
            // Like a command from the graphs page
            session.run(tuning("other: check"))
        }
        tick(6)
        assertEquals(listOf("other: check: finished", "ok: 1", "B: back"), lines)
    }
}
