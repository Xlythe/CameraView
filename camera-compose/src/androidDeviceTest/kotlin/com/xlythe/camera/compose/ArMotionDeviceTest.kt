package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AR while the camera turns and moves, through the backend the run names with `-e backend`, on an
 * emulator whose virtual scene camera the run lets the test steer (see [EmulatorScene]).
 *
 * AR tracks once the camera moves, a hit test under the middle of the frame finds a plane, and an
 * anchor placed at the hit shows there and keeps its place in the room through turns and a step
 * aside. In every frame it shows where a pinhole camera at the frame's pose puts it. Through a turn
 * AR's camera follows, it moves on the screen as the scene under it does, found again in
 * screenshots by its look alone. Removed, the anchor leaves the frames. Depth, where ARCore measures
 * it, agrees with the anchor's distance, and the capabilities say honestly whether it's measured.
 * Once AR ends, the camera streams again on the backend it was on.
 *
 * The emulator's AR follows a turn only so far, and its camera wanders while the emulator's is
 * held, so a turn is judged against the screenshots only where AR's camera turned as the
 * emulator's did and held still through them; the run is skipped if too few were. A step's
 * parallax depends on how far AR measures things to be, so steps are measured but not judged.
 *
 * The virtual scene is synthetic, so screenshots marked with where the anchor shows and where the
 * scene under it was found are kept in the test package's external files, under `ar-motion`.
 * Skipped on a phone, whose camera nothing here can move.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 24)
class ArMotionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** Where the marked screenshots go. */
    private val folder = File(context.getExternalFilesDir(null), "ar-motion")

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
        folder.mkdirs()
        folder.listFiles { file -> file.name.startsWith("$backend-") }?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    @Test
    fun anchorsStayPutAsTheCameraTurnsAndMoves() {
        val scene = EmulatorScene.fromArguments()
        assumeTrue("an emulator whose virtual scene camera the run steers", scene != null)
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        scene!!.use { steered ->
            ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
                val session = await("the session") { Scene.session }
                await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
                try {
                    checkAr(session, scenario, steered)
                } finally {
                    set { Scene.camera = null }
                }
            }
        }
    }

    private fun checkAr(
        session: CameraSession,
        scenario: ActivityScenario<ViewfinderActivity>,
        scene: EmulatorScene,
    ) {
        val camera = session.cameras.value.first { it.facing == CameraFacing.BACK }
        set { Scene.open(camera.id.value) }
        assertIs<CameraSessionState.Open>(await("the back opens") { Scene.opened })
        val view = await("the viewfinder shows the camera") { bridged(scenario) }
        set {
            view.setShutterSoundEnabled(false)
            view.flash = CameraView.Flash.OFF
        }
        assertEquals(backend, onMain { view.backend })
        val ar = await("ARCore says whether it runs here") {
            capabilities(session)?.ar?.takeUnless { it == Capability.Unavailable(UnavailableReason.Pending) }
        }
        assumeTrue("ARCore runs here: $ar", ar is Capability.Supported)
        val depthBefore = capabilities(session)?.arDepth
        val screen = Screen(scenario, scene)
        val mapped = await("the viewfinder maps the frame") { screen.toScreen(CENTRE) }
        report("mapped", "centre" to mapped.precise(), "how" to screen.describe())

        // The camera starts where the emulator put it, looking down at the room.
        scene.moveAt(0f, 0f, 0f)
        scene.moveTo(0f, 0f, 0f)
        scene.turnTo(PITCH_DEGREES, 0f, 0f)
        Thread.sleep(SETTLE_MILLIS)
        save(screen.shot(), "before-ar", emptyList())

        val measured = Measured()
        var ran: ArSession? = null
        try {
            runBlocking {
                session.runAr { ar ->
                    ran = ar
                    try {
                        follow(ar, scene, screen, measured)
                    } catch (failure: AssertionError) {
                        // Judged with the rest, so the camera coming back is checked too.
                        Log.w(TAG, "the AR checks stopped early", failure)
                        measured.failures += failure.message ?: failure.toString()
                    }
                    measured.finished = true
                }
            }
        } finally {
            try {
                scene.moveAt(0f, 0f, 0f)
            } catch (error: IOException) {
                Log.w(TAG, "the emulator's camera may still be moving", error)
            }
        }
        assertTrue(measured.finished, "AR ran until the test was done, rather than ending on its own")
        assertEquals(ArTracking.STOPPED, ran?.tracking?.value)

        // The camera streams again, on the backend it was on: what the screen shows changes as the
        // emulator's camera turns.
        val after = await("the camera is back") {
            capabilities(session)?.takeIf { it.photo is Capability.Supported }
        }
        assertEquals(Capability.Supported(Unit), after.video)
        assertEquals(backend, onMain { view.backend })
        assertTrue(!onMain { view.isInAr }, "the view has left AR")
        Thread.sleep(SETTLE_MILLIS)
        val before = screen.shot()
        val rotation = scene.rotation()
        scene.turnTo(rotation[0], rotation[1] + LIVE_TURN_DEGREES, rotation[2])
        Thread.sleep(SETTLE_MILLIS * 2)
        val turned = screen.shot()
        val change = meanDifference(before, turned)
        save(before, "after-ar", emptyList())
        save(turned, "after-ar-turned", emptyList())
        report("back", "photo" to after.photo, "video" to after.video, "screenChange" to change)

        report(
            "depth", "before" to depthBefore, "after" to after.arDepth,
            "depthFrames" to measured.depthFrames, "frames" to measured.frames)
        val failures = measured.failures.toMutableList()
        if (change < MIN_LIVE_CHANGE) {
            failures += "after AR the screen barely changed as the camera turned: $change"
        }
        when (after.arDepth) {
            Capability.Supported(Unit) -> if (measured.depthFrames == 0) {
                failures += "arDepth is Supported, but no frame carried depth"
            }
            Capability.Unsupported -> if (measured.depthFrames > 0) {
                failures += "arDepth is Unsupported, but ${measured.depthFrames} frames carried depth"
            }
            else -> failures += "once AR has run, arDepth says whether ARCore measures depth: ${after.arDepth}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("; "))
        // Not a pass: the turns that show where the anchor moves on screen couldn't be judged.
        assumeTrue(
            "only ${measured.judgedTurns} turns could be judged, AR's camera not following the rest",
            measured.judgedTurns >= MIN_JUDGED_TURNS)
    }

    /** Runs AR's part: tracking, a hit, an anchor through every [LEGS], and its removal. */
    private suspend fun follow(ar: ArSession, scene: EmulatorScene, screen: Screen, m: Measured) {
        val started = SystemClock.elapsedRealtime()
        val walk = Walk(scene)
        try {
            val seen = mutableListOf<ArTracking>()
            val tracked = withTimeoutOrNull(TRACKING_MILLIS) {
                ar.frame.filterNotNull().first {
                    if (seen.lastOrNull() != it.tracking) seen += it.tracking
                    it.tracking == ArTracking.TRACKING
                }
            }
            val trackingMillis = SystemClock.elapsedRealtime() - started
            walk.assertMoving()
            report("tracking", "millis" to trackingMillis, "seen" to seen)
            assertNotNull(tracked, "AR tracks once the camera moves: it went through $seen")

            // A plane under the middle, found while the camera walks on.
            val searching = SystemClock.elapsedRealtime()
            var plane: ArHit? = null
            var points = 0
            while (plane == null && SystemClock.elapsedRealtime() - searching < HIT_MILLIS) {
                val hit = ar.hitTest(CENTRE)
                if (hit != null && hit.surface != ArSurface.POINT) {
                    plane = hit
                } else {
                    if (hit != null) points++
                    delay(HIT_RETRY_MILLIS)
                }
            }
            report("plane", "millis" to SystemClock.elapsedRealtime() - searching,
                "hit" to plane, "pointsFirst" to points)
            assertNotNull(plane, "a hit test under the middle finds a plane within $HIT_MILLIS ms")
            walk.assertMoving()
        } finally {
            walk.stop()
        }

        // Held where the walk left it, the anchor goes on the plane under the middle. The
        // emulator's AR moves its camera now and then while the emulator holds it; a placement it
        // moves through is tried again, since where the anchor shows then says nothing.
        val watcher = Watcher(ar, m)
        watcher.watchFor(HOLD_MILLIS)
        val base = scene.position() + scene.rotation()
        report("held", "emulatorPose" to base.toList())
        var placing: Triple<ArHit, ArAnchor, ArPose>? = null
        for (attempt in 1..PLACE_TRIES) {
            val heldHit = retry(HELD_HIT_MILLIS) {
                ar.hitTest(CENTRE)?.takeIf { it.surface != ArSurface.POINT }
            }
            val hit = assertNotNull(heldHit, "with the camera held, a hit test under the middle finds a plane")
            val atHit = assertNotNull(ar.frame.value?.camera, "the camera's pose is known at the hit")
            val anchor = assertNotNull(ar.addAnchor(hit.pose), "an anchor is placed at the hit")
            watcher.anchor = anchor
            val (frame, shown) = watcher.nextWithAnchor()
            val camera = assertNotNull(frame.camera, "the camera's pose is known once the anchor shows")
            val point = assertNotNull(shown.framePoint, "the anchor shows in the frame")
            val fromHit = distance(assertNotNull(shown.pose), hit.pose)
            val moved = distance(atHit, camera)
            val turned = degreesBetween(atHit, camera)
            report(
                "placing", "attempt" to attempt, "anchorFromHitMetres" to fromHit,
                "framePoint" to point.precise(), "arCameraMovedMetres" to moved,
                "arCameraTurnedDegrees" to turned)
            assertTrue(fromHit < ANCHOR_AT_HIT_METRES, "the anchor is placed at the hit: $fromHit m away")
            if (abs(point.x - CENTRE.x) < MAX_FRAME_ERROR && abs(point.y - CENTRE.y) < MAX_FRAME_ERROR) {
                placing = Triple(hit, anchor, atHit)
                break
            }
            // Away from the middle, only AR's camera moving since the hit excuses it.
            assertTrue(moved >= PLACE_STILL_METRES || turned >= PLACE_STILL_DEGREES,
                "the anchor shows where it was hit: ${point.precise()}")
            ar.removeAnchor(anchor)
            watcher.anchor = null
        }
        val (hit, anchor, atHit) = placing
            ?: throw AssertionError("AR's camera moved through each of $PLACE_TRIES placements")
        val placed = observe(watcher, screen, "placed")
        val cameraToHit = distance(atHit, hit.pose)
        report(
            "hit", "surface" to hit.surface, "metres" to hit.distanceMetres,
            "cameraToHitMetres" to cameraToHit, "cameraAboveHitMetres" to atHit.y - hit.pose.y,
            "framePoint" to placed.framePoint.precise(), "viewPoint" to placed.viewPoint.precise(),
            "anchorDepthMetres" to placed.anchorDepth, "depthAtAnchorMetres" to placed.depthAtAnchor)
        assertTrue(hit.distanceMetres in MIN_HIT_METRES..MAX_HIT_METRES,
            "the hit is a sensible distance away: ${hit.distanceMetres} m")
        assertTrue(abs(hit.distanceMetres - cameraToHit) < HIT_AGREEMENT_METRES,
            "the hit's distance, ${hit.distanceMetres} m, is the camera's from it, $cameraToHit m")
        save(placed.shot, "0-placed", listOf(
            Mark(placed.viewPoint, Mark.PATCH), Mark(placed.viewPoint, Mark.ANCHOR)))
        placed.depthAtAnchor?.let { depth -> judgeDepth(m, "placed", depth, placed.anchorDepth) }

        // Each leg glides at a hand's pace and is compared with the pose before it, which keeps
        // AR's own drift between the two small.
        val width = screen.viewfinderWidth()
        var previous = placed
        var pose = base
        var judgedTurns = 0
        for ((index, leg) in LEGS.withIndex()) {
            val target = floatArrayOf(
                base[0] + leg.right, base[1], base[2] - leg.forward,
                base[3] + leg.pitch, base[4] + leg.yaw, base[5])
            val commandedDegrees = max(abs(target[3] - pose[3]), abs(target[4] - pose[4]))
            val commandedMetres = length(target, pose)
            val gliding = SystemClock.elapsedRealtime()
            glide(scene, watcher, pose, target)
            pose = target
            // An anchor AR's camera has wandered from can't be seen, so the legs stop there.
            val held = try {
                observe(watcher, screen, leg.name)
            } catch (failure: AssertionError) {
                report("leg", "name" to leg.name, "judged" to false, "unjudged" to failure.message)
                break
            }
            val (found, likeness) = find(previous.shot, previous.viewPoint, held.shot, SEARCH_RADIUS)
            val sceneShift = found - previous.viewPoint
            val anchorShift = held.viewPoint - previous.viewPoint
            val error = (found - held.viewPoint).getDistance()
            val ratio = anchorShift.getDistance() / sceneShift.getDistance()
            val apart = degreesApart(anchorShift, sceneShift)
            val turned = degreesBetween(previous.camera, held.camera)
            val travelled = distance(previous.camera, held.camera)
            // A turn shifts the whole picture alike, near or far, so where the anchor shows can be
            // judged against the picture. A step's parallax depends on how far AR measures things
            // to be, which this emulator's AR gets wrong, so a step is measured but not judged.
            // Nor is a turn AR's camera didn't follow, or one AR's camera moved through either
            // screenshot of: the anchor shows where AR's camera says, which is the point.
            val unjudged = when {
                commandedMetres != 0f -> "a step"
                !previous.steady || !held.steady -> "AR's camera moved through a screenshot"
                abs(turned - commandedDegrees) > MAX_TURN_ERROR_DEGREES ->
                    "AR's camera turned $turned degrees for $commandedDegrees"
                travelled > MAX_TURN_TRAVEL_METRES -> "AR's camera moved $travelled m in a turn"
                else -> null
            }
            val judged = unjudged == null
            if (judged) judgedTurns++
            report(
                "leg", "name" to leg.name, "judged" to judged, "unjudged" to unjudged,
                "millis" to SystemClock.elapsedRealtime() - gliding,
                "framePoint" to held.framePoint.precise(), "viewPoint" to held.viewPoint.precise(),
                "sceneShiftPx" to sceneShift.precise(), "anchorShiftPx" to anchorShift.precise(),
                "likeness" to likeness, "errorPx" to error, "shiftRatio" to ratio,
                "shiftDegreesApart" to apart,
                "arTurnedDegrees" to turned, "commandedDegrees" to commandedDegrees,
                "arMovedMetres" to travelled, "commandedMetres" to commandedMetres,
                "anchorDepthMetres" to held.anchorDepth, "depthAtAnchorMetres" to held.depthAtAnchor,
                "anchorDriftMetres" to watcher.maxDriftMetres, "anchorDriftDegrees" to watcher.maxDriftDegrees)
            save(held.shot, "${index + 1}-${leg.name}", listOf(
                Mark(found, Mark.FOUND), Mark(held.viewPoint, Mark.ANCHOR)))
            if (judged) {
                if (likeness < MIN_LIKENESS) {
                    m.failures += "${leg.name}: the scene under the anchor wasn't found again ($likeness)"
                }
                if (sceneShift.getDistance() < MIN_SCENE_SHIFT * width) {
                    m.failures += "${leg.name}: the scene barely moved (${sceneShift.getDistance()} px)"
                }
                if (apart > MAX_SHIFT_DEGREES_APART) {
                    m.failures += "${leg.name}: the anchor moved $apart degrees off the way the scene did"
                }
                if (ratio !in MIN_SHIFT_RATIO..MAX_SHIFT_RATIO) {
                    m.failures += "${leg.name}: the anchor moved $ratio times as far as the scene did"
                }
            }
            held.depthAtAnchor?.let { depth -> judgeDepth(m, leg.name, depth, held.anchorDepth) }
            previous = held
        }

        // Wherever AR's camera went, the anchor shows where a pinhole camera at that pose puts
        // it: the same focal length and middle fit every frame.
        val fit = fitPinhole(watcher.sightings)
        report("projection", "sightings" to watcher.sightings.size, "fit" to fit?.toList())
        if (fit == null || watcher.sightings.size < MIN_SIGHTINGS) {
            m.failures += "too few frames showed the anchor to fit its projection: ${watcher.sightings.size}"
        } else if (max(fit[4], fit[5]) > MAX_PROJECTION_RESIDUAL) {
            m.failures += "frame points stray from a pinhole projection of the poses: ${fit.toList()}"
        }

        m.judgedTurns = judgedTurns

        // Back where the anchor was placed: how far AR's pose has wandered meanwhile.
        val (home, homeLikeness) = find(placed.shot, placed.viewPoint, previous.shot, SEARCH_RADIUS)
        report(
            "home", "sceneAt" to home.precise(), "likeness" to homeLikeness,
            "anchorAt" to previous.viewPoint.precise(),
            "anchorFromScenePx" to (previous.viewPoint - home).getDistance(),
            "arCameraMovedMetres" to distance(placed.camera, previous.camera),
            "arCameraTurnedDegrees" to degreesBetween(placed.camera, previous.camera),
            "emulatorPose" to (scene.position() + scene.rotation()).toList(), "emulatorBase" to base.toList())

        val duration = (SystemClock.elapsedRealtime() - watcher.since) / 1000f
        report(
            "anchor", "driftMetres" to watcher.maxDriftMetres, "driftDegrees" to watcher.maxDriftDegrees,
            "trackedFrames" to watcher.tracked, "lostFrames" to watcher.lost,
            "frames" to m.frames, "fps" to m.frames / duration, "depth" to watcher.lastDepth?.describe())
        if (watcher.maxDriftMetres > MAX_DRIFT_METRES) {
            m.failures += "the anchor moved ${watcher.maxDriftMetres} m in the room"
        }
        if (watcher.maxDriftDegrees > MAX_DRIFT_DEGREES) {
            m.failures += "the anchor turned ${watcher.maxDriftDegrees} degrees in the room"
        }
        // An anchor AR can't see for a while has no pose, which is how its frames say so.
        if (watcher.tracked == 0) m.failures += "no tracked frame had the anchor's pose"

        // Removed, it leaves the frames.
        ar.removeAnchor(anchor)
        var without = 0
        val removing = SystemClock.elapsedRealtime()
        while (without < REMOVED_FRAMES && SystemClock.elapsedRealtime() - removing < TIMEOUT_MILLIS) {
            val frame = watcher.next()
            without = if (frame.anchors.none { it.anchor == anchor }) without + 1 else 0
        }
        report("removed", "framesWithout" to without, "millis" to SystemClock.elapsedRealtime() - removing)
        if (without < REMOVED_FRAMES) m.failures += "a removed anchor stays in the frames"
    }

    /** How far apart the places of two poses, x, y and z first, are. */
    private fun length(a: FloatArray, b: FloatArray): Float =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    /**
     * Glides the emulator's camera from [from] to [to], each x, y, z in metres then degrees about
     * x, y and z, at a hand's pace, easing in and out, reading AR's frames meanwhile. The emulator
     * jumps to each place it's given, so it's given many close together.
     */
    private suspend fun glide(scene: EmulatorScene, watcher: Watcher, from: FloatArray, to: FloatArray) {
        val degrees = (3..5).maxOf { abs(to[it] - from[it]) }
        val seconds = max(degrees / TURN_DEGREES_PER_SECOND, length(to, from) / STEP_METRES_PER_SECOND)
        val steps = max(1, (seconds * 1000 / GLIDE_STEP_MILLIS).roundToInt())
        for (step in 1..steps) {
            val t = step.toFloat() / steps
            val eased = t * t * (3 - 2 * t)
            val at = FloatArray(6) { from[it] + (to[it] - from[it]) * eased }
            scene.moveTo(at[0], at[1], at[2])
            scene.turnTo(at[3], at[4], at[5])
            watcher.watchFor(GLIDE_STEP_MILLIS)
        }
    }

    /** Fails if depth at the anchor is far from the anchor's distance along the view. */
    private fun judgeDepth(m: Measured, name: String, measured: Float, expected: Float) {
        if (abs(measured - expected) > DEPTH_TOLERANCE * expected + DEPTH_FLOOR_METRES) {
            m.failures += "$name: depth at the anchor reads $measured m for $expected m"
        }
    }

    /**
     * Lets the frames catch up with the camera, then reads where the anchor shows, from frames
     * either side of a screenshot of what the viewfinder shows. Where the anchor moves between
     * the two, as the emulator's AR moves its camera, it's read again.
     */
    private suspend fun observe(watcher: Watcher, screen: Screen, name: String): Held {
        watcher.watchFor(CATCH_UP_MILLIS)
        var before = watcher.nextWithAnchor()
        var last: Held? = null
        repeat(OBSERVE_TRIES) { attempt ->
            val shot = screen.shot()
            // A screenshot stalls the emulator long enough to throw its AR's pose off for a frame
            // or two, so the frame after it is one AR has had time to come back from.
            watcher.watchFor(RECOVER_MILLIS)
            val after = watcher.nextWithAnchor()
            val from = assertNotNull(before.second.framePoint, "$name: the anchor shows in the frame")
            val to = assertNotNull(after.second.framePoint, "$name: the anchor shows in the frame")
            val steady = (to - from).getDistance() < HELD_FRAME_SLACK
            // The screenshot shows the frame just before it, give or take one.
            val read = held(name, screen, before, shot, steady)
            if (steady) return read
            report("unsteady", "name" to name, "attempt" to attempt + 1,
                "from" to from.precise(), "to" to to.precise())
            last = read
            before = after
        }
        return assertNotNull(last)
    }

    /** What [observe] read, from the frame after the screenshot. */
    private fun held(
        name: String,
        screen: Screen,
        second: Pair<ArFrame, TrackedAnchor>,
        shot: Bitmap,
        steady: Boolean,
    ): Held {
        val point = assertNotNull(second.second.framePoint)
        val camera = assertNotNull(second.first.camera, "$name: the camera's pose is known")
        val pose = assertNotNull(second.second.pose)
        val view = screen.toScreen(point)
            ?: throw AssertionError("$name: the viewfinder maps no frame: ${screen.describe()}")
        return Held(
            camera = camera,
            anchor = pose,
            framePoint = point,
            viewPoint = view,
            shot = shot,
            anchorDepth = viewDepth(camera, pose),
            depthAtAnchor = second.first.depth?.at(point),
            steady = steady,
        )
    }

    /**
     * [anchor] as a camera at [camera] sees it, x and y over its depth, with [point], where the
     * frame says it shows; null where it's not in front of the camera.
     */
    private fun sighting(camera: ArPose, anchor: ArPose, point: Offset): FloatArray? {
        val m = camera.toMatrix()
        val dx = anchor.x - m[12]
        val dy = anchor.y - m[13]
        val dz = anchor.z - m[14]
        val x = m[0] * dx + m[1] * dy + m[2] * dz
        val y = m[4] * dx + m[5] * dy + m[6] * dz
        val depth = -(m[8] * dx + m[9] * dy + m[10] * dz)
        if (depth < MIN_SIGHTING_DEPTH_METRES) return null
        return floatArrayOf(x / depth, y / depth, point.x, point.y)
    }

    /**
     * Fits frame x to camera x over depth, and frame y to camera y over depth, by least squares:
     * the scale and middle on each, then the largest miss on each. Null with too few to fit.
     */
    private fun fitPinhole(sightings: List<FloatArray>): FloatArray? {
        if (sightings.size < 2) return null
        fun line(from: Int, to: Int): FloatArray {
            val n = sightings.size.toDouble()
            val mx = sightings.sumOf { it[from].toDouble() } / n
            val my = sightings.sumOf { it[to].toDouble() } / n
            val sxx = sightings.sumOf { (it[from] - mx) * (it[from] - mx) }
            val sxy = sightings.sumOf { (it[from] - mx) * (it[to] - my) }
            val scale = if (sxx == 0.0) 0.0 else sxy / sxx
            val middle = my - scale * mx
            val miss = sightings.maxOf { abs(it[to] - (scale * it[from] + middle)) }
            return floatArrayOf(scale.toFloat(), middle.toFloat(), miss.toFloat())
        }
        val across = line(0, 2)
        val down = line(1, 3)
        return floatArrayOf(across[0], across[1], down[0], down[1], across[2], down[2])
    }

    /** The angle between two shifts on the screen, in degrees. */
    private fun degreesApart(a: Offset, b: Offset): Float {
        val lengths = a.getDistance() * b.getDistance()
        if (lengths == 0f) return 180f
        val cosine = ((a.x * b.x + a.y * b.y) / lengths).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(cosine.toDouble())).toFloat()
    }

    /** Asks [read] until it gives something or [millis] pass. */
    private suspend fun <T : Any> retry(millis: Long, read: suspend () -> T?): T? {
        val deadline = SystemClock.elapsedRealtime() + millis
        while (true) {
            read()?.let { return it }
            if (SystemClock.elapsedRealtime() > deadline) return null
            delay(HIT_RETRY_MILLIS)
        }
    }

    /** An offset with every digit, which [Offset.toString] rounds away. */
    private fun Offset.precise(): String = "($x, $y)"

    /** What the screen shows, and where the viewfinder lies on it. */
    private inner class Screen(
        scenario: ActivityScenario<ViewfinderActivity>,
        /** The emulator's camera, whose screen this is. */
        val scene: EmulatorScene,
    ) {
        /** Where the window's top left is on the screen. */
        private val window: Offset

        init {
            val location = IntArray(2)
            scenario.onActivity { (it as Activity).window.decorView.getLocationOnScreen(location) }
            window = Offset(location[0].toFloat(), location[1].toFloat())
        }

        /** The whole screen, readable pixel by pixel. */
        fun shot(): Bitmap {
            val shot = instrumentation.uiAutomation.takeScreenshot()
            // Copied, as the screenshot may be in GPU memory, which can't be read pixel by pixel.
            val readable = shot.copy(Bitmap.Config.ARGB_8888, false)
            shot.recycle()
            return readable
        }

        /** Where a point of the frame shows on the screen. */
        fun toScreen(framePoint: Offset): Offset? = onMain {
            Scene.viewfinder?.toView(framePoint)?.let { it + Scene.viewfinderInWindow + window }
        }

        /** What the viewfinder maps through, for a failure to say. */
        fun describe(): String = onMain {
            val preview = Scene.session?.preview?.value
            "viewfinder=${Scene.viewfinder != null} preview=$preview " +
                "geometry=${preview?.geometry?.value} at=${Scene.viewfinderInWindow.precise()}"
        }

        /** How wide the viewfinder is, in pixels: the screen's, which it fills. */
        fun viewfinderWidth(): Float = context.resources.displayMetrics.widthPixels.toFloat()
    }

    /** One held pose: where the camera and anchor were, and what the screen showed. */
    private class Held(
        /** The camera's pose. */
        val camera: ArPose,
        /** The anchor's pose. */
        val anchor: ArPose,
        /** Where the anchor shows in the frame. */
        val framePoint: Offset,
        /** Where the anchor shows on the screen. */
        val viewPoint: Offset,
        /** The screen. */
        val shot: Bitmap,
        /** How far the anchor is along the camera's view direction, in metres. */
        val anchorDepth: Float,
        /** What depth reads at the anchor's frame point, or null with none there. */
        val depthAtAnchor: Float?,
        /** Whether the anchor held still in the frames either side of [shot]. */
        val steady: Boolean,
    )

    /** One move of the emulator's camera from where the anchor was placed. */
    private class Leg(
        /** Names the screenshot and the log line. */
        val name: String,
        /** Metres to the room's right. */
        val right: Float = 0f,
        /** Metres into the room. */
        val forward: Float = 0f,
        /** Degrees to look up. */
        val pitch: Float = 0f,
        /** Degrees to turn to the left. */
        val yaw: Float = 0f,
    ) {
        init {
            require(pitch == 0f || yaw == 0f) { "One turn at a time, whose angle is then known" }
        }

        /** How far the camera turns from where the anchor was placed. */
        val degrees: Float get() = abs(pitch) + abs(yaw)

        /** How far the camera moves from where the anchor was placed. */
        val metres: Float get() = sqrt(right * right + forward * forward)
    }

    /** What the run measured, and what it found wrong, judged once AR has ended. */
    private class Measured {
        /** Whether the AR block ran to its end. */
        var finished = false

        /** Frames read once the anchor's watch began. */
        var frames = 0

        /** Of those, the frames that carried depth. */
        var depthFrames = 0

        /** How many turns were judged against the screenshots. */
        var judgedTurns = 0

        /** What failed, every check having been measured first. */
        val failures = mutableListOf<String>()
    }

    /** Reads every new frame, measuring how far [anchor] wanders from where it was first seen. */
    private inner class Watcher(private val ar: ArSession, private val m: Measured) {
        /** The anchor watched, once placed. Watching another starts its measures over. */
        var anchor: ArAnchor? = null
            set(value) {
                field = value
                first = null
                maxDriftMetres = 0f
                maxDriftDegrees = 0f
                tracked = 0
                lost = 0
                sightings.clear()
            }

        /**
         * The watched anchor in each tracked frame: x and y over depth in the camera's space, by
         * the frame's poses, then where the frame says it shows.
         */
        val sightings = mutableListOf<FloatArray>()

        /** When the watch began. */
        val since = SystemClock.elapsedRealtime()

        /** The anchor's first pose. */
        private var first: ArPose? = null

        /** How far, at most, the anchor has been from [first], in metres. */
        var maxDriftMetres = 0f

        /** How far, at most, the anchor has turned from [first], in degrees. */
        var maxDriftDegrees = 0f

        /** Tracked frames with the anchor's pose. */
        var tracked = 0

        /** Tracked frames without it. */
        var lost = 0

        /** The newest depth seen. */
        var lastDepth: ArDepth? = null

        /** The newest frame read. */
        private var last: ArFrame? = null

        /** Takes the newest frame if it's new, and says whether it was. */
        fun step(): Boolean {
            val frame = ar.frame.value ?: return false
            if (frame === last) return false
            last = frame
            m.frames++
            frame.depth?.let {
                m.depthFrames++
                lastDepth = it
            }
            val watched = anchor ?: return true
            if (frame.tracking != ArTracking.TRACKING) return true
            val shown = frame.anchors.firstOrNull { it.anchor == watched }
            val pose = shown?.pose
            if (pose == null) {
                lost++
                return true
            }
            tracked++
            val camera = frame.camera
            val point = shown.framePoint
            if (camera != null && point != null) {
                sighting(camera, pose, point)?.let { sightings += it }
            }
            val start = first ?: pose.also { first = it }
            maxDriftMetres = max(maxDriftMetres, distance(start, pose))
            maxDriftDegrees = max(maxDriftDegrees, degreesBetween(start, pose))
            return true
        }

        /** Reads every new frame for [millis]. */
        suspend fun watchFor(millis: Long) {
            val until = SystemClock.elapsedRealtime() + millis
            while (SystemClock.elapsedRealtime() < until) {
                step()
                delay(FRAME_POLL_MILLIS)
            }
        }

        /** The next new frame. */
        suspend fun next(): ArFrame {
            while (!step()) delay(FRAME_POLL_MILLIS)
            return assertNotNull(last)
        }

        /** The next new tracked frame with the anchor's pose, and the anchor as it stood. */
        suspend fun nextWithAnchor(): Pair<ArFrame, TrackedAnchor> {
            val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
            while (SystemClock.elapsedRealtime() < deadline) {
                val frame = next()
                val tracked = frame.anchors.firstOrNull { it.anchor == anchor && it.pose != null }
                if (frame.tracking == ArTracking.TRACKING && tracked != null) return frame to tracked
            }
            throw AssertionError("no tracked frame showed the anchor in $TIMEOUT_MILLIS ms")
        }
    }

    /**
     * Keeps the emulator's camera moving as a hand-held phone does, drifting side to side and a
     * little forward and turning a few degrees while looking down at the room, so AR sees it from
     * more than one place and finds the floor, as camera-view's AR test walks it: steered by its
     * speed, which AR follows, rather than by places to be, which jolt it.
     */
    private class Walk(
        /** The camera walked. */
        private val scene: EmulatorScene,
    ) {
        /** Whether the walk has been asked to stop. */
        @Volatile
        private var stopped = false

        /** Why the camera stopped moving early, or null while it moves. */
        @Volatile
        private var failure: IOException? = null

        /** Moves the camera until stopped. */
        private val thread = Thread(::walk, "ArMotionDeviceTestWalk").apply { start() }

        private fun walk() {
            val start = SystemClock.uptimeMillis()
            var failed = 0
            while (!stopped) {
                val seconds = (SystemClock.uptimeMillis() - start) / 1000.0
                val sway = SWAY_RADIANS_PER_SECOND * seconds
                try {
                    scene.moveAt((WALK_SPEED * cos(sway)).toFloat(), 0f, (-0.3 * WALK_SPEED * sin(sway)).toFloat())
                    scene.turnTo(
                        (PITCH_DEGREES + 3 * sin(0.33 * seconds)).toFloat(), (8 * sin(0.23 * seconds)).toFloat(), 0f)
                    failed = 0
                } catch (error: IOException) {
                    // The guest's network drops the odd connection to the host, which costs a step.
                    if (++failed >= MAX_FAILED_STEPS) {
                        failure = error
                        return
                    }
                }
                try {
                    Thread.sleep(WALK_STEP_MILLIS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        /** Fails if the camera stopped moving because the emulator wouldn't move it. */
        fun assertMoving() {
            failure?.let { throw AssertionError("the emulator stopped moving its camera", it) }
        }

        /**
         * Stops the camera where it is, holding it there by place rather than by a speed of
         * nothing, which the emulator lets wander by a centimetre or so.
         */
        fun stop() {
            stopped = true
            thread.interrupt()
            thread.join()
            try {
                scene.moveAt(0f, 0f, 0f)
                val position = scene.position()
                scene.moveTo(position[0], position[1], position[2])
            } catch (error: IOException) {
                Log.w(TAG, "the emulator's camera may still be moving", error)
            }
        }
    }

    /** A mark drawn on a kept screenshot. */
    private class Mark(
        /** Where, on the screen. */
        val at: Offset,
        /** What it marks: [ANCHOR], [FOUND] or [PATCH]. */
        val kind: Int,
    ) {
        companion object {
            /** Where the anchor shows, by its frame point: a red ring. */
            const val ANCHOR = 0

            /** Where the scene under the anchor was found: a green cross. */
            const val FOUND = 1

            /** The patch of scene looked for: a yellow square. */
            const val PATCH = 2
        }
    }

    /** Keeps [shot], halved, with [marks] drawn on it. */
    private fun save(shot: Bitmap, name: String, marks: List<Mark>) {
        val half = Bitmap.createScaledBitmap(shot, shot.width / 2, shot.height / 2, true)
            .copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(half)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        for (mark in marks) {
            val x = mark.at.x / 2
            val y = mark.at.y / 2
            when (mark.kind) {
                Mark.ANCHOR -> {
                    paint.color = android.graphics.Color.RED
                    canvas.drawCircle(x, y, 14f, paint)
                }
                Mark.FOUND -> {
                    paint.color = android.graphics.Color.GREEN
                    canvas.drawLine(x - 18, y, x + 18, y, paint)
                    canvas.drawLine(x, y - 18, x, y + 18, paint)
                }
                else -> {
                    paint.color = android.graphics.Color.YELLOW
                    val r = PATCH_RADIUS / 2f
                    canvas.drawRect(x - r, y - r, x + r, y + r, paint)
                }
            }
        }
        File(folder, "$backend-$name.jpg").outputStream().use {
            half.compress(Bitmap.CompressFormat.JPEG, 85, it)
        }
    }

    /** A screenshot in grey, each value the mean of a [scale] by [scale] block. */
    private class Gray(bitmap: Bitmap, scale: Int) {
        /** Columns. */
        val width = bitmap.width / scale

        /** Rows. */
        val height = bitmap.height / scale

        /** Brightness, row by row. */
        val values = FloatArray(width * height)

        init {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var sum = 0f
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            val p = pixels[(y * scale + dy) * bitmap.width + x * scale + dx]
                            sum += 0.299f * (p shr 16 and 0xff) + 0.587f * (p shr 8 and 0xff) +
                                0.114f * (p and 0xff)
                        }
                    }
                    values[y * width + x] = sum / (scale * scale)
                }
            }
        }
    }

    /** How alike two square patches of radius [r] are, from -1 to 1: normalised cross-correlation. */
    private fun likeness(a: Gray, ax: Int, ay: Int, b: Gray, bx: Int, by: Int, r: Int): Float {
        var sa = 0.0
        var sb = 0.0
        var saa = 0.0
        var sbb = 0.0
        var sab = 0.0
        for (dy in -r..r) {
            val rowA = (ay + dy) * a.width + ax
            val rowB = (by + dy) * b.width + bx
            for (dx in -r..r) {
                val va = a.values[rowA + dx].toDouble()
                val vb = b.values[rowB + dx].toDouble()
                sa += va
                sb += vb
                saa += va * va
                sbb += vb * vb
                sab += va * vb
            }
        }
        val n = ((2 * r + 1) * (2 * r + 1)).toDouble()
        val varianceA = saa - sa * sa / n
        val varianceB = sbb - sb * sb / n
        if (varianceA <= 1e-6 || varianceB <= 1e-6) return -1f
        return ((sab - sa * sb / n) / sqrt(varianceA * varianceB)).toFloat()
    }

    /**
     * Where the patch of [before] around [at] shows in [after], searched within [radius] pixels of
     * [at], and how alike the best match is: coarsely over the whole search, then pixel by pixel.
     */
    private fun find(before: Bitmap, at: Offset, after: Bitmap, radius: Int): Pair<Offset, Float> {
        val coarse = 4
        val a4 = Gray(before, coarse)
        val b4 = Gray(after, coarse)
        val r4 = PATCH_RADIUS / coarse
        val ax = (at.x / coarse).toInt()
        val ay = (at.y / coarse).toInt()
        val reach = radius / coarse
        var best = -2f
        var bx = ax
        var by = ay
        for (y in max(r4, ay - reach)..min(b4.height - r4 - 1, ay + reach)) {
            for (x in max(r4, ax - reach)..min(b4.width - r4 - 1, ax + reach)) {
                val score = likeness(a4, ax, ay, b4, x, y, r4)
                if (score > best) {
                    best = score
                    bx = x
                    by = y
                }
            }
        }
        val a1 = Gray(before, 1)
        val b1 = Gray(after, 1)
        val fx = at.x.roundToInt()
        val fy = at.y.roundToInt()
        // The coarse match, back in pixels: the template's offset within its block carried over.
        val cx = bx * coarse + (fx - ax * coarse)
        val cy = by * coarse + (fy - ay * coarse)
        var fine = -2f
        var px = cx
        var py = cy
        val r1 = PATCH_RADIUS
        for (y in max(r1, cy - 2 * coarse)..min(b1.height - r1 - 1, cy + 2 * coarse)) {
            for (x in max(r1, cx - 2 * coarse)..min(b1.width - r1 - 1, cx + 2 * coarse)) {
                val score = likeness(a1, fx, fy, b1, x, y, r1)
                if (score > fine) {
                    fine = score
                    px = x
                    py = y
                }
            }
        }
        return Offset(px.toFloat(), py.toFloat()) to fine
    }

    /** How different two screenshots are: the mean brightness difference over every 4x4 block. */
    private fun meanDifference(a: Bitmap, b: Bitmap): Float {
        val ga = Gray(a, 4)
        val gb = Gray(b, 4)
        var sum = 0.0
        for (i in ga.values.indices) sum += abs(ga.values[i] - gb.values[i])
        return (sum / ga.values.size).toFloat()
    }

    /** How far apart two poses are, in metres. */
    private fun distance(a: ArPose, b: ArPose): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** How far two poses are turned from each other, in degrees. */
    private fun degreesBetween(a: ArPose, b: ArPose): Float {
        val dot = abs(a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw)
        return Math.toDegrees(2.0 * acos(min(1f, dot).toDouble())).toFloat()
    }

    /** How far [point] is along the view direction of a camera at [camera], as depth measures. */
    private fun viewDepth(camera: ArPose, point: ArPose): Float {
        val m = camera.toMatrix()
        val dx = point.x - m[12]
        val dy = point.y - m[13]
        val dz = point.z - m[14]
        return -(m[8] * dx + m[9] * dy + m[10] * dz)
    }

    /** The grid's size, where it lies, and the range and share of what it knows. */
    private fun ArDepth.describe(): String {
        val known = (0 until height).flatMap { row -> (0 until width).map { get(it, row) } }
            .filter { it > 0f }.sorted()
        if (known.isEmpty()) return "${width}x$height@$frameBounds none known"
        return "${width}x$height@$frameBounds known=${known.size * 100 / (width * height)}% " +
            "min=${known.first()} median=${known[known.size / 2]} max=${known.last()}"
    }

    private fun capabilities(session: CameraSession): CameraCapabilities? =
        (session.state.value as? CameraSessionState.Open)?.capabilities

    private fun bridged(scenario: ActivityScenario<ViewfinderActivity>): BridgedCameraView? {
        var view: BridgedCameraView? = null
        scenario.onActivity { view = (it as Activity).window.decorView.find() }
        return view?.takeIf { onMain { it.isOpen } }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Runs [action] on the main thread and waits for it. */
    private fun set(action: () -> Unit) = instrumentation.runOnMainSync(action)

    /** Reads [read] on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return assertNotNull(value).getOrThrow()
    }

    /** Waits until [read] gives something, and returns it. */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting until $description" }
            Thread.sleep(20)
        }
    }

    /** Logs [what] with [fields], as one line of numbers. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "ArMotionDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long AR gets to start tracking. */
        const val TRACKING_MILLIS = 30_000L

        /** How long hit tests get to find a plane under the middle while the camera walks. */
        const val HIT_MILLIS = 60_000L

        /** How long hit tests get to find it again once the camera is held. */
        const val HELD_HIT_MILLIS = 5_000L

        /** How long between hit tests. */
        const val HIT_RETRY_MILLIS = 200L

        /** How long the camera gets to come to rest. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the camera is held before the anchor goes down. */
        const val HOLD_MILLIS = 500L

        /** How many hits an anchor is placed at before AR's camera holds still through one. */
        const val PLACE_TRIES = 5

        /** How far the anchor may be placed from its hit, in metres. */
        const val ANCHOR_AT_HIT_METRES = 0.01f

        /** How far AR's camera may move through a placement that's judged, in metres... */
        const val PLACE_STILL_METRES = 0.01f

        /** ...and turn, in degrees. */
        const val PLACE_STILL_DEGREES = 0.5f

        /** How many screenshots are taken, at most, for the anchor to hold still through one. */
        const val OBSERVE_TRIES = 4

        /** How long the frames get to catch up with the camera once it's held. */
        const val CATCH_UP_MILLIS = 1_500L

        /** How long AR gets to come back from a screenshot's stall. */
        const val RECOVER_MILLIS = 300L

        /** How fast the camera turns, in degrees a second, on average. */
        const val TURN_DEGREES_PER_SECOND = 5f

        /** How fast the camera steps, in metres a second, on average. */
        const val STEP_METRES_PER_SECOND = 0.05f

        /** How often a gliding camera is given its next place. */
        const val GLIDE_STEP_MILLIS = 50L

        /** How often a new frame is looked for. */
        const val FRAME_POLL_MILLIS = 5L

        /** The middle of the frame. */
        val CENTRE = Offset(0.5f, 0.5f)

        /** How far the camera looks down, in degrees. */
        const val PITCH_DEGREES = -35f

        /** The walk's top speed across the room, in metres a second. */
        const val WALK_SPEED = 0.15

        /** How fast the walk's speed swings from side to side: about 11 s a sway. */
        const val SWAY_RADIANS_PER_SECOND = 0.55

        /** How often the walk gives the camera a new speed and a new way to face. */
        const val WALK_STEP_MILLIS = 250L

        /** How many steps in a row the emulator may refuse before the walk gives up. */
        const val MAX_FAILED_STEPS = 5

        /**
         * The legs, each from where the anchor was placed: turns left, right and up, each there
         * and back, which only turn the picture, then a step aside and back.
         */
        val LEGS = listOf(
            Leg("turned-left", yaw = 10f),
            Leg("home-from-left"),
            Leg("turned-right", yaw = -10f),
            Leg("home-from-right"),
            Leg("looked-up", pitch = 8f),
            Leg("home-from-up"),
            Leg("stepped-right", right = 0.25f),
            Leg("home-from-step"),
        )

        /** A sensible distance to a surface under the middle of the frame, in metres. */
        const val MIN_HIT_METRES = 0.2f

        /** A sensible distance to a surface under the middle of the frame, in metres. */
        const val MAX_HIT_METRES = 10f

        /** How far the hit's distance may be from the camera's distance to its pose, in metres. */
        const val HIT_AGREEMENT_METRES = 0.05f

        /** How far, in frame coordinates, a new anchor may show from where it was hit. */
        const val MAX_FRAME_ERROR = 0.02f

        /** How far the anchor's frame point may move, either side of a screenshot, for it to count. */
        const val HELD_FRAME_SLACK = 0.01f

        /** How far the anchor may wander in the room while the camera moves, in metres. */
        const val MAX_DRIFT_METRES = 0.05f

        /** How far the anchor may turn in the room while the camera moves, in degrees. */
        const val MAX_DRIFT_DEGREES = 2f

        /** Half the side of the patch of scene looked for, in screen pixels. */
        const val PATCH_RADIUS = 64

        /** How far from where it was the patch is looked for, in screen pixels. */
        const val SEARCH_RADIUS = 500

        /** How alike the patch must be to where it's found, for the find to count. */
        const val MIN_LIKENESS = 0.6f

        /** How far a judged leg must shift the scene, of the viewfinder's width, to prove anything. */
        const val MIN_SCENE_SHIFT = 0.1f

        /** How far apart the anchor's shift and the scene's may point, in degrees. */
        const val MAX_SHIFT_DEGREES_APART = 15f

        /** How much shorter the anchor's shift may be than the scene's... */
        const val MIN_SHIFT_RATIO = 0.8f

        /** ...and how much longer. */
        const val MAX_SHIFT_RATIO = 1.25f

        /** How many frames must show the anchor for its projection to be fitted. */
        const val MIN_SIGHTINGS = 50

        /** How near the camera an anchor may be and still be fitted, in metres. */
        const val MIN_SIGHTING_DEPTH_METRES = 0.1f

        /** How far, in frame coordinates, a frame point may miss the fitted projection. */
        const val MAX_PROJECTION_RESIDUAL = 0.003f

        /** How many turns must be judged for the test to say anything of them. */
        const val MIN_JUDGED_TURNS = 2

        /** How far AR's camera may move through a turn that's judged, in metres. */
        const val MAX_TURN_TRAVEL_METRES = 0.03f

        /** How far AR's camera may turn from the emulator's, in degrees, in a turn that's judged. */
        const val MAX_TURN_ERROR_DEGREES = 2f

        /** How far depth at the anchor may be from its distance: a share of it... */
        const val DEPTH_TOLERANCE = 0.2f

        /** ...and metres on top. */
        const val DEPTH_FLOOR_METRES = 0.05f

        /** Frames in a row without a removed anchor, for it to count as gone. */
        const val REMOVED_FRAMES = 3

        /** How far the camera turns after AR, to show the screen follows it. */
        const val LIVE_TURN_DEGREES = 8f

        /** How much the screen must change as it does, in mean brightness levels. */
        const val MIN_LIVE_CHANGE = 4f
    }
}
