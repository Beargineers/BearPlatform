package nl.beargineers.platform.config

import kotlin.test.Test
import kotlin.test.assertEquals

class ConfigTextTest {
    /** Sets [key] and checks that loading the result gives it the value, for [robot] */
    private fun set(text: String, key: String, value: String, robot: String? = null): String {
        val result = ConfigText.withValues(text, mapOf(key to value), robot)
        Config.load(result, robot)
        assertEquals(value, Config.valueText(key), "in\n$result")
        return result
    }

    @Test
    fun changesAValueWhereItIsKeepingTheRest() {
        val text = "# Drive\ndrive.maxPower = 0.5\n\n# Follower\nfollower.frictionPower: 0.08\nfollower.tolerance = 2cm\n"
        assertEquals(
            "# Drive\ndrive.maxPower = 0.5\n\n# Follower\nfollower.frictionPower = 0.11\nfollower.tolerance = 2cm\n",
            set(text, "follower.frictionPower", "0.11"),
        )
    }

    @Test
    fun addsAKeyAtTheEndOfTheSharedSettings() {
        val text = "a = 1\n\n[beta]\nb = 2\n"
        assertEquals("a = 1\nc = 3\n\n[beta]\nb = 2\n", set(text, "c", "3"))
        assertEquals("c = 3\n", set("", "c", "3"))
        assertEquals("c = 3\n\n[beta]\nb = 2\n", set("[beta]\nb = 2\n", "c", "3"))
    }

    @Test
    fun aRobotWithASectionGetsTheValueThereLeavingOtherRobotsTheirs() {
        val text = "frictionPower = 0.08\n\n[beta]\nmaxPower = 0.5\n\n[gamma]\nfrictionPower = 0.1\n"
        val result = set(text, "frictionPower", "0.12", robot = "beta")
        assertEquals("frictionPower = 0.08\n\n[beta]\nmaxPower = 0.5\nfrictionPower = 0.12\n\n[gamma]\nfrictionPower = 0.1\n", result)
        Config.load(result, "gamma")
        assertEquals("0.1", Config.valueText("frictionPower"))
        Config.load(result, null)
        assertEquals("0.08", Config.valueText("frictionPower"))

        // Set in the robot's section already: changed there
        assertEquals(
            "frictionPower = 0.08\n\n[beta]\nmaxPower = 0.5\nfrictionPower = 0.13\n\n[gamma]\nfrictionPower = 0.1\n",
            set(result, "frictionPower", "0.13", robot = "beta"),
        )
    }

    @Test
    fun aSharedValueAfterTheRobotsSectionIsChangedWhereItIs() {
        // [*] after the robot's section overrides it, so the value has to change there to take effect
        val text = "[beta]\nb = 1\n[*]\na = 1\n"
        assertEquals("[beta]\nb = 1\n[*]\na = 2\n", set(text, "a", "2", robot = "beta"))
    }

    @Test
    fun aRobotWithoutASectionChangesTheSharedValue() {
        val text = "a = 1\n[gamma]\na = 5\n"
        assertEquals("a = 2\n[gamma]\na = 5\n", set(text, "a", "2", robot = "beta"))
    }

    @Test
    fun aSectionOfSeveralRobotsCounts() {
        val text = "a = 1\n[beta, betaPractice]\na = 3\n"
        assertEquals("a = 1\n[beta, betaPractice]\na = 4\n", set(text, "a", "4", robot = "betaPractice"))
    }

    @Test
    fun continuedValuesAreReplacedWhole() {
        val text = "table = 1m: 3000rpm, \\\n    2m: 3500rpm\nb = 2\n"
        assertEquals("table = 1m: 3200rpm\nb = 2\n", set(text, "table", "1m: 3200rpm"))
    }

    @Test
    fun keepsWindowsLineEndingsAndIndentation() {
        val text = "a = 1\r\n  b = 2\r\n"
        assertEquals("a = 1\r\n  b = 3\r\n", set(text, "b", "3"))
        assertEquals("a = 1\r\n  b = 2\r\nc = 4\r\n", set(text, "c", "4"))
    }

    @Test
    fun valuesAreEscaped() {
        assertEquals("path = C:\\\\robot\n", ConfigText.withValues("", mapOf("path" to "C:\\robot")))
        set("", "path", "C:\\robot")
    }

    @Test
    fun severalValuesAtOnce() {
        val result = ConfigText.withValues("a = 1\n", mapOf("a" to "2", "b" to "3"))
        assertEquals("a = 2\nb = 3\n", result)
    }
}
