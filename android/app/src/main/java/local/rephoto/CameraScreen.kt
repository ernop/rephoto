package local.rephoto

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.Surface
import androidx.activity.compose.LocalActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.viewfinder.compose.MutableCoordinateTransformer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.time.LocalTime
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A zoom or a mix is logged once it has stayed this long. */
private const val SETTLE_MS = 1_500L

/** The controls beside or below the picture get at least this; the picture gets the rest, at the old photo's shape. */
private val PANEL_MIN = 260.dp

/** The position hint's searches run on this many threads at once. */
private const val STAND_THREADS = 4

/** Within this of the old photo's bearing, the guide says "facing it". */
private const val FACING_DEG = 4.0

private val OPACITY_NOTCHES = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
private val OPACITY_LABELS = listOf(0f to "0%", 0.25f to "25%", 0.5f to "50%", 0.75f to "75%", 1f to "100%")

/** Time of day against the old photo's is worked out again this often. */
private const val CLOCK_MS = 30_000L

/** Walk and Stand periodic telemetry throttle while active, ms. */
private const val GUIDE_TELEMETRY_MS = 2_000L

/** Consecutive found frames at or above the Auto-shutter threshold before shooting (~120 ms at 60 ms/frame). */
internal const val AUTO_STEADY_FRAMES = 2

/** Pause before Auto-shutter may retry after a capture or save error, ms. */
internal const val AUTO_COOLDOWN_MS = 2_000L

/**
 * Decides when Auto-shutter should fire from raw [LiveMatch] readings: requires [neededFrames]
 * consecutive found frames whose rounded Match percentage meets [AutoShutter.thresholdPct] while [ready] holds.
 */
internal class AutoShutterGuard(
    private val neededFrames: Int = AUTO_STEADY_FRAMES,
    private val cooldownMs: Long = AUTO_COOLDOWN_MS,
) {
    var streak: Int = 0
        private set
    private var cooldownUntil: Long = 0L

    fun reset(nowMs: Long = 0L, coolDown: Boolean = false) {
        streak = 0
        cooldownUntil = if (coolDown) nowMs + cooldownMs else 0L
    }

    fun onFrame(mode: AutoShutter, reading: Reading, ready: Boolean, nowMs: Long): Boolean {
        val threshold = mode.thresholdPct
        if (!ready || threshold == null || nowMs < cooldownUntil || !reading.found) {
            streak = 0
            return false
        }
        val aim = reading.aim ?: run {
            streak = 0
            return false
        }
        val pct = (aim * 100.0).roundToInt()
        if (pct >= threshold) {
            streak += 1
            if (streak >= neededFrames) {
                streak = 0
                return true
            }
            return false
        }
        streak = 0
        return false
    }
}

private class AutoHook {
    var onReading: ((Reading, Long) -> Unit)? = null
}

/** Per-photo camera session telemetry tracker (main thread only). */
private class CameraTelemetry(val sha: String) {
    val shortSha: String = sha.take(12)
    val openedAt: Long = SystemClock.elapsedRealtime()
    var oldWaitMs: Long? = null
    var shots = 0
    var shutterTaps = 0
    var firstLockMs: Long? = null
    var lockCount = 0
    private var lockedSince: Long? = null
    private var lockedTotalMs = 0L
    private var wasLocked = false
    private var streakPeakMatch = -1
    private var streakPeakSpot = -1
    var peakMatchPct = -1
    var peakSpotPct = -1
    var standSureCount = 0
    private var lastStandSure = false
    private var lastStandLoggedAt = 0L
    private var lastWalkLoggedAt = 0L
    private var lastWalkInZone: Boolean? = null
    private var lastWalkAtSpot: Boolean? = null
    private var lastWalkForced: Boolean? = null
    var startDistM: Double? = null
    var minDistM: Double? = null
    var endDistM: Double? = null
    var holdsTarget = 0
    var holdsLive = 0
    var pointDrags = 0
    var focusTaps = 0
    var forceWalk = false

    fun noteDist(distM: Double?) {
        if (distM == null || !distM.isFinite()) return
        if (startDistM == null) startDistM = distM
        if (minDistM == null || distM < minDistM!!) minDistM = distM
        endDistM = distM
    }

    fun onOldReady(wasKept: Boolean) {
        if (oldWaitMs != null) return
        val wait = SystemClock.elapsedRealtime() - openedAt
        oldWaitMs = wait
        Journal.event("camera.old_ready", "sha" to shortSha, "wait_ms" to wait, "was_kept" to wasKept)
    }

    fun onReading(fresh: Reading, spot: Double?, zoom: Float, distM: Double?, now: Long) {
        noteDist(distM)
        val matchPct = fresh.aim?.let(Journal::pct)
        val spotPct = spot?.let(Journal::pct)
        if (matchPct != null) {
            if (matchPct > peakMatchPct) peakMatchPct = matchPct
            if (matchPct > streakPeakMatch) streakPeakMatch = matchPct
        }
        if (spotPct != null) {
            if (spotPct > peakSpotPct) peakSpotPct = spotPct
            if (spotPct > streakPeakSpot) streakPeakSpot = spotPct
        }
        if (fresh.found && !wasLocked) {
            wasLocked = true
            lockCount += 1
            val sinceOpen = now - openedAt
            if (firstLockMs == null) firstLockMs = sinceOpen
            lockedSince = now
            streakPeakMatch = matchPct ?: -1
            streakPeakSpot = spotPct ?: -1
            Journal.event(
                "camera.lock",
                "sha" to shortSha,
                "ms_since_open" to sinceOpen,
                "lock_n" to lockCount,
                "dist_m" to distM?.let(Journal::round1),
                "confidence" to Journal.round1(fresh.confidence),
                "match_pct" to matchPct,
                "spot_pct" to spotPct,
                "turn" to Journal.round1(fresh.turn),
                "tilt" to Journal.round1(fresh.tilt),
                "rotate" to Journal.round1(fresh.rotate),
                "scale" to Journal.round2(fresh.scale),
                "zoom" to Journal.round2(zoom.toDouble()),
            )
        } else if (!fresh.found && wasLocked) {
            wasLocked = false
            val streak = lockedSince?.let { now - it } ?: 0L
            lockedTotalMs += streak
            lockedSince = null
            Journal.event(
                "camera.unlock",
                "sha" to shortSha,
                "streak_ms" to streak,
                "dist_m" to distM?.let(Journal::round1),
                "peak_match_pct" to streakPeakMatch.takeIf { it >= 0 },
                "peak_spot_pct" to streakPeakSpot.takeIf { it >= 0 },
            )
        }
    }

    fun onStanding(fresh: Standing, now: Long) {
        if (fresh.sure) standSureCount += 1
        val changed = fresh.sure != lastStandSure
        if (!changed && (!fresh.sure || now - lastStandLoggedAt < GUIDE_TELEMETRY_MS)) return
        lastStandSure = fresh.sure
        lastStandLoggedAt = now
        val rightCm = (-fresh.right * 100.0).roundToInt()
        val upCm = (-fresh.up * 100.0).roundToInt()
        val aheadCm = (-fresh.ahead * 100.0).roundToInt()
        Journal.event(
            "camera.stand",
            "sha" to shortSha,
            "sure" to fresh.sure,
            "right_cm" to rightCm,
            "up_cm" to upCm,
            "ahead_cm" to aheadCm,
            "score" to Journal.round2(fresh.score),
            "rival" to Journal.round2(fresh.rival),
            "fit_ms" to fresh.millis.roundToInt(),
            "lined_up" to (abs(rightCm) < 3 && abs(upCm) < 3),
            "ms_since_open" to (now - openedAt),
        )
    }

    fun onWalkSample(walk: WalkGuide?, locked: Boolean, faceTurn: Double?, now: Long) {
        noteDist(walk?.distanceM)
        if (locked && !forceWalk) return
        val inZone = walk?.inZone
        val atSpot = walk?.let { it.distanceM < 1.5 }
        val transition = inZone != lastWalkInZone || atSpot != lastWalkAtSpot || forceWalk != lastWalkForced
        if (!transition && now - lastWalkLoggedAt < GUIDE_TELEMETRY_MS) return
        lastWalkInZone = inZone
        lastWalkAtSpot = atSpot
        lastWalkForced = forceWalk
        lastWalkLoggedAt = now
        Journal.event(
            "camera.walk",
            "sha" to shortSha,
            "ms_since_open" to (now - openedAt),
            "dist_m" to walk?.distanceM?.let(Journal::round1),
            "my_acc_m" to walk?.myAccuracyM?.let(Journal::round1),
            "radius_m" to walk?.spotRadiusM?.let(Journal::round1),
            "in_zone" to inZone,
            "at_spot" to atSpot,
            "has_heading" to (walk?.heading != null),
            "rel_turn" to walk?.relativeTurn?.roundToInt(),
            "face_turn" to faceTurn?.roundToInt(),
            "forced" to forceWalk.takeIf { it },
        )
    }

    fun onClose(model: Model, finalZoom: Float) {
        val now = SystemClock.elapsedRealtime()
        val totalLocked = lockedTotalMs + (lockedSince?.let { now - it } ?: 0L)
        lockedSince = null
        Journal.event(
            "camera.close",
            "sha" to shortSha,
            "dwell_ms" to (now - openedAt),
            "shots" to shots,
            "shutter_taps" to shutterTaps,
            "abandoned" to (shots == 0),
            "old_wait_ms" to oldWaitMs,
            "first_lock_ms" to firstLockMs,
            "lock_count" to lockCount,
            "locked_ms" to totalLocked,
            "stand_sure_n" to standSureCount,
            "peak_match_pct" to peakMatchPct.takeIf { it >= 0 },
            "peak_spot_pct" to peakSpotPct.takeIf { it >= 0 },
            "start_dist_m" to startDistM?.let(Journal::round1),
            "min_dist_m" to minDistM?.let(Journal::round1),
            "end_dist_m" to endDistM?.let(Journal::round1),
            "holds_target" to holdsTarget,
            "holds_live" to holdsLive,
            "point_drags" to pointDrags,
            "focus_taps" to focusTaps,
            "final_overlay" to model.overlay.name.lowercase(),
            "final_edges" to model.edges,
            "final_zoom" to Journal.round2(finalZoom.toDouble()),
            "exit_to" to model.screenTag(model.screen),
        )
    }
}

@Composable
fun CameraScreen(model: Model, photo: Photo) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val sha = photo.sha256
    val kept = sha in model.downloads.kept
    val keptAtOpen = remember(sha) { kept }
    val telemetry = remember(sha) { CameraTelemetry(sha) }
    LaunchedEffect(sha, model.hasKey) { model.downloads.want(photo) }
    val allowed = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    var camera by remember { mutableStateOf<Camera?>(null) }
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var lens by remember { mutableStateOf<Sight.Lens?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val latestZoom by rememberUpdatedState(zoom)
    var zoomMin by remember { mutableFloatStateOf(1f) }
    var zoomMax by remember { mutableFloatStateOf(1f) }
    // The zoom last asked for: pinches multiply it, since the camera's own value arrives a frame or two late.
    var asked by remember(sha) { mutableFloatStateOf(model.cameraZooms[sha]?.zoom ?: 1f) }
    // The camera has told its zoom range.
    var zoomKnown by remember { mutableStateOf(false) }
    // The zoom stays at the old photo's while its zoom is known and this holds; kept across Retake again.
    var locked by remember(sha) { mutableStateOf(model.cameraZooms[sha]?.locked ?: true) }
    var resumeSeq by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        var seenPause = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) seenPause = true
            else if (event == Lifecycle.Event.ON_RESUME && seenPause) resumeSeq += 1
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    var peek by remember { mutableStateOf(false) }
    var peekLive by remember { mutableStateOf(false) }
    var shutterState by remember { mutableStateOf(ShutterState.READY) }
    var flashTick by remember { mutableIntStateOf(0) }
    var autoPending by remember(sha) { mutableStateOf(false) }
    val autoGuard = remember(sha) { AutoShutterGuard() }
    val autoHook = remember(sha) { AutoHook() }
    LaunchedEffect(sha, model.autoShutter) {
        autoGuard.reset()
        autoPending = false
    }
    var problem by remember { mutableStateOf<String?>(null) }
    val live = remember(sha) { LiveMatchState() }
    val liveEdges = remember(sha) { mutableStateOf<ImageBitmap?>(null) }
    // Where the points' squares of the old photo are in the view.
    val seen = remember(sha) { SeenPoints() }
    val edgesThread = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(edgesThread) { onDispose { edgesThread.shutdown() } }
    // Where he stands: one fit at a time, its nine searches on four threads.
    val standThread = remember { Executors.newSingleThreadExecutor() }
    val standPool = remember { Executors.newFixedThreadPool(STAND_THREADS) }
    DisposableEffect(standThread, standPool) {
        onDispose {
            standThread.shutdown()
            standPool.shutdown()
        }
    }
    DisposableEffect(sha) {
        val fix = model.where.location
        val dist = fix?.let { Geo.meters(it.latitude, it.longitude, photo.lat, photo.lng) }
        telemetry.noteDist(dist)
        Journal.event(
            "camera.open",
            "sha" to sha.take(12),
            "kind" to model.favoriteKind(photo).name.lowercase(),
            "fav" to (sha in model.favorites),
            "retakes_prior" to model.retakesOf(photo).size,
            "old_kept" to keptAtOpen,
            "radius_m" to photo.radius,
            "has_bearing" to (photo.bearing != null),
            "has_fov" to (photo.fov != null),
            "dist_m" to dist?.let(Journal::round1),
            "my_acc_m" to fix?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
            "landscape" to photo.landscape,
            "overlay" to model.overlay.name.lowercase(),
            "edges" to model.edges,
            "grey_rest" to model.greyRest,
            "old_pct" to Journal.pct(model.opacity.toDouble()),
            "live_pct" to Journal.pct(model.liveOpacity.toDouble()),
            "allowed" to allowed,
        )
        onDispose { telemetry.onClose(model, latestZoom) }
    }
    val feed = remember(live) {
        LiveFeed(
            ContextCompat.getMainExecutor(context), edgesThread, standThread, standPool,
            { reading ->
                val now = SystemClock.elapsedRealtime()
                live.take(reading, now)
                val fix = model.where.location
                val dist = fix?.let { Geo.meters(it.latitude, it.longitude, photo.lat, photo.lng) }
                telemetry.onReading(reading, live.spot, live.zoom, dist, now)
                autoHook.onReading?.invoke(reading, now)
            },
            { liveEdges.value = it },
            { seen.take(it) },
            { standing ->
                live.stand(standing)
                if (live.reading?.found == true) telemetry.onStanding(standing, SystemClock.elapsedRealtime())
            },
            { live.problem = it },
        )
    }
    // The old photo's distances for Move, if the push gave them.
    val depth by produceState<Depth?>(null, sha) {
        val read = withContext(Dispatchers.IO) { runCatching { model.store.depth(sha) } }
        read.onFailure { Journal.w("could not read the old photo's distances", it) }
        value = read.getOrNull()
        Journal.i(value?.let { "stand: distances for this photo, ${it.width}x${it.height}, field of view %.1f°".format(it.fov) } ?: "stand: no distances for this photo")
        Journal.event("camera.depth", "sha" to sha.take(12), "has_depth" to (value != null), "fov" to value?.fov?.let(Journal::round1))
    }
    // Where he put this old photo's points, else where they are picked once it is read; the one he drags.
    var points by remember(sha) { mutableStateOf(model.points[sha]) }
    var dragging by remember(sha) { mutableStateOf<Int?>(null) }
    var pointsProblem by remember(sha) { mutableStateOf<String?>(null) }
    val analysisThread = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(analysisThread) { onDispose { analysisThread.shutdown() } }

    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) {
        val wide = constraints.maxWidth > constraints.maxHeight
        // The screen is still turning to the old photo's orientation: the camera waits for the shape it will keep.
        if (wide != photo.landscape) return@BoxWithConstraints
        val density = LocalDensity.current
        val box = pictureSize(constraints.maxWidth, constraints.maxHeight, photo.aspect, with(density) { PANEL_MIN.roundToPx() })
        val boxW = box.width
        val boxH = box.height
        val side = max(boxW, boxH)

        val old by produceState<ImageBitmap?>(null, sha, kept, side) {
            if (kept) {
                model.touchPhoto(sha)
                val loaded = withContext(Dispatchers.IO) { runCatching { Images.decode(model.store.original(sha), side).asImageBitmap() } }
                loaded.onSuccess { value = it }
                    .onFailure { err -> model.onCorruptPhoto(photo, err) }
            }
        }
        LaunchedEffect(old) { if (old != null) telemetry.onOldReady(keptAtOpen) }
        val wantEdges = model.edges
        val edgeSize = boxW to boxH
        val edges by produceState<ImageBitmap?>(null, old, wantEdges, edgeSize) {
            val picture = old
            value = if (!wantEdges || picture == null) null else withContext(Dispatchers.Default) {
                runCatching { Edges.of(picture.asAndroidBitmap(), boxW, boxH).asImageBitmap() }
                    .onFailure { Journal.w("could not find the old photo's edges", it) }
                    .getOrNull()
            }
        }
        LaunchedEffect(feed, wantEdges, edgeSize) {
            feed.edgeSize = if (wantEdges) edgeSize else null
            if (!wantEdges) liveEdges.value = null
        }
        // The old photo for the live match, at twice its grid.
        val grid = remember(boxW, boxH) { LiveMatch.grid(boxW, boxH) }
        val oldGray by produceState<Gray?>(null, old, grid) {
            val picture = old ?: return@produceState
            val made = withContext(Dispatchers.Default) {
                runCatching {
                    val bitmap = picture.asAndroidBitmap()
                    val argb = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    Gray.ofArgb(argb, bitmap.width, bitmap.height, 2 * grid.first, 2 * grid.second)
                }
            }
            made.onFailure {
                Journal.w("could not read the old photo for the live match", it)
                live.problem = "Live match: could not read the old photo: ${it.message}"
            }
            value = made.getOrNull()
        }
        LaunchedEffect(sha) {
            points?.let { Journal.i("points: his for this photo, ${Points.describe(it)}") }
        }
        LaunchedEffect(sha, oldGray) {
            val gray = oldGray ?: return@LaunchedEffect
            if (points != null) return@LaunchedEffect
            val started = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Default) { runCatching { Points.pick(gray) } }
                .onSuccess {
                    points = it.points
                    Journal.i(
                        "points: picked ${Points.describe(it.points)} in ${SystemClock.elapsedRealtime() - started} ms" +
                            if (it.found < Points.COUNT) ", ${it.found} from the old photo, the rest placed evenly" else "",
                    )
                }
                .onFailure {
                    Journal.w("could not pick the points", it)
                    pointsProblem = "Could not pick the points: ${it.message ?: it.javaClass.simpleName}"
                }
        }

        DisposableEffect(owner, boxW, boxH, allowed, feed) {
            if (!allowed) return@DisposableEffect onDispose { }
            val rotation = view.display?.rotation ?: Surface.ROTATION_90
            val fourThree = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            val preview = Preview.Builder()
                .setTargetRotation(rotation)
                .setResolutionSelector(fourThree.build())
                .build()
                .apply { setSurfaceProvider { request = it } }
            val shot = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetRotation(rotation)
                .setJpegQuality(95)
                .setResolutionSelector(fourThree.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build())
                .build()
            // Small frames for the live match: it averages them down to its grid of 160 pixels, Points' search to twice
            // that.
            val analysis = ImageAnalysis.Builder()
                .setTargetRotation(rotation)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        )
                        .build(),
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .apply { setAnalyzer(analysisThread, feed) }
            // Preview, capture and analysis share one viewport of the old photo's shape: the saved photo is cropped
            // as the screen shows it, and the live match sees the same.
            val group = UseCaseGroup.Builder()
                .setViewPort(ViewPort.Builder(Rational(boxW, boxH), rotation).setScaleType(ViewPort.FILL_CENTER).build())
                .addUseCase(preview)
                .addUseCase(shot)
                .addUseCase(analysis)
                .build()
            var provider: ProcessCameraProvider? = null
            var disposed = false
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    if (disposed) return@addListener
                    try {
                        val cameras = future.get()
                        provider = cameras
                        val bound = cameras.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group)
                        camera = bound
                        capture = shot
                        val turned = bound.cameraInfo.getSensorRotationDegrees(rotation) % 180 != 0
                        lens = lensOf(bound)?.let { if (turned) it.turned() else it }
                    } catch (e: Exception) {
                        Journal.w("camera unavailable", e)
                        problem = "No camera: ${e.message}"
                    }
                },
                ContextCompat.getMainExecutor(context),
            )
            onDispose {
                disposed = true
                analysis.clearAnalyzer()
                provider?.unbind(preview, shot, analysis)
                camera = null
                capture = null
                request = null
            }
        }

        DisposableEffect(camera, owner) {
            val bound = camera ?: return@DisposableEffect onDispose { }
            val live = bound.cameraInfo.zoomState
            val observer = Observer<ZoomState> { state ->
                zoom = state.zoomRatio
                zoomMin = state.minZoomRatio
                zoomMax = state.maxZoomRatio
                if (!zoomKnown) Journal.i("camera on: zoom ${Format.zoom(state.zoomRatio)}, from ${Format.zoom(state.minZoomRatio)} to ${Format.zoom(state.maxZoomRatio)}")
                zoomKnown = true
            }
            live.observe(owner, observer)
            asked = model.cameraZooms[sha]?.zoom ?: (live.value?.zoomRatio ?: 1f)
            onDispose { live.removeObserver(observer) }
        }

        val retakes = model.retakes
        // The old photo's zoom, from its field of view, or the zoom it was taken at when it is one of the app's own.
        val lock = remember(lens, photo, retakes) {
            val sensor = lens
            val fov = photo.fov
            if (sensor != null && fov != null) Sight.lock(sensor, photo.aspect.toDouble(), fov)
            else ownZoom(photo, retakes)?.toDouble()?.let { Sight.Lock(it, it) }
        }
        val pinned = lock != null && locked
        // Read here, not in the SideEffect: a state read only there does not run it again when it changes, and the
        // old photo, made ready after the camera, would never reach the feed.
        val gray = oldGray
        val distances = depth
        val ratio = zoom
        val fov = lens?.let { Sight.fov(it, boxW.toDouble() / boxH, ratio.toDouble()) } ?: photo.fov ?: 70.0
        val sought = points.takeIf { model.overlay == Overlay.POINTS }
        LaunchedEffect(model.overlay) { seen.clear() }
        SideEffect {
            feed.old = gray
            feed.depth = distances
            feed.points = sought
            feed.zoom = ratio
            feed.target = lock?.same ?: 0.0
            feed.linedScale = lock?.let { it.zoom / it.same } ?: 1.0
            feed.fovDegrees = fov
            live.zoom = ratio
        }
        val applyZoom: (Float, Boolean) -> Unit = applyZoom@{ z, rememberChoice ->
            val bound = camera ?: return@applyZoom
            asked = z.coerceIn(zoomMin, zoomMax)
            bound.cameraControl.setZoomRatio(asked)
            if (rememberChoice) model.cameraZooms[sha] = CameraZoomChoice(asked, locked)
        }
        val setZoom: (Float) -> Unit = { z -> applyZoom(z, true) }
        // Again each time the camera starts or resumes from background, since CameraX resets hardware zoom to 1x.
        LaunchedEffect(camera, zoomKnown, lock?.zoom, pinned, resumeSeq) {
            if (camera == null || !zoomKnown) return@LaunchedEffect
            val goal = lock?.zoom?.toFloat()
            if (pinned && goal != null) {
                applyZoom(goal, false)
                Journal.i(
                    "zoom locked at the old photo's, ${Format.zoom(goal)} (things as large at %.3fx), from %s".format(
                        lock.same, if (photo.fov != null && lens != null) "its field of view" else "the retake it is",
                    ),
                )
                return@LaunchedEffect
            }
            val saved = model.cameraZooms[sha]
            if (saved != null) {
                applyZoom(saved.zoom, false)
                Journal.i("zoom restored to ${Format.zoom(saved.zoom)}")
                Journal.event("camera.zoom_restore", "sha" to sha.take(12), "zoom" to Journal.round2(saved.zoom.toDouble()), "locked" to locked)
                return@LaunchedEffect
            }
            if (goal == null) {
                Journal.i(
                    "zoom free: the old photo's is not known, " +
                        if (lens == null) "this camera's lens not read"
                        else "no field of view in the list (camera ${photo.camera}) and not one of the app's retakes",
                )
            }
        }
        // What he does, once it settles, for the log.
        LaunchedEffect(zoom) {
            delay(SETTLE_MS)
            Journal.i("zoom ${Format.zoom(zoom)}")
            Journal.event("camera.zoom", "sha" to sha.take(12), "zoom" to Journal.round2(zoom.toDouble()), "pinned" to pinned)
        }
        LaunchedEffect(model.overlay, model.edges, model.greyRest) {
            val grey = model.overlay == Overlay.POINTS && model.greyRest
            Journal.i("compare: ${model.overlay.label}${if (grey) ", grey out" else ""}${if (model.edges) ", edges" else ""}")
            Journal.event("camera.compare", "sha" to sha.take(12), "overlay" to model.overlay.name.lowercase(), "edges" to model.edges, "grey_rest" to grey)
        }
        LaunchedEffect(model.opacity, model.liveOpacity) {
            delay(SETTLE_MS)
            Journal.i("old photo ${Format.percent(model.opacity.toDouble())}, live view ${Format.percent(model.liveOpacity.toDouble())}")
            Journal.event("camera.mix", "sha" to sha.take(12), "old_pct" to Journal.pct(model.opacity.toDouble()), "live_pct" to Journal.pct(model.liveOpacity.toDouble()))
        }
        val holds = remember { HashMap<String, Long>() }
        val hold: (String, Boolean) -> Unit = { what, held ->
            val now = SystemClock.elapsedRealtime()
            if (held) holds[what] = now
            else holds.remove(what)?.let {
                val ms = now - it
                if (what == "Target") telemetry.holdsTarget += 1 else telemetry.holdsLive += 1
                Journal.i("held $what %.1f s".format(ms / 1000.0))
                Journal.event("camera.hold", "sha" to sha.take(12), "what" to what.lowercase(), "ms" to ms)
            }
        }

        val take: (String) -> Unit = take@{ via ->
            val shot = capture ?: return@take
            if (shutterState != ShutterState.READY) return@take
            shutterState = ShutterState.CAPTURING
            autoPending = false
            problem = null
            if (via != "auto") view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val shutterAt = SystemClock.elapsedRealtime()
            var captureStartMs: Long? = null
            val file = File(context.cacheDir, "shot-${System.currentTimeMillis()}.jpg")
            val fix = model.where.location
            val heading = model.where.heading
            val ratio = zoom
            val focal35 = lens?.let { Sight.equivalentFocal(it, boxW.toDouble() / boxH, ratio.toDouble()).roundToInt() }
            val stand = live.standing?.let { StandNote.of(it, SystemClock.elapsedRealtime()) }
            val reading = live.reading
            val standing = live.standing
            val dist = fix?.let { Geo.meters(it.latitude, it.longitude, photo.lat, photo.lng) }
            telemetry.noteDist(dist)
            telemetry.shutterTaps += 1
            Journal.i(
                "shutter ($via) at zoom ${Format.zoom(ratio)}; match ${reading?.aim?.let { Format.percent(it) } ?: "-"}, " +
                    "confidence ${reading?.confidence?.let { "%.1f".format(it) } ?: "-"}",
            )
            Journal.event(
                "camera.shutter",
                "sha" to sha.take(12),
                "via" to via,
                "ms_since_open" to (shutterAt - telemetry.openedAt),
                "zoom" to Journal.round2(ratio.toDouble()),
                "pinned" to pinned,
                "focal35" to focal35,
                "locked" to (reading?.found == true),
                "match_pct" to reading?.aim?.let(Journal::pct),
                "spot_pct" to live.spot?.let(Journal::pct),
                "confidence" to reading?.confidence?.let(Journal::round1),
                "turn" to reading?.takeIf { it.found }?.turn?.let(Journal::round1),
                "tilt" to reading?.takeIf { it.found }?.tilt?.let(Journal::round1),
                "rotate" to reading?.takeIf { it.found }?.rotate?.let(Journal::round1),
                "scale" to reading?.takeIf { it.found }?.scale?.let(Journal::round2),
                "stand_sure" to standing?.sure,
                "stand_right_cm" to standing?.takeIf { it.sure }?.let { (-it.right * 100.0).roundToInt() },
                "stand_up_cm" to standing?.takeIf { it.sure }?.let { (-it.up * 100.0).roundToInt() },
                "stand_ahead_cm" to standing?.takeIf { it.sure }?.let { (-it.ahead * 100.0).roundToInt() },
                "dist_m" to dist?.let(Journal::round1),
                "my_acc_m" to fix?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
                "overlay" to model.overlay.name.lowercase(),
                "edges" to model.edges,
                "grey_rest" to (model.overlay == Overlay.POINTS && model.greyRest),
            )
            val options = ImageCapture.OutputFileOptions.Builder(file)
                .setMetadata(ImageCapture.Metadata().apply { location = fix })
                .build()
            shot.takePicture(
                options,
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onCaptureStarted() {
                        captureStartMs = SystemClock.elapsedRealtime() - shutterAt
                        shutterState = ShutterState.TAKEN
                        flashTick += 1
                        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    }

                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        val captureMs = SystemClock.elapsedRealtime() - shutterAt
                        if (shutterState != ShutterState.TAKEN) {
                            shutterState = ShutterState.TAKEN
                            flashTick += 1
                            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        }
                        model.scope.launch {
                            try {
                                val retake = model.keepRetake(photo, file, fix, heading, ratio, focal35, stand, captureStartMs, captureMs)
                                telemetry.shots += 1
                                if (model.screen == Screen.Camera(sha)) model.screen = Screen.Pair(retake.id)
                            } catch (e: Exception) {
                                Journal.w("could not keep the retake", e)
                                Journal.event("camera.shutter_fail", "sha" to sha.take(12), "stage" to "keep", "error" to e.javaClass.simpleName)
                                problem = "Could not save the photo: ${e.message}"
                                autoGuard.reset(SystemClock.elapsedRealtime(), coolDown = true)
                                file.delete()
                            } finally {
                                shutterState = ShutterState.READY
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Journal.w("could not take the photo", exception)
                        Journal.event("camera.shutter_fail", "sha" to sha.take(12), "stage" to "capture", "error" to exception.javaClass.simpleName)
                        problem = "Could not take the photo: ${exception.message}"
                        autoGuard.reset(SystemClock.elapsedRealtime(), coolDown = true)
                        shutterState = ShutterState.READY
                        file.delete()
                    }
                },
            )
        }
        val wrongWay = model.where.held == if (photo.landscape) Held.UPRIGHT else Held.SIDEWAYS
        val autoMode = model.autoShutter
        SideEffect {
            autoHook.onReading = { reading, now ->
                val ready = shutterState == ShutterState.READY && capture != null && old != null && !peek && !peekLive && dragging == null && !wrongWay
                val fire = autoGuard.onFrame(autoMode, reading, ready, now)
                autoPending = !fire && autoGuard.streak > 0
                if (fire) take("auto")
            }
        }
        val press by rememberUpdatedState(take)
        DisposableEffect(activity) {
            activity?.shutter = { press("volume") }
            onDispose { activity?.shutter = null }
        }

        val boxWidth = with(density) { boxW.toDp() }
        val boxHeight = with(density) { boxH.toDp() }
        PictureAndPanel(
            wide,
            if (wide) boxWidth else boxHeight,
            picture = { area ->
                Box(area, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(boxWidth, boxHeight).clipToBounds().background(Color.Black)) {
                        val transformer = remember { MutableCoordinateTransformer() }
                        request?.let { surface ->
                            CameraXViewfinder(surfaceRequest = surface, coordinateTransformer = transformer, modifier = Modifier.fillMaxSize())
                        }
                        if (!peekLive) {
                            if (model.liveOpacity < 1f && dimsLive(model)) Veil(Color.Black.copy(alpha = 1f - model.liveOpacity), sought, seen.seen)
                            OldPicture(model, old, peek)
                        }
                        if (model.edges) EdgeLines(edges, liveEdges)
                        sought?.let { shown ->
                            if (model.greyRest) Veil(GREY, shown, seen.seen)
                            PointBoxes(old.takeUnless { peekLive }, shown, seen.seen, dragging)
                        }
                        Box(
                            Modifier
                                .fillMaxSize()
                                .pointerInput(camera, pinned) {
                                    detectTransformGestures { _, _, scale, _ ->
                                        if (scale != 1f && !pinned) setZoom(asked * scale)
                                    }
                                }
                                .pointerInput(camera, request) {
                                    detectTapGestures { tap ->
                                        val control = camera?.cameraControl ?: return@detectTapGestures
                                        val surface = request ?: return@detectTapGestures
                                        val at = with(transformer) { tap.transform() }
                                        val factory = SurfaceOrientedMeteringPointFactory(surface.resolution.width.toFloat(), surface.resolution.height.toFloat())
                                        control.startFocusAndMetering(FocusMeteringAction.Builder(factory.createPoint(at.x, at.y)).build())
                                        telemetry.focusTaps += 1
                                        Journal.event(
                                            "camera.focus",
                                            "sha" to sha.take(12),
                                            "x" to Journal.round2(tap.x.toDouble() / max(1, size.width)),
                                            "y" to Journal.round2(tap.y.toDouble() / max(1, size.height)),
                                        )
                                    }
                                }
                                // Last, so it sees a touch first: a touch on either of a point's squares, or just
                                // beside one, drags the point, and neither pans nor focuses.
                                .pointerInput(sha, model.overlay) {
                                    if (model.overlay != Overlay.POINTS) return@pointerInput
                                    val reach = GRAB_REACH.toPx()
                                    val gap = PAIR_GAP.toPx()
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val width = size.width.toFloat()
                                        val height = size.height.toFloat()
                                        val grabbed = points?.let { Points.grab(it, down.position.x, down.position.y, width, height, reach, gap) }
                                            ?: return@awaitEachGesture
                                        down.consume()
                                        dragging = grabbed
                                        var moved = false
                                        try {
                                            while (true) {
                                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                                if (!change.pressed) break
                                                val step = change.positionChange()
                                                if (step == Offset.Zero) continue
                                                change.consume()
                                                val now = points ?: break
                                                val at = now[grabbed]
                                                points = now.toMutableList().also {
                                                    it[grabbed] = Points.inside(ComparePoint(at.x + step.x / width, at.y + step.y / height), width, height)
                                                }
                                                moved = true
                                            }
                                        } finally {
                                            dragging = null
                                        }
                                        val placed = points
                                        if (moved && placed != null) {
                                            telemetry.pointDrags += 1
                                            model.keepPoints(sha, placed)
                                            Journal.i("points: ${grabbed + 1} moved, now ${Points.describe(placed)}")
                                            val pt = placed[grabbed]
                                            Journal.event(
                                                "camera.point_drag",
                                                "sha" to sha.take(12),
                                                "point" to (grabbed + 1),
                                                "x" to Journal.round2(pt.x.toDouble()),
                                                "y" to Journal.round2(pt.y.toDouble()),
                                            )
                                        }
                                    }
                                },
                        )
                        if (wrongWay) {
                            Text(
                                if (photo.landscape) "Hold the phone sideways" else "Hold the phone upright",
                                style = Type.head,
                                modifier = Modifier.align(Alignment.Center).background(Color.Black).padding(12.dp),
                            )
                        }
                        ShutterFlash(flashTick)
                        if (old == null) {
                            val state = model.downloads.states[sha]
                            Text(
                                if (state is Downloads.State.Failed) "Old photo: ${state.why}" else "Old photo: ${downloadText(state).ifEmpty { "waiting" }}",
                                style = Type.label,
                                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).background(Color.Black).padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        ZoomBar(
                            sha, live, zoom, lock?.zoom?.toFloat(), locked,
                            onLock = { on ->
                                locked = on
                                model.cameraZooms[sha] = CameraZoomChoice(if (on) lock?.zoom?.toFloat() ?: asked else asked, on)
                                Journal.i(if (on) "zoom locked" else "zoom unlocked")
                                Journal.event("camera.zoom_lock", "sha" to sha.take(12), "locked" to on, "lock_zoom" to lock?.zoom?.let(Journal::round2))
                            },
                            onZoom = setZoom,
                            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                        )
                        if (!allowed) {
                            Text("No camera permission", style = Type.head, modifier = Modifier.align(Alignment.Center).padding(12.dp))
                        }
                    }
                }
            },
            panel = { area ->
                Controls(
                    model, photo, live, telemetry, boxW.toFloat() / boxH, lock?.let { it.same / zoom }, depth != null, shutterState, autoPending, problem, pointsProblem,
                    onTake = { take("button") },
                    onPeek = { held -> peek = held; hold("Target", held) },
                    onPeekLive = { held -> peekLive = held; hold("Live", held) },
                    modifier = area,
                )
            },
        )
    }
}

/**
 * On the picture, always in reach: the zoom now, and with the old photo's zoom [lockZoom] known, the lock: "Locked
 * 1.1x", on, while it holds, "Lock 1.1x" to set it back. Without it, Match proposes the zoom the
 * scene shows once the old view is found, white while the zoom is on it. Its own scope, so the live match's
 * readings recompose only this.
 */
@Composable
private fun ZoomBar(
    sha: String,
    live: LiveMatchState,
    zoom: Float,
    lockZoom: Float?,
    locked: Boolean,
    onLock: (Boolean) -> Unit,
    onZoom: (Float) -> Unit,
    modifier: Modifier,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(Format.zoom(zoom), style = Type.head, modifier = Modifier.background(Color.Black).padding(horizontal = 8.dp, vertical = 2.dp))
        if (lockZoom != null) {
            Chip("${if (locked) "Locked" else "Lock"} ${Format.zoom(lockZoom)}", locked, { onLock(!locked) })
        }
        if (lockZoom == null || !locked) {
            val match = live.reading?.takeIf { it.found }?.let { (zoom / it.scale).toFloat() }
            if (match != null) {
                Chip("Match ${Format.zoom(match)}", abs(zoom / match - 1f) < AT_MATCH, {
                    Journal.i("Match tapped: ${Format.zoom(match)}")
                    Journal.event("camera.match_tap", "sha" to sha.take(12), "from_zoom" to Journal.round2(zoom.toDouble()), "to_zoom" to Journal.round2(match.toDouble()))
                    onZoom(match)
                })
            } else if (lockZoom == null) {
                Lettering("Old zoom not known", style = Type.label)
            }
        }
    }
}

/** Within this of the match zoom, Match shows as on. */
private const val AT_MATCH = 0.015f

@Composable
private fun OldPicture(model: Model, old: ImageBitmap?, peek: Boolean) {
    val picture = old ?: return
    if (peek) {
        Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        return
    }
    when (model.overlay) {
        // The view, the old photo only in the points' squares.
        Overlay.POINTS -> Unit
        Overlay.BLEND -> Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, alpha = model.opacity)
        Overlay.BLINK -> {
            var shown by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) {
                while (true) {
                    delay(BLINK_MS)
                    shown = !shown
                }
            }
            if (shown) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
    }
}

/** The old photo's colour wherever it is compared with the view: its edges, and its squares in Points. */
private val TARGET_COLOUR = Color(0xFF000000 or Palette.EDGE.toLong())

/** The view's: its edges, and where Points finds the old photo's squares in it. */
private val LIVE_COLOUR = Color(0xFF000000 or Palette.LIVE_EDGE.toLong())

private val OLD_INK = ColorFilter.tint(TARGET_COLOUR)
private val LIVE_INK = ColorFilter.tint(LIVE_COLOUR)

/** A touch this far outside either of a point's squares still grabs the point. */
private val GRAB_REACH = 16.dp

/** Between a point's square of the view and the old photo's square beside it. */
private val PAIR_GAP = 6.dp

/** Grey out, over the picture but for the view's squares: the scene shows faintly through it. */
private val GREY = Color(0xFF404040).copy(alpha = 0.9f)

/** A square found within this share of its side from his is on it: one white frame for the two. */
private const val ON_SHARE = 0.1f

/**
 * The old photo's edges in magenta and the view's in green, each a mask of lines at the picture's size, added in a
 * layer of their own, so where they meet they show white. The view's are read only while drawing: a new frame of
 * them redraws this, nothing else.
 */
@Composable
private fun EdgeLines(old: ImageBitmap?, live: State<ImageBitmap?>) {
    Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        val box = IntSize(size.width.roundToInt(), size.height.roundToInt())
        old?.let { drawImage(it, dstSize = box, colorFilter = OLD_INK) }
        live.value?.let { drawImage(it, dstSize = box, colorFilter = LIVE_INK, blendMode = BlendMode.Plus) }
    }
}

/** [point]'s square of the view on a picture of [size], kept inside it. */
private fun squareOn(point: ComparePoint, size: Size): Rect = Points.onScreen(point, size.width, size.height).rect()

private fun ScreenSquare.rect() = Rect(left, top, right, bottom)

/** Where the line from [square]'s centre toward [toward] leaves it. */
private fun edgeToward(square: Rect, toward: Offset): Offset {
    val step = toward - square.center
    val far = max(abs(step.x), abs(step.y))
    return if (far <= square.width / 2) toward else square.center + step * (square.width / 2 / far)
}

/** Where [found] puts a square [side] across on a picture of [size]: centred on it, partly off the picture if it is. */
private fun foundOn(found: SeenPoint, side: Float, size: Size): Rect {
    val x = found.x * size.width
    val y = found.y * size.height
    return Rect(x - side / 2, y - side / 2, x + side / 2, y + side / 2)
}

/**
 * [colour] over the picture: Live view's dimming, and Grey out. In Points, [points] given, not over the
 * view's squares at them or where the view has the old photo's squares now [seen], so those show at full strength
 * beside the old photo's.
 */
@Composable
private fun Veil(colour: Color, points: List<ComparePoint>?, seen: List<SeenPoint?>) {
    Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        drawRect(colour)
        points?.forEachIndexed { k, point ->
            val square = squareOn(point, size)
            drawRect(Color.Black, square.topLeft, square.size, blendMode = BlendMode.Clear)
            seen.getOrNull(k)?.takeIf { it.of == point }?.let {
                val found = foundOn(it, square.width, size)
                drawRect(Color.Black, found.topLeft, found.size, blendMode = BlendMode.Clear)
            }
        }
    }
}

/**
 * Points on the picture: at each of his points the view's square there, framed green, and
 * beside it the old photo's same square, framed magenta, one number for the two, so he sees how alike that part of the
 * scene is now. Where the search finds the old photo's square in the view, a green frame with the same number and a
 * line from it to the view's square at his point, so he sees each part of the scene, and how far apart they lie, move
 * in; once on it, both squares of the point framed white. While Live is held, [old] is null: the view's squares and
 * the search's frames alone. The point he drags is framed thicker.
 */
@Composable
private fun PointBoxes(old: ImageBitmap?, points: List<ComparePoint>, seen: List<SeenPoint?>, dragging: Int?) {
    val measurer = rememberTextMeasurer()
    val numbers = remember(measurer) { List(Points.COUNT) { measurer.measure("${it + 1}", Type.label) } }
    Canvas(Modifier.fillMaxSize()) {
        val views = points.map { squareOn(it, size) }
        val olds = Points.beside(points, size.width, size.height, PAIR_GAP.toPx()).map { it.rect() }
        val found = points.mapIndexed { k, point -> seen.getOrNull(k)?.takeIf { it.of == point }?.let { foundOn(it, views[k].width, size) } }
        val on = views.indices.map { k -> found[k]?.let { (it.center - views[k].center).getDistance() <= ON_SHARE * views[k].width } == true }
        if (old != null) {
            points.forEachIndexed { k, point ->
                val cut = Points.square(point, old.width, old.height)
                val square = olds[k]
                drawImage(
                    old, IntOffset(cut.left, cut.top), IntSize(cut.side, cut.side),
                    IntOffset(square.left.roundToInt(), square.top.roundToInt()), IntSize(square.width.roundToInt(), square.height.roundToInt()),
                )
            }
        }
        for (k in points.indices) {
            val at = found[k]?.takeUnless { on[k] } ?: continue
            // Edge to edge, so the line hides neither square's middle.
            if (!at.overlaps(views[k])) {
                val from = edgeToward(at, views[k].center)
                val to = edgeToward(views[k], at.center)
                drawLine(Color.Black, from, to, 5.dp.toPx(), StrokeCap.Round)
                drawLine(Color.White, from, to, 2.dp.toPx(), StrokeCap.Round)
            }
            squareFrame(at, LIVE_COLOUR, thick = false)
            numberTag(numbers[k], at)
        }
        for (k in points.indices) {
            val thick = k == dragging
            squareFrame(views[k], if (on[k]) Color.White else LIVE_COLOUR, thick)
            if (old == null) {
                numberTag(numbers[k], views[k])
                continue
            }
            val beside = olds[k]
            squareFrame(beside, if (on[k]) Color.White else TARGET_COLOUR, thick)
            numberTag(numbers[k], Rect(min(views[k].left, beside.left), min(views[k].top, beside.top), max(views[k].right, beside.right), max(views[k].bottom, beside.bottom)))
        }
    }
}

/**
 * A square's frame in [colour], edged in black to show on any picture, with a tick at the middle of each side to see
 * where things sit in it.
 */
private fun DrawScope.squareFrame(square: Rect, colour: Color, thick: Boolean) {
    val width = (if (thick) 4 else 2).dp.toPx()
    val tick = 8.dp.toPx()
    val mid = square.center
    val ticks = listOf(
        Offset(mid.x, square.top) to Offset(mid.x, square.top + tick),
        Offset(mid.x, square.bottom) to Offset(mid.x, square.bottom - tick),
        Offset(square.left, mid.y) to Offset(square.left + tick, mid.y),
        Offset(square.right, mid.y) to Offset(square.right - tick, mid.y),
    )
    for ((stroke, ink) in listOf(width + 3.dp.toPx() to Color.Black, width to colour)) {
        drawRect(ink, square.topLeft, square.size, style = Stroke(stroke))
        for ((a, b) in ticks) drawLine(ink, a, b, stroke)
    }
}

/** [number] on black over [square]'s top left corner, or inside it at the top of the picture. */
private fun DrawScope.numberTag(number: TextLayoutResult, square: Rect) {
    val pad = 4.dp.toPx()
    val tag = Size(number.size.width + 2 * pad, number.size.height.toFloat())
    val y = if (square.top >= tag.height) square.top - tag.height else square.top
    drawRect(Color.Black, Offset(square.left, y), tag)
    drawText(number, topLeft = Offset(square.left + pad, y))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(
    model: Model,
    photo: Photo,
    live: LiveMatchState,
    telemetry: CameraTelemetry,
    aspect: Float,
    sameOverZoom: Double?,
    hints: Boolean,
    shutterState: ShutterState,
    autoPending: Boolean,
    problem: String?,
    pointsProblem: String?,
    onTake: () -> Unit,
    onPeek: (Boolean) -> Unit,
    onPeekLive: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val clock by produceState(LocalTime.now()) {
        while (true) {
            delay(CLOCK_MS)
            value = LocalTime.now()
        }
    }
    val walkHeading = model.where.walkHeading
    val walk = walkGuideOf(model.where.location, walkHeading, photo)
    val faceTurn = if (photo.bearing != null && walkHeading != null) Geo.turn(walkHeading, photo.bearing) else null
    val isLocked = live.reading?.found == true
    val photoRetakes = model.retakesOf(photo)
    SideEffect {
        telemetry.onWalkSample(walk, isLocked, faceTurn, SystemClock.elapsedRealtime())
    }
    // What he aims by first, as large as the controls under it leave; no help texts.
    Column(modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            FillColumn(constraints.maxHeight, 6.dp) {
                MatchLine(live)
                ViewGuide(
                    live.reading, aspect, compassTurn(model, photo), sameOverZoom, hints, live.standing,
                    walk, Modifier.layoutId(FILL),
                    onToggleGuide = { mode -> Journal.event("camera.guide_toggle", "sha" to telemetry.shortSha, "mode" to mode) },
                    onForceWalkChanged = { forced ->
                        telemetry.forceWalk = forced
                        telemetry.onWalkSample(walk, isLocked, faceTurn, SystemClock.elapsedRealtime())
                    },
                )
                Taken(photo, clock)
                problem?.let { Text(it, style = Type.label, modifier = Modifier.fillMaxWidth().background(Palette.Skip).padding(6.dp)) }
            }
        }
        // Outside the part that may scroll, so the ways to compare, and the mixes while aiming, are always in sight.
        if (model.overlay == Overlay.POINTS) {
            pointsProblem?.let { Text(it, style = Type.label, modifier = Modifier.fillMaxWidth().background(Palette.Skip).padding(6.dp)) }
        }
        Mixes(model)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val chip = Modifier.height(CHIP_HEIGHT)
            Overlay.entries.forEach { mode -> Chip(mode.label, model.overlay == mode, { model.overlay = mode }, chip, Type.chip, CHIP_PAD) }
            Chip("Edges", model.edges, { model.edges = !model.edges }, chip, Type.chip, CHIP_PAD)
            if (model.overlay == Overlay.POINTS) Chip("Grey out", model.greyRest, { model.greyRest = !model.greyRest }, chip, Type.chip, CHIP_PAD)
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Hold("Target", onPeek)
            Hold("Live", onPeekLive)
            Chip(
                model.autoShutter.label,
                model.autoShutter != AutoShutter.OFF,
                { model.autoShutter = model.autoShutter.next() },
                Modifier.height(HOLD_HEIGHT),
                Type.chip,
                CHIP_PAD,
            )
        }
        val ready = shutterState == ShutterState.READY
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Action("Back", { model.screen = Screen.Browse }, outlined = true)
            photoRetakes.lastOrNull()?.let { latest ->
                Action("Pair", {
                    Journal.event("camera.action", "action" to "pair", "sha" to telemetry.shortSha, "retake_id" to latest.id)
                    model.screen = Screen.Pair(latest.id)
                }, fill = Palette.Rephoto, ink = Color.Black)
            }
            Spacer(Modifier.weight(1f))
            when (shutterState) {
                ShutterState.TAKEN -> Text("Taken", style = Type.label, color = Palette.Done)
                ShutterState.CAPTURING -> Text("Taking", style = Type.label)
                ShutterState.READY -> Unit
            }
            Box(
                Modifier
                    .size(SHUTTER)
                    .clip(CircleShape)
                    .background(
                        when (shutterState) {
                            ShutterState.READY -> Color.White
                            ShutterState.CAPTURING -> Palette.Accent
                            ShutterState.TAKEN -> Palette.Done
                        },
                    )
                    .border(
                        5.dp,
                        if (shutterState == ShutterState.TAKEN || autoPending) Palette.Done else Palette.Accent,
                        CircleShape,
                    )
                    .clickable(enabled = ready, onClick = onTake),
            )
        }
    }
}

private val SHUTTER = 76.dp
private val HOLD_HEIGHT = 38.dp
private val CHIP_HEIGHT = 32.dp
/** Narrow enough that all five ways to compare fit one line sideways. */
private val CHIP_PAD = 8.dp

/** Live view dims the view under what is laid over it: the old photo in Blend and Blink, and the edges. Points alone
 * has Grey out. */
private fun dimsLive(model: Model) = model.overlay != Overlay.POINTS || model.edges

/** The child of [FillColumn] that gets the height the others leave. */
private const val FILL = "fill"

/**
 * [content] in a column [room] pixels high, [gap] apart: the child marked [FILL] gets the height the others leave, at
 * least what it needs, and the column scrolls when even that does not fit.
 */
@Composable
private fun FillColumn(room: Int, gap: Dp, content: @Composable () -> Unit) {
    Layout(content, Modifier.verticalScroll(rememberScrollState())) { measurables, constraints ->
        val width = constraints.maxWidth
        val space = gap.roundToPx()
        val rows = arrayOfNulls<Placeable>(measurables.size)
        measurables.forEachIndexed { k, it -> if (it.layoutId != FILL) rows[k] = it.measure(Constraints(maxWidth = width)) }
        val used = rows.sumOf { it?.height ?: 0 } + space * (measurables.size - 1)
        measurables.forEachIndexed { k, it ->
            if (it.layoutId == FILL) {
                val height = max(room - used, it.minIntrinsicHeight(width))
                rows[k] = it.measure(Constraints(width, width, height, height))
            }
        }
        val placed = rows.map { it!! }
        layout(width, placed.sumOf { it.height } + space * (placed.size - 1).coerceAtLeast(0)) {
            var y = 0
            for (row in placed) {
                row.place(0, y)
                y += row.height + space
            }
        }
    }
}

/** When the old photo was taken and the time of day now against then, small, on one line where it fits. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Taken(photo: Photo, clock: LocalTime) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val then = photo.takenAt.toLocalTime()
        // A historic photo's holder gives a date at most, so no time of day to match.
        if (photo.historic) {
            Field("Taken", photo.dateWords, valueStyle = Type.body, labelStyle = Type.smallLabel)
        } else {
            Field("Taken", "${Format.date(photo.day)} ${Format.clock(then)}", valueStyle = Type.body, labelStyle = Type.smallLabel)
            Field("Time of day", Format.timeOfDay(then, clock), valueStyle = Type.body, labelStyle = Type.smallLabel)
        }
    }
}

/**
 * Blend's Old photo, and Live view where it dims the view, on one line where both fit. Chosen by width, not a
 * FlowRow: its weighted items are asked for intrinsic sizes, which the slider's BoxWithConstraints cannot give.
 */
@Composable
private fun Mixes(model: Model) {
    val blend = model.overlay == Overlay.BLEND
    val dims = dimsLive(model)
    if (!blend && !dims) return
    @Composable
    fun Each(modifier: Modifier) {
        if (blend) MixSlider("Old photo", model.opacity, modifier) { model.opacity = it }
        if (dims) MixSlider("Live view", model.liveOpacity, modifier) { model.liveOpacity = it }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= MIX_LEAST * 2 + MIX_GAP) Row(horizontalArrangement = Arrangement.spacedBy(MIX_GAP)) { Each(Modifier.weight(1f)) }
        else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Each(Modifier) }
    }
}

/** Narrower than this, a mix goes under the other. */
private val MIX_LEAST = 190.dp
private val MIX_GAP = 12.dp

/** A mix from 0 to 100%: its name and value, then the slider beside them on the same line. */
@Composable
private fun MixSlider(label: String, value: Float, modifier: Modifier = Modifier, onChange: (Float) -> Unit) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            Text(label, style = Type.label, maxLines = 1)
            Text(Format.percent(value.toDouble()), style = Type.value, maxLines = 1)
        }
        NotchedSlider(value, onChange, OPACITY_NOTCHES, OPACITY_LABELS, Modifier.weight(1f))
    }
}

/** The turn by compass to the old photo's bearing, until the picture itself shows the way; null without either. */
private fun compassTurn(model: Model, photo: Photo): String? {
    val bearing = photo.bearing ?: return null
    val heading = model.where.walkHeading ?: return null
    val turn = Geo.turn(heading, bearing)
    val label = if (abs(turn) < FACING_DEG) "facing it" else "${abs(turn).roundToInt()}\u00B0 ${if (turn > 0) "right" else "left"}"
    return if (model.where.compassUncalibrated) "$label (compass weak)" else label
}

@Composable
private fun Hold(text: String, onHold: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val hold by rememberUpdatedState(onHold)
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier
            .height(HOLD_HEIGHT)
            .widthIn(min = 60.dp)
            .clip(shape)
            .border(2.dp, Color.White, shape)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        hold(true)
                        try {
                            tryAwaitRelease()
                        } finally {
                            hold(false)
                        }
                    },
                )
            }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.chip, textAlign = TextAlign.Center, maxLines = 1)
    }
}

/** The main lens at 1x: its sensor area that makes pictures, and its focal length. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal fun lensOf(camera: Camera): Sight.Lens? {
    val info = Camera2CameraInfo.from(camera.cameraInfo)
    val physical = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
    val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
    val pixels = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    val active = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    val sx = if (pixels != null && active != null && pixels.width > 0) active.width().toDouble() / pixels.width else 1.0
    val sy = if (pixels != null && active != null && pixels.height > 0) active.height().toDouble() / pixels.height else 1.0
    return Sight.Lens(physical.width * sx, physical.height * sy, focal.toDouble()).also { Journal.i("1x lens: $it") }
}
