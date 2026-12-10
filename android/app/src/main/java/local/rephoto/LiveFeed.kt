package local.rephoto

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gives camera frames to [LiveMatch] on the analysis thread, at most [PER_SECOND] a second, and each reading to
 * [onReading] on [main]. While [edgeSize] is set, also the view's edges, drawn on [edgesThread] at most
 * [EDGES_PER_SECOND] a second, to [onEdges]. While [points] is set, also where their squares of the old photo are in
 * the same frames, to [onSeen]. While [depth] is set and the old view is found, also where he stands ([Stand]), fitted
 * on [standThread] with its searches on [standPool], one frame at a time and [STAND_GAP_MS] after the last, to
 * [onStanding]. The screen sets the old photo, its distances, the field of view and the zoom as they change.
 */
class LiveFeed(
    private val main: Executor,
    private val edgesThread: Executor,
    private val standThread: Executor,
    private val standPool: ExecutorService,
    private val onReading: (Reading) -> Unit,
    private val onEdges: (ImageBitmap) -> Unit,
    private val onSeen: (List<SeenPoint?>) -> Unit,
    private val onStanding: (Standing) -> Unit,
    private val onProblem: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    /** The old photo at twice the match grid; null until it is decoded. */
    @Volatile var old: Gray? = null

    /** The old photo's distances; null while they are read, or when the push gave none. */
    @Volatile var depth: Depth? = null

    /** The view's angle across, degrees, at the zoom now. */
    @Volatile var fovDegrees = 70.0

    @Volatile var zoom = 1f

    /** The zoom at which the view should see what the old photo saw, from its field of view; 0 if unknown. */
    @Volatile var target = 0.0

    /** How much larger things look from the old photo's spot at the zoom the camera locks at; 1 where unknown. */
    @Volatile var linedScale = 1.0

    private var match: LiveMatch? = null
    private var matchFor: Gray? = null
    private var matchTarget = 0.0
    private var matchLined = 1.0
    private var matchZoom = 1f
    private var luma = ByteArray(0)
    private var last = 0L
    private var frames = 0
    private var spent = 0.0
    private var failed = false

    /** The size of the old photo's lines, the picture's on the screen, at which the view's are drawn; null while Edges is off. */
    @Volatile var edgeSize: kotlin.Pair<Int, Int>? = null

    private var lastEdges = 0L
    private val edging = AtomicBoolean(false)
    private var edgeLuma = ByteArray(0)

    // The edges thread's own.
    private var edges: Edges? = null
    private var drawn: List<ImageBitmap> = emptyList()
    private var nextDrawn = 0
    private var edgeFrames = 0
    private var edgeSpent = 0.0
    private var edgesFailed = false

    /** Points' points, whose squares of the old photo are looked for in the view; null unless Points is chosen. */
    @Volatile var points: List<ComparePoint>? = null

    private var finder: LivePoints? = null
    private var finderFor: Gray? = null
    private var pointFrames = 0
    private var pointSpent = 0.0
    private var pointsFailed = false

    /** When the last fit ended, ms since boot. */
    @Volatile private var standDone = 0L
    private val standing = AtomicBoolean(false)

    // The stand thread's own.
    private var stand: Stand? = null
    private var standOld: Gray? = null
    private var standDepth: Depth? = null
    private var standFailed = false

    override fun analyze(image: ImageProxy) {
        image.use { frame ->
            val now = SystemClock.elapsedRealtime()
            val picture = old ?: return
            val size = edgeSize
            if (size != null && now - lastEdges >= 1000 / EDGES_PER_SECOND && edging.compareAndSet(false, true)) {
                lastEdges = now
                queueEdges(frame, size)
            }
            if (now - last < 1000 / PER_SECOND) return
            last = now
            try {
                var m = match
                val goal = target
                val lined = linedScale
                if (m == null || matchFor !== picture || matchTarget != goal || matchLined != lined) {
                    m = LiveMatch(picture, if (goal > 0) zoom / goal else 1.0, lined)
                    match = m
                    matchFor = picture
                    matchTarget = goal
                    matchLined = lined
                    matchZoom = zoom
                    Journal.i("live match: the old photo is in, ${m.width}x${m.height}, zoom ${zoom}x, its field of view's zoom ${goal}x")
                } else if (zoom != matchZoom) {
                    m.zoomBy((zoom / matchZoom).toDouble())
                    matchZoom = zoom
                }
                val plane = frame.planes[0]
                val buffer = plane.buffer.duplicate()
                buffer.rewind()
                val length = buffer.remaining()
                if (luma.size < length) luma = ByteArray(length)
                buffer.get(luma, 0, length)
                val crop = frame.cropRect
                val gray = Gray.ofLuma(
                    luma, plane.rowStride, crop.left, crop.top, crop.width(), crop.height(),
                    frame.imageInfo.rotationDegrees, m.width, m.height,
                )
                val fov = fovDegrees
                val reading = m.next(gray, fov)
                val distances = depth
                if (distances != null && reading.found && now - standDone >= STAND_GAP_MS && standing.compareAndSet(false, true)) {
                    queueStand(picture, distances, gray, fov, reading, now)
                }
                failed = false
                spent += reading.millis
                if (++frames % LOG_EVERY == 0) {
                    Journal.i(
                        String.format(
                            Locale.US,
                            "live match: %.1f ms a frame, %dx%d from %dx%d turned %d, zoom %.3fx; score %.3f, lined up %s, match %s, " +
                                "confidence %.1f%s",
                            spent / LOG_EVERY, m.width, m.height, crop.width(), crop.height(), frame.imageInfo.rotationDegrees, zoom, reading.score,
                            reading.linedUp?.let { String.format(Locale.US, "%.3f", it) } ?: "-",
                            reading.aim?.let { String.format(Locale.US, "%.0f%%", 100 * it) } ?: "-", reading.confidence,
                            if (!reading.found) ", not found" else String.format(
                                Locale.US, ", turn %+.1f°, tilt %+.1f°, rotate %+.1f°, scale %.3f",
                                reading.turn, reading.tilt, reading.rotate, reading.scale,
                            ),
                        ),
                    )
                    spent = 0.0
                }
                main.execute { onReading(reading) }
                points?.let { findPoints(picture, it, reading, plane.rowStride, crop, frame.imageInfo.rotationDegrees) }
            } catch (e: Exception) {
                if (!failed) {
                    Journal.w("live match failed", e)
                    main.execute { onProblem("Live match failed: ${e.message ?: e.javaClass.simpleName}") }
                }
                failed = true
            }
        }
    }

    /**
     * Looks for [wanted]'s squares of [picture] in the frame whose brightness [luma] holds, near where [reading] puts
     * them; none until it has found the old view.
     */
    private fun findPoints(picture: Gray, wanted: List<ComparePoint>, reading: Reading, rowStride: Int, crop: Rect, rotation: Int) {
        if (!reading.found) {
            main.execute { onSeen(wanted.map { null }) }
            return
        }
        try {
            val started = SystemClock.elapsedRealtimeNanos()
            var f = finder
            if (f == null || finderFor !== picture) {
                f = LivePoints(picture)
                finder = f
                finderFor = picture
            }
            val gray = Gray.ofLuma(luma, rowStride, crop.left, crop.top, crop.width(), crop.height(), rotation, picture.width, picture.height)
            val seen = f.find(gray, wanted, reading)
            main.execute { onSeen(seen) }
            pointsFailed = false
            pointSpent += (SystemClock.elapsedRealtimeNanos() - started) / 1e6
            if (++pointFrames % POINTS_LOG_EVERY == 0) {
                Journal.i(
                    String.format(
                        Locale.US, "live points: %.1f ms a frame, %dx%d; peak and rival %s", pointSpent / POINTS_LOG_EVERY, gray.width, gray.height,
                        seen.joinToString(" ") { s -> s?.let { String.format(Locale.US, "%.2f/%.2f", it.peak, it.rival) } ?: "-" },
                    ),
                )
                pointSpent = 0.0
            }
        } catch (e: Exception) {
            if (!pointsFailed) {
                Journal.w("live points failed", e)
                main.execute { onProblem("Points: the search in the view failed: ${e.message ?: e.javaClass.simpleName}") }
            }
            pointsFailed = true
        }
    }

    /**
     * Fits where he stands from [gray], the frame [reading] read, on the stand thread, from the turn the reading says
     * undone. Only while [standing] is held, so one fit runs at a time.
     */
    private fun queueStand(picture: Gray, distances: Depth, gray: Gray, fov: Double, reading: Reading, at: Long) {
        try {
            standThread.execute {
                try {
                    var s = stand
                    if (s == null || standOld !== picture || standDepth !== distances) {
                        s = Stand(picture, distances)
                        stand = s
                        standOld = picture
                        standDepth = distances
                        Journal.i(
                            String.format(
                                Locale.US, "stand: the old photo's distances are in, %d of %dx%d pixels, field of view %.1f°",
                                s.known, s.width, s.height, distances.fov,
                            ),
                        )
                    }
                    val found = s.fit(gray, fov, -reading.turn, -reading.tilt, -reading.rotate, at, standPool)
                    main.execute { onStanding(found) }
                    standFailed = false
                    Journal.i(
                        String.format(
                            Locale.US,
                            "stand: right %+.2f m, up %+.2f m, ahead %+.2f m; turn %+.1f°, tilt %+.1f°, roll %+.1f°; score %.3f, " +
                                "rival %.3f, %s; %.0f ms, %d scores, zoom %.3fx",
                            found.right, found.up, found.ahead, found.turn, found.tilt, found.roll, found.score, found.rival,
                            if (found.sure) "sure" else "not sure", found.millis, found.evaluations, zoom,
                        ),
                    )
                } catch (e: Exception) {
                    if (!standFailed) Journal.w("stand failed", e)
                    standFailed = true
                } finally {
                    standDone = SystemClock.elapsedRealtime()
                    standing.set(false)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            standing.set(false)
        }
    }

    /** Copies the frame's brightness, which the edges thread turns into the view's lines at [size]. Only while
     * [edging] is held, so the copy is never read and written at once. */
    private fun queueEdges(frame: ImageProxy, size: kotlin.Pair<Int, Int>) {
        val plane = frame.planes[0]
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val length = buffer.remaining()
        if (edgeLuma.size < length) edgeLuma = ByteArray(length)
        buffer.get(edgeLuma, 0, length)
        val luma = edgeLuma
        val crop = frame.cropRect
        val stride = plane.rowStride
        val rotation = frame.imageInfo.rotationDegrees
        try {
            edgesThread.execute {
                try {
                    val started = SystemClock.elapsedRealtimeNanos()
                    val (width, height) = size
                    var finder = edges
                    if (finder == null || finder.width != width || finder.height != height) {
                        finder = Edges(width, height)
                        edges = finder
                        drawn = List(3) { Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8).asImageBitmap() }
                    }
                    // Three in turn: the screen still shows the last while the next is drawn.
                    val target = drawn[nextDrawn]
                    nextDrawn = (nextDrawn + 1) % drawn.size
                    val (readWidth, readHeight) = finder.detail
                    val gray = Gray.ofLuma(luma, stride, crop.left, crop.top, crop.width(), crop.height(), rotation, readWidth, readHeight)
                    finder.draw(gray, target.asAndroidBitmap())
                    main.execute { onEdges(target) }
                    edgesFailed = false
                    edgeSpent += (SystemClock.elapsedRealtimeNanos() - started) / 1e6
                    if (++edgeFrames % EDGES_LOG_EVERY == 0) {
                        Journal.i(String.format(Locale.US, "live edges: %.1f ms a frame, %dx%d", edgeSpent / EDGES_LOG_EVERY, width, height))
                        edgeSpent = 0.0
                    }
                } catch (e: Exception) {
                    if (!edgesFailed) Journal.w("live edges failed", e)
                    edgesFailed = true
                } finally {
                    edging.set(false)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            edging.set(false)
        }
    }

    private companion object {
        const val PER_SECOND = 8

        /** A line a second at [PER_SECOND] frames a second. */
        const val LOG_EVERY = 8

        const val EDGES_PER_SECOND = 15

        /** A line every 5 seconds at [EDGES_PER_SECOND]. */
        const val EDGES_LOG_EVERY = 75

        /** A line every 5 seconds at [PER_SECOND]. */
        const val POINTS_LOG_EVERY = 40

        /** The pause after each fit, which takes about a second on four threads, so the phone keeps cool. */
        const val STAND_GAP_MS = 1000L
    }
}
