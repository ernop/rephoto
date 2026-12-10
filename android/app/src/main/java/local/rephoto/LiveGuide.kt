package local.rephoto

import android.location.Location
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** The scores of the last this many ms make the trend line. */
private const val TREND_MS = 10_000L

/** Each reading moves what is shown this share of the way to it, steadying the numbers. */
private const val SMOOTH = 0.5

/** Within these, a direction says "lined up". */
private const val LINED_DEG = 0.5
private const val LINED_ZOOM = 0.015

/** Within this, Step says "lined up": EXIF's whole millimetres leave the old photo's zoom 2% unsure at 24 mm. */
private const val LINED_STEP = 0.025

/** Within this, Move says "lined up": its fits fell within 3 cm of MapAnything's for most retakes. */
private const val LINED_CM = 3

/** Move forgets a fit whose frame is this old: the next takes about a second. */
private const val STAND_STALE_MS = 5_000L

/** Spot starts again when the zoom moves more than this from the zoom its best was found at. */
private const val SPOT_ZOOM = 0.02

private val TREND_HEIGHT = 38.dp

/** Narrower than this beside Match and Spot, the trend goes under them. */
private val TREND_LEAST = 150.dp

/** The drawing's side: as tall as the guide is given, within these, leaving its numbers [NUMBERS_LEAST] beside it. */
private val GUIDE_LEAST = 116.dp
private val GUIDE_MOST = 240.dp
private val NUMBERS_LEAST = 170.dp
private val GUIDE_GAP = 10.dp

private const val DASH = "\u2013"

/** The view's frame in the drawing, a share of its side; the old frame's offsets enlarged to be seen. */
private const val FRAME_SHARE = 0.6f
private const val SHIFT_GAIN = 0.06
private const val ROTATE_GAIN = 3.0
private const val ZOOM_GAIN = 3.0

private val CORNERS = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)

/** One moment of the trend: Match and Spot, 0 to 1, Spot null while the old view is not found. */
data class TrendPoint(val at: Long, val match: Float, val spot: Float?)

/**
 * Spot: the score lined up here over the best since it started, so 1 at the best place yet. It starts
 * again when the zoom moves more than [SPOT_ZOOM] from where its best was found: zoomed, the same place scores
 * differently.
 */
class BestSpot {
    private var best = 0.0
    private var bestZoom = 0f

    /** Spot for a reading lined up as [linedUp] (null while the old view is not found) at [zoom]. */
    fun take(linedUp: Double?, zoom: Float): Double? {
        if (bestZoom <= 0f || abs(zoom / bestZoom - 1f) > SPOT_ZOOM) {
            best = 0.0
            bestZoom = zoom
        }
        if (linedUp == null) return null
        if (linedUp > best) best = linedUp
        return if (best > 0) (linedUp / best).coerceIn(0.0, 1.0) else null
    }
}

/** The camera's live match for its panel, main thread only: the latest reading, steadied, and the last scores. */
class LiveMatchState {
    var reading by mutableStateOf<Reading?>(null)
        private set

    /** Scores with their times (ms since boot), oldest first, back [TREND_MS]. */
    var trend by mutableStateOf<List<TrendPoint>>(emptyList())
        private set

    /**
     * How good this place is: the score lined up here over the best since the photo opened or the zoom last moved,
     * so 1 at the best place yet. Null while the old view is not found.
     */
    var spot by mutableStateOf<Double?>(null)
        private set

    /** The camera's zoom now, which the screen keeps up to date. */
    var zoom = 1f

    /** Where he stands, the last fit's; null while the old view is not found and once its frame
     * is [STAND_STALE_MS] old. */
    var standing by mutableStateOf<Standing?>(null)
        private set

    private val bestSpot = BestSpot()

    var problem by mutableStateOf<String?>(null)

    fun stand(fresh: Standing) {
        if (reading?.found == true) standing = fresh
    }

    fun take(fresh: Reading, now: Long) {
        val last = reading
        if (fresh.found != (last?.found ?: false)) {
            Journal.i(if (fresh.found) "live match: found, confidence ${"%.1f".format(fresh.confidence)}" else "live match: lost")
        }
        if (!fresh.found || standing?.let { now - it.at > STAND_STALE_MS } == true) standing = null
        reading = if (last == null || last.found != fresh.found) {
            fresh
        } else {
            fresh.copy(
                score = mix(last.score, fresh.score),
                linedUp = fresh.linedUp?.let { new -> last.linedUp?.let { mix(it, new) } ?: new },
                turn = mix(last.turn, fresh.turn),
                tilt = mix(last.tilt, fresh.tilt),
                rotate = mix(last.rotate, fresh.rotate),
                scale = mix(last.scale, fresh.scale),
                aim = fresh.aim?.let { new -> last.aim?.let { mix(it, new) } ?: new },
            )
        }
        spot = bestSpot.take(reading?.linedUp, zoom)
        trend = trend.dropWhile { now - it.at > TREND_MS } + TrendPoint(now, (fresh.aim ?: 0.0).toFloat(), spot?.toFloat())
        problem = null
    }

    private fun mix(old: Double, new: Double) = old + SMOOTH * (new - old)
}

/**
 * "Match 62%", how well the view frames the old photo (Reading.aim), and "Spot 90%", how good the place is (decision
 * 39), then their last ten seconds as lines, Match white and Spot green, beside them where there is room, else under
 * them; and the live match's problem if it has one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MatchLine(state: LiveMatchState, modifier: Modifier = Modifier) {
    Column(modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Field("Match", state.reading?.aim?.let { Format.percent(it) } ?: DASH, Modifier.align(Alignment.CenterVertically), Type.lead)
            Field("Spot", state.spot?.let { Format.percent(it) } ?: DASH, Modifier.align(Alignment.CenterVertically), Type.lead)
            Row(
                Modifier.weight(1f).widthIn(min = TREND_LEAST).align(Alignment.CenterVertically),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Trend(state.trend, Modifier.weight(1f).height(TREND_HEIGHT))
                Column(Modifier.height(TREND_HEIGHT), verticalArrangement = Arrangement.SpaceBetween) {
                    Text("100%", style = Type.small, maxLines = 1)
                    Text("0%", style = Type.small, maxLines = 1)
                }
            }
        }
        state.problem?.let { Text(it, style = Type.label, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).background(Palette.Skip).padding(6.dp)) }
    }
}

@Composable
private fun Trend(points: List<TrendPoint>, modifier: Modifier) {
    Canvas(modifier) {
        val top = 1.dp.toPx()
        val bottom = size.height - 1.dp.toPx()
        fun y(v: Float) = bottom - (bottom - top) * v.coerceIn(0f, 1f)
        for (v in listOf(0f, 0.5f, 1f)) drawLine(Palette.Track, Offset(0f, y(v)), Offset(size.width, y(v)), 1.dp.toPx())
        if (points.size < 2) return@Canvas
        val end = points.last().at
        fun x(at: Long) = size.width * (1f - (end - at).toFloat() / TREND_MS)
        val stroke = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round)
        val spot = Path()
        var drawing = false
        for (point in points) {
            val v = point.spot
            if (v == null) {
                drawing = false
                continue
            }
            if (drawing) spot.lineTo(x(point.at), y(v)) else spot.moveTo(x(point.at), y(v))
            drawing = true
        }
        drawPath(spot, Palette.Done, style = stroke)
        val match = Path()
        points.forEachIndexed { i, point -> if (i == 0) match.moveTo(x(point.at), y(point.match)) else match.lineTo(x(point.at), y(point.match)) }
        drawPath(match, Color.White, style = stroke)
    }
}

/** Within this of the old photo's placed spot (or its confidence radius when wider), Walk says "In zone". */
private const val WALK_ZONE_MIN_M = 5.0
/** Closer than this, Walk says "At spot". */
private const val WALK_AT_SPOT_M = 1.5
/** Half-width of the old photo's facing wedge in the walk radar, degrees. */
private const val WEDGE_HALF_DEG = 24.0

/** Where he stands relative to the old photo's spot, for the walk-to-spot radar before LiveMatch locks. */
data class WalkGuide(
    val distanceM: Double,
    val bearingToSpot: Double,
    /** Turn from his current compass heading to the spot, degrees (-180..180, + right); null without heading. */
    val relativeTurn: Double?,
    val myAccuracyM: Double?,
    val spotRadiusM: Double?,
    val photoBearing: Double?,
    val heading: Double?,
) {
    val inZone: Boolean get() = distanceM <= max(WALK_ZONE_MIN_M, spotRadiusM ?: 0.0)
}

internal fun walkGuide(
    myLat: Double,
    myLng: Double,
    myAccuracyM: Double?,
    heading: Double?,
    photoLat: Double,
    photoLng: Double,
    photoRadiusM: Double?,
    photoBearing: Double?,
): WalkGuide {
    val distance = Geo.meters(myLat, myLng, photoLat, photoLng)
    val toSpot = Geo.bearing(myLat, myLng, photoLat, photoLng)
    val rel = heading?.let { Geo.turn(it, toSpot) }
    return WalkGuide(
        distanceM = distance,
        bearingToSpot = toSpot,
        relativeTurn = rel,
        myAccuracyM = myAccuracyM?.takeIf { it > 0.0 },
        spotRadiusM = photoRadiusM?.takeIf { it > 0.0 },
        photoBearing = photoBearing,
        heading = heading,
    )
}

internal fun walkGuideOf(location: Location?, heading: Double?, photo: Photo): WalkGuide? {
    val fix = location ?: return null
    val acc = fix.takeIf { it.hasAccuracy() }?.accuracy?.toDouble()
    return walkGuide(fix.latitude, fix.longitude, acc, heading, photo.lat, photo.lng, photo.radius?.toDouble(), photo.bearing)
}

internal fun relativeWalkDirection(turnDeg: Double): String {
    val t = ((turnDeg % 360.0) + 540.0) % 360.0 - 180.0
    return when {
        abs(t) <= 22.5 -> "ahead"
        t > 22.5 && t <= 67.5 -> "ahead-right"
        t > 67.5 && t <= 112.5 -> "right"
        t > 112.5 && t <= 157.5 -> "back-right"
        abs(t) > 157.5 -> "behind"
        t >= -157.5 && t < -112.5 -> "back-left"
        t >= -112.5 && t < -67.5 -> "left"
        else -> "ahead-left"
    }
}

internal fun walkText(walk: WalkGuide?): String {
    if (walk == null) return "No GPS yet"
    if (walk.distanceM < WALK_AT_SPOT_M) return "At spot"
    if (walk.inZone) return "In zone (${Format.distance(walk.distanceM)})"
    val dir = walk.relativeTurn?.let(::relativeWalkDirection) ?: Format.compass(walk.bearingToSpot)
    return "${Format.distance(walk.distanceM)} $dir"
}

internal fun walkGpsText(walk: WalkGuide?): String {
    if (walk == null) return DASH
    val you = walk.myAccuracyM?.let { "\u00B1${Format.distance(it)}" } ?: "?"
    val spot = walk.spotRadiusM?.let { "\u00B1${Format.distance(it)}" } ?: "?"
    return "you $you, spot $spot"
}

/**
 * Which way to move the phone: while the old view is not found in the frame (or when tapped to peek at Walk), a
 * GPS walk-to-spot radar with relative walking arrow, overlapping GPS circles, and target facing wedge; once the
 * old view locks, the alignment frame with Move's standpoint offset drawn directly inside it, and the numbers beside
 * it. Tapping the drawing while locked switches between alignment and walk.
 */
@Composable
fun ViewGuide(
    reading: Reading?,
    aspect: Float,
    compassTurn: String?,
    sameOverZoom: Double?,
    hints: Boolean,
    standing: Standing?,
    walk: WalkGuide? = null,
    modifier: Modifier = Modifier,
    onToggleGuide: ((String) -> Unit)? = null,
    onForceWalkChanged: ((Boolean) -> Unit)? = null,
) {
    val found = reading?.takeIf { it.found }
    val seen = if (found != null && sameOverZoom != null) found.copy(scale = found.scale * sameOverZoom) else found
    val stepping = sameOverZoom != null
    var forceWalk by remember { mutableStateOf(false) }
    val lockedNow = seen != null
    LaunchedEffect(lockedNow) {
        if (lockedNow) forceWalk = false
    }
    LaunchedEffect(forceWalk) { onForceWalkChanged?.invoke(forceWalk) }
    val showWalk = !lockedNow || forceWalk
    val tapToggle = Modifier.clickable(enabled = lockedNow) {
        forceWalk = !forceWalk
        val mode = if (forceWalk) "walk" else "align"
        Journal.i("guide: $mode")
        onToggleGuide?.invoke(mode)
    }
    Layout(
        content = {
            if (showWalk) WalkDrawing(walk, tapToggle)
            else GuideDrawing(seen, aspect, stepping, standing, tapToggle)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (showWalk) {
                    Field("Walk", walkText(walk))
                    Field("GPS", walkGpsText(walk))
                    Field("Face", compassTurn ?: DASH)
                    Field("Match", when {
                        lockedNow -> "Locked (tap radar)"
                        walk?.inZone == true -> "Aim to lock"
                        else -> "Searching"
                    })
                } else {
                    Field("Turn", seen?.let { steer(it.turn, "right", "left") } ?: compassTurn ?: DASH)
                    Field("Tilt", seen?.let { steer(it.tilt, "up", "down") } ?: DASH)
                    Field("Rotate", seen?.let { steer(it.rotate, "right", "left") } ?: DASH)
                    if (stepping) Field("Step", seen?.let { stepText(it.scale) } ?: DASH)
                    else Field("Zoom", seen?.let { zoomText(it.scale) } ?: DASH)
                    if (hints) Field("Move", if (seen != null) moveText(standing) else DASH)
                }
            }
        },
        modifier = modifier,
        measurePolicy = GuideRow,
    )
}

/**
 * The guide's drawing and its numbers side by side: the drawing a square as tall as the guide is given, from
 * [GUIDE_LEAST] to [GUIDE_MOST], leaving the numbers [NUMBERS_LEAST] or more; the least where the numbers would
 * not fit beside more. Its least height is the least drawing's, or the numbers' beside it.
 */
private object GuideRow : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val (drawing, numbers) = measurables
        val width = constraints.maxWidth
        val gap = GUIDE_GAP.roundToPx()
        val least = GUIDE_LEAST.roundToPx()
        val tall = if (constraints.hasBoundedHeight) constraints.maxHeight else GUIDE_MOST.roundToPx()
        val roomy = width - gap - (NUMBERS_LEAST.toPx() * fontScale).roundToInt()
        var side = minOf(tall, roomy, GUIDE_MOST.roundToPx()).coerceAtLeast(least)
        if (numbers.minIntrinsicHeight(max(0, width - side - gap)) > tall) side = least
        val text = numbers.measure(Constraints(maxWidth = max(0, width - side - gap)))
        val picture = drawing.measure(Constraints.fixed(side, side))
        val height = max(side, text.height).coerceIn(constraints.minHeight, constraints.maxHeight)
        return layout(width, height) {
            picture.place(0, (height - side) / 2)
            text.place(side + gap, (height - text.height) / 2)
        }
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int {
        val least = GUIDE_LEAST.roundToPx()
        return max(least, measurables[1].minIntrinsicHeight(max(0, width - least - GUIDE_GAP.roundToPx())))
    }

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        minIntrinsicHeight(measurables, width)

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        GUIDE_LEAST.roundToPx() + GUIDE_GAP.roundToPx() + measurables[1].minIntrinsicWidth(height)

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        GUIDE_LEAST.roundToPx() + GUIDE_GAP.roundToPx() + measurables[1].maxIntrinsicWidth(height)
}

private fun steer(degrees: Double, plus: String, minus: String): String =
    if (abs(degrees) < LINED_DEG) "lined up" else "${Format.degrees(abs(degrees))} ${if (degrees > 0) plus else minus}"

/** Things look [scale] times as large as in the old photo: the zoom should change by 1 / scale. */
private fun zoomText(scale: Double): String {
    val change = 1 / scale - 1
    return if (abs(change) < LINED_ZOOM) "lined up" else "${Format.percent(abs(change))} ${if (change < 0) "out" else "in"}"
}

/**
 * Things look [larger] times as large as from the old spot, at its zoom: he stands nearer by that, so back by
 * larger - 1 of the distance to them; under 1, forward.
 */
internal fun stepText(larger: Double): String {
    val off = larger - 1
    return if (abs(off) < LINED_STEP) "lined up" else "${if (off > 0) "back" else "forward"} ${Format.percent(abs(off))}"
}

/**
 * Which way to move to stand where the old photo was taken, from where [standing] says he stands: across and up or
 * down, whole centimetres, "lined up" within [LINED_CM]; a dash until a fit is sure. Forward and back is Step's.
 */
internal fun moveText(standing: Standing?): String {
    val s = standing?.takeIf { it.sure } ?: return "\u2013"
    val moves = listOfNotNull(centimetres(-s.right, "right", "left"), centimetres(-s.up, "up", "down"))
    return if (moves.isEmpty()) "lined up" else moves.joinToString(", ")
}

private fun centimetres(metres: Double, plus: String, minus: String): String? {
    val cm = (metres * 100).roundToInt()
    return if (abs(cm) < LINED_CM) null else "${abs(cm)} cm ${if (cm > 0) plus else minus}"
}

private fun lined(r: Reading, stepping: Boolean) =
    abs(r.turn) < LINED_DEG && abs(r.tilt) < LINED_DEG && abs(r.rotate) < LINED_DEG &&
        if (stepping) abs(r.scale - 1) < LINED_STEP else abs(1 / r.scale - 1) < LINED_ZOOM

/**
 * The view as a white frame, and in yellow the old photo's frame where it lies from the view, turned, tilted,
 * rotated and sized as the phone must follow; green when lined up. When [standing] is sure, Move's sideways and
 * vertical offset is also drawn as a blue standpoint target inside the frame (green when within [LINED_CM]).
 */
@Composable
private fun GuideDrawing(reading: Reading?, aspect: Float, stepping: Boolean, standing: Standing?, modifier: Modifier) {
    Canvas(modifier.clipToBounds()) {
        val side = size.minDimension
        val w = if (aspect >= 1f) side * FRAME_SHARE else side * FRAME_SHARE * aspect
        val h = w / aspect
        drawRect(Color.White, Offset(center.x - w / 2, center.y - h / 2), Size(w, h), style = Stroke(2.dp.toPx()))
        if (reading == null) return@Canvas
        val colour = if (lined(reading, stepping)) Palette.Done else Palette.Todo
        var ox = (reading.turn * SHIFT_GAIN * w).toFloat()
        var oy = (-reading.tilt * SHIFT_GAIN * w).toFloat()
        val reach = side * 0.4f
        val apart = hypot(ox, oy)
        if (apart > reach) {
            ox *= reach / apart
            oy *= reach / apart
        }
        val angle = Math.toRadians((reading.rotate * ROTATE_GAIN).coerceIn(-40.0, 40.0))
        val grow = reading.scale.pow(ZOOM_GAIN).coerceIn(0.55, 1.6).toFloat()
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        val frame = Path()
        CORNERS.forEachIndexed { k, (sx, sy) ->
            val x = sx * w / 2 * grow
            val y = sy * h / 2 * grow
            val px = center.x + ox + x * c - y * s
            val py = center.y + oy + x * s + y * c
            if (k == 0) frame.moveTo(px, py) else frame.lineTo(px, py)
        }
        frame.close()
        drawPath(frame, colour, style = Stroke(3.dp.toPx()))
        if (hypot(ox, oy) > 6.dp.toPx()) arrow(center, center + Offset(ox, oy), colour) else drawCircle(colour, 5.dp.toPx(), center)

        // Move standpoint offset: move toward the blue dot (green once within LINED_CM).
        val stand = standing?.takeIf { it.sure } ?: return@Canvas
        val moveRight = -stand.right
        val moveUp = -stand.up
        val moveLined = abs(moveRight * 100.0) < LINED_CM && abs(moveUp * 100.0) < LINED_CM
        val moveColour = if (moveLined) Palette.Done else Palette.Me
        val span = Stand.SHOW_WITHIN
        val mx = ((moveRight / span) * (w * 0.44f)).toFloat().coerceIn(-w * 0.44f, w * 0.44f)
        val my = ((-moveUp / span) * (h * 0.44f)).toFloat().coerceIn(-h * 0.44f, h * 0.44f)
        val target = Offset(center.x + mx, center.y + my)
        if (!moveLined && hypot(mx, my) > 4.dp.toPx()) {
            drawLine(moveColour, center, target, 2.5.dp.toPx(), StrokeCap.Round)
        }
        drawCircle(Color.White, 6.dp.toPx(), target)
        drawCircle(moveColour, 4.5.dp.toPx(), target)
    }
}

/**
 * GPS walk-to-spot radar centered on him: heading-up when his compass heading is known (top = straight ahead, with N
 * rotating on the outer ring), north-up otherwise. Shows his GPS accuracy circle (blue), the target photo's confidence
 * circle (yellow, turning green once inside), the target photo's facing wedge, and a walking arrow to the spot.
 */
@Composable
private fun WalkDrawing(walk: WalkGuide?, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val northLabel = remember(measurer) { measurer.measure("N", Type.fine) }
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }
    Canvas(modifier.clipToBounds()) {
        val side = size.minDimension
        val outerR = side * 0.43f
        val ringStroke = 1.5.dp.toPx()
        // Outer compass ring and half-range ring.
        drawCircle(Palette.Track, outerR * 0.5f, center, style = Stroke(1.dp.toPx()))
        drawCircle(Color.White, outerR, center, style = Stroke(ringStroke))

        // North marker on the outer compass ring (-heading when heading-up, top when north-up).
        val northDeg = -(walk?.heading ?: 0.0)
        val northRad = Math.toRadians(northDeg)
        val nx = center.x + outerR * sin(northRad).toFloat()
        val ny = center.y - outerR * cos(northRad).toFloat()
        val labelR = outerR - 8.dp.toPx()
        val lx = center.x + labelR * sin(northRad).toFloat() - northLabel.size.width / 2f
        val ly = center.y - labelR * cos(northRad).toFloat() - northLabel.size.height / 2f
        drawCircle(Color.White, 2.5.dp.toPx(), Offset(nx, ny))
        drawText(northLabel, topLeft = Offset(lx, ly))

        if (walk == null) {
            drawCircle(Palette.Me, 5.dp.toPx(), center)
            drawCircle(Color.White, 5.dp.toPx(), center, style = Stroke(1.5.dp.toPx()))
            return@Canvas
        }

        // Scale so both his accuracy ring and the target spot fit cleanly inside outerR.
        val spotR = walk.spotRadiusM ?: 0.0
        val myAcc = walk.myAccuracyM ?: 0.0
        val reachM = maxOf(8.0, walk.distanceM + spotR * 0.45, myAcc * 1.15) * 1.12
        val pxPerM = (outerR / reachM).toFloat()

        // His GPS accuracy ring around center.
        if (myAcc > 0.0) {
            val accPx = (myAcc * pxPerM).toFloat().coerceIn(6.dp.toPx(), outerR)
            drawCircle(Palette.Me.copy(alpha = 0.22f), accPx, center)
            drawCircle(Palette.Me, accPx, center, style = Stroke(1.5.dp.toPx()))
        }

        // Target spot offset in screen coords (0 deg = up, +90 deg = right).
        val spotAngleDeg = walk.relativeTurn ?: walk.bearingToSpot
        val spotRad = Math.toRadians(spotAngleDeg)
        val spotDistPx = min((walk.distanceM * pxPerM).toFloat(), outerR * 0.90f)
        val spotAt = Offset(
            center.x + spotDistPx * sin(spotRad).toFloat(),
            center.y - spotDistPx * cos(spotRad).toFloat(),
        )
        val spotColour = if (walk.inZone) Palette.Done else Palette.Todo

        // Target photo's confidence circle (solid if known, dashed minimum ring if unknown).
        if (walk.spotRadiusM != null) {
            val rPx = (walk.spotRadiusM * pxPerM).toFloat().coerceIn(7.dp.toPx(), outerR * 1.1f)
            drawCircle(spotColour.copy(alpha = 0.20f), rPx, spotAt)
            drawCircle(spotColour, rPx, spotAt, style = Stroke(2.dp.toPx()))
        } else {
            val rPx = 11.dp.toPx()
            drawCircle(spotColour, rPx, spotAt, style = Stroke(1.5.dp.toPx(), pathEffect = dashEffect))
        }

        // Target photo's facing wedge from its spot.
        walk.photoBearing?.let { photoB ->
            val faceDeg = walk.heading?.let { Geo.turn(it, photoB) } ?: photoB
            val wedgeLen = 18.dp.toPx()
            val leftRad = Math.toRadians(faceDeg - WEDGE_HALF_DEG)
            val rightRad = Math.toRadians(faceDeg + WEDGE_HALF_DEG)
            val wedge = Path().apply {
                moveTo(spotAt.x, spotAt.y)
                lineTo(spotAt.x + wedgeLen * sin(leftRad).toFloat(), spotAt.y - wedgeLen * cos(leftRad).toFloat())
                lineTo(spotAt.x + wedgeLen * sin(rightRad).toFloat(), spotAt.y - wedgeLen * cos(rightRad).toFloat())
                close()
            }
            drawPath(wedge, Palette.Picked.copy(alpha = 0.55f))
            drawPath(wedge, Color.White, style = Stroke(1.dp.toPx()))
        }

        // Walking arrow from him to the spot (green line when inside zone, yellow arrow when walking to it).
        if (spotDistPx > 10.dp.toPx()) {
            arrow(center, spotAt, spotColour)
        }
        // Target dot and his position dot on top.
        drawCircle(spotColour, 4.5.dp.toPx(), spotAt)
        drawCircle(Color.Black, 4.5.dp.toPx(), spotAt, style = Stroke(1.dp.toPx()))
        drawCircle(Palette.Me, 5.5.dp.toPx(), center)
        drawCircle(Color.White, 5.5.dp.toPx(), center, style = Stroke(2.dp.toPx()))
    }
}

private fun DrawScope.arrow(from: Offset, to: Offset, colour: Color) {
    val width = 3.dp.toPx()
    drawLine(colour, from, to, width, StrokeCap.Round)
    val angle = atan2(to.y - from.y, to.x - from.x)
    val head = 9.dp.toPx()
    for (side in listOf(-1f, 1f)) {
        val a = angle + PI.toFloat() + side * 0.5f
        drawLine(colour, to, Offset(to.x + head * cos(a), to.y + head * sin(a)), width, StrokeCap.Round)
    }
}
