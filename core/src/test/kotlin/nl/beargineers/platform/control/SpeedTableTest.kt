package nl.beargineers.platform.control

import nl.beargineers.platform.config.Config
import nl.beargineers.platform.config.ConfigException
import nl.beargineers.platform.config.config
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.rpm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class Shooter {
    val speeds by config(SpeedTable(100.cm to 3000.rpm))
}

class SpeedTableTest {
    private val table = SpeedTable(200.cm to 3600.rpm, 100.cm to 3200.rpm, 300.cm to 4100.rpm)

    @Test
    fun interpolatesBetweenPointsAndHoldsBeyondThem() {
        assertEquals(3200.0, table[100.cm].inRpm, 1e-6)
        assertEquals(3400.0, table[150.cm].inRpm, 1e-6)
        assertEquals(3850.0, table[250.cm].inRpm, 1e-6)
        assertEquals(3200.0, table[50.cm].inRpm, 1e-6, "closer than the first point")
        assertEquals(4100.0, table[400.cm].inRpm, 1e-6, "farther than the last")
        assertEquals(3000.0, SpeedTable(100.cm to 3000.rpm)[250.cm].inRpm, 1e-6, "one point: always its speed")
    }

    @Test
    fun aDistanceHasOneSpeed() {
        assertFailsWith<IllegalArgumentException> { SpeedTable(100.cm to 3000.rpm, 1.0.cm * 100 to 3100.rpm) }
        assertFailsWith<IllegalArgumentException> { SpeedTable(emptyList()) }
    }

    @Test
    fun fromConfig() {
        val shooter = Shooter()
        Config.load("Shooter.speeds = 1m: 3200rpm, 200cm: 3600rpm, 3m : 4100 rpm")
        assertEquals(table, shooter.speeds)
        val thrown = assertFailsWith<ConfigException> { Config.load("Shooter.speeds = 1m 3200rpm") }
        assertTrue("distance: speed pairs" in thrown.message!!, thrown.message)
        Config.load("")
    }
}
