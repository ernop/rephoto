package local.rephoto

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.Surface
import androidx.activity.compose.LocalActivity
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The controls beside or below the picture get at least this; the picture gets the rest, at 4:3. */
private val NEW_SPOT_PANEL = 240.dp

/** Within this of level, the level line shows green. */
private const val LEVEL_DEG = 1.0

/** The zooms a tap away: the ultrawide, the main lens and its 2x crop, as the phone's own camera offers. */
private val ZOOMS = listOf(0.5f, 1f, 2f)

/** How sure his place is, read again this often: it improves as he holds still. */
private const val SPOT_MS = 1_000L

/**
 * The camera for a new spot: a photo of a place to retake later, at the largest size the camera gives
 * apps, in whichever way he holds the phone. It is starred and on the map once saved, and the camera stays open for
 * another. While he aims it shows how sure his place is, which way he faces, how far up or down, and a level line, so
 * the shot is easy to repeat; each goes with the photo.
 */
@Composable
fun NewSpotScreen(model: Model) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val allowed = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    var camera by remember { mutableStateOf<Camera?>(null) }
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var lens by remember { mutableStateOf<Sight.Lens?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var zoomMin by remember { mutableFloatStateOf(1f) }
    var zoomMax by remember { mutableFloatStateOf(1f) }
    var asked by remember { mutableFloatStateOf(1f) }
    var shutterState by remember { mutableStateOf(ShutterState.READY) }
    var flashTick by remember { mutableIntStateOf(0) }
    var takenBanner by remember { mutableStateOf(false) }
    LaunchedEffect(flashTick) {
        if (flashTick <= 0) return@LaunchedEffect
        takenBanner = true
        delay(900L)
        takenBanner = false
    }
    var problem by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf<List<Base>>(emptyList()) }
    var rotation by remember { mutableIntStateOf(view.display?.rotation ?: Surface.ROTATION_0) }
    val latestSaved by rememberUpdatedState(saved)
    DisposableEffect(Unit) {
        val opened = SystemClock.elapsedRealtime()
        val fix = model.where.location
        Journal.event(
            "new_spot.open",
            "has_gps" to (fix != null),
            "acc_m" to fix?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
            "allowed" to allowed,
        )
        onDispose {
            Journal.event(
                "new_spot.close",
                "dwell_ms" to (SystemClock.elapsedRealtime() - opened),
                "shots_saved" to latestSaved.size,
            )
        }
    }

    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // A half turn, from one landscape to the other, changes no configuration and leaves the box as it was, so only
    // the display tells of it; bound for the old rotation, the picture and the photo would be upside down.
    DisposableEffect(view) {
        val displays = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(displayId: Int) {
                view.display?.takeIf { it.displayId == displayId }?.let { rotation = it.rotation }
            }

            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit
        }
        displays.registerDisplayListener(listener, null)
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    val leave = {
        saved.lastOrNull()?.takeIf { it.lat != null }?.let { model.pick(it.sha256, "new_spot") }
        model.screen = Screen.Browse
    }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) {
        val wide = constraints.maxWidth > constraints.maxHeight
        val density = LocalDensity.current
        val box = pictureSize(
            constraints.maxWidth, constraints.maxHeight, if (wide) 4f / 3f else 3f / 4f,
            with(density) { NEW_SPOT_PANEL.roundToPx() },
        )
        val boxW = box.width
        val boxH = box.height

        DisposableEffect(owner, boxW, boxH, allowed, rotation) {
            if (!allowed) return@DisposableEffect onDispose { }
            val fourThree = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            val preview = Preview.Builder()
                .setTargetRotation(rotation)
                .setResolutionSelector(fourThree.build())
                .build()
                .apply { setSurfaceProvider { request = it } }
            // Full 4:3 sensor resolution with fast capture.
            val shot = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetRotation(rotation)
                .setJpegQuality(95)
                .setResolutionSelector(fourThree.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build())
                .build()
            val group = UseCaseGroup.Builder()
                .setViewPort(ViewPort.Builder(Rational(boxW, boxH), rotation).setScaleType(ViewPort.FILL_CENTER).build())
                .addUseCase(preview)
                .addUseCase(shot)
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
                provider?.unbind(preview, shot)
                camera = null
                capture = null
                request = null
            }
        }

        DisposableEffect(camera, owner) {
            val bound = camera ?: return@DisposableEffect onDispose { }
            val state = bound.cameraInfo.zoomState
            val observer = Observer<ZoomState> {
                zoom = it.zoomRatio
                zoomMin = it.minZoomRatio
                zoomMax = it.maxZoomRatio
            }
            state.observe(owner, observer)
            asked = state.value?.zoomRatio ?: 1f
            onDispose { state.removeObserver(observer) }
        }
        val setZoom: (Float) -> Unit = setZoom@{ ratio ->
            val bound = camera ?: return@setZoom
            asked = ratio.coerceIn(zoomMin, zoomMax)
            bound.cameraControl.setZoomRatio(asked)
        }

        val take: (String) -> Unit = take@{ via ->
            val shot = capture ?: return@take
            if (shutterState != ShutterState.READY) return@take
            shutterState = ShutterState.CAPTURING
            problem = null
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val shutterAt = SystemClock.elapsedRealtime()
            var captureStartMs: Long? = null
            val file = File(context.cacheDir, "spot-${System.currentTimeMillis()}.jpg")
            val spot = model.where.spot()
            val at = placeOf(spot, model.where.location)
            val heading = model.where.heading
            val pitch = model.where.pitch
            val roll = model.where.roll
            val ratio = zoom
            val focal35 = lens?.let { Sight.equivalentFocal(it, boxW.toDouble() / boxH, ratio.toDouble()).roundToInt() }
            Journal.i("new spot shutter at zoom ${Format.zoom(ratio)}")
            Journal.event(
                "new_spot.shutter",
                "via" to via,
                "zoom" to Journal.round2(ratio.toDouble()),
                "focal35" to focal35,
                "has_gps" to (at != null),
                "acc_m" to at?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
                "spot_fixes" to spot?.fixes,
                "spot_s" to spot?.seconds,
                "heading" to heading?.let(Journal::round1),
                "pitch" to pitch?.let(Journal::round1),
                "roll" to roll?.let(Journal::round1),
            )
            val options = ImageCapture.OutputFileOptions.Builder(file)
                .setMetadata(ImageCapture.Metadata().apply { location = at })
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
                                saved = saved + model.keepBase(file, at, spot, heading, pitch, roll, ratio, focal35, captureStartMs, captureMs)
                            } catch (e: Exception) {
                                Journal.w("could not keep the new spot", e)
                                Journal.event("new_spot.fail", "stage" to "keep", "error" to e.javaClass.simpleName)
                                problem = "Could not save the photo: ${e.message}"
                                file.delete()
                            } finally {
                                shutterState = ShutterState.READY
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Journal.w("could not take the new spot", exception)
                        Journal.event("new_spot.fail", "stage" to "capture", "error" to exception.javaClass.simpleName)
                        problem = "Could not take the photo: ${exception.message}"
                        shutterState = ShutterState.READY
                        file.delete()
                    }
                },
            )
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
                        LevelLine(model)
                        ShutterFlash(flashTick)
                        Box(
                            Modifier
                                .fillMaxSize()
                                .pointerInput(camera) {
                                    detectTransformGestures { _, _, scale, _ -> if (scale != 1f) setZoom(asked * scale) }
                                }
                                .pointerInput(camera, request) {
                                    detectTapGestures { tap ->
                                        val control = camera?.cameraControl ?: return@detectTapGestures
                                        val surface = request ?: return@detectTapGestures
                                        val point = with(transformer) { tap.transform() }
                                        val factory = SurfaceOrientedMeteringPointFactory(surface.resolution.width.toFloat(), surface.resolution.height.toFloat())
                                        control.startFocusAndMetering(FocusMeteringAction.Builder(factory.createPoint(point.x, point.y)).build())
                                        Journal.event(
                                            "new_spot.focus",
                                            "x" to Journal.round2(tap.x.toDouble() / max(1, size.width)),
                                            "y" to Journal.round2(tap.y.toDouble() / max(1, size.height)),
                                        )
                                    }
                                },
                        )
                        Row(
                            Modifier.align(Alignment.BottomStart).padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(Format.zoom(zoom), style = Type.head, modifier = Modifier.background(Color.Black).padding(horizontal = 8.dp, vertical = 2.dp))
                            ZOOMS.filter { it in zoomMin..zoomMax }.forEach { ratio ->
                                Chip(Format.zoom(ratio), abs(zoom - ratio) < 0.05f, {
                                    Journal.event("new_spot.zoom", "via" to "chip", "zoom" to Journal.round2(ratio.toDouble()))
                                    setZoom(ratio)
                                }, style = Type.chip)
                            }
                        }
                        if (!allowed) {
                            Text("No camera permission", style = Type.head, modifier = Modifier.align(Alignment.Center).padding(12.dp))
                        }
                    }
                }
            },
            panel = { area -> SpotPanel(model, saved, shutterState, takenBanner, problem, onTake = { take("button") }, onBack = leave, modifier = area) }
        )
    }
}

/**
 * Where the photo is placed: his steady fixes averaged, timed now, with the altitude of the latest fix; else the
 * latest fix as it is, which may be the phone network's; null without either.
 */
private fun placeOf(spot: Spot?, latest: Location?): Location? {
    if (spot == null) return latest
    return Location(LocationManager.GPS_PROVIDER).apply {
        latitude = spot.lat
        longitude = spot.lng
        accuracy = spot.accuracy
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        latest?.takeIf { it.hasAltitude() }?.let { fix ->
            altitude = fix.altitude
            if (fix.hasVerticalAccuracy()) verticalAccuracyMeters = fix.verticalAccuracyMeters
            if (fix.hasMslAltitude()) mslAltitudeMeters = fix.mslAltitudeMeters
        }
    }
}

/** What [LevelLine] shows for a phone rolled [rollDeg] clockwise: whether level, which way to rotate, and degrees off. */
internal data class LevelCue(
    val level: Boolean,
    /** True when the user should rotate the phone counter-clockwise (right side up); false for clockwise (left side up). */
    val rotateCcw: Boolean,
    val degrees: Double,
    /** Signed arc sweep in Compose screen degrees (+ CW, - CCW) proportional to tilt, 0 when level. */
    val sweepDeg: Float,
)

internal fun levelCue(rollDeg: Double): LevelCue {
    val deg = abs(rollDeg)
    if (deg < LEVEL_DEG) return LevelCue(level = true, rotateCcw = false, degrees = deg, sweepDeg = 0f)
    val ccw = rollDeg > 0.0
    val mag = (14.0 + deg * 1.1).coerceIn(14.0, 52.0).toFloat()
    return LevelCue(level = false, rotateCcw = ccw, degrees = deg, sweepDeg = if (ccw) -mag else mag)
}

/**
 * An artificial horizon across the picture's middle: fixed horizontal wing ticks at both sides, a
 * central horizon bar that stays level with the world, and when off-level by [LEVEL_DEG] or more, curved yellow
 * rotation arrows on both ends pointing the exact direction and extent to turn the phone plus a crisp degree readout
 * pill above center. All elements turn green once within [LEVEL_DEG] of level. None with the phone flat. Reads the
 * roll only while drawing, so only it redraws.
 */
@Composable
private fun LevelLine(model: Model) {
    val measurer = rememberTextMeasurer()
    Canvas(Modifier.fillMaxSize()) {
        val roll = model.where.roll ?: return@Canvas
        val cue = levelCue(roll)
        val half = size.minDimension * 0.24f
        val gap = 10.dp.toPx()
        val wing = 20.dp.toPx()
        val arcR = half + gap + wing * 0.5f
        val centre = Offset(size.width / 2, size.height / 2)
        val barColour = if (cue.level) Palette.Done else Color.White

        // Fixed horizontal reference wings on left and right of the horizon bar.
        val leftStart = Offset(centre.x - half - gap - wing, centre.y)
        val leftEnd = Offset(centre.x - half - gap, centre.y)
        val rightStart = Offset(centre.x + half + gap, centre.y)
        val rightEnd = Offset(centre.x + half + gap + wing, centre.y)
        for ((stroke, ink) in listOf(5.dp.toPx() to Color.Black, 2.dp.toPx() to barColour)) {
            drawLine(ink, leftStart, leftEnd, stroke, StrokeCap.Round)
            drawLine(ink, rightStart, rightEnd, stroke, StrokeCap.Round)
        }

        // Rotating world-horizon bar.
        rotate(-roll.toFloat(), centre) {
            drawLine(Color.Black, centre - Offset(half, 0f), centre + Offset(half, 0f), 5.5.dp.toPx(), StrokeCap.Round)
            drawLine(barColour, centre - Offset(half, 0f), centre + Offset(half, 0f), 2.5.dp.toPx(), StrokeCap.Round)
        }
        drawCircle(Color.Black, 4.5.dp.toPx(), centre)
        drawCircle(barColour, 2.5.dp.toPx(), centre)

        // Curved directional rotation arrows on both sides when off-level: point which way to rotate the phone, sized to tilt.
        if (!cue.level) {
            val arcTopLeft = Offset(centre.x - arcR, centre.y - arcR)
            val arcSize = Size(arcR * 2f, arcR * 2f)
            val sign = if (cue.rotateCcw) -1.0 else 1.0
            val head = 10.dp.toPx()
            val wingAngle = Math.toRadians(148.0)
            for (startDeg in listOf(0f, 180f)) {
                val endRad = Math.toRadians((startDeg + cue.sweepDeg).toDouble())
                val tip = Offset(
                    centre.x + (arcR * cos(endRad)).toFloat(),
                    centre.y + (arcR * sin(endRad)).toFloat(),
                )
                val tx = (-sign * sin(endRad)).toFloat()
                val ty = (sign * cos(endRad)).toFloat()
                val wingEnds = listOf(-1.0, 1.0).map { side ->
                    val c = cos(side * wingAngle).toFloat()
                    val s = sin(side * wingAngle).toFloat()
                    Offset(tip.x + head * (tx * c - ty * s), tip.y + head * (tx * s + ty * c))
                }
                for ((stroke, ink) in listOf(6.dp.toPx() to Color.Black, 3.dp.toPx() to Palette.Todo)) {
                    drawArc(ink, startDeg, cue.sweepDeg, false, arcTopLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
                    for (end in wingEnds) drawLine(ink, tip, end, stroke, StrokeCap.Round)
                }
            }
        }

        // Crisp numeric tilt badge above the bar.
        val accent = if (cue.level) Palette.Done else Palette.Todo
        val text = if (cue.level) "0\u00B0" else Format.degrees(cue.degrees)
        val measured = measurer.measure(text, Type.label.copy(color = accent))
        val padH = 8.dp.toPx()
        val padV = 2.dp.toPx()
        val pillW = measured.size.width + 2f * padH
        val pillH = measured.size.height + 2f * padV
        val pillTopLeft = Offset(centre.x - pillW / 2f, centre.y - 24.dp.toPx() - pillH)
        val radius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
        drawRoundRect(Color.Black, pillTopLeft, Size(pillW, pillH), radius)
        drawRoundRect(accent, pillTopLeft, Size(pillW, pillH), radius, style = Stroke(1.5.dp.toPx()))
        drawText(measured, topLeft = Offset(pillTopLeft.x + padH, pillTopLeft.y + padV))
    }
}

/** What goes with the photo, as he aims: his place and how sure, which way he faces, up or down, and the level. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpotPanel(
    model: Model,
    saved: List<Base>,
    shutterState: ShutterState,
    takenBanner: Boolean,
    problem: String?,
    onTake: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val spot by produceState(model.where.spot()) {
        while (true) {
            delay(SPOT_MS)
            value = model.where.spot()
        }
    }
    Column(modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("New spot", style = Type.head)
            Field("Place", spot?.let { "\u00B1${Format.distance(it.accuracy.toDouble())}" } ?: "no GPS fix", valueStyle = Type.big)
            spot?.let { Text("${it.fixes} fixes over ${Format.seconds(it.seconds)}; hold still and it gets surer", style = Type.body) }
            Attitude(model)
            if (saved.isNotEmpty()) {
                Field("Saved", "${saved.size}", valueStyle = Type.big)
                val last = saved.last()
                Text(
                    if (last.lat != null) "${last.id}: starred, on the map" else "${last.id}: starred, but without a GPS fix it is not on the map",
                    style = Type.body,
                )
            }
            problem?.let { Text(it, style = Type.label, modifier = Modifier.fillMaxWidth().background(Palette.Skip).padding(6.dp)) }
        }
        val ready = shutterState == ShutterState.READY
        val showTaken = shutterState == ShutterState.TAKEN || takenBanner
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Action(if (saved.isEmpty()) "Back" else "Done", onBack, outlined = true)
            Spacer(Modifier.weight(1f))
            if (showTaken) Text("Taken", style = Type.label, color = Palette.Done)
            else if (shutterState == ShutterState.CAPTURING) Text("Taking", style = Type.label)
            Box(
                Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(
                        when (shutterState) {
                            ShutterState.READY -> Color.White
                            ShutterState.CAPTURING -> Palette.Accent
                            ShutterState.TAKEN -> Palette.Done
                        },
                    )
                    .border(5.dp, if (showTaken) Palette.Done else Palette.Favorite, CircleShape)
                    .clickable(enabled = ready, onClick = onTake),
            )
        }
    }
}

/** Which way he faces, how far up or down, and how far turned from level; on its own, as it follows every sensor reading. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Attitude(model: Model) {
    val heading = model.where.heading
    val pitch = model.where.pitch
    val roll = model.where.roll
    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Field("Facing", heading?.let { "${it.roundToInt() % 360}\u00B0 ${Format.compass(it)}" } ?: "no compass")
        Field("Tilt", pitch?.let { "${Format.degrees(abs(it))} ${if (it >= 0) "up" else "down"}" } ?: "-")
        Field("Roll", roll?.let { if (abs(it) < LEVEL_DEG) "level" else "${Format.degrees(abs(it))} ${if (it > 0) "cw" else "ccw"}" } ?: "-")
    }
}
