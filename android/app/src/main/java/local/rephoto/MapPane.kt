package local.rephoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.DisplayMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Point

/** Photos this close on screen, in dp, group into a cluster, up to [CLUSTER_MAX_ZOOM]. */
private const val CLUSTER_RADIUS = 20

/** The last zoom at which photos group; from the next, every photo is a dot of its own. */
private const val CLUSTER_MAX_ZOOM = 15

/** How long the map takes to ease to a new place or zoom, ms. */
private const val EASE_MS = 300

/** A move further than this, in screens, jumps rather than eases, so OpenStreetMap is asked for no tiles on the way. */
private const val EASE_SCREENS = 2f

/** Small single-dot removals (Never / Star) hide immediately via layer filter and coalesce disk rewrites over this window. */
private const val DOTS_REWRITE_DEBOUNCE_MS = 5_000L

/** Map camera moves smaller than this (m) do not trigger a thumbnail re-sort. */
private const val MAP_CENTER_EPSILON_M = 1.0

/** Maximum hidden SHAs held in a live MapLibre filter before forcing an immediate GeoJSON rewrite. */
internal const val DOTS_FILTER_MAX = 64

internal enum class DotsAction { CLEAR, REUSE, FILTER_THEN_REWRITE, REWRITE }

internal data class DotsPlan(val action: DotsAction, val hidden: Set<String> = emptySet())

/** Decides how [Maps.PHOTOS] should update from [cachedShas] to [currentShas]. */
internal fun planDotsUpdate(
    currentShas: Set<String>,
    cachedShas: Set<String>,
    hasFile: Boolean,
    maxFilter: Int = DOTS_FILTER_MAX,
): DotsPlan {
    if (currentShas.isEmpty()) return DotsPlan(DotsAction.CLEAR)
    if (hasFile && currentShas.size == cachedShas.size && currentShas == cachedShas) {
        return DotsPlan(DotsAction.REUSE)
    }
    if (hasFile && currentShas.size < cachedShas.size && (cachedShas.size - currentShas.size) <= maxFilter &&
        currentShas.all { it in cachedShas }
    ) {
        val hidden = cachedShas.filterTo(HashSet()) { it !in currentShas }
        return DotsPlan(DotsAction.FILTER_THEN_REWRITE, hidden)
    }
    return DotsPlan(DotsAction.REWRITE)
}

/**
 * OpenStreetMap's own tiles, on the terms of its tile policy (operations.osmfoundation.org/policies/tiles/): the
 * address comes in photos.json; requests name the app and its version only; only the tiles on
 * screen are fetched, none ahead (MapLibre's prefetching is off), and MapLibre's cache keeps them as long as the
 * tile servers say and asks again conditionally; the attribution is on the map, always visible.
 */
object Maps {
    val USER_AGENT = "Rephoto/${BuildConfig.VERSION_NAME}"
    const val PHOTOS = "photos"
    const val CLUSTERS = "clusters"
    const val POINTS = "points"
    /**
     * The favorites, each always drawn: in no cluster, over the other photos, by what it is: a star for
     * one of his own, a clock turning back on sepia for a historic photo, a camera on gold for a new spot.
     */
    const val FAVORITES = "favorites"
    /** The rephotos, each always drawn: in no cluster, a larger green dot over the other photos. */
    const val REPHOTOS = "rephotos"
    /** His walk of the last hour, under everything. */
    const val TRAIL = "trail"
    private const val STAR = "star"
    private const val HISTORIC = "historic"
    private const val NEW_SPOT = "new-spot"
    private const val STAR_DP = 26f
    /** A disc's mark, a little smaller than the star, whose points reach further than its body. */
    private const val DISC_DP = 22f
    /** Where the attribution links: OpenStreetMap's sources and the Open Database License. */
    const val COPYRIGHT = "https://www.openstreetmap.org/copyright"
    private const val PICKED = "picked"
    /** How far from its dot the picked photo can have been taken: a ring of its radius. */
    private const val ROUND = "round"
    /** The way between the two fixes that put the picked photo where it is. */
    private const val WAY = "way"
    /** The picked photo's own GPS, where it is put elsewhere. */
    private const val RECORDED = "recorded"
    private const val ME = "me"
    private const val NOTHING = """{"type":"FeatureCollection","features":[]}"""
    private val geoSeq = AtomicInteger()
    private var ready = false

    fun init(context: Context) {
        if (ready) return
        context.cacheDir.listFiles { f ->
            f.name.startsWith("map-photos-") && (f.name.endsWith(".geojson") || f.name.endsWith(".geojson.part"))
        }?.forEach { it.delete() }
        MapLibre.getInstance(context.applicationContext)
        HttpRequestUtil.setOkHttpClient(
            OkHttpClient.Builder()
                .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build()) }
                .build(),
        )
        ready = true
    }

    fun style(tiles: String): String = buildJsonObject {
        put("version", 8)
        putJsonObject("sources") {
            putJsonObject("osm") {
                put("type", "raster")
                putJsonArray("tiles") { add(tiles) }
                put("tileSize", 256)
                put("maxzoom", 19)
            }
        }
        putJsonArray("layers") {
            addJsonObject {
                put("id", "osm")
                put("type", "raster")
                put("source", "osm")
            }
        }
    }.toString()

    fun addLayers(style: Style, density: Float) {
        style.addSource(
            GeoJsonSource(
                PHOTOS, NOTHING,
                GeoJsonOptions().withCluster(true).withClusterMaxZoom(CLUSTER_MAX_ZOOM).withClusterRadius(CLUSTER_RADIUS),
            ),
        )
        style.addSource(GeoJsonSource(FAVORITES, NOTHING))
        style.addSource(GeoJsonSource(REPHOTOS, NOTHING))
        style.addImage(STAR, star(density))
        style.addImage(HISTORIC, disc(density, Glyphs.HISTORY, Palette.Historic, Color.White))
        style.addImage(NEW_SPOT, disc(density, Glyphs.NEW_SPOT, Palette.Favorite, Color.Black))
        style.addSource(GeoJsonSource(PICKED, NOTHING))
        style.addSource(GeoJsonSource(ROUND, NOTHING))
        style.addSource(GeoJsonSource(WAY, NOTHING))
        style.addSource(GeoJsonSource(RECORDED, NOTHING))
        style.addSource(GeoJsonSource(ME, NOTHING))
        style.addSource(GeoJsonSource(TRAIL, NOTHING))
        val paper = Color.White.toArgb()
        val picked = Palette.Picked.toArgb()
        // His walk in his dot's blue, faint, each minute of it fainter than the next (Trail.geoJson).
        style.addLayer(
            LineLayer(TRAIL, TRAIL).withProperties(
                PropertyFactory.lineColor(Palette.Me.toArgb()),
                PropertyFactory.lineWidth(4f),
                PropertyFactory.lineOpacity(Expression.get("o")),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            ),
        )
        // Where the picked photo can have been taken and the way that put it there, under the photos, which show
        // through them.
        style.addLayer(
            FillLayer("$ROUND-fill", ROUND).withProperties(
                PropertyFactory.fillColor(picked),
                PropertyFactory.fillOpacity(0.12f),
            ),
        )
        style.addLayer(
            LineLayer("$ROUND-edge", ROUND).withProperties(
                PropertyFactory.lineColor(picked),
                PropertyFactory.lineWidth(2f),
            ),
        )
        style.addLayer(
            LineLayer(WAY, WAY).withProperties(
                PropertyFactory.lineColor(picked),
                PropertyFactory.lineWidth(3f),
                PropertyFactory.lineDasharray(arrayOf(2f, 1.5f)),
            ),
        )
        // The picked photo's halo, under the photos round it so they still show through it.
        style.addLayer(
            CircleLayer("$PICKED-halo", PICKED).withProperties(
                PropertyFactory.circleRadius(18f),
                PropertyFactory.circleColor(picked),
                PropertyFactory.circleOpacity(0.25f),
            ),
        )
        style.addLayer(
            CircleLayer(CLUSTERS, PHOTOS).withFilter(Expression.has("point_count")).withProperties(
                PropertyFactory.circleColor(Palette.Photo.toArgb()),
                PropertyFactory.circleStrokeColor(paper),
                PropertyFactory.circleStrokeWidth(1.5f),
                PropertyFactory.circleRadius(
                    Expression.step(
                        Expression.get("point_count"), Expression.literal(6f),
                        Expression.stop(10, 8f), Expression.stop(100, 10f), Expression.stop(1000, 12f),
                    ),
                ),
            ),
        )
        style.addLayer(
            CircleLayer(POINTS, PHOTOS).withFilter(Expression.not(Expression.has("point_count"))).withProperties(
                PropertyFactory.circleColor(Palette.Photo.toArgb()),
                PropertyFactory.circleRadius(4f),
                PropertyFactory.circleStrokeColor(paper),
                PropertyFactory.circleStrokeWidth(1f),
            ),
        )
        // Edged in black, so the green holds on the green of a park.
        style.addLayer(
            CircleLayer(REPHOTOS, REPHOTOS).withProperties(
                PropertyFactory.circleColor(Palette.Rephoto.toArgb()),
                PropertyFactory.circleRadius(8f),
                PropertyFactory.circleStrokeColor(Color.Black.toArgb()),
                PropertyFactory.circleStrokeWidth(2.5f),
            ),
        )
        // Its own GPS: a white dot in a red ring, apart from the photos' black dots and the picked red one.
        style.addLayer(
            CircleLayer(RECORDED, RECORDED).withProperties(
                PropertyFactory.circleRadius(4.5f),
                PropertyFactory.circleColor(paper),
                PropertyFactory.circleStrokeColor(picked),
                PropertyFactory.circleStrokeWidth(2.5f),
            ),
        )
        // A picked favorite keeps its star, over the halo; any other picked photo becomes a red dot.
        style.addLayer(
            CircleLayer(PICKED, PICKED).withFilter(Expression.not(Expression.get("star"))).withProperties(
                PropertyFactory.circleRadius(7.5f),
                PropertyFactory.circleColor(picked),
                PropertyFactory.circleStrokeColor(paper),
                PropertyFactory.circleStrokeWidth(2f),
            ),
        )
        style.addLayer(
            SymbolLayer(FAVORITES, FAVORITES).withProperties(
                PropertyFactory.iconImage(Expression.get("icon")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
        )
        style.addLayer(
            CircleLayer(ME, ME).withProperties(
                PropertyFactory.circleRadius(8f),
                PropertyFactory.circleColor(Palette.Me.toArgb()),
                PropertyFactory.circleStrokeColor(paper),
                PropertyFactory.circleStrokeWidth(3f),
            ),
        )
    }

    /** The favorites' star, as the list draws it ([Glyphs.favorite]), [STAR_DP] across. */
    private fun star(density: Float): Bitmap {
        val px = (STAR_DP * density).roundToInt()
        val scale = px / 24f
        val path = addPathNodes(Glyphs.STAR).toPath().asAndroidPath()
        path.transform(Matrix().apply { setScale(scale, scale) })
        // MapLibre sizes the image by its density, so it is STAR_DP on any screen.
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).apply { this.density = (density * DisplayMetrics.DENSITY_DEFAULT).roundToInt() }
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.Favorite.toArgb() }
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = 1.5f * scale
        paint.color = Color.Black.toArgb()
        canvas.drawPath(path, paint)
        return bitmap
    }

    /** A favorite's disc, [DISC_DP] across: [glyph] in [ink] on [fill], edged in black as the star is. */
    private fun disc(density: Float, glyph: String, fill: Color, ink: Color): Bitmap {
        val px = (DISC_DP * density).roundToInt()
        val scale = px / 24f
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).apply { this.density = (density * DisplayMetrics.DENSITY_DEFAULT).roundToInt() }
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill.toArgb() }
        val edge = 1.5f * scale
        canvas.drawCircle(px / 2f, px / 2f, px / 2f - edge / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = edge
        paint.color = Color.Black.toArgb()
        canvas.drawCircle(px / 2f, px / 2f, px / 2f - edge / 2, paint)
        val path = addPathNodes(glyph).toPath().asAndroidPath()
        path.transform(Matrix().apply { setScale(scale * Glyphs.ON_DISC, scale * Glyphs.ON_DISC, 0f, 0f); postTranslate(px * (1 - Glyphs.ON_DISC) / 2, px * (1 - Glyphs.ON_DISC) / 2) })
        paint.style = Paint.Style.FILL
        paint.color = ink.toArgb()
        canvas.drawPath(path, paint)
        return bitmap
    }

    /** The name of the map's image for a favorite of [kind]. */
    fun mark(kind: Favorite): String = when (kind) {
        Favorite.OWN -> STAR
        Favorite.HISTORIC -> HISTORIC
        Favorite.NEW_SPOT -> NEW_SPOT
    }

    /** Writes [photos] as a GeoJSON FeatureCollection to [out], each with its SHA-256 and optional favorite [icon]. */
    fun writePoints(out: Appendable, photos: List<Photo>, icon: ((Photo) -> String)? = null) {
        out.append("""{"type":"FeatureCollection","features":[""")
        photos.forEachIndexed { i, photo ->
            if (i > 0) out.append(',')
            out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
            out.append(photo.lng.toString()).append(',').append(photo.lat.toString())
            out.append("""]},"properties":{"sha":"""").append(photo.sha256).append('"')
            if (icon != null) out.append(""","icon":"""").append(icon(photo)).append('"')
            out.append("}}")
        }
        out.append("]}")
    }

    /** [photos] as points, each with its SHA-256 and, given [icon], the image the favorites' layer draws for it. */
    fun points(photos: List<Photo>, icon: ((Photo) -> String)? = null): String =
        buildString(photos.size * 180 + 64) { writePoints(this, photos, icon) }

    /** Writes [photos] atomically via `.part` into [cacheDir] so MapLibre reads 100k+ points without a large heap string. */
    fun writePointsFile(cacheDir: File, photos: List<Photo>): File {
        val seq = geoSeq.incrementAndGet()
        val file = File(cacheDir, "map-photos-$seq.geojson")
        val part = File(cacheDir, "map-photos-$seq.geojson.part")
        try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(part), Charsets.UTF_8), 65_536).use { writer ->
                writePoints(writer, photos)
            }
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return file
        } catch (t: Throwable) {
            part.delete()
            file.delete()
            throw t
        }
    }

    fun point(lat: Double, lng: Double): String = """{"type":"Point","coordinates":[$lng,$lat]}"""

    /** The picked photo, and whether it is a favorite, which keeps its star. */
    fun picked(photo: Photo, star: Boolean): String =
        """{"type":"Feature","geometry":${point(photo.lat, photo.lng)},"properties":{"star":$star}}"""

    /** Round [photo], none picked clearing them: its radius, the way between its fixes, and its own GPS. */
    fun place(style: Style, photo: Photo?) {
        val radius = photo?.radius
        if (photo == null || radius == null) clear(style, ROUND) else setSource(style, ROUND, round(photo.lat, photo.lng, radius.toDouble()))
        val way = photo?.path?.filter { it.size == 2 }.orEmpty()
        if (way.size < 2) clear(style, WAY) else setSource(style, WAY, line(way))
        val gps = photo?.recorded
        if (gps == null || gps.size != 2) clear(style, RECORDED) else setSource(style, RECORDED, point(gps[0], gps[1]))
    }

    private fun round(lat: Double, lng: Double, radius: Double): String =
        Geo.round(lat, lng, radius).joinToString(",", """{"type":"Polygon","coordinates":[[""", "]]}") { (y, x) -> "[$x,$y]" }

    private fun line(way: List<List<Double>>): String =
        way.joinToString(",", """{"type":"LineString","coordinates":[""", "]}") { "[${it[1]},${it[0]}]" }

    fun setSource(style: Style, id: String, json: String) {
        style.getSourceAs<GeoJsonSource>(id)?.setGeoJson(json)
    }

    fun setSourceUri(style: Style, id: String, uri: String) {
        style.getSourceAs<GeoJsonSource>(id)?.setUri(uri)
    }

    /** Hides [hidden] SHAs on the unclustered [POINTS] layer immediately while a debounced file rewrite waits. */
    fun filterHiddenPoints(style: Style, hidden: Set<String>) {
        val layer = style.getLayerAs<CircleLayer>(POINTS) ?: return
        val notCluster = Expression.not(Expression.has("point_count"))
        if (hidden.isEmpty()) {
            layer.setFilter(notCluster)
        } else {
            layer.setFilter(
                Expression.all(
                    notCluster,
                    Expression.not(Expression.`in`(Expression.get("sha"), Expression.literal(hidden.toTypedArray()))),
                ),
            )
        }
    }

    fun clear(style: Style, id: String) = setSource(style, id, NOTHING)

    const val PICKED_SOURCE = PICKED
    const val ME_SOURCE = ME
}

/** Where the map was before a tap on a cluster zoomed in on [sha], the photo the tap picked. */
private class Back(val sha: String, val camera: CameraPosition)

/**
 * The map of [shown], the photos the filters leave and the favorites; [from] is where cluster ordering measures
 * distance from, [kinds] the count of each kind for the Shows menu, [types] the count of each [PhotoType] for the Type
 * menu, and [wide] whether Browse's panes stand side by side.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MapPane(
    model: Model,
    shown: List<Photo>,
    kinds: Map<String, Int>,
    types: Map<PhotoType, Int>,
    from: Pair<Double, Double>?,
    selected: Photo?,
    wide: Boolean,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val tiles = model.listing?.tiles ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val density = LocalDensity.current.density
    val view = remember {
        Maps.init(context)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .textureMode(true)
            .attributionEnabled(false)
            .logoEnabled(false)
            .compassEnabled(false)
            .rotateGesturesEnabled(false)
            .tiltGesturesEnabled(false)
        MapView(context, options).apply { onCreate(null) }
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val pick by rememberUpdatedState<(String, String) -> Unit> { sha, source -> model.pick(sha, source) }
    val latestFrom by rememberUpdatedState(from)
    val latestOrder by rememberUpdatedState(model.order)
    val latestBySha by rememberUpdatedState(model.bySha)
    val activeDots = remember { mutableStateOf<Set<String>>(emptySet()) }
    // Close on the photo a tap on a cluster picked, before he picks another or moves the map, zooms back out.
    val back = remember { mutableStateOf<Back?>(null) }
    val fix = model.where.location
    val trail = model.trail
    val favorites = model.favorites
    val newSpots = model.newSpots
    val retaken = model.retaken

    DisposableEffect(lifecycle, view) {
        var told = Lifecycle.State.CREATED
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
            told = event.targetState
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (told.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (told.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }

    LaunchedEffect(view) {
        view.getMapAsync { m ->
            m.prefetchZoomDelta = 0
            m.uiSettings.isAttributionEnabled = false
            m.uiSettings.isLogoEnabled = false
            val here = model.where.location
            val start = when {
                model.mapFocus != null -> model.mapFocus!!.let { LatLng(it.lat, it.lng) }
                here != null -> LatLng(here.latitude, here.longitude)
                selected != null -> LatLng(selected.lat, selected.lng)
                shown.isNotEmpty() -> LatLng(shown[0].lat, shown[0].lng)
                else -> LatLng(37.7749, -122.4194)
            }
            val initialPos = model.mapCamera ?: CameraPosition.Builder().target(start).zoom(14.0).build()
            m.cameraPosition = initialPos
            if (model.mapCenter == null) {
                initialPos.target?.let { model.mapCenter = it.latitude to it.longitude }
            }
            m.setStyle(Style.Builder().fromJson(Maps.style(tiles))) { loaded ->
                Maps.addLayers(loaded, density)
                style = loaded
            }
            var moveFrom: CameraPosition? = null
            var moveReason = "api"
            m.addOnCameraIdleListener {
                val pos = m.cameraPosition
                model.mapCamera = pos
                val toTarget = pos.target
                if (toTarget != null) {
                    val prev = model.mapCenter
                    if (prev == null || Geo.meters(prev.first, prev.second, toTarget.latitude, toTarget.longitude) >= MAP_CENTER_EPSILON_M) {
                        model.mapCenter = toTarget.latitude to toTarget.longitude
                    }
                }
                val startPos = moveFrom
                moveFrom = null
                val fromTarget = startPos?.target
                if (startPos != null && fromTarget != null && toTarget != null) {
                    val movedM = Geo.meters(fromTarget.latitude, fromTarget.longitude, toTarget.latitude, toTarget.longitude)
                    val dzoom = pos.zoom - startPos.zoom
                    if (movedM >= 5.0 || abs(dzoom) >= 0.1) {
                        Journal.event(
                            "map.camera_idle",
                            "reason" to moveReason,
                            "zoom" to Journal.round2(pos.zoom),
                            "dzoom" to Journal.round2(dzoom),
                            "moved_m" to Journal.round1(movedM),
                            "lat" to Journal.round5(toTarget.latitude),
                            "lng" to Journal.round5(toTarget.longitude),
                        )
                    }
                }
            }
            m.addOnCameraMoveStartedListener { reason ->
                moveFrom = m.cameraPosition
                moveReason = if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) "gesture" else "api"
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) back.value = null
            }
            m.addOnMapClickListener { at ->
                tap(
                    m, at, density, latestBySha, latestOrder, latestFrom, activeDots.value,
                    pick = { sha, source -> pick(sha, source) },
                    zoomedIn = { sha, camera -> back.value = Back(sha, camera) },
                )
            }
            map = m
        }
    }
    // Not on the list's order, which changes with each photo picked: the points change only with what is shown.
    // The 92k regular dots file is cached on Model across Browse/Camera switches and debounced on small removals.
    val boundDotsFile = remember(style) { mutableStateOf<File?>(null) }
    LaunchedEffect(style, shown, favorites, newSpots, retaken) {
        val loaded = style ?: return@LaunchedEffect
        val started = SystemClock.elapsedRealtime()
        val (stars, rephotos, others, otherShas, starCount, rephotoCount) = withContext(Dispatchers.Default) {
            val starred = ArrayList<Photo>(favorites.size)
            val again = ArrayList<Photo>(retaken.size)
            val regular = ArrayList<Photo>(shown.size)
            val regularShas = HashSet<String>(shown.size)
            for (photo in shown) {
                when {
                    photo.sha256 in favorites -> starred += photo
                    photo.sha256 in retaken -> again += photo
                    else -> {
                        regular += photo
                        regularShas += photo.sha256
                    }
                }
            }
            PartitionedPoints(
                Maps.points(starred) { Maps.mark(favoriteKind(it, newSpots)) },
                Maps.points(again),
                regular,
                regularShas,
                starred.size,
                again.size,
            )
        }
        Maps.setSource(loaded, Maps.REPHOTOS, rephotos)
        Maps.setSource(loaded, Maps.FAVORITES, stars)
        activeDots.value = otherShas

        val cache = model.mapDotsCache
        val plan = planDotsUpdate(otherShas, cache.shas, cache.file?.isFile == true)
        when (plan.action) {
            DotsAction.CLEAR -> {
                if (boundDotsFile.value != null || cache.file != null) {
                    Maps.clear(loaded, Maps.PHOTOS)
                    Maps.filterHiddenPoints(loaded, emptySet())
                    val previous = cache.file
                    cache.file = null
                    cache.shas = emptySet()
                    boundDotsFile.value = null
                    if (previous != null) withContext(NonCancellable + Dispatchers.IO) { previous.delete() }
                }
            }
            DotsAction.REUSE -> {
                val cachedFile = cache.file!!
                if (boundDotsFile.value != cachedFile) {
                    Maps.setSourceUri(loaded, Maps.PHOTOS, "file://${cachedFile.absolutePath}")
                    Maps.filterHiddenPoints(loaded, emptySet())
                    boundDotsFile.value = cachedFile
                    Journal.event(
                        "map.points_ready",
                        "dots" to others.size,
                        "stars" to starCount,
                        "rephotos" to rephotoCount,
                        "write_ms" to (SystemClock.elapsedRealtime() - started),
                        "kb" to (cachedFile.length() / 1_000L).toInt(),
                        "reused" to true,
                    )
                } else {
                    Maps.filterHiddenPoints(loaded, emptySet())
                }
            }
            DotsAction.FILTER_THEN_REWRITE -> {
                val cachedFile = cache.file!!
                if (boundDotsFile.value != cachedFile) {
                    Maps.setSourceUri(loaded, Maps.PHOTOS, "file://${cachedFile.absolutePath}")
                    boundDotsFile.value = cachedFile
                }
                Maps.filterHiddenPoints(loaded, plan.hidden)
                delay(DOTS_REWRITE_DEBOUNCE_MS)
                val writeStart = SystemClock.elapsedRealtime()
                var dotsFile: File? = null
                try {
                    dotsFile = withContext(Dispatchers.IO) { Maps.writePointsFile(context.cacheDir, others) }
                    Maps.setSourceUri(loaded, Maps.PHOTOS, "file://${dotsFile.absolutePath}")
                    Maps.filterHiddenPoints(loaded, emptySet())
                    val previous = cache.file
                    cache.file = dotsFile
                    cache.shas = otherShas
                    boundDotsFile.value = dotsFile
                    val written = dotsFile
                    dotsFile = null
                    Journal.event(
                        "map.points_ready",
                        "dots" to others.size,
                        "stars" to starCount,
                        "rephotos" to rephotoCount,
                        "write_ms" to (SystemClock.elapsedRealtime() - writeStart),
                        "kb" to (written.length() / 1_000L).toInt(),
                        "debounced" to true,
                    )
                    if (previous != null && previous != written) {
                        withContext(NonCancellable + Dispatchers.IO) { previous.delete() }
                    }
                } catch (ce: CancellationException) {
                    dotsFile?.let { f -> withContext(NonCancellable + Dispatchers.IO) { f.delete() } }
                    throw ce
                } catch (e: IOException) {
                    dotsFile?.let { f -> withContext(NonCancellable + Dispatchers.IO) { f.delete() } }
                    Journal.w("could not write map points file", e)
                    model.problem = "Could not update map points: ${e.message}"
                }
            }
            DotsAction.REWRITE -> {
                var dotsFile: File? = null
                try {
                    dotsFile = withContext(Dispatchers.IO) { Maps.writePointsFile(context.cacheDir, others) }
                    // MapLibre's LocalFileSource matches the "file://" prefix; File.toURI() emits "file:/" which falls through to HTTP.
                    Maps.setSourceUri(loaded, Maps.PHOTOS, "file://${dotsFile.absolutePath}")
                    Maps.filterHiddenPoints(loaded, emptySet())
                    val previous = cache.file
                    cache.file = dotsFile
                    cache.shas = otherShas
                    boundDotsFile.value = dotsFile
                    val written = dotsFile
                    dotsFile = null
                    Journal.event(
                        "map.points_ready",
                        "dots" to others.size,
                        "stars" to starCount,
                        "rephotos" to rephotoCount,
                        "write_ms" to (SystemClock.elapsedRealtime() - started),
                        "kb" to (written.length() / 1_000L).toInt(),
                    )
                    if (previous != null && previous != written) {
                        withContext(NonCancellable + Dispatchers.IO) { previous.delete() }
                    }
                } catch (ce: CancellationException) {
                    dotsFile?.let { f -> withContext(NonCancellable + Dispatchers.IO) { f.delete() } }
                    throw ce
                } catch (e: IOException) {
                    dotsFile?.let { f -> withContext(NonCancellable + Dispatchers.IO) { f.delete() } }
                    Journal.w("could not write map points file", e)
                    model.problem = "Could not update map points: ${e.message}"
                }
            }
        }
    }
    LaunchedEffect(style, fix) {
        val loaded = style ?: return@LaunchedEffect
        if (fix != null) Maps.setSource(loaded, Maps.ME_SOURCE, Maps.point(fix.latitude, fix.longitude))
    }
    // With each step, and every minute as it fades.
    LaunchedEffect(style, trail) {
        val loaded = style ?: return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            Maps.setSource(loaded, Maps.TRAIL, withContext(Dispatchers.Default) { Trail.geoJson(trail, now) })
            delay(Trail.FADE_MS)
        }
    }
    val pickedStar = selected != null && selected.sha256 in favorites
    LaunchedEffect(style, selected, pickedStar) {
        val loaded = style ?: return@LaunchedEffect
        if (selected == null) Maps.clear(loaded, Maps.PICKED_SOURCE) else Maps.setSource(loaded, Maps.PICKED_SOURCE, Maps.picked(selected, pickedStar))
        Maps.place(loaded, selected)
    }
    // Selecting a photo from the thumbnail list never moves the map; only cluster close zooms back out.
    LaunchedEffect(style, selected) {
        if (style == null) return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        val armed = back.value
        if (selected == null) {
            back.value = null
            if (armed != null) {
                Journal.event("map.cluster_back", "sha" to armed.sha.take(12), "zoom_to" to Journal.round2(armed.camera.zoom))
                m.easeCamera(CameraUpdateFactory.newCameraPosition(armed.camera), EASE_MS)
            }
            return@LaunchedEffect
        }
        if (armed != null && armed.sha != selected.sha256) back.value = null
    }
    LaunchedEffect(map, model.mapFocus) {
        val req = model.mapFocus ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        back.value = null
        Journal.event("map.focus", "source" to req.source, "sha" to req.sha.take(12), "zoom" to Journal.round2(m.cameraPosition.zoom))
        pan(m, LatLng(req.lat, req.lng))
        model.mapFocus = null
    }

    Box(modifier) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopStart).fillMaxWidth()) {
            FlowRow(
                Modifier.weight(1f).padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TypeAndShows(model, kinds, types, Ground.MAP)
            }
            Column(horizontalAlignment = Alignment.End) {
                Credit(Modifier.padding(4.dp))
                PanesSwitch(model, wide, Ground.MAP, Modifier.padding(top = 4.dp, end = 8.dp))
                // A new spot to retake later: placed top-right under Panes so bottom-left stays free for Back.
                MapButton({
                    Journal.event("map.btn", "btn" to "new_spot", "has_gps" to (fix != null), "zoom" to map?.cameraPosition?.zoom?.let(Journal::round2))
                    model.screen = Screen.NewSpot
                }, Modifier.padding(top = 6.dp, end = 8.dp)) {
                    Icon(Glyphs.newSpot, contentDescription = "New spot", modifier = Modifier.size(22.dp), tint = Color.Black)
                }
            }
        }
        Column(Modifier.align(Alignment.BottomEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PhotoCenterButton(selected = selected) {
                    val m = map
                    Journal.event(
                        "map.btn",
                        "btn" to "center_photo",
                        "has_selected" to (selected != null),
                        "sha" to selected?.sha256?.take(12),
                        "zoom" to m?.cameraPosition?.zoom?.let(Journal::round2),
                    )
                    if (selected != null && m != null) {
                        back.value = null
                        pan(m, LatLng(selected.lat, selected.lng))
                    }
                }
                // Centres the map on him at the zoom it has.
                LocationButton(found = fix != null) {
                    val m = map
                    Journal.event("map.btn", "btn" to "my_location", "has_gps" to (fix != null), "zoom" to m?.cameraPosition?.zoom?.let(Journal::round2))
                    if (fix != null && m != null) {
                        back.value = null
                        pan(m, LatLng(fix.latitude, fix.longitude))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ZoomButton(Glyphs.zoomOut, "Zoom out") {
                    Journal.event("map.btn", "btn" to "zoom_out", "zoom" to map?.cameraPosition?.zoom?.let(Journal::round2))
                    back.value = null
                    map?.easeCamera(CameraUpdateFactory.zoomOut(), EASE_MS)
                }
                ZoomButton(Glyphs.zoomIn, "Zoom in") {
                    Journal.event("map.btn", "btn" to "zoom_in", "zoom" to map?.cameraPosition?.zoom?.let(Journal::round2))
                    back.value = null
                    map?.easeCamera(CameraUpdateFactory.zoomIn(), EASE_MS)
                }
            }
        }
    }
}

/**
 * The map's centre to [at] at the zoom it has: eased when [at] is within [EASE_SCREENS] screens, so the eye follows,
 * and else at once.
 */
private fun pan(m: MapLibreMap, at: LatLng) {
    val update = CameraUpdateFactory.newLatLng(at)
    if (m.width <= 0f || m.height <= 0f) {
        m.moveCamera(update)
        return
    }
    val from = m.projection.toScreenLocation(m.cameraPosition.target ?: at)
    val to = m.projection.toScreenLocation(at)
    val screens = maxOf(abs(to.x - from.x) / m.width, abs(to.y - from.y) / m.height)
    if (screens <= EASE_SCREENS) m.easeCamera(update, EASE_MS) else m.moveCamera(update)
}

/**
 * The credit the tile policy requires, always in view and never behind a button: "© OpenStreetMap", a form the
 * attribution guidelines accept, small and black on a pale tag, linking to the licence.
 */
@Composable
private fun Credit(modifier: Modifier) {
    val links = LocalUriHandler.current
    Text(
        "\u00A9 OpenStreetMap",
        style = Type.credit,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(3.dp))
            .background(Color.White.copy(alpha = 0.75f))
            .clickable { runCatching { links.openUri(Maps.COPYRIGHT) } }
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

/** A map button, small and pale so the map stays in front; always taking its taps, so none picks a photo under it. */
@Composable
private fun MapButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.size(36.dp).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.8f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** One step of zoom. */
@Composable
private fun ZoomButton(glyph: ImageVector, description: String, onClick: () -> Unit) {
    MapButton(onClick) { Icon(glyph, contentDescription = description, modifier = Modifier.size(20.dp), tint = Color.Black) }
}

/** Centres the map on the selected photo without changing zoom. */
@Composable
private fun PhotoCenterButton(selected: Photo?, modifier: Modifier = Modifier, onClick: () -> Unit) {
    MapButton(onClick, modifier) {
        Icon(
            Glyphs.centerPhoto,
            contentDescription = "Center on photo",
            modifier = Modifier.size(22.dp),
            tint = if (selected != null) Palette.Picked else Color.Black,
        )
    }
}

/** Google Maps' button to centre the map on him: its crosshair, dotted once there is a fix. */
@Composable
private fun LocationButton(found: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    MapButton(onClick, modifier) {
        Icon(
            if (found) LocationIcon.found else LocationIcon.searching,
            contentDescription = "My location",
            modifier = Modifier.size(22.dp),
            tint = if (found) Palette.Me else Color.Black,
        )
    }
}

/** Material's my_location and location_searching icons, the ones Google Maps' button shows. */
private object LocationIcon {
    private const val CROSSHAIR = "M20.94,11c-0.46,-4.17 -3.77,-7.48 -7.94,-7.94L13,1h-2v2.06C6.83,3.52 3.52,6.83 3.06,11L1,11v2h2.06" +
        "c0.46,4.17 3.77,7.48 7.94,7.94L11,23h2v-2.06c4.17,-0.46 7.48,-3.77 7.94,-7.94L23,13v-2h-2.06z" +
        "M12,19c-3.87,0 -7,-3.13 -7,-7s3.13,-7 7,-7 7,3.13 7,7 -3.13,7 -7,7z"
    private const val DOT = "M12,8c-2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4 -1.79,-4 -4,-4z"

    val found = Glyphs.icon(CROSSHAIR, DOT)
    val searching = Glyphs.icon(CROSSHAIR)
}

private data class PartitionedPoints(
    val stars: String,
    val rephotos: String,
    val others: List<Photo>,
    val otherShas: Set<String>,
    val starCount: Int,
    val rephotoCount: Int,
)

/**
 * A tap picks what is nearest it within reach: a photo, a star, the ringed photo or a cluster. On a cluster it picks
 * the cluster's photo that comes first in [order] from [from], and zooms in on it until it is a dot of its own,
 * apart from the cluster's other photos; [zoomedIn] hears which photo, and where the map was, first.
 */
private fun tap(
    m: MapLibreMap,
    at: LatLng,
    density: Float,
    bySha: Map<String, Photo>,
    order: Order,
    from: Pair<Double, Double>?,
    activeDots: Set<String>,
    pick: (String, String) -> Unit,
    zoomedIn: (String, CameraPosition) -> Unit,
): Boolean {
    val tapped = m.projection.toScreenLocation(at)
    val reach = 22 * density
    val box = RectF(tapped.x - reach, tapped.y - reach, tapped.x + reach, tapped.y + reach)
    val layers = listOf(
        Maps.FAVORITES to "star",
        Maps.REPHOTOS to "rephoto",
        Maps.POINTS to "dot",
        Maps.CLUSTERS to "cluster",
    )
    var nearest: Feature? = null
    var hitKind = "empty"
    var bestDist = Float.MAX_VALUE
    for ((layer, kind) in layers) {
        for (feature in m.queryRenderedFeatures(box, layer)) {
            if (kind == "dot") {
                val sha = feature.getStringProperty("sha") ?: continue
                if (sha !in activeDots) continue
            }
            val point = feature.geometry() as? Point ?: continue
            val screen = m.projection.toScreenLocation(LatLng(point.latitude(), point.longitude()))
            val dist = hypot(screen.x - tapped.x, screen.y - tapped.y)
            if (dist < bestDist) {
                bestDist = dist
                nearest = feature
                hitKind = kind
            }
        }
    }
    val curZoom = Journal.round2(m.cameraPosition.zoom)
    val hit = nearest
    if (hit == null) {
        Journal.event("map.tap", "hit" to "empty", "zoom" to curZoom)
        return false
    }
    if (!hit.hasProperty("point_count")) {
        val sha = hit.getStringProperty("sha") ?: return false
        Journal.event("map.tap", "hit" to hitKind, "sha" to sha.take(12), "zoom" to curZoom)
        pick(sha, "map_$hitKind")
        return true
    }
    val source = m.style?.getSourceAs<GeoJsonSource>(Maps.PHOTOS) ?: return false
    val point = hit.geometry() as? Point ?: return false
    val count = hit.getNumberProperty("point_count")?.toLong() ?: 0L
    val started = SystemClock.elapsedRealtime()
    val inside = source.getClusterLeaves(hit, count, 0).features().orEmpty().mapNotNull {
        it.getStringProperty("sha")?.takeIf { sha -> sha in activeDots }?.let { sha -> bySha[sha] }
    }
    val first = Arrange.items(inside, order, from?.first, from?.second).firstOrNull()?.photo
    val zoom = if (first == null) source.getClusterExpansionZoom(hit).toDouble() else apart(source, hit, first)
    val elapsed = SystemClock.elapsedRealtime() - started
    val targetZoom = maxOf(zoom, m.cameraPosition.zoom)
    Journal.i("map: a cluster of $count photos read in $elapsed ms; its photo is apart at zoom ${zoom.roundToInt()}")
    Journal.event(
        "map.tap",
        "hit" to "cluster",
        "sha" to first?.sha256?.take(12),
        "cluster_n" to count,
        "cluster_ms" to elapsed,
        "zoom" to curZoom,
        "zoom_to" to Journal.round2(targetZoom),
    )
    val centre = first?.let { LatLng(it.lat, it.lng) } ?: LatLng(point.latitude(), point.longitude())
    first?.let { zoomedIn(it.sha256, m.cameraPosition) }
    m.easeCamera(CameraUpdateFactory.newLatLngZoom(centre, targetZoom), EASE_MS)
    first?.let { pick(it.sha256, "map_cluster") }
    return true
}

/**
 * The zoom at which [photo], one of [cluster]'s, is a dot of its own: where the cluster splits, then where each
 * smaller cluster holding it splits in turn, at most the first zoom without clusters.
 */
private fun apart(source: GeoJsonSource, cluster: Feature, photo: Photo): Double {
    var holder = cluster
    var zoom = source.getClusterExpansionZoom(holder)
    while (zoom <= CLUSTER_MAX_ZOOM) {
        val (groups, dots) = source.getClusterChildren(holder).features().orEmpty().partition { it.hasProperty("point_count") }
        if (dots.any { it.getStringProperty("sha") == photo.sha256 }) break
        // The children hold every photo of their cluster, so a lone group holds this one; of several, the group
        // nearest the photo is the one most likely to.
        holder = groups.singleOrNull() ?: groups.sortedBy { group ->
            (group.geometry() as? Point)?.let { Geo.meters(it.latitude(), it.longitude(), photo.lat, photo.lng) } ?: Double.MAX_VALUE
        }.firstOrNull { group ->
            val size = group.getNumberProperty("point_count")?.toLong() ?: 0L
            source.getClusterLeaves(group, size, 0).features().orEmpty().any { it.getStringProperty("sha") == photo.sha256 }
        } ?: break
        zoom = source.getClusterExpansionZoom(holder)
    }
    return zoom.toDouble()
}
