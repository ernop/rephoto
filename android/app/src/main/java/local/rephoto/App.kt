package local.rephoto

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private val PERMISSIONS = arrayOf(
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
)

@Composable
fun App(model: Model) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        Journal.event("app.permissions", "granted" to results.filterValues { it }.keys.sorted(), "denied" to results.filterValues { !it }.keys.sorted())
        model.where.stop()
        model.where.start()
    }
    LaunchedEffect(Unit) {
        val missing = PERMISSIONS.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ask.launch(missing.toTypedArray())
        model.ensureLoaded()
    }
    val fgStarted = remember { mutableLongStateOf(0L) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    model.fgSeq += 1
                    fgStarted.longValue = SystemClock.elapsedRealtime()
                    val fix = model.where.location
                    Journal.event(
                        "app.foreground",
                        "fg" to model.fgSeq,
                        "screen" to model.screenTag(model.screen),
                        "photos" to model.photos.size,
                        "has_gps" to (fix != null),
                        "acc_m" to fix?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
                        "mem_mb" to Journal.memMb(),
                    )
                    model.where.start()
                    model.watch(true)
                }
                Lifecycle.Event.ON_STOP -> {
                    val dwell = if (fgStarted.longValue > 0L) SystemClock.elapsedRealtime() - fgStarted.longValue else null
                    Journal.event(
                        "app.background",
                        "fg" to model.fgSeq,
                        "dwell_ms" to dwell,
                        "screen" to model.screenTag(model.screen),
                        "mem_mb" to Journal.memMb(),
                    )
                    model.where.stop()
                    model.watch(false)
                    model.saveTrail()
                    model.saveCacheIndex()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    BackHandler(enabled = model.screen != Screen.Browse) {
        Journal.event("nav.back", "from" to model.screenTag(model.screen))
        model.screen = Screen.Browse
    }
    val activity = LocalActivity.current
    val orientation = when (val screen = model.screen) {
        Screen.Browse, Screen.NewSpot -> null
        is Screen.Camera -> model.bySha[screen.sha]
        is Screen.Pair -> model.retakes.firstOrNull { it.id == screen.retakeId }?.let { model.bySha[it.old] }
    }.let { photo ->
        when {
            photo == null -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            photo.landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }
    LaunchedEffect(activity, orientation) { activity?.requestedOrientation = orientation }

    MaterialTheme(colorScheme = darkColorScheme(background = Color.Black, surface = Color.Black, onSurface = Color.White)) {
        CompositionLocalProvider(LocalContentColor provides Color.White, LocalTextStyle provides Type.body) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                when (val screen = model.screen) {
                    Screen.Browse -> Browse(model)
                    is Screen.Camera -> {
                        val photo = model.bySha[screen.sha]
                        if (photo != null) CameraScreen(model, photo) else LaunchedEffect(screen) { model.screen = Screen.Browse }
                    }
                    is Screen.Pair -> {
                        val retake = model.retakes.firstOrNull { it.id == screen.retakeId }
                        val photo = retake?.let { model.bySha[it.old] }
                        if (retake != null && photo != null) PairScreen(model, retake, photo) else LaunchedEffect(screen) { model.screen = Screen.Browse }
                    }
                    Screen.NewSpot -> NewSpotScreen(model)
                }
            }
        }
    }
}
