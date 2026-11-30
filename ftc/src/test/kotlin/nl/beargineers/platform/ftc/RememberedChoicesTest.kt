package nl.beargineers.platform.ftc

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RememberedChoicesTest {
    private val directory = Files.createTempDirectory("bear-choices").toFile()
    private val file = File(directory, "settings/choices.properties")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun nothingIsRememberedAtFirst() {
        assertEquals(emptyMap(), RememberedChoices(file).read())
    }

    @Test
    fun picksStayForTheNextRunWithOtherOpModesPicks() {
        RememberedChoices(file).remember(mapOf("alliance" to "RED", "start" to "near goal"))
        // TeleOp's picks, after autonomous'
        RememberedChoices(file).remember(mapOf("alliance" to "BLUE", "drive" to "field-centric"))
        assertEquals(
            mapOf("alliance" to "BLUE", "start" to "near goal", "drive" to "field-centric"),
            RememberedChoices(file).read(),
        )
        assertTrue(file.readText().startsWith("# "), file.readText())
        assertEquals(listOf("choices.properties"), file.parentFile.list()!!.toList(), "no file left over")
    }

    @Test
    fun anOptionNameMayHaveAnEqualsSign() {
        RememberedChoices(file).remember(mapOf("routine" to "cycles = 3"))
        assertEquals(mapOf("routine" to "cycles = 3"), RememberedChoices(file).read())
    }
}
