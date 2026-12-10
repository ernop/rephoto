package local.rephoto

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream

private val atomicTempSeq = AtomicInteger()

/**
 * Writes [target] via a sibling `.part` file with optional `fsync` before an atomic rename, deleting the `.part` file
 * if writing or moving fails so [target] is never left partial or zero-byte.
 */
fun writeAtomically(target: File, sync: Boolean = true, write: (OutputStream) -> Unit) {
    val parent = target.parentFile
    if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Could not create folder $parent")
    }
    val part = File(parent ?: File("."), "${target.name}.${atomicTempSeq.incrementAndGet()}.part")
    try {
        FileOutputStream(part).use { out ->
            write(out)
            out.flush()
            if (sync) out.fd.sync()
        }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        // Clean up any leftover legacy AtomicFile backup once a fresh write succeeds.
        File(parent ?: File("."), "${target.name}.bak").delete()
    } catch (t: Throwable) {
        part.delete()
        throw t
    }
}

/**
 * Returns [target] when present, or the legacy Android `AtomicFile` backup (`<name>.bak`) left after an interrupted
 * write; null when neither exists.
 */
fun openReadable(target: File): File? {
    if (target.isFile) return target
    val backup = File(target.parentFile ?: File("."), "${target.name}.bak")
    return if (backup.isFile) backup else null
}

@Serializable
data class CachedPhoto(
    val bytes: Long,
    @SerialName("used_at") val usedAt: Long,
    val shrunk: Boolean = false,
)

@Serializable
data class PhotoCacheState(
    val version: Int = 1,
    @SerialName("shrink_done") val shrinkDone: Boolean = false,
    val entries: Map<String, CachedPhoto> = emptyMap(),
)

data class PhotoCacheSnapshot(
    val state: PhotoCacheState,
    val thumbs: Set<String>,
    val totalBytes: Long,
    val removedZeroByteFiles: Int,
)

data class OrphanCleanupPlan(
    val dropPhotos: Set<String>,
    val dropThumbs: Set<String>,
    val dropAligned: Set<String>,
)

/**
 * Bounded LRU storage accounting and cleanup rules for downloaded 2,400 px photo copies in `files/photos/`,
 * their thumbnails in `files/thumbs/`, and aligned retakes in `files/aligned/`.
 */
object PhotoCache {
    const val MAX_BYTES = 2_500_000_000L
    const val TARGET_BYTES = 2_000_000_000L
    const val MIN_FREE_BYTES = 5_000_000_000L
    const val MIN_DOWNLOAD_FREE_BYTES = 500_000_000L

    /**
     * Loads `photo-cache.json` if present, removes 0-byte or temporary `.part`/`.new` files from [originalsDir] and
     * [thumbsDir], and reconciles the live sets on disk without failing if the index JSON was corrupt.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun reconcile(
        originalsDir: File,
        thumbsDir: File,
        indexFile: File,
        nowMs: Long = System.currentTimeMillis(),
        onWarn: (String, Throwable?) -> Unit = { _, _ -> },
    ): PhotoCacheSnapshot {
        val loaded = openReadable(indexFile)?.let { readable ->
            runCatching {
                readable.inputStream().use { Store.json.decodeFromStream<PhotoCacheState>(it) }
            }.onFailure { err ->
                onWarn("could not read ${indexFile.name}; rebuilding cache index from disk", err)
            }.getOrNull()
        } ?: PhotoCacheState()

        var removedZero = 0
        val nextEntries = HashMap<String, CachedPhoto>()
        var totalBytes = 0L

        if (originalsDir.isDirectory) {
            for (file in originalsDir.listFiles().orEmpty()) {
                val name = file.name
                if (name.endsWith(".part") || name.endsWith(".new")) {
                    file.delete()
                    continue
                }
                if (!file.isFile || !name.endsWith(".jpg")) continue
                val len = file.length()
                if (len <= 0L) {
                    file.delete()
                    removedZero += 1
                    continue
                }
                val sha = name.removeSuffix(".jpg")
                val prev = loaded.entries[sha]
                val usedAt = prev?.usedAt ?: file.lastModified().takeIf { it > 0L } ?: nowMs
                val shrunk = prev?.shrunk ?: false
                nextEntries[sha] = CachedPhoto(bytes = len, usedAt = usedAt, shrunk = shrunk)
                totalBytes += len
            }
        }

        val thumbs = HashSet<String>()
        if (thumbsDir.isDirectory) {
            for (file in thumbsDir.listFiles().orEmpty()) {
                val name = file.name
                if (name.endsWith(".part") || name.endsWith(".new")) {
                    file.delete()
                    continue
                }
                if (!file.isFile || !name.endsWith(".jpg")) continue
                if (file.length() <= 0L) {
                    file.delete()
                    removedZero += 1
                    continue
                }
                thumbs += name.removeSuffix(".jpg")
            }
        }

        val state = PhotoCacheState(
            version = loaded.version,
            shrinkDone = loaded.shrinkDone,
            entries = nextEntries,
        )
        return PhotoCacheSnapshot(state, thumbs, totalBytes, removedZero)
    }

    fun save(indexFile: File, state: PhotoCacheState) {
        writeAtomically(indexFile) { out ->
            out.write(Store.json.encodeToString(state).toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Picks unpinned cached originals to evict (oldest `usedAt` first) until total kept bytes fit within
     * [targetBytes] (whenever [maxBytes] was exceeded) and free space meets [minFreeBytes]. Thumbnails stay on disk.
     */
    fun planEviction(
        entries: Map<String, CachedPhoto>,
        pinned: Set<String>,
        usableSpaceBytes: Long,
        maxBytes: Long = MAX_BYTES,
        targetBytes: Long = TARGET_BYTES,
        minFreeBytes: Long = MIN_FREE_BYTES,
    ): List<String> {
        var totalBytes = 0L
        for (entry in entries.values) totalBytes += entry.bytes
        val overCap = if (totalBytes > maxBytes) (totalBytes - targetBytes).coerceAtLeast(0L) else 0L
        val lowDisk = if (usableSpaceBytes < minFreeBytes) (minFreeBytes - usableSpaceBytes).coerceAtLeast(0L) else 0L
        val needToFree = maxOf(overCap, lowDisk)
        if (needToFree <= 0L) return emptyList()

        val candidates = entries.entries
            .asSequence()
            .filter { it.key !in pinned }
            .sortedWith(compareBy<Map.Entry<String, CachedPhoto>> { it.value.usedAt }.thenBy { it.key })

        val chosen = ArrayList<String>()
        var freed = 0L
        for ((sha, entry) in candidates) {
            if (freed >= needToFree) break
            chosen += sha
            freed += entry.bytes
        }
        return chosen
    }

    /**
     * Finds skipped or dropped photos/thumbs and unreferenced `aligned/<id>.jpg` files to delete.
     * When [listedShas] is empty (no list loaded yet or quarantined), only explicitly skipped SHAs are dropped.
     */
    fun planOrphanCleanup(
        originals: Set<String>,
        thumbs: Set<String>,
        alignedIds: Set<String>,
        listedShas: Set<String>,
        skippedShas: Set<String>,
        pinnedShas: Set<String>,
        activeRetakeIds: Set<String>,
        aligningIds: Set<String>,
    ): OrphanCleanupPlan {
        val hasListing = listedShas.isNotEmpty()
        fun obsolete(sha: String): Boolean = sha in skippedShas || (hasListing && sha !in listedShas && sha !in pinnedShas)
        val dropPhotos = originals.filterTo(HashSet(), ::obsolete)
        val dropThumbs = thumbs.filterTo(HashSet(), ::obsolete)
        val dropAligned = alignedIds.filterTo(HashSet()) { id -> id !in activeRetakeIds && id !in aligningIds }
        return OrphanCleanupPlan(dropPhotos, dropThumbs, dropAligned)
    }

    /** Removes leftover temporary files in [dirs] (never pass `inbox/`!) and, on cold start, stale camera temp JPEGs. */
    fun sweepTempFiles(dirs: List<File>, cacheDir: File, cleanCameraTemps: Boolean) {
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            for (file in dir.listFiles().orEmpty()) {
                val name = file.name
                if (file.isFile && (name.endsWith(".part") || name.endsWith(".new"))) {
                    file.delete()
                }
            }
        }
        if (cleanCameraTemps && cacheDir.isDirectory) {
            for (file in cacheDir.listFiles().orEmpty()) {
                val name = file.name
                if (file.isFile && (name.startsWith("shot-") || name.startsWith("spot-")) && name.endsWith(".jpg")) {
                    file.delete()
                }
            }
        }
    }
}
