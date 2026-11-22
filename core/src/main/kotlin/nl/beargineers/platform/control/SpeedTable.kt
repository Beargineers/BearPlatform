package nl.beargineers.platform.control

import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.Distance
import java.util.Locale

/**
 * Speeds by distance, like a flywheel's for shooting from different distances, measured at a few distances and
 * interpolated in between: `table[distance]`. Closer than the first point or farther than the last, the speed of
 * that point. In config: `shooter.speeds = 100cm: 3200rpm, 200cm: 3600rpm, 3m: 4000rpm`.
 */
class SpeedTable(points: List<Pair<Distance, AngularVelocity>>) {
    val points: List<Pair<Distance, AngularVelocity>> = points.sortedBy { it.first.inCm }

    init {
        require(this.points.isNotEmpty()) { "A speed table needs at least one point" }
        val repeated = this.points.zipWithNext().firstOrNull { (a, b) -> a.first == b.first }
        require(repeated == null) { "A speed table has two speeds for ${repeated?.first?.first}" }
    }

    constructor(vararg points: Pair<Distance, AngularVelocity>) : this(points.asList())

    operator fun get(distance: Distance): AngularVelocity {
        val first = points.first()
        if (distance <= first.first) return first.second
        for (i in 1 until points.size) {
            val (farDistance, farSpeed) = points[i]
            if (distance <= farDistance) {
                val (nearDistance, nearSpeed) = points[i - 1]
                val share = (distance - nearDistance).inCm / (farDistance - nearDistance).inCm
                return nearSpeed + (farSpeed - nearSpeed) * share
            }
        }
        return points.last().second
    }

    override fun equals(other: Any?) = other is SpeedTable && points == other.points

    override fun hashCode() = points.hashCode()

    override fun toString() = points.joinToString { String.format(Locale.US, "%s: %.0frpm", it.first, it.second.inRpm) }
}
