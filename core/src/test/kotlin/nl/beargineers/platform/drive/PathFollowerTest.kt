package nl.beargineers.platform.drive

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import nl.beargineers.platform.component.Component
import nl.beargineers.platform.component.Robot
import nl.beargineers.platform.component.RobotHost
import nl.beargineers.platform.component.RobotRunner
import nl.beargineers.platform.config.Config
import nl.beargineers.platform.geometry.Pose
import nl.beargineers.platform.geometry.PoseVelocity
import nl.beargineers.platform.geometry.RobotOffset
import nl.beargineers.platform.localization.Localizer
import nl.beargineers.platform.runtime.nextTick
import nl.beargineers.platform.units.cm
import nl.beargineers.platform.units.degrees
import nl.beargineers.platform.units.perSecond
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

private val LOOP = 10.milliseconds

private class SimLocalizer(parent: Component) : Localizer(parent) {
    override var pose: Pose = Pose.ZERO
    override var velocity: PoseVelocity = PoseVelocity.ZERO
}

/**
 * A simple robot: its speeds head for 150 cm/s and 360°/s at full power, catching up over about 80 ms, as a robot's
 * mass makes it. With [friction], that much of each power goes into friction, like a real robot that doesn't move on
 * small powers. [strafeSpeed] slows it sideways, as mecanum wheels slip. With [veer], driving forward also turns it, by
 * that many °/s for each cm/s, as a robot with one side stronger does, and with [stopVeer] when it slows down with no
 * power forward, as one braking harder on one side does. It can't go into [obstacle]. With [speedNoise], the speed it
 * reports jumps by up to that many cm/s, as a real localizer's does.
 */
private class SimDrive(parent: Component, private val localizer: SimLocalizer) : OmniDrivetrain(parent, "drive") {
    var forward = 0.0
    var right = 0.0
    var turn = 0.0
    var stuck = false
    var friction = 0.0
    var strafeSpeed = 1.0
    var veer = 0.0
    var stopVeer = 0.0
    var speedNoise = 0.0

    /** Power that gravity adds forward, on a floor sloping down ahead */
    var slope = 0.0
    private val random = kotlin.random.Random(7)
    var obstacle: (Pose) -> Boolean = { false }

    /** How far forward and back of the start it went, in cm along x */
    var furthestX = 0.0
    var furthestBackX = 0.0

    /** How far it went from the x axis, in cm */
    var furthestY = 0.0

    // Speeds relative to the robot, cm/s and degrees/s, and when they last moved the robot
    private var lastUpdate: Duration? = null
    private var forwardSpeed = 0.0
    private var rightSpeed = 0.0
    private var turnSpeed = 0.0

    /** Every command, with where the robot was when it came */
    val commands = mutableListOf<Pair<Pose, List<Double>>>()

    override fun drive(forward: Double, right: Double, turn: Double) {
        // As a mecanum drive does, when a wheel would need more than full power
        val scale = maxOf(1.0, abs(forward) + abs(right) + abs(turn))
        this.forward = forward / scale
        this.right = right / scale
        this.turn = turn / scale
        commands += localizer.pose to listOf(forward, right, turn)
    }

    private fun veering() = (if (forward == 0.0) stopVeer else veer) * forwardSpeed

    override fun update() {
        if (stuck) {
            localizer.velocity = PoseVelocity.ZERO
            return
        }
        // The time since the last loop: a long loop moves the robot further at the same powers
        val now = runtime.elapsed
        val seconds = lastUpdate?.let { (now - it).inWholeMicroseconds / 1e6 } ?: (LOOP.inWholeMilliseconds / 1000.0)
        lastUpdate = now
        // Friction takes its share of the forward and sideways power together, and of turning; a slope adds its own
        val pushed = forward + slope
        val translation = hypot(pushed, right)
        val moving = if (translation > friction) (translation - friction) / translation else 0.0
        val turning = sign(turn) * maxOf(0.0, abs(turn) - friction)
        val catchUp = minOf(1.0, seconds / 0.08)
        forwardSpeed += (pushed * moving * 150 - forwardSpeed) * catchUp
        rightSpeed += (right * moving * 150 * strafeSpeed - rightSpeed) * catchUp
        turnSpeed += (turning * 360 - turnSpeed) * catchUp
        val before = localizer.pose
        val next = before + RobotOffset(
            forward = (forwardSpeed * seconds).cm,
            right = (rightSpeed * seconds).cm,
            turn = ((turnSpeed + veering()) * seconds).degrees,
        )
        if (obstacle(next)) {
            forwardSpeed = 0.0
            rightSpeed = 0.0
            turnSpeed = 0.0
            localizer.velocity = PoseVelocity.ZERO
            return
        }
        localizer.pose = next
        furthestX = maxOf(furthestX, localizer.pose.x.inCm)
        furthestBackX = minOf(furthestBackX, localizer.pose.x.inCm)
        furthestY = maxOf(furthestY, abs(localizer.pose.y.inCm))
        val moved = localizer.pose.point - before.point
        val step = (seconds * 1e6).toLong().microseconds
        val noise = { (random.nextDouble() * 2 - 1) * speedNoise }
        localizer.velocity = PoseVelocity(
            moved.x / step + noise().cm.perSecond,
            moved.y / step + noise().cm.perSecond,
            (turnSpeed + veering()).degrees.perSecond,
        )
    }
}

private class SimRobot(host: RobotHost) : Robot(host) {
    val localizer = SimLocalizer(this)
    val drive = SimDrive(this, localizer)
    val follower = PathFollower(this, drive, localizer)
}

class PathFollowerTest {
    private val time = TestTimeSource()
    private val logged = mutableListOf<String>()
    private val runner = RobotRunner(time) { logged += it }
    private val robot = SimRobot(runner)
    private val drive = robot.drive

    @BeforeTest
    fun setUp() {
        Config.load("")
        runner.init()
    }

    private fun tick() {
        time += LOOP
        runner.tick()
    }

    /** Runs [action] on the robot loop until it finishes; returns its result and how long it took */
    private fun <T> run(action: suspend () -> T): Pair<T, Duration> {
        var result: Result<T>? = null
        val start = time.markNow()
        runner.start { result = runCatching { action() } }
        repeat(9000) { if (result == null) tick() }
        return (result ?: error("still driving after 90 s")).getOrThrow() to start.elapsedNow()
    }

    private fun stopped() = drive.forward == 0.0 && drive.right == 0.0 && drive.turn == 0.0

    @Test
    fun drivesToATargetAndStops() {
        val target = Pose(100.cm, 50.cm, 90.degrees)
        val (reached, _) = run { robot.follower.driveTo(target) }
        assertTrue(reached)
        assertTrue(robot.localizer.pose.distanceTo(target) <= 2.cm, "${robot.localizer.pose}")
        assertTrue(abs((robot.localizer.pose.heading - target.heading).inDegrees) <= 1.0, "${robot.localizer.pose}")
        assertTrue(stopped())
        assertTrue(logged.any { it.startsWith("follower: reached") }, "$logged")
    }

    @Test
    fun drivesThroughPointsWithoutStopping() {
        val a = Pose(100.cm, 0.cm, 0.degrees)
        val b = Pose(100.cm, 100.cm, 0.degrees)
        val c = Pose(0.cm, 100.cm, 0.degrees)
        val (_, stopping) = run {
            robot.follower.driveTo(a)
            robot.follower.driveTo(b)
            robot.follower.driveTo(c)
        }
        robot.localizer.pose = Pose.ZERO
        val (reached, passing) = run { robot.follower.drivePath(Waypoint(a), Waypoint(b), Waypoint(c)) }
        assertTrue(reached)
        assertTrue(robot.localizer.pose.distanceTo(c) <= 2.cm, "${robot.localizer.pose}")
        assertTrue(passing < stopping, "through the points took $passing, stopping at each $stopping")
    }

    @Test
    fun saysWhereItIsDrivingTo() {
        val a = Pose(100.cm, 0.cm, 0.degrees)
        val b = Pose(100.cm, 100.cm, 0.degrees)
        val seen = mutableListOf<List<Pose>>()
        run {
            coroutineScope {
                val watching = launch { while (true) { seen += robot.follower.destinations; nextTick() } }
                robot.follower.drivePath(Waypoint(a), Waypoint(b))
                watching.cancel()
            }
        }
        // Both points, then only the second once past the first, then nothing
        assertEquals(listOf(listOf(a, b), listOf(b)), seen.distinct().filter { it.isNotEmpty() })
        assertEquals(emptyList(), robot.follower.destinations)
    }

    @Test
    fun speedLimitsThePower() {
        run { robot.follower.driveTo(Pose(200.cm, 100.cm, 180.degrees), speed = 0.3) }
        for ((_, powers) in drive.commands) {
            assertTrue(hypot(powers[0], powers[1]) <= 0.3 + 1e-9, "$powers")
            assertTrue(abs(powers[2]) <= 0.3 + 1e-9, "$powers")
        }
    }

    @Test
    fun frictionPowerPushesTowardTheTarget() {
        // Standing still, so the first powers are P and friction alone: p = 0.03 forward, 0.045 sideways
        drive.stuck = true
        run { robot.follower.driveTo(Pose(5.cm, 0.cm, 0.degrees)) }
        assertPowers(0.15 + 0.08, 0.0, 0.0, drive.commands.first().second)

        drive.commands.clear()
        run { robot.follower.driveTo(Pose(0.cm, 5.cm, 0.degrees)) }
        assertPowers(0.0, -(0.225 + 0.14), 0.0, drive.commands.first().second)

        // Diagonally, friction power blends between forward's and sideways'
        drive.commands.clear()
        run { robot.follower.driveTo(Pose(5.cm, -5.cm, 0.degrees)) }
        val friction = hypot(0.08, 0.14) / Math.sqrt(2.0)
        assertPowers(0.15 + friction / Math.sqrt(2.0), 0.225 + friction / Math.sqrt(2.0), 0.0, drive.commands.first().second)
    }

    private fun assertPowers(forward: Double, right: Double, turn: Double, powers: List<Double>) {
        assertEquals(forward, powers[0], 1e-9, "forward of $powers")
        assertEquals(right, powers[1], 1e-9, "right of $powers")
        assertEquals(turn, powers[2], 1e-9, "turn of $powers")
    }

    @Test
    fun arrivesOnlyOnceTurningHasStopped() {
        // Every 15th loop stalls for 150 ms, as the robot's did, so the robot can reach the heading still turning fast
        var result: Boolean? = null
        runner.start { result = robot.follower.driveTo(Pose(0.cm, 0.cm, 90.degrees)) }
        var loops = 0
        while (result == null && loops < 1000) {
            time += if (++loops % 15 == 0) 150.milliseconds else LOOP
            runner.tick()
        }
        assertEquals(true, result)
        // With the motors off the robot coasts to a stop; it must not carry on past the heading
        repeat(30) { tick() }
        val off = abs((robot.localizer.pose.heading - 90.degrees.toHeading()).inDegrees)
        assertTrue(off <= 2.0, "ended ${robot.localizer.pose.heading}")
    }

    @Test
    fun givesUpWhenStalled() {
        drive.stuck = true
        val (reached, took) = run { robot.follower.driveTo(Pose(100.cm, 0.cm, 0.degrees)) }
        assertFalse(reached)
        // After stallTime without getting closer
        assertTrue(took in 500.milliseconds..600.milliseconds, "gave up after $took")
        assertTrue(stopped())
        assertTrue(logged.any { "gave up" in it && "stalled" in it }, "$logged")
        assertTrue(logged.any { it.startsWith("follower: stopped short of") }, "$logged")
    }

    @Test
    fun frictionPowerGetsARealRobotThere() {
        // Friction eats 0.07 of every power: the PIDs alone would crawl in on their integrals, or stop short
        drive.friction = 0.07
        val target = Pose(60.cm, 20.cm, 90.degrees)
        val (reached, withFriction) = run { robot.follower.driveTo(target) }
        assertTrue(reached, "$logged")
        assertTrue(robot.localizer.pose.distanceTo(target) <= 2.cm, "${robot.localizer.pose}")

        robot.localizer.pose = Pose.ZERO
        Config.load("follower.frictionPower = 0\nfollower.frictionStrafePower = 0\nfollower.frictionTurnPower = 0")
        val (reachedWithout, without) = run { robot.follower.driveTo(target) }
        assertTrue(!reachedWithout || without > withFriction, "with friction power $withFriction, without $without")
    }

    @Test
    fun holdsAPoseUntilStoppedDrivingBackWhenPushed() {
        val spot = Pose(0.cm, 0.cm, 45.degrees)
        robot.localizer.pose = spot
        runner.start { launch { robot.follower.hold(spot) } }
        repeat(20) { tick() }
        assertTrue(stopped(), "already there")

        robot.localizer.pose = Pose(10.cm, 0.cm, 40.degrees)
        tick()
        assertTrue(drive.forward != 0.0 || drive.right != 0.0, "pushed away, it drives back")
        repeat(200) { tick() }
        assertTrue(robot.localizer.pose.distanceTo(spot) <= 2.cm, "${robot.localizer.pose}")
        assertTrue(abs((robot.localizer.pose.heading - spot.heading).inDegrees) <= 1.0, "${robot.localizer.pose}")
        assertTrue(stopped())
        assertTrue(logged.none { it.startsWith("follower:") }, "nothing to log while holding: $logged")
        assertTrue(drive.isBusy)

        drive.cancelAction()
        tick()
        assertTrue(!drive.isBusy)
    }

    @Test
    fun stoppingTheActionStopsTheMotors() {
        var ended: Throwable? = null
        runner.start {
            launch {
                try {
                    robot.follower.driveTo(Pose(300.cm, 0.cm, 0.degrees))
                } catch (e: Throwable) {
                    ended = e
                    throw e
                }
            }
        }
        repeat(20) { tick() }
        assertTrue(drive.forward > 0.0)
        drive.cancelAction()
        tick()
        assertTrue(stopped())
        assertTrue(ended is kotlinx.coroutines.CancellationException, "$ended")
    }

    @Test
    fun keepsDrivingWhenNotStoppingAtTheEnd() {
        val (reached, _) = run { robot.follower.drivePath(listOf(Waypoint(Pose(100.cm, 0.cm, 0.degrees))), stopAtEnd = false) }
        assertTrue(reached)
        assertTrue(drive.forward > 0.0, "still driving at the end")
    }

    // Tunings

    private val session by lazy { nl.beargineers.platform.tuning.TuningSession(robot) }

    private fun tune(title: String): nl.beargineers.platform.tuning.TuningResult {
        val tuning = session.find(title) ?: error("no tuning $title among ${session.tunings}")
        return run { session.run(tuning) }.first
    }

    private fun measurement(result: nl.beargineers.platform.tuning.TuningResult, label: String): String =
        result.measurements.firstOrNull { it.label == label }?.value ?: error("no $label in ${result.measurements}")

    /** The first number in [text] */
    private fun number(text: String): Double = Regex("-?[0-9]+(\\.[0-9]+)?").find(text)!!.value.toDouble()

    @Test
    fun theFollowerOffersCharacterizationAndTestMoves() {
        assertEquals(
            listOf("follower: characterize forward", "follower: characterize strafe", "follower: characterize turn", "follower: test moves"),
            session.tunings.map { it.title },
        )
        assertEquals("200 cm clear ahead and 30 cm behind", session.find("follower: characterize forward")!!.needs)
        assertEquals("200 cm clear to the right and 30 cm to the left", session.find("follower: characterize strafe")!!.needs)
    }

    @Test
    fun characterizingForwardMeasuresFrictionSpeedAndAcceleration() {
        drive.friction = 0.07
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        // The sim's speed is (power - friction) * 150 cm/s, so it starts moving just above 0.07
        val suggested = result.suggestions.single()
        assertEquals("follower.frictionPower", suggested.key)
        assertEquals(0.08, suggested.value.toDouble(), 0.021, "$result")
        assertEquals(150.0, number(measurement(result, "speed per power")), 6.0, "${result.measurements}")
        assertEquals(140.0, number(measurement(result, "top speed")), 6.0, "${result.measurements}")
        assertTrue(number(measurement(result, "acceleration")) > 500, "${result.measurements}")
        assertTrue("forward" in measurement(result, "friction power") && "back" in measurement(result, "friction power"))
        // Within the room, and back about where it started
        assertTrue(drive.furthestX <= 200.0, "went to ${drive.furthestX} cm")
        assertTrue(drive.furthestBackX >= -30.0, "went back to ${drive.furthestBackX} cm")
        assertTrue(abs(robot.localizer.pose.x.inCm) < 25, "ended at ${robot.localizer.pose}")
        assertTrue(stopped())
    }

    @Test
    fun strafingIsMeasuredOnItsOwn() {
        drive.friction = 0.07
        drive.strafeSpeed = 0.7
        val result = tune("follower: characterize strafe")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertEquals("follower.frictionStrafePower", result.suggestions.single().key)
        assertEquals(105.0, number(measurement(result, "speed per power")), 6.0, "${result.measurements}")
    }

    @Test
    fun characterizingTurningMeasuresInDegrees() {
        drive.friction = 0.07
        val result = tune("follower: characterize turn")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertEquals("follower.frictionTurnPower", result.suggestions.single().key)
        assertEquals(360.0, number(measurement(result, "speed per power")), 15.0, "${result.measurements}")
        assertTrue("°/s" in measurement(result, "top speed"), measurement(result, "top speed"))
        assertTrue(abs(robot.localizer.pose.heading.inDegrees) <= 2.5, "ends facing where it started: ${robot.localizer.pose}")
        assertTrue(stopped())
    }

    @Test
    fun characterizationStaysInTheRoomItHas() {
        Config.load("follower.tuning.room = 60cm")
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertTrue(drive.furthestX <= 60.0, "went to ${drive.furthestX} cm")
        assertTrue("the room ran out before it held a speed" in measurement(result, "top speed"), measurement(result, "top speed"))
    }

    @Test
    fun aRobotThatVeersIsHeldOnItsLine() {
        drive.friction = 0.07
        // At full power it would turn 7° a second, and end up far off to the side
        drive.veer = -0.05
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertTrue(drive.furthestY < 5.0, "went ${drive.furthestY} cm off its line")
        assertEquals(150.0, number(measurement(result, "speed per power")), 8.0, "${result.measurements}")
        val holding = measurement(result, "holding its line")
        assertTrue(Regex("correcting with up to [0-9.]+ power sideways and 0\\.(0[1-9]|[1-9][0-9]) turning").containsMatchIn(holding), holding)
    }

    @Test
    fun aRobotThatSwingsRoundWhenItBrakesStartsEachStepStraight() {
        drive.friction = 0.07
        // From full speed it swings round 11° as it stops
        drive.stopVeer = 1.0
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        val starts = drive.commands.zipWithNext().filter { (before, now) -> abs(before.second[0]) < 0.29 && abs(now.second[0]) >= 0.29 }
        assertEquals(6, starts.size, "a step at 0.3, 0.6 and 1.0 each way")
        for ((_, now) in starts) {
            assertTrue(abs(now.first.heading.inDegrees) <= 2.0, "a step started at ${now.first}")
        }
        assertTrue(drive.furthestY < 8.0, "went ${drive.furthestY} cm off its line")
        assertEquals(150.0, number(measurement(result, "speed per power")), 8.0, "${result.measurements}")
    }

    @Test
    fun aJumpySpeedStillHolds() {
        drive.friction = 0.07
        // As Beta's Pinpoint: ±3 cm/s around 38 cm/s
        drive.speedNoise = 3.0
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertFalse("≥" in measurement(result, "speeds forward"), measurement(result, "speeds forward"))
        assertEquals(150.0, number(measurement(result, "speed per power")), 8.0, "${result.measurements}")
        assertEquals(0.08, result.suggestions.single().value.toDouble(), 0.021, "$result")
    }

    @Test
    fun aSlopeShowsAsFrictionThatDiffersByDirection() {
        drive.friction = 0.07
        // Downhill forward: the robot starts moving forward at less power than back
        drive.slope = 0.03
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertTrue(result.measurements.any { "starts moving more easily forward" in it.label }, "${result.measurements}")
        assertEquals(0.08, result.suggestions.single().value.toDouble(), 0.021, "$result")
    }

    @Test
    fun hittingSomethingStopsTheCharacterization() {
        drive.friction = 0.07
        drive.obstacle = { it.x > 30.cm }
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FAILED, result.outcome, result.summary)
        val stoppedAt = Regex("slowed from [0-9]+ to 0 cm/s with the power on, (29|30) cm ahead and 0 cm to the right of where it started: did it hit something\\?")
        assertTrue(stoppedAt.containsMatchIn(result.summary), result.summary)
        assertTrue(stopped())
    }

    @Test
    fun startingAgainstSomethingStopsToo() {
        drive.friction = 0.07
        // It finds the friction power, then pushes against something
        drive.obstacle = { drive.forward > 0.25 }
        val result = tune("follower: characterize forward")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FAILED, result.outcome, result.summary)
        assertTrue("didn't move forward at power 0.3" in result.summary, result.summary)
        assertTrue(stopped())
    }

    @Test
    fun aRobotThatDoesntMoveSaysSo() {
        drive.stuck = true
        val result = tune("follower: characterize forward")
        assertEquals("didn't move forward, didn't move back", measurement(result, "friction power"))
        assertTrue(result.suggestions.isEmpty())
        assertTrue(result.measurements.any { "is the localizer on" in it.label })
    }

    @Test
    fun aTestMoveThatStallsStopsThemAll() {
        drive.obstacle = { it.x > 30.cm }
        val result = tune("follower: test moves")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FAILED, result.outcome, result.summary)
        assertTrue("stalled on the way forward 60 cm" in result.summary && "did it hit something?" in result.summary, result.summary)
        assertEquals(listOf("forward 60 cm"), result.measurements.map { it.label })
        assertTrue(robot.localizer.pose.x.inCm > 25, "stays where it stalled: ${robot.localizer.pose}")
        assertTrue(stopped())
    }

    @Test
    fun testMovesSayHowEachWent() {
        val result = tune("follower: test moves")
        assertEquals(nl.beargineers.platform.tuning.TuningOutcome.FINISHED, result.outcome, result.summary)
        assertEquals(
            listOf("forward 60 cm", "  back", "right 60 cm", "  back", "quarter turn", "  back", "diagonal", "  back"),
            result.measurements.map { it.label },
        )
        for (measurement in result.measurements) {
            assertTrue(Regex("^[0-9.]+ s, overshot [0-9.]+( cm|°), [0-9.]+ cm and [0-9.]+° off$").matches(measurement.value!!), measurement.value)
        }
        for (turn in result.measurements.subList(4, 6)) {
            assertTrue("°, " in turn.value!!, "a turn overshoots in degrees: ${turn.value}")
        }
        assertTrue(robot.localizer.pose.distanceTo(Pose.ZERO) <= 2.cm, "back at the start: ${robot.localizer.pose}")
    }
}
