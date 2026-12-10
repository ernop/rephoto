package local.rephoto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** How the phone is held: upright, sideways, or flat with the camera looking up or down. */
enum class Held { UPRIGHT, SIDEWAYS, FLAT }

/** Pure orientation computed from Android's ENU rotation matrix and display rotation. */
internal data class DeviceOrientation(
    /** True heading the back camera (-Z) looks along, degrees; null only when camera points almost straight up/down. */
    val cameraHeading: Double?,
    /** Singularity-free true heading for walking/guiding, degrees; follows back camera upright and screen-top flat. */
    val walkHeading: Double,
    val pitch: Double,
    val roll: Double?,
    val held: Held,
)

/**
 * Remaps Android's device-to-world ENU rotation matrix [r] (3x3 row-major) into the current screen frame
 * (+X screen right, +Y screen top, +Z out of screen) for [displayRotation] (`Surface.ROTATION_*`).
 */
internal fun screenRotationMatrix(r: FloatArray, displayRotation: Int): FloatArray {
    // Columns of r are device +x, +y, +z in world (East, North, Up).
    return when (displayRotation) {
        Surface.ROTATION_90 -> floatArrayOf(
            -r[1], r[0], r[2],
            -r[4], r[3], r[5],
            -r[7], r[6], r[8],
        )
        Surface.ROTATION_180 -> floatArrayOf(
            -r[0], -r[1], r[2],
            -r[3], -r[4], r[5],
            -r[6], -r[7], r[8],
        )
        Surface.ROTATION_270 -> floatArrayOf(
            r[1], -r[0], r[2],
            r[4], -r[3], r[5],
            r[7], -r[6], r[8],
        )
        else -> r.copyOf()
    }
}

/**
 * Computes camera heading, singularity-free walking heading, pitch, roll and [Held] from Android's rotation matrix
 * [deviceMatrix] (3x3 row-major, device axes to East/North/Up), [displayRotation] (`Surface.ROTATION_*`), and
 * magnetic [declinationDeg] (degrees east of true north).
 *
 * For [DeviceOrientation.walkHeading], blends the back camera horizontal projection `cam = (-s[2], -s[5])` with
 * `topFwd = (-s[3], s[0])` (90 degrees CCW from screen-right projected onto the horizon, equal to `Up x screenRight`).
 * Because `|cam|^2 + |topFwd|^2 = 1 + s[7]^2 >= 1` for every 3D rotation, this has no gimbal-lock singularity when
 * tilting from upright to flat, past flat, looking steeply upward, or holding a locked-landscape screen upright.
 */
internal fun orientationFromMatrix(
    deviceMatrix: FloatArray,
    displayRotation: Int,
    declinationDeg: Double,
): DeviceOrientation {
    val east = -deviceMatrix[2].toDouble()
    val north = -deviceMatrix[5].toDouble()
    val up = -deviceMatrix[8].toDouble()
    val flat = abs(up) > CAMERA_FLAT
    val (lookUp, turned) = attitude(deviceMatrix[6].toDouble(), deviceMatrix[7].toDouble(), deviceMatrix[8].toDouble())
    val held = when {
        abs(up) > HELD_FLAT -> Held.FLAT
        abs(deviceMatrix[7]) > abs(deviceMatrix[6]) -> Held.UPRIGHT
        else -> Held.SIDEWAYS
    }
    val declRad = Math.toRadians(declinationDeg)
    val cameraHeading = if (flat) {
        null
    } else {
        (Math.toDegrees(atan2(east, north) + declRad) + 360.0) % 360.0
    }

    val s = screenRotationMatrix(deviceMatrix, displayRotation)
    val camE = -s[2].toDouble()
    val camN = -s[5].toDouble()
    val topE = -s[3].toDouble()
    val topN = s[0].toDouble()
    val camLen = hypot(camE, camN)
    val topLen = hypot(topE, topN)
    val s7 = s[7].toDouble()
    val s8 = s[8].toDouble()
    val (fwdE, fwdN) = if (s8 > 0.3 && s7 < 0.0 && topLen > 0.2) {
        // Screen tilted slightly past horizontal while facing upward: keep top-of-screen forward with no 180-deg flip.
        (topE / topLen) to (topN / topLen)
    } else {
        val uCamE = if (camLen > 1e-6) camE / camLen else 0.0
        val uCamN = if (camLen > 1e-6) camN / camLen else 0.0
        val uTopE = if (topLen > 1e-6) topE / topLen else 0.0
        val uTopN = if (topLen > 1e-6) topN / topLen else 0.0
        if ((uCamE * uTopE + uCamN * uTopN) < 0.0 && camLen > topLen) {
            uCamE to uCamN
        } else {
            val wTop = (s8 * s8) * topLen
            val wCam = (1.0 - s8 * s8) * camLen
            (wCam * uCamE + wTop * uTopE) to (wCam * uCamN + wTop * uTopN)
        }
    }
    val walkHeading = (Math.toDegrees(atan2(fwdE, fwdN) + declRad) + 360.0) % 360.0
    return DeviceOrientation(
        cameraHeading = cameraHeading,
        walkHeading = walkHeading,
        pitch = lookUp,
        roll = if (abs(up) > HELD_FLAT) null else turned,
        held = held,
    )
}

private const val HELD_FLAT = 0.9
private const val CAMERA_FLAT = 0.98

/**
 * Where the phone is and which way its back camera looks, while the app is open: GPS and network fixes from the
 * platform's LocationManager, and the rotation vector sensor turned to true north. [heard] hears each GPS fix: where,
 * and how sure, m.
 */
class Where(private val context: Context, private val heard: (Double, Double, Float) -> Unit) : LocationListener, SensorEventListener {
    var location by mutableStateOf<Location?>(null)
        private set

    /** The true compass heading the back camera looks along, degrees; null without a fix or looking straight up/down. */
    var heading by mutableStateOf<Double?>(null)
        private set

    /**
     * Singularity-free true heading for walking and guiding, degrees; follows the back camera when upright and
     * smoothly transitions to top-of-screen forward when tilted or held flat. Null only before a location fix gives
     * magnetic declination.
     */
    var walkHeading by mutableStateOf<Double?>(null)
        private set

    /** True when the magnetometer/rotation sensor reports low or unreliable accuracy (nearby metal or uncalibrated). */
    var compassUncalibrated by mutableStateOf(false)
        private set

    var held by mutableStateOf(Held.FLAT)
        private set

    /** Degrees the back camera looks above the horizon, and the phone is turned clockwise from level ([attitude]). */
    var pitch by mutableStateOf<Double?>(null)
        private set
    var roll by mutableStateOf<Double?>(null)
        private set

    /** The GPS's own fixes of the last [RECENT_MS], oldest first, each kept whether or not it became [location]. */
    private val recent = ArrayDeque<GpsFix>()

    /** Where he stands, his steady fixes of the last [STEADY_MS] averaged ([steady]); null without one. */
    fun spot(): Spot? {
        val now = SystemClock.elapsedRealtime()
        return steady(recent.filter { now - it.atMs <= STEADY_MS })
    }

    private val locations = context.getSystemService(LocationManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val matrix = FloatArray(9)
    private var declination = 0f
    private var declinationFor: Location? = null
    private var smoothX = 0.0
    private var smoothY = 0.0
    private var walkSmoothX = 0.0
    private var walkSmoothY = 0.0
    private var listening = false
    private var sensing = false

    fun start() {
        if (!listening && allowed()) {
            for (provider in PROVIDERS) {
                if (!locations.allProviders.contains(provider)) continue
                try {
                    locations.getLastKnownLocation(provider)?.let(::offer)
                    locations.requestLocationUpdates(provider, 1_000L, 0f, this, Looper.getMainLooper())
                    listening = true
                } catch (_: SecurityException) {
                }
            }
        }
        if (!sensing) {
            sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
                sensing = sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    fun stop() {
        locations.removeUpdates(this)
        sensors.unregisterListener(this)
        listening = false
        sensing = false
    }

    private fun allowed() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onLocationChanged(fix: Location) {
        if (fix.provider == LocationManager.GPS_PROVIDER && fix.hasAccuracy()) {
            val at = fix.elapsedRealtimeNanos / 1_000_000
            recent.addLast(GpsFix(fix.latitude, fix.longitude, fix.accuracy, at, fix.takeIf { it.hasSpeed() }?.speed))
            while (recent.isNotEmpty() && at - recent.first().atMs > RECENT_MS) recent.removeFirst()
            heard(fix.latitude, fix.longitude, fix.accuracy)
        }
        offer(fix)
    }

    private fun offer(fix: Location) {
        val current = location
        if (current == null || better(fix, current)) location = fix
    }

    /** A newer fix wins unless it is much less accurate and the current one is still fresh. */
    private fun better(fix: Location, current: Location): Boolean {
        val age = fix.elapsedRealtimeNanos - current.elapsedRealtimeNanos
        if (age > STALE_NS) return true
        if (age < -STALE_NS) return false
        return fix.accuracy <= current.accuracy || (age > 0 && fix.accuracy <= current.accuracy * 2)
    }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        val fix = location
        if (fix != null && declinationFor?.let { it.distanceTo(fix) < 10_000f } != true) {
            declination = GeomagneticField(fix.latitude.toFloat(), fix.longitude.toFloat(), fix.altitude.toFloat(),
                System.currentTimeMillis()).declination
            declinationFor = fix
        }
        val rotation = displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val oriented = orientationFromMatrix(matrix, rotation, declination.toDouble())
        pitch = oriented.pitch
        roll = oriented.roll
        held = oriented.held
        if (fix == null) {
            heading = null
            walkHeading = null
            return
        }
        val camHeading = oriented.cameraHeading
        if (camHeading == null) {
            heading = null
        } else {
            val angle = Math.toRadians(camHeading)
            val first = heading == null
            smoothX = if (first) cos(angle) else smoothX * (1 - SMOOTH) + cos(angle) * SMOOTH
            smoothY = if (first) sin(angle) else smoothY * (1 - SMOOTH) + sin(angle) * SMOOTH
            heading = (Math.toDegrees(atan2(smoothY, smoothX)) + 360) % 360
        }
        val walkAngle = Math.toRadians(oriented.walkHeading)
        val walkFirst = walkHeading == null
        walkSmoothX = if (walkFirst) cos(walkAngle) else walkSmoothX * (1 - SMOOTH) + cos(walkAngle) * SMOOTH
        walkSmoothY = if (walkFirst) sin(walkAngle) else walkSmoothY * (1 - SMOOTH) + sin(walkAngle) * SMOOTH
        walkHeading = (Math.toDegrees(atan2(walkSmoothY, walkSmoothX)) + 360) % 360
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        compassUncalibrated = accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE ||
            accuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW
    }

    private companion object {
        val PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        const val STALE_NS = 10_000_000_000L
        const val RECENT_MS = 2 * STEADY_MS
        const val SMOOTH = 0.25
    }
}
