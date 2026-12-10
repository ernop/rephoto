package local.rephoto

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** A camera shutter's lifecycle from tap to capture start to saved. */
enum class ShutterState { READY, CAPTURING, TAKEN }

/** Brief white flash over the viewfinder the instant the sensor captures a frame. */
@Composable
fun ShutterFlash(tick: Int, modifier: Modifier = Modifier) {
    var alpha by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(tick) {
        if (tick <= 0) return@LaunchedEffect
        alpha = 0.65f
        delay(60L)
        alpha = 0.25f
        delay(60L)
        alpha = 0f
    }
    if (alpha > 0f) Box(modifier.fillMaxSize().background(Color.White.copy(alpha = alpha)))
}

/** White on black throughout; colours only where they mean something and stay legible. */
object Palette {
    val Ink = Color(0xFF000000)
    val Paper = Color(0xFFFFFFFF)
    val Accent = Color(0xFF1F5BFF)
    val Todo = Color(0xFFFFD400)
    val Skip = Color(0xFFD71A1A)
    val Done = Color(0xFF1FC95B)
    val Me = Color(0xFF2F80FF)
    /** The photos on the map: black dots edged in white, legible on every tile without competing with the rest. */
    val Photo = Color(0xFF000000)
    /** The picked photo on the map: red, as a picked place is on most maps. */
    val Picked = Color(0xFFE5332A)
    /** A favorite: a gold star, as starred things are elsewhere; nothing else on the map is gold. */
    val Favorite = Color(0xFFFFC107)
    /** A rephoto, an old photo he has retaken: green, as for a match; nothing else on the map is green. */
    val Rephoto = Color(0xFF1FC95B)
    /** A historic photo he accepted: sepia, as old prints are; nothing else on the map is brown. */
    val Historic = Color(0xFF8A5A2B)
    /** An image's ground before it loads; never behind text alone. */
    val Well = Color(0xFF202020)
    val Track = Color(0xFF4A4A4A)
    /** The old photo's edges: magenta, rare in streets and skies. */
    const val EDGE = 0xFF00FF

    /** The view's edges: green, which added to magenta makes white, so lines that meet show white. */
    const val LIVE_EDGE = 0x00FF00
}

/**
 * Labels, headings and controls are bold; values and body text are regular weight, and a value is larger than its
 * label. A label is always the heavier, as a heading must be, and the value stays the easiest thing to read.
 */
object Type {
    val small = TextStyle(fontSize = 14.sp, color = Color.White)
    val body = TextStyle(fontSize = 16.sp, color = Color.White)
    val label = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
    val value = TextStyle(fontSize = 20.sp, color = Color.White, fontFeatureSettings = "tnum")
    val big = TextStyle(fontSize = 28.sp, color = Color.White, fontFeatureSettings = "tnum")
    /** The camera's Match and Spot, the numbers he aims by. */
    val lead = TextStyle(fontSize = 32.sp, color = Color.White, fontFeatureSettings = "tnum")
    val head = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
    /** A label for a [body] value where room is short, as the camera's Taken. */
    val smallLabel = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
    /** Small print, such as the GPS accuracy beside the chips. */
    val fine = TextStyle(fontSize = 12.sp, color = Color.White, fontFeatureSettings = "tnum")
    /** The chips over Browse, a little larger than [fine], so their line holds across his phone. */
    val chip = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
    /** Letters over a picture, with [Lettering]: small, so they leave the photo to be seen. */
    val overlay = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color.White, fontFeatureSettings = "tnum")
    /** The map's credit to OpenStreetMap: small, black on a pale tag. */
    val credit = TextStyle(fontSize = 11.sp, color = Color.Black)
}

/**
 * What a favorite is, which its mark on the map and in the grid tells apart: one of his own photos, a
 * historic photo he accepted, or a new spot he took in the app to retake later.
 */
enum class Favorite { OWN, HISTORIC, NEW_SPOT }

/** What [photo] is among the favorites, given his [newSpots] by SHA-256. */
fun favoriteKind(photo: Photo, newSpots: Set<String>): Favorite = when {
    photo.historic -> Favorite.HISTORIC
    photo.newSpot || photo.sha256 in newSpots -> Favorite.NEW_SPOT
    else -> Favorite.OWN
}

/** Material's icons as vectors, in their own colours rather than tinted. */
object Glyphs {
    const val STAR = "M12,17.27L18.18,21l-1.64,-7.03L22,9.24l-7.19,-0.61L12,2L9.19,8.63L2,9.24l5.46,4.73L5.82,21z"
    /** Material's history: a clock turning back, for a historic photo. */
    const val HISTORY = "M13,3c-4.97,0 -9,4.03 -9,9L1,12l3.89,3.89 0.07,0.14L9,12L6,12c0,-3.87 3.13,-7 7,-7s7,3.13 7,7 " +
        "-3.13,7 -7,7c-1.93,0 -3.68,-0.79 -4.94,-2.06l-1.42,1.42C8.27,19.99 10.51,21 13,21c4.97,0 9,-4.03 9,-9s-4.03,-9 " +
        "-9,-9zM12,8v5l4.28,2.54 0.72,-1.21 -3.5,-2.08L13.5,8L12,8z"
    /** Material's add_a_photo: a camera with a plus, for a new spot. */
    const val NEW_SPOT = "M3,4V1h2v3h3v2H5v3H3V6H0V4H3z" +
        "M6,10V7h3V4h7l1.83,2H21c1.1,0 2,0.9 2,2v12c0,1.1 -0.9,2 -2,2H5c-1.1,0 -2,-0.9 -2,-2V10H6z" +
        "M13,19c2.76,0 5,-2.24 5,-5s-2.24,-5 -5,-5 -5,2.24 -5,5 2.24,5 5,5z" +
        "M9.8,14c0,1.77 1.43,3.2 3.2,3.2s3.2,-1.43 3.2,-3.2 -1.43,-3.2 -3.2,-3.2 -3.2,1.43 -3.2,3.2z"
    /** A disc filling the 24-unit box but for its edge. */
    private const val DISC = "M12,1a11,11 0 1,1 0,22a11,11 0 1,1 0,-22z"
    /** How much of the disc a glyph on it fills. */
    const val ON_DISC = 0.64f
    private const val CLOSE = "M19,6.41L17.59,5L12,10.59L6.41,5L5,6.41L10.59,12L5,17.59L6.41,19L12,13.41L17.59,19L19,17.59L13.41,12z"

    /** A favorite: the star in gold, edged in black so it shows on any picture. */
    val favorite = vector {
        addPath(addPathNodes(STAR), fill = SolidColor(Palette.Favorite), stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f, strokeLineJoin = StrokeJoin.Round)
    }
    /** The star on [Star]'s gold disc. */
    val starOn = vector { addPath(addPathNodes(STAR), fill = SolidColor(Color.Black)) }
    /** The star's outline in white, in [Star]'s white ring. */
    val starOff = vector {
        addPath(addPathNodes(STAR), stroke = SolidColor(Color.White), strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round)
    }
    val close = vector { addPath(addPathNodes(CLOSE), fill = SolidColor(Color.White)) }
    val zoomIn = icon("M19,13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
    val zoomOut = icon("M19,13H5v-2h14v2z")
    val newSpot = icon(NEW_SPOT)
    /** Material's image icon: for the map button that centres on the selected photo. */
    val centerPhoto = holed(
        "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2z" +
            "M8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z",
    )
    /** Browse's panes: two frames for the map and the photos, stacked as the panes stand upright and side
     * by side as they stand sideways; Material's map; and its grid_view for the photos. */
    val stacked = holed("M4,3v8h16V3H4z M18,9H6V5h12V9z M4,13v8h16v-8H4z M18,19H6v-4h12V19z")
    val sideBySide = holed("M3,4v16h8V4H3z M9,18H5V6h4V18z M13,4v16h8V4H13z M19,18h-4V6h4V18z")
    val map = holed(
        "M20.5,3l-0.16,0.03L15,5.1 9,3 3.36,4.9c-0.21,0.07 -0.36,0.25 -0.36,0.48V20.5c0,0.28 0.22,0.5 0.5,0.5l0.16,-0.03" +
            "L9,18.9l6,2.1 5.64,-1.9c0.21,-0.07 0.36,-0.25 0.36,-0.48V3.5c0,-0.28 -0.22,-0.5 -0.5,-0.5z" +
            "M10,5.47l4,1.4v11.66l-4,-1.4V5.47z M5,6.46l3,-1.01v11.7l-3,1.16V6.46z M19,17.54l-3,1.01V6.86l3,-1.16v11.84z",
    )
    val photos = holed(
        "M3,3v8h8V3H3z M9,9H5V5h4V9z M3,13v8h8v-8H3z M9,19H5v-4h4V19z" +
            "M13,3v8h8V3H13z M19,9h-4V5h4V9z M13,13v8h8v-8H13z M19,19h-4v-4h4V19z",
    )
    /** A historic photo among the favorites: the clock turning back in white on a sepia disc edged in black. */
    val historic = onDisc(HISTORY, Palette.Historic, Color.White)
    /** A new spot among the favorites: the camera with a plus in black on a gold disc edged in black. */
    val base = onDisc(NEW_SPOT, Palette.Favorite, Color.Black)

    /** The glyph that marks a favorite of [kind] in the grid. */
    fun markOf(kind: Favorite): ImageVector = when (kind) {
        Favorite.OWN -> favorite
        Favorite.HISTORIC -> historic
        Favorite.NEW_SPOT -> base
    }

    private fun onDisc(glyph: String, fill: Color, ink: Color): ImageVector = vector {
        addPath(addPathNodes(DISC), fill = SolidColor(fill), stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f)
        addGroup(scaleX = ON_DISC, scaleY = ON_DISC, pivotX = 12f, pivotY = 12f)
        addPath(addPathNodes(glyph), fill = SolidColor(ink))
        clearGroup()
    }

    /** Black shapes from [paths], for an Icon to tint. */
    fun icon(vararg paths: String): ImageVector = vector { paths.forEach { addPath(addPathNodes(it), fill = SolidColor(Color.Black)) } }

    /** A black shape from [path], each shape inside another cut out of it, for an Icon to tint. */
    private fun holed(path: String): ImageVector =
        vector { addPath(addPathNodes(path), fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) }

    private fun vector(build: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply(build).build()
}

/** White letters thinly edged in black, legible over any picture. */
@Composable
fun Lettering(text: String, modifier: Modifier = Modifier, style: TextStyle = Type.overlay) {
    val edge = with(LocalDensity.current) { 2.dp.toPx() }
    Box(modifier) {
        Text(text, style = style.copy(color = Color.Black, drawStyle = Stroke(width = edge, join = StrokeJoin.Round)), maxLines = 1, softWrap = false)
        Text(text, style = style.copy(color = Color.White), maxLines = 1, softWrap = false)
    }
}

/** A round button over a picture: a white glyph on translucent black, so it shows on any photo without a hard edge. */
@Composable
fun Disc(glyph: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.size(36.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(glyph, contentDescription = description, modifier = Modifier.size(22.dp))
    }
}

/** A favorite or not, beside the actions: a gold disc with a black star, or a white ring round a white star's outline. */
@Composable
fun Star(on: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .then(if (on) Modifier.background(Palette.Favorite) else Modifier.border(2.dp, Color.White, CircleShape))
            .toggleable(value = on, role = Role.Checkbox, onValueChange = { onToggle() }),
        contentAlignment = Alignment.Center,
    ) {
        Image(if (on) Glyphs.starOn else Glyphs.starOff, contentDescription = "Favorite", modifier = Modifier.size(24.dp))
    }
}

/** A label and its value, on one line when they fit and else the value under its label: the label bold, the value larger and regular. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Field(label: String, value: String, modifier: Modifier = Modifier, valueStyle: TextStyle = Type.value, labelStyle: TextStyle = Type.label) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = labelStyle, maxLines = 1, modifier = Modifier.alignByBaseline())
        Text(value, style = valueStyle, maxLines = 1, modifier = Modifier.alignByBaseline())
    }
}

@Composable
fun Action(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = Palette.Accent,
    ink: Color = Color.White,
    enabled: Boolean = true,
    outlined: Boolean = false,
) {
    val shape = RoundedCornerShape(10.dp)
    val filled = enabled && !outlined
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(shape)
            .then(if (filled) Modifier.background(fill) else Modifier.border(2.dp, Color.White, shape))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.label, color = if (filled) ink else Color.White, maxLines = 1)
    }
}

@Composable
fun Chip(text: String, picked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, style: TextStyle = Type.label, pad: Dp = 12.dp) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .height(36.dp)
            .clip(shape)
            .background(if (picked) Color.White else Color.Black)
            .border(1.5.dp, Color.White, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = pad),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = style, color = if (picked) Color.Black else Color.White, maxLines = 1)
    }
}

@Composable
fun Badge(text: String, fill: Color, ink: Color, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(6.dp)).background(fill).padding(horizontal = 8.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.label, color = ink, maxLines = 1)
    }
}

/** A chip over Browse showing the current choice in short, which opens a menu of [choices] by their full names. */
@Composable
fun <T> ChipMenu(text: String, choices: List<T>, name: (T) -> String, onPick: (T) -> Unit, picked: Boolean = true) {
    var open by remember { mutableStateOf(false) }
    Box {
        Chip(text, picked = picked, onClick = { open = true }, style = Type.chip)
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = Color.Black,
            modifier = Modifier.border(1.5.dp, Color.White),
        ) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(name(choice), style = Type.label, color = Color.White, maxLines = 1) },
                    onClick = {
                        open = false
                        onPick(choice)
                    },
                )
            }
        }
    }
}

@Composable
fun KeyMenu(key: Key, onPick: (Key) -> Unit) = ChipMenu(key.short, Key.entries, { it.label }, onPick)

/**
 * The size of a picture of [aspect] in a screen [width] x [height] pixels, leaving the controls at least [panel]
 * pixels beside it on a wide screen, or below it on a tall one.
 */
fun pictureSize(width: Int, height: Int, aspect: Float, panel: Int): IntSize =
    if (width > height) {
        val w = min((height * aspect).roundToInt(), width - panel).coerceAtLeast(1)
        IntSize(w, (w / aspect).roundToInt().coerceAtLeast(1))
    } else {
        val h = min((width / aspect).roundToInt(), height - panel).coerceAtLeast(1)
        IntSize((h * aspect).roundToInt().coerceAtLeast(1), h)
    }

/** The picture and its controls: side by side on a wide screen, the picture [size] across; else one above the other. */
@Composable
fun PictureAndPanel(
    wide: Boolean,
    size: Dp,
    picture: @Composable (Modifier) -> Unit,
    panel: @Composable (Modifier) -> Unit,
) {
    if (wide) {
        Row(Modifier.fillMaxSize()) {
            picture(Modifier.width(size).fillMaxHeight())
            panel(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            picture(Modifier.fillMaxWidth().height(size))
            panel(Modifier.weight(1f).fillMaxWidth())
        }
    }
}

/**
 * A slider from 0 to 1 with a notch at each of [notches] and [labels] under the scale: the ends always, those between
 * where they keep clear of each other. The caller shows the current value beside it, in numbers.
 */
@Composable
fun NotchedSlider(
    value: Float,
    onChange: (Float) -> Unit,
    notches: List<Float>,
    labels: List<kotlin.Pair<Float, String>>,
    modifier: Modifier = Modifier,
    step: Float = 0.05f,
) {
    val change by rememberUpdatedState(onChange)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val insetPx = with(LocalDensity.current) { 14.dp.toPx() }
        val span = (constraints.maxWidth - 2 * insetPx).coerceAtLeast(1f)
        fun at(x: Float) = (((x - insetPx) / span).coerceIn(0f, 1f) / step).roundToInt() * step
        // The scale's numbers take touches too, so the slider is a finger high though its line is lower.
        Column(
            Modifier
                .pointerInput(span) { detectTapGestures { change(at(it.x)) } }
                .pointerInput(span) {
                    detectHorizontalDragGestures { pointer, _ ->
                        pointer.consume()
                        change(at(pointer.position.x))
                    }
                },
        ) {
            Canvas(Modifier.fillMaxWidth().height(28.dp)) {
                val y = size.height / 2
                val left = insetPx
                val right = size.width - insetPx
                val x = left + (right - left) * value
                drawLine(Palette.Track, Offset(left, y), Offset(right, y), 6.dp.toPx(), StrokeCap.Round)
                drawLine(Palette.Accent, Offset(left, y), Offset(x, y), 6.dp.toPx(), StrokeCap.Round)
                for (notch in notches) {
                    val nx = left + (right - left) * notch
                    drawLine(Color.White, Offset(nx, y - 9.dp.toPx()), Offset(nx, y + 9.dp.toPx()), 2.dp.toPx())
                }
                drawCircle(Color.White, 11.dp.toPx(), Offset(x, y))
                drawCircle(Palette.Accent, 5.dp.toPx(), Offset(x, y))
            }
            Layout(content = { labels.forEach { Text(it.second, style = Type.fine) } }, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
                val placed = measurables.map { it.measure(Constraints()) }
                val room = constraints.maxWidth
                val xs = placed.mapIndexed { i, label ->
                    (insetPx + span * labels[i].first - label.width / 2f).roundToInt().coerceIn(0, (room - label.width).coerceAtLeast(0))
                }
                val clear = 6.dp.roundToPx()
                val last = placed.lastIndex
                fun apart(i: Int, j: Int) = xs[i] + placed[i].width + clear <= xs[j] || xs[j] + placed[j].width + clear <= xs[i]
                val shown = placed.indices.filter { it == 0 || it == last }.toMutableList()
                // The middle first, so a short scale reads 0, 50 and 100% rather than 0, 25 and 100%.
                for (i in (1 until last).sortedBy { abs(labels[it].first - 0.5f) }) if (shown.all { apart(i, it) }) shown += i
                layout(room, placed.maxOfOrNull { it.height } ?: 0) {
                    for (i in shown) placed[i].place(xs[i], 0)
                }
            }
        }
    }
}
