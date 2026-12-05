package nl.beargineers.platform.geometry

import nl.beargineers.platform.units.Distance

/**
 * Something the field view draws, like a zone or a field element: a season's [Field.layout], or what the simulator
 * draws. Positions are on the field, in its coordinates, except for a simulated robot's own shapes, which are in the
 * robot's frame. Colors as CSS has them, like `#e03131` or `rgba(224, 49, 49, 0.2)`.
 */
sealed class FieldShape {
    /** A shape with corners at [points], or a line through them unless [closed], [width] pixels wide or the default */
    class Polygon internal constructor(
        val points: List<Point>,
        val fill: String?,
        val line: String?,
        val dashed: Boolean,
        val width: Double?,
        val closed: Boolean,
    ) : FieldShape()

    /** A circle of [radius] around [center] */
    class Circle internal constructor(
        val center: Point,
        val radius: Distance,
        val fill: String?,
        val line: String?,
        val dashed: Boolean,
    ) : FieldShape()

    /** [text] at [at] */
    class Label internal constructor(val at: Point, val text: String, val color: String) : FieldShape()

    companion object {
        /** A shape with corners at [points], filled with [fill] and outlined in [line], dashed or not */
        fun polygon(points: List<Point>, fill: String? = null, line: String? = null, dashed: Boolean = false): FieldShape =
            Polygon(points, fill, line, dashed, width = null, closed = true)

        /** A circle around [center] */
        fun circle(center: Point, radius: Distance, fill: String? = null, line: String? = null, dashed: Boolean = false): FieldShape =
            Circle(center, radius, fill, line, dashed)

        /** A line from [from] to [to], [width] pixels wide */
        fun line(from: Point, to: Point, color: String, width: Double = 2.0): FieldShape =
            Polygon(listOf(from, to), fill = null, line = color, dashed = false, width = width, closed = false)

        /** [text] at [at] */
        fun label(at: Point, text: String, color: String = "#868e96"): FieldShape = Label(at, text, color)
    }
}
