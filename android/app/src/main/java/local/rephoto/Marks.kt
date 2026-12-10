package local.rephoto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * User marks on one old photo, synced via marks.json: a favorite, to visit
 * and retake, and skipped, of no use for a retake, each with when he last gave or took back that answer, in
 * milliseconds since 1970 UTC, or null for never.
 */
@Serializable
data class Mark(
    val favorite: Boolean = false,
    @SerialName("favorite_at") val favoriteAt: Long? = null,
    val skipped: Boolean = false,
    @SerialName("skipped_at") val skippedAt: Long? = null,
)

/** The answer that wins of two (answer, when): the later; one never given loses; at the same millisecond, yes. */
fun later(ours: Pair<Boolean, Long?>, theirs: Pair<Boolean, Long?>): Pair<Boolean, Long?> {
    val (ourAnswer, ourAt) = ours
    val (theirAnswer, theirAt) = theirs
    return when {
        theirAt == null -> ours
        ourAt == null || theirAt > ourAt -> theirs
        theirAt == ourAt && theirAnswer && !ourAnswer -> theirs
        else -> ours
    }
}

/**
 * [ours] with [theirs] merged in, each photo and each question apart, by [later]: matches server-side mark merge
 * by the same rule, so after a push both hold the same.
 */
fun mergeMarks(ours: Map<String, Mark>, theirs: Map<String, Mark>): Map<String, Mark> {
    val merged = ours.toMutableMap()
    for ((sha, mark) in theirs) {
        val mine = ours[sha] ?: Mark()
        val (favorite, favoriteAt) = later(mine.favorite to mine.favoriteAt, mark.favorite to mark.favoriteAt)
        val (skipped, skippedAt) = later(mine.skipped to mine.skippedAt, mark.skipped to mark.skippedAt)
        val next = Mark(favorite, favoriteAt, skipped, skippedAt)
        if (next != mine) merged[sha] = next
    }
    return merged
}

/**
 * Legacy mark formats: skips ({sha256: "skip"}) and favorites ([sha256]), without timestamps, each
 * answer given when its file last changed, the latest it can have been.
 */
fun marksBefore(skips: Map<String, String>, skipsAt: Long, favorites: Set<String>, favoritesAt: Long): Map<String, Mark> {
    val skipped = skips.filterValues { it == "skip" }.keys
    return (skipped + favorites).associateWith { sha ->
        Mark(
            favorite = sha in favorites, favoriteAt = if (sha in favorites) favoritesAt else null,
            skipped = sha in skipped, skippedAt = if (sha in skipped) skipsAt else null,
        )
    }
}
