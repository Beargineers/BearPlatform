package nl.beargineers.platform.ftc

import nl.beargineers.platform.control.PidfGains
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.tuning.TuningRun
import nl.beargineers.platform.units.AngularVelocity
import nl.beargineers.platform.units.rpm
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.DurationUnit

/**
 * Finds gains for the hub's speed control of [wheel]'s motors, at [speed], the way they were found by hand on Beta:
 * f from the power that holds the speed, then the p that gets the wheel ready soonest from half the speed and keeps it
 * steady, with no i or d.
 */
internal class FlywheelGains(private val wheel: Flywheel, private val speed: AngularVelocity) {
    private val motor = wheel.motor
    private val target = speed.inRpm

    /** The hub measures speed in steps of 20 encoder ticks per second: this many rpm of the wheel */
    private val quantum = 20 / motor.ticksPerSecondAt(1.rpm)

    suspend fun run(report: TuningRun) = wheel.takeOver("find gains") {
        try {
            wheel.shooting { find(report) }
        } finally {
            wheel.motors.forEach { it.trialGains = null }
            wheel.coast()
        }
    }

    private suspend fun find(report: TuningRun) {
        for (own in wheel.motors.filter { it.hubVelocityGains != null }) {
            report.note("${own.configScope}.hubVelocityGains is set, and goes before the wheel's: remove it for these to apply")
        }

        // f: the power that holds the speed, as the hub's units have it
        var power = (motor.effectiveGains?.f?.takeIf { it > 0 }?.let { it * motor.ticksPerSecondAt(speed) / HUB_UNITS } ?: 0.5)
            .coerceIn(0.2, 1.0)
        var held = 0.0
        for (attempt in 1..3) {
            for (motor in wheel.motors) motor.power = power
            held = awaitSteady("power ${fmt(power, 2)}", 10.0)
            check(held >= 50) {
                "The wheel didn't spin at power ${fmt(power, 2)}: are the motors plugged in, and their encoders?"
            }
            checkMotorsAgree(power)
            if (abs(held - target) <= 0.03 * target || power >= 1.0) break
            power = (power * target / held).coerceAtMost(1.0)
        }
        val f = Math.round(power * HUB_UNITS / motor.ticksPerSecondAt(held.rpm) * 10) / 10.0
        report.measured("holds", "${fmt(held, 0)} rpm at power ${fmt(power, 3)}, so f = ${fmt(f, 1)}")
        if (held < target * 0.97) report.note("Even full power holds only ${fmt(held, 0)} rpm, short of ${fmt(target, 0)}")

        // p: from a step from half the speed, the one that gets the wheel ready soonest and keeps it steady
        val band = wheel.readyWithin * 100
        val quantumPercent = quantum / target * 100
        val steadyOnes = mutableListOf<Pair<Double, Double>>()
        for (factor in P_FACTORS) {
            val p = Math.round(factor * f).toDouble()
            for (motor in wheel.motors) motor.trialGains = PidfGains(p = p, f = f)
            wheel.target = speed / 2
            awaitSteady("p=${fmt(p, 0)}, at half speed", 6.0)
            wheel.target = speed
            val samples = record("p=${fmt(p, 0)}", STEP_SECONDS)
            val outside = samples.indexOfLast { abs(it.second - target) > target * wheel.readyWithin }
            // When it was last outside the band, or never inside it by the end
            val settled = if (outside < samples.lastIndex) samples[outside + 1].first else null
            val overshoot = max(0.0, samples.maxOf { it.second } - target) / target * 100
            val last = samples.filter { it.first >= STEP_SECONDS - 1.0 }.map { it.second }
            val mean = last.average()
            val wobble = sqrt(last.sumOf { (it - mean) * (it - mean) } / last.size) / target * 100
            report.measured(
                "p=${fmt(p, 0)}",
                (settled?.let { "ready to stay in ${fmt(it, 2)} s" } ?: "never steady in the band") +
                    ", overshoot ${fmt(overshoot, 1)}%, wobble ±${fmt(wobble, 1)}%",
            )
            val steady = settled != null && wobble <= max(band / 4, quantumPercent)
            if (steady) steadyOnes += p to settled!! else if (steadyOnes.isNotEmpty()) break
        }
        // Of those about as quick, the largest: it brings the speed back sooner after a shot
        val quickest = steadyOnes.minOfOrNull { it.second }
        val chosen = steadyOnes.filter { it.second <= quickest!! + 0.05 }.maxOfOrNull { it.first }
        if (chosen == null) {
            report.note("The speed wobbled even with p=${fmt(P_FACTORS.first() * f, 0)}: is the wheel balanced, and its encoder firmly plugged in?")
        }
        report.suggest("${wheel.configScope}.hubVelocityGains", PidfGains(p = chosen ?: Math.round(P_FACTORS.first() * f).toDouble(), f = f))
    }

    /**
     * The wheel's motors turn it together, so at the same power they spin as fast: one much faster turns freely, not
     * connected to the wheel, or its belt slips, and the gains would be found for a wheel that isn't there. Compares
     * their speeds over half a second, as each reading of the hub can be a step or two off.
     */
    private suspend fun checkMotorsAgree(power: Double) {
        if (wheel.motors.size < 2) return
        val sums = DoubleArray(wheel.motors.size)
        var readings = 0
        val begin = wheel.runtime.elapsed
        while ((wheel.runtime.elapsed - begin).toDouble(DurationUnit.SECONDS) < 0.5) {
            nextTick()
            wheel.motors.forEachIndexed { i, motor -> sums[i] += motor.velocity.inRpm }
            readings++
        }
        val speeds = wheel.motors.mapIndexed { i, motor -> motor to sums[i] / readings }
        val (fastest, top) = speeds.maxBy { it.second }
        val (slowest, bottom) = speeds.minBy { it.second }
        check(bottom >= top * (1 - MOTORS_AGREE)) {
            "Stopped: at power ${fmt(power, 2)}, ${fastest.name} spins at ${fmt(top, 0)} rpm and ${slowest.name} at " +
                "${fmt(bottom, 0)}. They turn the same wheel: is ${fastest.name} connected to it, and does its belt grip?"
        }
    }

    /**
     * Waits until the speed holds, at most [maxSeconds]; returns the speed it holds, in rpm. A heavy wheel creeps up to
     * its speed for seconds, so it holds once the last half second is no faster than the half second before it.
     */
    private suspend fun awaitSteady(what: String, maxSeconds: Double): Double {
        val samples = record(what, maxSeconds) { samples, t ->
            if (t < 1.5) return@record false
            val last = samples.filter { it.first >= t - 0.5 }.map { it.second }.average()
            val before = samples.filter { it.first >= t - 1.0 && it.first < t - 0.5 }.map { it.second }.average()
            abs(last - before) <= max(0.005 * abs(last), quantum / 2)
        }
        return samples.filter { it.first >= samples.last().first - 0.5 }.map { it.second }.average()
    }

    /** The wheel's speed every loop for [seconds], or until [done]: time since the start, and rpm */
    private suspend fun record(
        what: String,
        seconds: Double,
        done: (List<Pair<Double, Double>>, Double) -> Boolean = { _, _ -> false },
    ): List<Pair<Double, Double>> {
        val begin = wheel.runtime.elapsed
        val samples = mutableListOf<Pair<Double, Double>>()
        while (true) {
            nextTick()
            val t = (wheel.runtime.elapsed - begin).toDouble(DurationUnit.SECONDS)
            samples += t to wheel.speed.inRpm
            wheel.show("Finding gains") { "$what: ${wheel.speed.inRpm.roundToInt()} rpm" }
            if (t >= seconds || done(samples, t)) return samples
        }
    }

    private fun fmt(value: Double, decimals: Int) = String.format(Locale.US, "%.${decimals}f", value)

    private companion object {
        /** The hub's gains give power in 1/32767ths */
        const val HUB_UNITS = 32767.0

        /** p to try, as multiples of f: Beta's flywheel did well with 10 */
        val P_FACTORS = listOf(2.0, 4.0, 7.0, 10.0, 15.0)

        const val STEP_SECONDS = 2.5

        /** How much slower than the fastest a wheel's motor may spin, at the same power */
        const val MOTORS_AGREE = 0.1
    }
}
