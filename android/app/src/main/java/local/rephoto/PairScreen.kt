package local.rephoto

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import java.time.OffsetDateTime
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The controls beside or below the picture get at least this; the picture gets the rest, at the old photo's shape. */
private val PANEL_MIN = 260.dp

/** The old photo and its retake, flipped by a touch or blinking, the retake lined up with the old one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairScreen(model: Model, retake: Retake, photo: Photo) {
    val context = LocalContext.current
    val sha = photo.sha256
    val kept = sha in model.downloads.kept
    val alignment = retake.align
    LaunchedEffect(sha, model.hasKey) { model.downloads.want(photo) }
    LaunchedEffect(kept, alignment?.problem, alignment?.version) {
        if (!kept) return@LaunchedEffect
        // None while it aligns, or for a retake brought back from its note, or one whose aligning the app's end cut short.
        if (alignment == null) {
            if (!model.aligning(retake.id)) model.realign(retake, photo)
        } else if (alignment.problem == Align.NOT_DOWNLOADED || alignment.version < Align.VERSION) model.realign(retake, photo)
    }
    var showOld by remember { mutableStateOf(false) }
    var blink by remember { mutableStateOf(false) }
    var asTaken by remember { mutableStateOf(true) }
    var flips by remember(retake.id) { mutableIntStateOf(0) }
    var usedBlink by remember(retake.id) { mutableStateOf(false) }
    var usedReshaped by remember(retake.id) { mutableStateOf(false) }
    val latestAlignment by rememberUpdatedState(alignment)
    DisposableEffect(retake.id) {
        val opened = SystemClock.elapsedRealtime()
        val all = model.retakesOf(photo)
        val at = all.indexOfFirst { it.id == retake.id }
        Journal.event(
            "pair.open",
            "retake_id" to retake.id,
            "sha" to sha.take(12),
            "retake_n" to (at + 1).takeIf { at >= 0 },
            "retake_total" to all.size,
            "good" to alignment?.good,
            "inliers" to alignment?.inliers,
            "coverage_pct" to alignment?.coverage?.let(Journal::pct),
            "problem" to alignment?.problem,
            "kept" to kept,
        )
        onDispose {
            val a = latestAlignment
            Journal.event(
                "pair.close",
                "retake_id" to retake.id,
                "sha" to sha.take(12),
                "dwell_ms" to (SystemClock.elapsedRealtime() - opened),
                "flips" to flips,
                "used_blink" to usedBlink,
                "used_reshaped" to usedReshaped,
                "good" to a?.good,
                "problem" to a?.problem,
            )
        }
    }
    LaunchedEffect(blink) {
        while (blink) {
            delay(BLINK_MS)
            showOld = !showOld
        }
    }
    val newTaken = remember(retake.taken) { OffsetDateTime.parse(retake.taken) }
    val newDay = newTaken.toLocalDate()
    val oldTime = photo.takenAt.toLocalTime()
    val newTime = newTaken.toLocalTime()
    val aligned = alignment != null && alignment.problem == null && model.store.aligned(retake.id).isFile

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) {
        val wide = constraints.maxWidth > constraints.maxHeight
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
        val useAligned = aligned && !asTaken
        val newer by produceState<ImageBitmap?>(null, retake.id, useAligned, side) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    if (useAligned) Images.decode(model.store.aligned(retake.id), side)
                    else Images.decode(context, Uri.parse(retake.uri), side)
                }.getOrNull()?.asImageBitmap()
            }
        }

        val boxWidth = with(density) { boxW.toDp() }
        val boxHeight = with(density) { boxH.toDp() }
        PictureAndPanel(
            wide,
            if (wide) boxWidth else boxHeight,
            picture = { area ->
                Box(area, contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(boxWidth, boxHeight)
                            .background(Palette.Well)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onPress = {
                                        blink = false
                                        showOld = !showOld
                                        flips += 1
                                        Journal.event("pair.flip", "retake_id" to retake.id, "showing" to if (showOld) "old" else "new", "via" to "tap")
                                    },
                                )
                            },
                    ) {
                        val shown = if (showOld) old else newer
                        shown?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                        if (shown == null) {
                            Text(
                                if (showOld) "Old photo: ${downloadText(model.downloads.states[sha]).ifEmpty { "waiting" }}" else "Opening the new photo",
                                style = Type.label,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                        Badge(
                            when {
                                !showOld -> "NEW ${Format.date(newDay)} ${Format.clock(newTime)}"
                                photo.historic -> "OLD ${photo.dateWords}"
                                else -> "OLD ${Format.date(photo.day)} ${Format.clock(oldTime)}"
                            },
                            fill = if (showOld) Color.White else Palette.Accent,
                            ink = if (showOld) Color.Black else Color.White,
                            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                        )
                    }
                }
            },
            panel = { area ->
                Column(area.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(verdict(alignment), style = Type.head)
                        // A historic photo's date is a year at best, so its span is in years, and it has no time of day.
                        if (!photo.historic) {
                            Text("${Format.span(photo.day, newDay)} later", style = Type.big)
                            Field("Time of day", Format.timeOfDay(oldTime, newTime))
                        } else if (photo.dated) {
                            Text("${newDay.year - photo.year} years later", style = Type.big)
                        }
                        val all = model.retakesOf(photo)
                        if (all.size > 1) Steps(model, all, retake)
                        if (alignment != null && alignment.problem == null) {
                            Field("Points in common", Format.count(alignment.inliers))
                            Field("Frame covered", Format.percent(alignment.coverage))
                        }
                        alignment?.problem?.let { Text(it, style = Type.body) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Chip("Old", showOld && !blink, {
                                blink = false
                                showOld = true
                                flips += 1
                                Journal.event("pair.flip", "retake_id" to retake.id, "showing" to "old", "via" to "chip")
                            })
                            Chip("New", !showOld && !blink, {
                                blink = false
                                showOld = false
                                flips += 1
                                Journal.event("pair.flip", "retake_id" to retake.id, "showing" to "new", "via" to "chip")
                            })
                            Chip("Blink", blink, {
                                blink = !blink
                                if (blink) usedBlink = true
                                Journal.event("pair.blink", "retake_id" to retake.id, "on" to blink)
                            })
                        }
                        if (aligned) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Chip("As taken", asTaken, {
                                    asTaken = true
                                    Journal.event("pair.form", "retake_id" to retake.id, "form" to "as_taken")
                                })
                                Chip("Reshaped", !asTaken, {
                                    asTaken = false
                                    usedReshaped = true
                                    Journal.event("pair.form", "retake_id" to retake.id, "form" to "reshaped")
                                })
                            }
                        }
                    }
                    FlowRow(
                        Modifier.padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Action("Done", {
                            Journal.event("pair.action", "retake_id" to retake.id, "action" to "done")
                            model.screen = Screen.Browse
                        })
                        Action("Retake again", {
                            Journal.event("pair.action", "retake_id" to retake.id, "action" to "retake_again")
                            model.screen = Screen.Camera(sha)
                        }, outlined = true)
                        if (alignment?.problem != null && kept) {
                            Action("Reshape again", {
                                Journal.event("pair.action", "retake_id" to retake.id, "action" to "reshape_again")
                                model.realign(retake, photo)
                            }, outlined = true)
                        }
                    }
                }
            },
        )
    }
}

/** Which of a rephoto's retakes, [all], oldest first, this is, and steps to the one before it and after it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Steps(model: Model, all: List<Retake>, retake: Retake) {
    val at = all.indexOfFirst { it.id == retake.id }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Retake ${at + 1} of ${all.size}", style = Type.label, modifier = Modifier.align(Alignment.CenterVertically))
        if (at > 0) Action("Earlier", {
            Journal.event("pair.action", "retake_id" to retake.id, "action" to "earlier")
            model.screen = Screen.Pair(all[at - 1].id)
        }, outlined = true)
        if (at in 0 until all.lastIndex) Action("Later", {
            Journal.event("pair.action", "retake_id" to retake.id, "action" to "later")
            model.screen = Screen.Pair(all[at + 1].id)
        }, outlined = true)
    }
}

private fun verdict(alignment: local.rephoto.Alignment?): String = when {
    alignment == null -> "Reshaping"
    alignment.problem != null -> "Could not reshape"
    alignment.good -> "A good new version of the same photo"
    else -> "Not a close match"
}
