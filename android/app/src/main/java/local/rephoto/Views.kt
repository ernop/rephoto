package local.rephoto

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * The panes Browse gives its room under the chips to: the map and the photos, the picked photo between
 * them; the map alone; or the photos alone. The one alone takes the other's room, and the picked photo
 * shows with either.
 */
enum class Panes(val label: String) {
    BOTH("Map and photos"),
    MAP("Map"),
    PHOTOS("Photos"),
}

/**
 * What Browse's view controls sit on: the map, where they are pale so it stays in front, as its other buttons are; or
 * black, in a line of their own while the map is put away, where they look as the chips do. Either way a control that
 * is on is the other way round.
 */
enum class Ground { MAP, BLACK }

private val SHAPE = RoundedCornerShape(8.dp)

private fun fill(on: Boolean, ground: Ground): Color = when (ground) {
    Ground.MAP -> if (on) Color.Black else Color.White.copy(alpha = 0.8f)
    Ground.BLACK -> if (on) Color.White else Color.Black
}

private fun ink(on: Boolean, ground: Ground): Color = if (on == (ground == Ground.MAP)) Color.White else Color.Black

/** On black a control is edged in white, as a chip is. */
private fun Modifier.edged(ground: Ground): Modifier = if (ground == Ground.BLACK) border(1.5.dp, Color.White, SHAPE) else this

/** The view controls in a line of their own under the chips while the map is put away, each where the map has it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewBar(model: Model, kinds: Map<String, Int>, types: Map<PhotoType, Int>, wide: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TypeAndShows(model, kinds, types, Ground.BLACK)
        }
        PanesSwitch(model, wide, Ground.BLACK, Modifier.padding(start = 6.dp))
    }
}

/**
 * Which panes Browse shows, a segment each with the current one lit: Map and photos, Map, Photos. The lit Map or Photos
 * pressed again goes back to Map and photos, as a mode pressed again does on the pair's page.
 */
@Composable
fun PanesSwitch(model: Model, wide: Boolean, ground: Ground, modifier: Modifier = Modifier) {
    Row(modifier.height(36.dp).clip(SHAPE).edged(ground).selectableGroup()) {
        Panes.entries.forEach { panes ->
            val on = panes == model.panes
            Box(
                Modifier.size(36.dp).background(fill(on, ground))
                    .selectable(selected = on, role = Role.RadioButton) { model.panes = if (on) Panes.BOTH else panes },
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph(panes, wide), contentDescription = panes.label, modifier = Modifier.size(22.dp), tint = ink(on, ground))
            }
        }
    }
}

/** Map and photos drawn as the panes stand: stacked upright, side by side sideways. */
private fun glyph(panes: Panes, wide: Boolean): ImageVector = when (panes) {
    Panes.BOTH -> if (wide) Glyphs.sideBySide else Glyphs.stacked
    Panes.MAP -> Glyphs.map
    Panes.PHOTOS -> Glyphs.photos
}

/** Which photos Browse shows: Type, then Shows. */
@Composable
fun TypeAndShows(model: Model, kinds: Map<String, Int>, types: Map<PhotoType, Int>, ground: Ground) {
    TypeButton(model, types, ground)
    ShowsButton(model, kinds, ground)
}

/** Filters Browse by photo source/type: all, my old photos, historic, new spots, or rephotos. */
@Composable
private fun TypeButton(model: Model, types: Map<PhotoType, Int>, ground: Ground) {
    val current = model.photoType
    val (bg, fg) = when (current) {
        PhotoType.ALL -> fill(false, ground) to ink(false, ground)
        PhotoType.REPHOTOS -> Palette.Rephoto to Color.Black
        PhotoType.HISTORIC -> Palette.Historic to Color.White
        PhotoType.NEW_SPOTS -> Palette.Favorite to Color.Black
        PhotoType.MINE -> fill(true, ground) to ink(true, ground)
    }
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.height(36.dp).clip(SHAPE)
                .background(bg)
                .edged(ground)
                .clickable { open = true }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(current.short, style = Type.chip, color = fg, maxLines = 1)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = Color.Black,
            modifier = Modifier.border(1.5.dp, Color.White),
        ) {
            PhotoType.entries.forEach { option ->
                Kind(option.label, types[option] ?: 0, on = current == option) {
                    model.photoType = option
                    Journal.event("filter.type", "type" to option.name.lowercase())
                    open = false
                }
            }
        }
    }
}

/**
 * Which kinds of photo Browse shows, by subject: every kind until the user picks some, then only
 * those, lit while chosen. The menu lists each kind in server order with counts left by other filters
 * it; a tap adds or takes away a kind and leaves the menu open for the next, and Any kind clears the choice.
 */
@Composable
private fun ShowsButton(model: Model, kinds: Map<String, Int>, ground: Ground) {
    val subjects = model.listing?.subjects.orEmpty().mapNotNull { pair -> if (pair.size == 2) pair[0] to pair[1] else null }
    if (subjects.isEmpty()) return
    val names = subjects.toMap()
    val chosen = model.shows
    // A kind no photo has now stays in the menu while chosen, so he can take it away.
    val offered = (subjects.map { it.first } + (kinds.keys + chosen).filter { it !in names }.sorted())
        .filter { (kinds[it] ?: 0) > 0 || it in chosen }
    val picked = offered.filter { it in chosen }
    val text = when (picked.size) {
        0 -> "Any kind"
        1, 2 -> picked.joinToString(", ") { names[it] ?: it }
        else -> "${picked.size} kinds"
    }
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.height(36.dp).clip(SHAPE)
                .background(fill(chosen.isNotEmpty(), ground))
                .edged(ground)
                .clickable { open = true }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = Type.chip, color = ink(chosen.isNotEmpty(), ground), maxLines = 1)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = Color.Black,
            modifier = Modifier.border(1.5.dp, Color.White),
        ) {
            Kind("Any kind", kinds.values.sum(), on = chosen.isEmpty()) {
                model.shows = emptySet()
                open = false
            }
            offered.forEach { value ->
                Kind(names[value] ?: value, kinds[value] ?: 0, on = value in chosen) {
                    model.shows = if (value in chosen) chosen - value else chosen + value
                }
            }
        }
    }
}

/** A kind in the Shows menu and how many photos are of it: white while chosen, as a picked chip is. */
@Composable
private fun Kind(name: String, count: Int, on: Boolean, onClick: () -> Unit) {
    val ink = if (on) Color.Black else Color.White
    DropdownMenuItem(
        text = { Text(name, style = Type.label, color = ink, maxLines = 1) },
        trailingIcon = { Text(Format.count(count), style = Type.value, color = ink, maxLines = 1) },
        onClick = onClick,
        modifier = if (on) Modifier.background(Color.White) else Modifier,
    )
}
