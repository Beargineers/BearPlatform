package nl.beargineers.platform.ftc

import nl.beargineers.platform.geometry.FieldShape
import nl.beargineers.platform.geometry.Point
import java.util.Locale

/** Where a point of a shape goes on the field, in cm: where it is, for the field's shapes; by the robot's pose, for its own */
internal typealias Placing = (x: Double, y: Double) -> Pair<Double, Double>

/** As JSON for the field view's script, its points placed by [place]: where they are on the field, unless told otherwise */
internal fun FieldShape.json(place: Placing = { x, y -> x to y }): String = when (this) {
    is FieldShape.Polygon ->
        "{\"k\":\"poly\",\"p\":[" + points.joinToString(",") { at(place, it) } + "]" + colors(fill, line) +
            ",\"d\":$dashed" + (width?.let { ",\"w\":$it" } ?: "") + (if (closed) "" else ",\"open\":true") + "}"
    is FieldShape.Circle -> {
        val (x, y) = place(center.x.inCm, center.y.inCm)
        "{\"k\":\"circle\",\"x\":${tenths(x)},\"y\":${tenths(y)},\"r\":${tenths(radius.inCm)}" + colors(fill, line) + ",\"d\":$dashed}"
    }
    is FieldShape.Label -> {
        val (x, y) = place(at.x.inCm, at.y.inCm)
        "{\"k\":\"text\",\"x\":${tenths(x)},\"y\":${tenths(y)},\"t\":${GraphsPage.json(text)},\"c\":${GraphsPage.json(color)}}"
    }
}

private fun at(place: Placing, point: Point): String {
    val (x, y) = place(point.x.inCm, point.y.inCm)
    return "[${tenths(x)},${tenths(y)}]"
}

private fun colors(fill: String?, line: String?) =
    ",\"f\":" + (fill?.let(GraphsPage::json) ?: "null") + ",\"s\":" + (line?.let(GraphsPage::json) ?: "null")

private fun tenths(cm: Double) = String.format(Locale.US, "%.1f", cm)
