package nl.beargineers.platform.menu

import kotlinx.coroutines.launch
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.geometry.Alliance
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.input.Controls
import nl.beargineers.platform.runtime.everyTick
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private val NEAR_GOAL = Pose(120.cm, 30.cm, 180.degrees)
private val FAR = Pose((-150).cm, 30.cm, 0.degrees)

/** Choices the way an opmode declares them */
private class Picks {
    val choices = Choices()
    val ran = mutableListOf<String>()

    val alliance: Alliance by choices.choice(Alliance.RED, Alliance.BLUE)
    val start: Pose by choices.choice("near goal" to NEAR_GOAL, "far" to FAR)
    val wait: Duration by choices.choice(0.seconds, 3.seconds, 5.seconds)
    val routine: suspend () -> Unit by choices.choice<suspend () -> Unit>(
        "preload" to { nextTick(); ran += "preload" },
        "cycles" to { ran += "cycles" },
    )
    val drivingStart: Pose? by choices.choice<Pose?>("where autonomous ended" to null, "center" to Pose.ZERO, remember = false)
}

private class Pad(host: RobotHost) : Controls(host, "pad") {
    val down = mutableSetOf<String>()
    private fun key(name: String) = button { name in down }
    val keys = MenuKeys(key("up"), key("down"), key("left"), key("right"), key("a"), key("b"), key("x"), key("y"))
}

class ChoicesTest {
    private val time = TestTimeSource()
    private val runner = RobotRunner(time)
    private val pad = Pad(runner)
    private val picks = Picks()
    private val changes = mutableListOf<String>()
    private var lines: List<String> = emptyList()

    @BeforeTest
    fun everyLoopShows() {
        Config.load("telemetry.updateInterval = 0ms")
    }

    private fun tick(times: Int = 1) {
        repeat(times) {
            time += 10.milliseconds
            runner.telemetry.startLoop()
            runner.tick()
            lines = runner.telemetry.finishLoop() ?: lines
        }
    }

    private fun press(key: String) {
        pad.down += key
        tick()
        pad.down -= key
        tick()
    }

    private fun startMenu() {
        runner.init { ChoiceMenu(picks.choices, pad.keys, runner.telemetry) { changes += it.toString() }.run() }
        tick()
    }

    @Test
    fun eachChoiceIsItsPickedValue() {
        assertEquals(Alliance.RED, picks.alliance)
        assertEquals(NEAR_GOAL, picks.start)
        assertEquals(0.seconds, picks.wait)
        assertNull(picks.drivingStart)
        assertEquals(listOf("alliance", "start", "wait", "routine", "drivingStart"), picks.choices.all.map { it.name })
        // The menu calls them by their names in words
        assertEquals(listOf("Alliance", "Start", "Wait", "Routine", "Driving start"), picks.choices.all.map { it.label })
        assertEquals("Pick up PPG", Choice("pickUpPPG", listOf("yes" to true), remember = true).label)
        // Plain values are named the way the Driver Station shows them
        assertEquals(listOf("RED", "BLUE"), picks.choices.all[0].options.map { it.first })
        assertEquals(listOf("0s", "3s", "5s"), picks.choices.all[2].options.map { it.first })
    }

    @Test
    fun theMenuPicksWithTheDpad() {
        startMenu()
        assertEquals(
            listOf(
                " ▸ Alliance: ◂ RED ▸",
                "    Start: near goal",
                "    Wait: 0s",
                "    Routine: preload",
                "    Driving start: where autonomous ended",
            ),
            lines,
        )
        press("right")
        assertEquals(Alliance.BLUE, picks.alliance)
        assertEquals(" ▸ Alliance: ◂ BLUE ▸", lines[0])
        press("right")
        assertEquals(Alliance.BLUE, picks.alliance, "the last option stays")
        assertEquals(listOf("alliance: BLUE"), changes, "only changes are remembered")

        press("down")
        press("down")
        press("right")
        press("right")
        assertEquals(5.seconds, picks.wait)
        press("left")
        assertEquals(3.seconds, picks.wait)
        assertEquals("    Alliance: BLUE", lines[0])
        assertEquals(" ▸ Wait: ◂ 3s ▸", lines[2])

        press("up")
        press("up")
        press("up")
        assertEquals(" ▸ Driving start: ◂ where autonomous ended ▸", lines[4], "wraps around")
    }

    @Test
    fun theMenuStaysAboveOtherLines() {
        runner.init {
            everyTick { runner.telemetry.show("Ready") }
            launch { ChoiceMenu(picks.choices, pad.keys, runner.telemetry).run() }
        }
        tick()
        assertEquals(" ▸ Alliance: ◂ RED ▸", lines.first())
        assertEquals("Ready", lines.last())
    }

    @Test
    fun theChosenLineIsBoldAndTheAllianceInItsColorOnTheDriverStation() {
        startMenu()
        time += 100.milliseconds
        runner.telemetry.startLoop()
        runner.tick()
        assertEquals(
            listOf("&nbsp;▸ <b>Alliance</b>: ◂ <font color=\"#FF5252\">RED</font>&nbsp;▸", "&nbsp;&nbsp;&nbsp; Start: near goal"),
            runner.telemetry.finishLoop(html = true)!!.take(2),
        )
    }

    @Test
    fun theMenuLeavesTheOtherKeysToTheOpMode() {
        startMenu()
        press("a")
        press("b")
        press("x")
        press("y")
        assertEquals(" ▸ Alliance: ◂ RED ▸", lines[0])
        assertEquals(emptyList(), changes)
    }

    @Test
    fun codeRunningInInitSeesPicksAsTheyChange() {
        // Like robot code showing the alliance on its lights before START
        val seen = mutableListOf<Alliance>()
        runner.init {
            launch { ChoiceMenu(picks.choices, pad.keys, runner.telemetry).run() }
            everyTick { if (seen.lastOrNull() != picks.alliance) seen += picks.alliance }
        }
        tick()
        press("right")
        press("left")
        assertEquals(listOf(Alliance.RED, Alliance.BLUE, Alliance.RED), seen)
    }

    @Test
    fun theMenuStopsAtStartAndThePicksStay() {
        startMenu()
        press("right")
        runner.start { picks.routine() }
        press("left")
        assertEquals(Alliance.BLUE, picks.alliance)
        assertEquals(listOf("preload"), picks.ran)
    }

    @Test
    fun picksAreRememberedByName() {
        picks.choices.recall(mapOf("alliance" to "BLUE", "start" to "far", "wait" to "10s", "drivingStart" to "center", "other" to "x"))
        assertEquals(Alliance.BLUE, picks.alliance)
        assertEquals(FAR, picks.start)
        assertEquals(0.seconds, picks.wait, "10s is no option: it starts at the first")
        assertNull(picks.drivingStart, "drivingStart isn't remembered")
        assertEquals(
            mapOf("alliance" to "BLUE", "start" to "far", "wait" to "0s", "routine" to "preload"),
            picks.choices.toRemember(),
        )
        assertEquals("alliance BLUE, start far, wait 0s, routine preload, drivingStart where autonomous ended", picks.choices.toString())
    }

    @Test
    fun optionsAreNamedOnce() {
        val choices = Choices()
        assertFailsWith<IllegalArgumentException> {
            object {
                val start by choices.choice("near" to 1, "near" to 2)
            }.start
        }
        assertFailsWith<IllegalArgumentException> { Choice("start", emptyList<Pair<String, Int>>(), remember = true) }
    }
}
