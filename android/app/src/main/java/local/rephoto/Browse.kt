package local.rephoto

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.location.Location
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The list is ordered again from here once the phone has moved this far, so photos do not jump with GPS noise. */
private const val RESORT_M = 25f

/** A photo in the list asks for its file only after it has stayed on screen this long, so a fast scroll downloads nothing. */
private const val CELL_WAIT_MS = 300L

/** The light filters compare with the time now, read this often. */
private const val CLOCK_MS = 60_000L

/** The full-screen photo zooms in this far at most. */
private const val MAX_ZOOM = 8f

/** A double tap on the full-screen photo zooms in this far, and another back out. */
private const val DOUBLE_TAP_ZOOM = 3f

/** Upright, the picked photo's facts keep this much width beside it; the photo may take the rest. */
private val FACTS_MIN = 130.dp

/** The picked photo's frame is at least this wide, a narrower photo centred in it, so what is on it fits. */
private val PICTURE_MIN = 160.dp

/** The list's photos are at least this wide: four across his phone upright, each 248 px there for a 240 px thumbnail. */
private val CELL_MIN = 104.dp

/**
 * With the map and the photos, the map's share of the room under the chips, the picked photo's and the list's: of the
 * height upright, of the width sideways. A pane alone adds the other's share to its own.
 */
private const val MAP_SHARE = 0.42f
private const val DETAIL_SHARE = 0.28f
private const val LIST_SHARE = 0.30f

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** The list in its order, anchored on [center]. */
private class Arranged(val items: List<Item>, val center: Pair<Double, Double>?)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun Browse(model: Model) {
    val listing = model.listing
    if (listing == null) {
        Empty(model)
        return
    }
    val fix = model.where.location
    var anchor by remember { mutableStateOf<Location?>(null) }
    LaunchedEffect(fix) {
        val last = anchor
        if (fix != null && (last == null || last.distanceTo(fix) > RESORT_M)) anchor = fix
    }
    val clock by produceState(Instant.now()) {
        while (true) {
            delay(CLOCK_MS)
            value = Instant.now()
        }
    }
    val light = model.light
    val age = model.age
    // The time only when a filter compares with it, so the list is not arranged again each minute for nothing.
    val now = if (light.timed || age.days > 0) clock.epochSecond else 0L
    val filters = Filters(age, light, now, LocalDate.ofInstant(clock, ZoneId.systemDefault()), model.photoType, model.shows)
    val photos = model.photos
    val marks = model.marks
    val retaken = model.retaken
    val favorites = model.favorites
    val newSpots = model.newSpots
    val order = model.order
    val panes = model.panes
    val withMap = panes != Panes.PHOTOS
    val withList = panes != Panes.MAP
    val selected = model.selected?.let { model.bySha[it] }
    val shownKey = listOf<Any?>(photos, marks, retaken, favorites, newSpots, filters)
    val shown by produceState(model.shownCache?.shown ?: Shown(emptyList(), emptyMap()), shownKey) {
        val cached = model.shownCache
        if (cached != null && cached.key == shownKey) {
            value = cached.shown
            return@produceState
        }
        val started = SystemClock.elapsedRealtime()
        val result = withContext(Dispatchers.Default) { filters.shown(photos, model::status, favorites, newSpots) }
        model.shownCache = ShownCache(shownKey, result)
        value = result
        if (photos.isNotEmpty()) {
            Journal.event(
                "browse.shown",
                "shown" to result.photos.size,
                "total" to photos.size,
                "ms" to (SystemClock.elapsedRealtime() - started),
                "age_yr" to filters.age.years,
                "age_d" to filters.age.days,
                "light" to filters.light.name.lowercase(),
                "type" to filters.type.name.lowercase(),
                "shows_n" to filters.subjects.size,
            )
        }
    }
    // Thumbnail selection & ordering follow map centre; before a map opens, fall back to live GPS anchor.
    val sortCenter = model.mapCenter ?: anchor?.let { it.latitude to it.longitude }
    val arranged by produceState(Arranged(emptyList(), null), withList, shown, order, sortCenter) {
        if (!withList) {
            value = Arranged(emptyList(), null)
            return@produceState
        }
        val started = SystemClock.elapsedRealtime()
        val result = withContext(Dispatchers.Default) {
            Arranged(Arrange.items(shown.photos, order, sortCenter?.first, sortCenter?.second), sortCenter)
        }
        value = result
        if (shown.photos.isNotEmpty()) {
            Journal.event(
                "browse.arranged",
                "count" to result.items.size,
                "ms" to (SystemClock.elapsedRealtime() - started),
                "first" to order.first.name.lowercase(),
                "then" to order.then.name.lowercase(),
                "from_map" to (model.mapCenter != null),
                "has_center" to (sortCenter != null),
            )
        }
    }
    val oldestYears = remember(photos, filters.today) {
        var oldest: Photo? = null
        for (photo in photos) {
            if (photo.dated && (oldest == null || photo.ymd < oldest.ymd)) oldest = photo
        }
        oldest?.let { Format.years(it.day, filters.today) } ?: 0
    }
    // In the picked photo's place while none is picked: why nothing shows, or, with both panes, how to pick a photo.
    val hint = when {
        shown.photos.isEmpty() -> when (model.photoType) {
            PhotoType.REPHOTOS -> if (retaken.isEmpty()) "No rephotos yet: retake a photo and it becomes one" else "No rephoto passes these filters"
            PhotoType.NEW_SPOTS -> if (newSpots.isEmpty()) "No new spots yet: capture one from the map" else "No new spot passes these filters"
            PhotoType.HISTORIC -> "No historic photo passes these filters"
            PhotoType.MINE -> "None of your old photos pass these filters"
            PhotoType.ALL -> "No photo passes these filters"
        }
        panes == Panes.BOTH -> "Pick a photo in the list or on the map"
        else -> null
    }
    var viewing by remember { mutableStateOf(false) }
    val view = { viewing = true }
    // Kept in Browse so hiding/showing the photo pane preserves scroll position until map centre shifts.
    val grid = remember { LazyGridState() }
    var lastListCenter by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) {
        val wide = maxWidth > maxHeight
        // The pane alone takes the other's room too.
        val mapShare = if (withList) MAP_SHARE else MAP_SHARE + LIST_SHARE
        val listShare = if (withMap) LIST_SHARE else LIST_SHARE + MAP_SHARE
        Column(Modifier.fillMaxSize()) {
            Bars(model, oldestYears)
            model.problem?.let { Banner(it) }
            if (!model.hasKey) Banner("No storage key yet, so library photos cannot download: push inbox/key.json and inbox/photos.json via adb.")
            if (!withMap) ViewBar(model, shown.kinds, shown.types, wide)
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    if (withList) {
                        ListPane(
                            model, arranged, grid,
                            lastCenter = lastListCenter,
                            onCenterSettled = { lastListCenter = it },
                            modifier = Modifier.weight(listShare).fillMaxHeight(),
                        )
                    }
                    if (withMap) {
                        MapPane(model, shown.photos, shown.kinds, shown.types, sortCenter, selected, wide, Modifier.weight(mapShare).fillMaxHeight())
                    }
                    val side = Modifier.weight(DETAIL_SHARE).fillMaxHeight()
                    if (selected != null) DetailPane(model, selected, wide = true, view, side) else hint?.let { Hint(it, side) }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    if (withMap) {
                        MapPane(model, shown.photos, shown.kinds, shown.types, sortCenter, selected, wide, Modifier.weight(mapShare).fillMaxWidth())
                    }
                    if (selected != null) {
                        DetailPane(model, selected, wide = false, view, Modifier.weight(DETAIL_SHARE).fillMaxWidth())
                    } else {
                        hint?.let { Hint(it, Modifier.fillMaxWidth()) }
                    }
                    // With none picked, the photos take the picked photo's room too.
                    if (withList) {
                        val share = if (selected != null) listShare else listShare + DETAIL_SHARE
                        ListPane(
                            model, arranged, grid,
                            lastCenter = lastListCenter,
                            onCenterSettled = { lastListCenter = it },
                            modifier = Modifier.weight(share).fillMaxWidth(),
                        )
                    }
                }
            }
        }
        if (viewing && selected != null) {
            FullPhoto(model, selected) { viewing = false }
        } else {
            Action(
                "Back",
                {
                    Journal.event("browse.back_exit")
                    activity?.moveTaskToBack(true)
                },
                outlined = true,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
                    .systemGestureExclusion()
                    .background(Color.Black, RoundedCornerShape(10.dp)),
            )
        }
    }
}

/** A line in the picked photo's place while none is picked. */
@Composable
private fun Hint(text: String, modifier: Modifier) {
    Box(modifier.padding(12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = Type.body)
    }
}

@Composable
private fun Empty(model: Model) {
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        if (model.loading) {
            Text("Reading the list", style = Type.head)
        } else {
            Text("No photos yet", style = Type.head)
            Text("Push inbox/photos.json via adb, or tap New spot.", style = Type.body)
        }
        model.problem?.let { Banner(it) }
    }
}

@Composable
private fun Banner(text: String) {
    Text(
        text,
        style = Type.label,
        modifier = Modifier.fillMaxWidth().background(Palette.Skip).padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/**
 * The filters, age and light, then the list's order: chips that open menus, on one line when they fit; at its end, how
 * close the GPS fix is.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Bars(model: Model, oldestYears: Int) {
    val age = model.age
    // The last day and week first, to try the app out on the day.
    val ages = listOf(Age(years = 0, days = 1), Age(years = 0, days = 7)) + (0..max(age.years, oldestYears)).map { Age(it) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ChipMenu(ageName(age), ages, ::ageName, { model.age = it }, picked = age != Age(0))
            ChipMenu(model.light.short, Light.entries, { it.label }, { model.light = it }, picked = model.light != Light.ANY)
            KeyMenu(model.order.first) { model.order = model.order.copy(first = it) }
            Text("then", style = Type.chip, modifier = Modifier.align(Alignment.CenterVertically))
            KeyMenu(model.order.then) { model.order = model.order.copy(then = it) }
        }
        Accuracy(model, Modifier.padding(start = 6.dp))
    }
}

/** The GPS fix's accuracy ("±5m"), or "No GPS"; on its own, so only it follows each fix. */
@Composable
private fun Accuracy(model: Model, modifier: Modifier) {
    val fix = model.where.location
    Text(fix?.let { "\u00B1${Format.distance(it.accuracy.toDouble())}" } ?: "No GPS", style = Type.fine, maxLines = 1, modifier = modifier)
}

private fun ageName(age: Age) = when {
    age.days == 1 -> "Last 24 h"
    age.days > 1 -> "Last ${age.days} days"
    age.years == 0 -> "Any age"
    else -> "\u2265 ${age.years} yr"
}

/**
 * The photos near the map centre, in the list's order, in [grid]. Scrolls back to the top when the map shifts to a
 * new centre, and stays in place when thumbnails are selected or while live GPS updates.
 */
@Composable
private fun ListPane(
    model: Model,
    arranged: Arranged,
    grid: LazyGridState,
    lastCenter: Pair<Double, Double>?,
    onCenterSettled: (Pair<Double, Double>) -> Unit,
    modifier: Modifier,
) {
    val atTop = remember(arranged) {
        Snapshot.withoutReadObservation { grid.firstVisibleItemIndex == 0 && grid.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(arranged) {
        val next = arranged.center ?: return@LaunchedEffect
        val centerMoved = lastCenter != null && next != lastCenter
        onCenterSettled(next)
        if (centerMoved) grid.scrollToItem(0) else if (atTop) grid.requestScrollToItem(0)
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(CELL_MIN),
        modifier = modifier,
        state = grid,
        contentPadding = PaddingValues(bottom = 68.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(arranged.items, key = { _, it -> it.photo.sha256 }) { index, item ->
            val photo = item.photo
            Cell(model, photo, selected = model.selected == photo.sha256) {
                model.pick(photo.sha256, "list", index)
            }
        }
    }
}

/**
 * A photo in the list: its thumbnail, how far it is from current live GPS and which way written on it, a star on a
 * favorite, how many takes on a rephoto, and a red border while selected.
 */
@Composable
private fun Cell(model: Model, photo: Photo, selected: Boolean, onClick: () -> Unit) {
    val hasThumbOrKept = photo.sha256 in model.downloads.thumbs || photo.sha256 in model.downloads.kept
    // Again when the key arrives or if a corrupt cached file was invalidated: skip download when thumbnail is already kept.
    DisposableEffect(photo.sha256, model.hasKey, hasThumbOrKept) {
        if (hasThumbOrKept) return@DisposableEffect onDispose { }
        val job = model.scope.launch {
            delay(CELL_WAIT_MS)
            model.downloads.want(photo)
        }
        onDispose {
            job.cancel()
            model.downloads.drop(photo)
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).clickable(onClick = onClick)) {
        Thumb(model, photo, Modifier.fillMaxSize())
        val retakes = model.retakesOf(photo)
        if (retakes.isNotEmpty()) Takes(retakes.size + 1, Modifier.align(Alignment.TopStart).padding(3.dp))
        if (photo.sha256 in model.favorites) {
            val kind = model.favoriteKind(photo)
            Image(Glyphs.markOf(kind), favoriteName(kind), Modifier.align(Alignment.TopEnd).padding(3.dp).size(18.dp))
        }
        CellAway(model, photo, Modifier.align(Alignment.BottomStart).padding(horizontal = 5.dp, vertical = 3.dp))
        if (selected) Box(Modifier.fillMaxSize().border(3.dp, Palette.Picked))
    }
}

/** Distance and compass direction from current live GPS on its own, so GPS ticks never re-sort the grid. */
@Composable
private fun CellAway(model: Model, photo: Photo, modifier: Modifier) {
    val fix = model.where.location ?: return
    val meters = Geo.meters(fix.latitude, fix.longitude, photo.lat, photo.lng)
    val bearing = Geo.bearing(fix.latitude, fix.longitude, photo.lat, photo.lng)
    Lettering(Format.away(meters, bearing), modifier)
}

/** What a favorite's mark says it is, for the screen reader. */
private fun favoriteName(kind: Favorite) = when (kind) {
    Favorite.OWN -> "Favorite"
    Favorite.HISTORIC -> "Historic photo"
    Favorite.NEW_SPOT -> "New spot"
}

/** A rephoto's mark in the list: how many takes there are of it, the old photo and each retake. */
@Composable
private fun Takes(count: Int, modifier: Modifier) {
    Text(
        "$count takes",
        style = Type.fine.copy(fontWeight = FontWeight.Bold),
        color = Color.Black,
        maxLines = 1,
        modifier = modifier.clip(RoundedCornerShape(4.dp)).background(Palette.Rephoto)
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
fun Thumb(model: Model, photo: Photo, modifier: Modifier) {
    val sha = photo.sha256
    val hasFile = sha in model.downloads.thumbs || sha in model.downloads.kept
    val image by produceState(Thumbs.cached(sha), sha, hasFile) {
        if (hasFile && value == null) {
            val loaded = withContext(Dispatchers.IO) { runCatching { Thumbs.load(model.store, sha) } }
            loaded.onSuccess { img ->
                value = img
                if (img != null) model.downloads.markThumbPresent(sha)
            }.onFailure { err ->
                model.onCorruptPhoto(photo, err)
            }
        }
    }
    Box(modifier.background(Palette.Well), contentAlignment = Alignment.Center) {
        val shown = image
        if (shown != null) {
            Image(shown, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(downloadText(model.downloads.states[sha]), style = Type.small, maxLines = 1)
        }
    }
}

fun downloadText(state: Downloads.State?): String = when (state) {
    null -> ""
    Downloads.State.Waiting -> "waiting"
    is Downloads.State.Loading ->
        if (state.total > 0) Format.percent(state.done.toDouble() / state.total) else Format.megabytes(state.done)
    is Downloads.State.Failed -> "failed"
}

/**
 * The picked photo: beside the list and map on a wide screen, the picture above its facts and no taller than the pane;
 * on a tall one, a band between them, the picture beside its facts and as large as leaving them [FACTS_MIN] allows. On
 * the picture: Close, which picks none, and how far it is from him. A tap on the picture calls [onView], to see it on
 * the whole screen.
 */
@Composable
private fun DetailPane(model: Model, photo: Photo, wide: Boolean, onView: () -> Unit, modifier: Modifier) {
    val sha = photo.sha256
    LaunchedEffect(sha, model.hasKey) { model.downloads.want(photo) }
    val kept = sha in model.downloads.kept
    val state = model.downloads.states[sha]
    BoxWithConstraints(modifier) {
        val side = max(constraints.maxWidth, constraints.maxHeight)
        val image by produceState<ImageBitmap?>(Thumbs.cached(sha), sha, kept, side) {
            value = Thumbs.cached(sha)
            if (kept) {
                model.touchPhoto(sha)
                val loaded = withContext(Dispatchers.IO) { runCatching { Images.decode(model.store.original(sha), side).asImageBitmap() } }
                loaded.onSuccess { value = it }
                    .onFailure { err -> model.onCorruptPhoto(photo, err) }
            }
        }
        val picture = @Composable { pictureModifier: Modifier ->
            Box(
                pictureModifier.background(Palette.Well).clickable(enabled = image != null, onClick = onView),
                contentAlignment = Alignment.Center,
            ) {
                val shown = image
                if (shown != null) {
                    Image(shown, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                } else {
                    Text(
                        if (state is Downloads.State.Failed) state.why else downloadText(state).ifEmpty { "waiting" },
                        style = Type.body,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Disc(Glyphs.close, "Close", { model.pick(null, "close") }, Modifier.align(Alignment.TopStart).padding(6.dp))
                FromHim(model, photo, Modifier.align(Alignment.BottomStart).padding(horizontal = 8.dp, vertical = 6.dp))
            }
        }
        // 16 dp: the padding each side, and above and below.
        val tallest = (maxHeight - 16.dp).coerceAtLeast(0.dp)
        if (wide) {
            val size = frame(photo, maxWidth - 16.dp, tallest)
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                picture(Modifier.align(Alignment.CenterHorizontally).size(size))
                Facts(model, photo)
            }
        } else {
            // 24 dp: the padding each side and the gap between the photo and its facts.
            val widest = maxWidth - 24.dp - FACTS_MIN
            Row(Modifier.fillMaxSize().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                picture(Modifier.size(frame(photo, widest, tallest)))
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Facts(model, photo)
                }
            }
        }
    }
}

/** The picked photo's frame: as large as [widest] by [tallest] holds at its shape, and at least [PICTURE_MIN] wide. */
private fun frame(photo: Photo, widest: Dp, tallest: Dp): DpSize {
    val room = widest.coerceAtLeast(0.dp)
    val width = (tallest * photo.aspect).coerceAtMost(room).coerceAtLeast(minOf(PICTURE_MIN, room))
    return DpSize(width, minOf(tallest, width / photo.aspect))
}

/** How far [photo] is from him and which way; on its own, so only it follows each GPS fix. */
@Composable
private fun FromHim(model: Model, photo: Photo, modifier: Modifier) {
    val fix = model.where.location ?: return
    val meters = Geo.meters(fix.latitude, fix.longitude, photo.lat, photo.lng)
    val away = Format.away(meters, Geo.bearing(fix.latitude, fix.longitude, photo.lat, photo.lng))
    Lettering(if (away == "0m") "0m from you" else "$away of you", modifier)
}

/**
 * When it was taken, how sure its place is and non-GPS placement note if any, how many takes there are of a rephoto,
 * and what to do with it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Facts(model: Model, photo: Photo) {
    // The day, the date and the time wrap apart, so a narrow column cuts off none of them. A historic photo has its
    // title, and its holder's date for the time.
    if (photo.historic) photo.title?.takeIf { it.isNotBlank() }?.let { Text(it, style = Type.body) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Taken", style = Type.label, maxLines = 1, modifier = Modifier.alignByBaseline())
        if (photo.historic) {
            Text(photo.dateWords, style = Type.value, maxLines = 1, modifier = Modifier.alignByBaseline())
        } else {
            Text(Format.weekday(photo.day), style = Type.value, maxLines = 1, modifier = Modifier.alignByBaseline())
            Text(Format.date(photo.day), style = Type.value, maxLines = 1, modifier = Modifier.alignByBaseline())
            Text(photo.takenAt.format(TIME), style = Type.value, maxLines = 1, modifier = Modifier.alignByBaseline())
        }
    }
    Field("Place", photo.radius?.let { "\u00B1${Format.distance(it.toDouble())}" } ?: "its GPS")
    placeNote(photo)?.let { Text(it, style = Type.body) }
    val retakes = model.retakesOf(photo)
    if (retakes.isNotEmpty()) Field("Rephoto", "${retakes.size + 1} takes")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Action("Retake", {
            val fix = model.where.location
            val dist = fix?.let { Journal.round1(Geo.meters(it.latitude, it.longitude, photo.lat, photo.lng)) }
            Journal.event("browse.action", "action" to "retake", "sha" to photo.sha256.take(12), "kept" to (photo.sha256 in model.downloads.kept), "dist_m" to dist)
            model.screen = Screen.Camera(photo.sha256)
        }, fill = Color.White, ink = Color.Black)
        retakes.lastOrNull()?.let { latest ->
            val label = if (retakes.size == 1) "Pair" else "Pair (${retakes.size})"
            Action(label, {
                Journal.event("browse.action", "action" to "pair", "sha" to photo.sha256.take(12), "retake_id" to latest.id)
                model.screen = Screen.Pair(latest.id)
            }, fill = Palette.Rephoto, ink = Color.Black)
        }
        Action("Go to", {
            Journal.event("browse.action", "action" to "go_to", "sha" to photo.sha256.take(12))
            model.centerMapOn(photo, "detail", showMap = true)
        }, outlined = true)
        Action(if (model.status(photo) == Status.SKIPPED) "Undo never" else "Never", { model.toggleSkip(photo) }, outlined = true)
        Star(photo.sha256 in model.favorites, { model.toggleFavorite(photo) })
    }
}

/**
 * The picked photo on the whole screen, as large as it fits: pinch or double-tap to zoom in, drag to move about; Back
 * on lower-left returns to Browse.
 */
@Composable
private fun FullPhoto(model: Model, photo: Photo, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val sha = photo.sha256
    val kept = sha in model.downloads.kept
    var maxZoom by remember(sha) { mutableFloatStateOf(1f) }
    DisposableEffect(sha) {
        val opened = SystemClock.elapsedRealtime()
        Journal.event("photo.full_open", "sha" to sha.take(12), "kept" to kept)
        onDispose {
            Journal.event("photo.full_close", "sha" to sha.take(12), "dwell_ms" to (SystemClock.elapsedRealtime() - opened), "max_zoom" to Journal.round2(maxZoom.toDouble()))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        // Twice the screen's longer side, so a photo zoomed in still has detail to show.
        val side = 2 * max(constraints.maxWidth, constraints.maxHeight)
        val image by produceState<ImageBitmap?>(Thumbs.cached(sha), sha, kept, side) {
            if (kept) {
                model.touchPhoto(sha)
                val loaded = withContext(Dispatchers.IO) { runCatching { Images.decode(model.store.original(sha), side).asImageBitmap() } }
                loaded.onSuccess { value = it }
                    .onFailure { err -> model.onCorruptPhoto(photo, err) }
            }
        }
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        var scale by remember(sha) { mutableFloatStateOf(1f) }
        var offset by remember(sha) { mutableStateOf(Offset.Zero) }
        // Moved no further than keeps the zoomed frame over the whole screen.
        fun held(at: Offset) = Offset(
            at.x.coerceIn(-width * (scale - 1) / 2, width * (scale - 1) / 2),
            at.y.coerceIn(-height * (scale - 1) / 2, height * (scale - 1) / 2),
        )
        val shown = image
        if (shown != null) {
            Image(
                shown,
                null,
                Modifier.fillMaxSize()
                    .pointerInput(sha, width, height) {
                        detectTapGestures(onDoubleTap = {
                            scale = if (scale > 1f) 1f else DOUBLE_TAP_ZOOM
                            if (scale > maxZoom) maxZoom = scale
                            offset = held(offset)
                        })
                    }
                    .pointerInput(sha, width, height) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                            if (scale > maxZoom) maxZoom = scale
                            offset = held(offset + pan)
                        }
                    }
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                contentScale = ContentScale.Fit,
            )
        } else {
            Text(
                downloadText(model.downloads.states[sha]).ifEmpty { "waiting" },
                style = Type.body,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        Action(
            "Back",
            onClose,
            outlined = true,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(12.dp)
                .systemGestureExclusion()
                .background(Color.Black, RoundedCornerShape(10.dp)),
        )
        Lettering(
            if (photo.historic) photo.dateWords else "${Format.weekday(photo.day)} ${Format.date(photo.day)} ${photo.takenAt.format(TIME)}",
            Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.displayCutout).padding(horizontal = 12.dp, vertical = 14.dp),
        )
    }
}
