package local.rephoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Per-SHA mutex so thumbnail generation, shrinking, and UI reads never race on the same file. */
internal object PhotoLocks {
    private val locks = ConcurrentHashMap<String, Any>()
    fun forSha(sha: String): Any = locks.computeIfAbsent(sha) { Any() }
}

/**
 * The originals, downloaded only when shown: a photo in the list on screen, the photo picked, or the camera's overlay.
 * The latest asked goes first, three at a time; one that scrolls out of the list before its turn is forgotten. Each is
 * downloaded once and kept as its [Copies] copy until evicted by the LRU cache, while its thumbnail stays.
 * Main thread only.
 */
class Downloads(private val store: Store, private val scope: CoroutineScope) {
    sealed interface State {
        data object Waiting : State
        data class Loading(val done: Long, val total: Long) : State
        data class Failed(val why: String) : State
    }

    var b2: B2? = null

    /** Optional hook run before a download starts to free space if storage is low; returns false to abort cleanly. */
    var ensureDownloadSpace: (suspend () -> Boolean)? = null

    /** Optional hook run when cached photo entries or thumbnails change. */
    var onCacheChanged: (() -> Unit)? = null

    /** The downloads not kept yet, by SHA-256. */
    var states by mutableStateOf<Map<String, State>>(emptyMap())
        private set

    /** The 2,400 px copies currently on disk, by SHA-256. */
    var kept by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The 240 px thumbnails currently on disk, by SHA-256. */
    var thumbs by mutableStateOf<Set<String>>(emptySet())
        private set

    var keptBytes by mutableLongStateOf(0L)
        private set

    var shrinkDone: Boolean = false
        private set

    private val entries = HashMap<String, CachedPhoto>()
    private val queue = ArrayDeque<Photo>()
    private val running = HashSet<String>()
    private val retriedCorrupt = HashSet<String>()
    private val downloadSeq = AtomicInteger()

    fun loaded(snapshot: PhotoCacheSnapshot) {
        entries.clear()
        entries.putAll(snapshot.state.entries)
        shrinkDone = snapshot.state.shrinkDone
        kept = entries.keys.toSet()
        thumbs = snapshot.thumbs.toSet()
        keptBytes = recomputeBytes()
    }

    fun known(shas: Set<String>, bytes: Long) {
        kept = shas
        keptBytes = bytes
    }

    fun currentEntries(): Map<String, CachedPhoto> = entries.toMap()

    fun cacheState(): PhotoCacheState = PhotoCacheState(shrinkDone = shrinkDone, entries = entries.toMap())

    fun markShrinkComplete() {
        shrinkDone = true
    }

    fun touch(sha: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val current = entries[sha] ?: return false
        if (nowMs - current.usedAt < TOUCH_DEBOUNCE_MS) return false
        entries[sha] = current.copy(usedAt = nowMs)
        return true
    }

    fun markShrunk(sha: String, newBytes: Long) {
        val current = entries[sha]
        if (current != null) {
            entries[sha] = current.copy(bytes = newBytes, shrunk = true)
            keptBytes = recomputeBytes()
        }
    }

    fun markThumbPresent(sha: String) {
        if (sha !in thumbs) thumbs = thumbs + sha
    }

    fun recordNewSpot(sha: String, bytes: Long, hasThumb: Boolean, shrunk: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val existingUsedAt = entries[sha]?.usedAt ?: nowMs
        entries[sha] = CachedPhoto(bytes = bytes, usedAt = maxOf(existingUsedAt, nowMs), shrunk = shrunk)
        kept = entries.keys.toSet()
        if (hasThumb) thumbs = thumbs + sha
        keptBytes = recomputeBytes()
    }

    fun applyEviction(evicted: Set<String>) {
        if (evicted.isEmpty()) return
        for (sha in evicted) entries.remove(sha)
        kept = entries.keys.toSet()
        keptBytes = recomputeBytes()
    }

    fun applyDrops(dropPhotos: Set<String>, dropThumbs: Set<String>) {
        var changed = false
        for (sha in dropPhotos) {
            if (entries.remove(sha) != null) changed = true
        }
        if (dropThumbs.isNotEmpty()) {
            thumbs = thumbs - dropThumbs
        }
        if (changed) {
            kept = entries.keys.toSet()
            keptBytes = recomputeBytes()
        }
    }

    /** Deletes corrupt cached files for [sha], drops it from state/memory cache, and re-downloads once per session. */
    fun invalidate(sha: String, photo: Photo?, error: Throwable) {
        if (sha !in kept && sha !in thumbs) return
        Journal.w("invalidating corrupt cached photo ${sha.take(12)}", error)
        Thumbs.evict(sha)
        entries.remove(sha)
        kept = entries.keys.toSet()
        thumbs = thumbs - sha
        keptBytes = recomputeBytes()
        scope.launch {
            withContext(Dispatchers.IO) {
                synchronized(PhotoLocks.forSha(sha)) {
                    store.original(sha).delete()
                    store.thumb(sha).delete()
                }
            }
            onCacheChanged?.invoke()
            if (photo != null && b2 != null && retriedCorrupt.add(sha)) {
                want(photo)
            } else {
                states = states + (sha to State.Failed("Corrupt cached photo"))
            }
        }
    }

    fun want(photo: Photo) {
        val sha = photo.sha256
        if (sha in kept || sha in running) return
        if (b2 == null) {
            states = states + (sha to State.Failed("No B2 key yet"))
            return
        }
        queue.removeAll { it.sha256 == sha }
        queue.addFirst(photo)
        states = states + (sha to State.Waiting)
        pump()
    }

    fun drop(photo: Photo) {
        if (queue.removeAll { it.sha256 == photo.sha256 }) states = states - photo.sha256
    }

    private fun recomputeBytes(): Long {
        var sum = 0L
        for (entry in entries.values) sum += entry.bytes
        return sum
    }

    private fun pump() {
        val b2 = b2 ?: return
        while (running.size < PARALLEL && queue.isNotEmpty()) {
            val photo = queue.removeFirst()
            val sha = photo.sha256
            running += sha
            scope.launch {
                var shown = 0L
                val started = SystemClock.elapsedRealtime()
                val result = runCatching {
                    val spaceOk = ensureDownloadSpace?.invoke() ?: (withContext(Dispatchers.IO) {
                        store.usableSpaceBytes() >= PhotoCache.MIN_DOWNLOAD_FREE_BYTES
                    })
                    if (!spaceOk) throw IOException("Low storage space")
                    withContext(Dispatchers.IO) {
                        val rawTemp = File(store.originalsDir, "$sha.dl-${downloadSeq.incrementAndGet()}.part")
                        try {
                            b2.download(photo.fileId, sha, rawTemp) { done, total ->
                                val now = SystemClock.uptimeMillis()
                                if (now - shown >= PROGRESS_MS) {
                                    shown = now
                                    scope.launch { if (sha in running) states = states + (sha to State.Loading(done, total)) }
                                }
                            }
                            val target = store.original(sha)
                            val thumb = store.thumb(sha)
                            synchronized(PhotoLocks.forSha(sha)) {
                                if (Copies.needsShrink(rawTemp)) {
                                    val bitmap = Images.decode(rawTemp, Copies.LONG_SIDE)
                                    try {
                                        Images.saveJpeg(bitmap, target, Copies.QUALITY)
                                        Thumbs.makeFromBitmap(bitmap, thumb)
                                    } finally {
                                        bitmap.recycle()
                                    }
                                    rawTemp.delete()
                                } else {
                                    Files.move(
                                        rawTemp.toPath(),
                                        target.toPath(),
                                        StandardCopyOption.REPLACE_EXISTING,
                                        StandardCopyOption.ATOMIC_MOVE,
                                    )
                                    Thumbs.make(target, thumb)
                                }
                                target.length()
                            }
                        } finally {
                            rawTemp.delete()
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                running -= sha
                result.fold(
                    onSuccess = { bytes ->
                        val now = System.currentTimeMillis()
                        entries[sha] = CachedPhoto(bytes = bytes, usedAt = now, shrunk = true)
                        kept = entries.keys.toSet()
                        thumbs = thumbs + sha
                        keptBytes = recomputeBytes()
                        states = states - sha
                        Journal.event(
                            "download.done",
                            "sha" to sha.take(12),
                            "ms" to elapsed,
                            "kb" to (bytes / 1_000L),
                            "kept" to kept.size,
                            "queued" to queue.size,
                        )
                        onCacheChanged?.invoke()
                    },
                    onFailure = {
                        Journal.w("download of ${sha.take(12)} failed", it)
                        Journal.event("download.fail", "sha" to sha.take(12), "ms" to elapsed, "error" to (it.message ?: it.javaClass.simpleName))
                        states = states + (sha to State.Failed(it.message ?: it.javaClass.simpleName))
                    },
                )
                pump()
            }
        }
    }

    private companion object {
        const val PARALLEL = 3
        const val PROGRESS_MS = 250L
        const val TOUCH_DEBOUNCE_MS = 5_000L
    }
}

object Images {
    /** The JPEG upright (ImageDecoder applies its EXIF orientation), its long side at most [longSide] pixels. */
    fun decode(file: File, longSide: Int): Bitmap = decode(ImageDecoder.createSource(file), longSide)

    fun decode(context: Context, uri: Uri, longSide: Int): Bitmap =
        decode(ImageDecoder.createSource(context.contentResolver, uri), longSide)

    private fun decode(source: ImageDecoder.Source, longSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            fitted(info.size.width, info.size.height, longSide)?.let { (width, height) -> decoder.setTargetSize(width, height) }
            // Pixels OpenCV and Bitmap.compress can read.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    /** The JPEG's width and height upright, its EXIF orientation applied, without decoding its pixels. */
    fun upright(file: File): kotlin.Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Could not read the size of ${file.name}")
        val quarter = ExifInterface(file).rotationDegrees % 180 != 0
        return if (quarter) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
    }

    fun saveJpeg(bitmap: Bitmap, target: File, quality: Int) {
        writeAtomically(target) { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw IOException("Could not encode JPEG ${target.name}")
            }
        }
    }
}

/** [width] by [height] made at most [longSide] pixels along its long side; null when it is no larger. */
fun fitted(width: Int, height: Int, longSide: Int): kotlin.Pair<Int, Int>? {
    val scale = longSide.toFloat() / max(width, height)
    if (scale >= 1f) return null
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

/**
 * The copy of each photo the app keeps in place of its original: upright, at most [LONG_SIDE] pixels
 * along its long side. Nothing on the phone shows or aligns an old photo larger, but for a zoom in on the whole screen.
 */
object Copies {
    const val LONG_SIDE = 2400
    const val QUALITY = 90

    fun needsShrink(file: File): Boolean {
        val (width, height) = Images.upright(file)
        return fitted(width, height, LONG_SIDE) != null
    }

    /** Puts the copy in place of the photo at [file]; false when the photo is no larger. Not on the main thread. */
    fun shrink(file: File): Boolean {
        val sha = file.name.removeSuffix(".jpg")
        return synchronized(PhotoLocks.forSha(sha)) {
            if (!needsShrink(file)) return@synchronized false
            val bitmap = Images.decode(file, LONG_SIDE)
            try {
                Images.saveJpeg(bitmap, file, QUALITY)
            } finally {
                bitmap.recycle()
            }
            true
        }
    }
}

/** Small copies for the list, made once from each original and kept beside it. */
object Thumbs {
    private const val SIDE = 240
    private val cache = LruCache<String, ImageBitmap>(200)

    fun cached(sha: String): ImageBitmap? = cache.get(sha)

    fun evict(sha: String) {
        cache.remove(sha)
    }

    fun makeFromBitmap(bitmap: Bitmap, target: File) {
        val size = fitted(bitmap.width, bitmap.height, SIDE)
        if (size == null) {
            Images.saveJpeg(bitmap, target, 85)
            return
        }
        val scaled = Bitmap.createScaledBitmap(bitmap, size.first, size.second, true)
        try {
            Images.saveJpeg(scaled, target, 85)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun make(original: File, target: File) {
        val bitmap = Images.decode(original, SIDE)
        try {
            Images.saveJpeg(bitmap, target, 85)
        } finally {
            bitmap.recycle()
        }
    }

    /** IO thread. Regenerates missing thumbnails from [Store.original]; throws if on-disk files are unreadable/corrupt. */
    fun load(store: Store, sha: String): ImageBitmap? {
        cache.get(sha)?.let { return it }
        return synchronized(PhotoLocks.forSha(sha)) {
            cache.get(sha)?.let { return@synchronized it }
            val file = store.thumb(sha)
            val original = store.original(sha)
            if (!file.isFile) {
                if (!original.isFile) return@synchronized null
                make(original, file)
            }
            val decoded = BitmapFactory.decodeFile(file.path)
            if (decoded != null) {
                return@synchronized decoded.asImageBitmap().also { cache.put(sha, it) }
            }
            file.delete()
            if (!original.isFile) throw IOException("Corrupt thumbnail for ${sha.take(12)}")
            make(original, file)
            val rebuilt = BitmapFactory.decodeFile(file.path)
                ?: throw IOException("Could not decode rebuilt thumbnail for ${sha.take(12)}")
            rebuilt.asImageBitmap().also { cache.put(sha, it) }
        }
    }
}
