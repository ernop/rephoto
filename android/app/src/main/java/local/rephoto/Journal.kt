package local.rephoto

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.io.Writer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The app's own log and local usage telemetry. Each line goes to a file a day, `logs/rephoto-<date>.log` in the app's
 * folder on shared storage (`Android/data/local.rephoto/files/`), which no other app reads and adb pulls at any time
 * for adb inspection. `I`/`W`/`E` lines are human-readable and also go to Android's log; `T` lines are
 * structured JSON usage events (`HH:mm:ss.SSS T <event> <json>`) written only to the local file for offline analysis
 *. Never sent over any network. Kept for [KEEP_DAYS] days and capped at [DAY_BYTES] a day.
 */
object Journal {
    private const val TAG = "Rephoto"
    private const val KEEP_DAYS = 14L

    /** A day's file stops here, so a fault that logs in a loop cannot fill the phone. */
    private const val DAY_BYTES = 20L * 1024 * 1024

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val NAME = Regex("""rephoto-(\d{4}-\d{2}-\d{2})\.log""")
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "journal").apply { isDaemon = true } }

    @Volatile
    private var folder: File? = null

    /** Short per-process session identifier attached to lifecycle events. */
    private val sessionId: String = java.lang.Long.toHexString(System.currentTimeMillis() and 0xFFFFFFL).padStart(6, '0')

    // On the journal thread only.
    private var day: LocalDate? = null
    private var out: Writer? = null
    private var bytes = 0L

    /** Opens today's file, deletes those past [KEEP_DAYS], and writes a crash's trace before the app dies. */
    fun start(context: Context) {
        val dir = context.getExternalFilesDir("logs") ?: run {
            Log.w(TAG, "no folder for the log files")
            return
        }
        folder = dir
        thread.execute { prune(dir, LocalDate.now()) }
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { crashed, e ->
            Log.e(TAG, "crash on ${crashed.name}", e)
            runCatching {
                thread.submit {
                    write("T", formatEvent("app.crash", "thread" to crashed.name, "error" to e.javaClass.simpleName, "msg" to e.message), null)
                    write("E", "crash on ${crashed.name}", e)
                }.get(2, TimeUnit.SECONDS)
            }
            before?.uncaughtException(crashed, e)
        }
        val installed = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            LocalDateTime.ofInstant(Instant.ofEpochMilli(info.lastUpdateTime), ZoneId.systemDefault()).withNano(0)
        }.getOrNull()
        val largeHeapMb = runCatching { context.getSystemService(ActivityManager::class.java)?.largeMemoryClass }.getOrNull()
        i("app started: version ${BuildConfig.VERSION_NAME}, installed $installed")
        event(
            "app.start",
            "sid" to sessionId,
            "version" to BuildConfig.VERSION_NAME,
            "installed" to installed?.toString(),
            "sdk" to Build.VERSION.SDK_INT,
            "model" to Build.MODEL,
            "heap_cap_mb" to largeHeapMb,
            "mem_mb" to memMb(),
        )
    }

    fun i(message: String) {
        Log.i(TAG, message)
        append("I", message, null)
    }

    fun w(message: String, error: Throwable? = null) {
        Log.w(TAG, message, error)
        append("W", message, error)
    }

    /** Records one structured usage telemetry event on the journal thread without writing to Android logcat. */
    fun event(name: String, vararg fields: Pair<String, Any?>) {
        if (folder == null) return
        val formatted = formatEvent(name, *fields)
        thread.execute { write("T", formatted, null) }
    }

    /** Current Java heap used in MB (SI, 1 MB = 1,000,000 B), for lightweight memory telemetry. */
    fun memMb(): Int {
        val rt = Runtime.getRuntime()
        return ((rt.totalMemory() - rt.freeMemory()) / 1_000_000L).toInt()
    }

    fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0
    fun round2(v: Double): Double = (v * 100.0).roundToLong() / 100.0
    fun round5(v: Double): Double = (v * 100_000.0).roundToLong() / 100_000.0
    fun pct(v: Double): Int = (v * 100.0).roundToInt()

    /** Formats `<name> {<compact json>}` omitting null fields and sanitizing non-finite floats. */
    internal fun formatEvent(name: String, vararg fields: Pair<String, Any?>): String = buildString(128) {
        append(name).append(' ').append('{')
        var first = true
        for ((k, v) in fields) {
            if (v == null) continue
            if (v is Double && !v.isFinite()) continue
            if (v is Float && !v.isFinite()) continue
            if (!first) append(',')
            first = false
            appendJsonString(k)
            append(':')
            appendJsonValue(v)
        }
        append('}')
    }

    private fun StringBuilder.appendJsonValue(v: Any?) {
        when (v) {
            null -> append("null")
            is Boolean -> append(if (v) "true" else "false")
            is Int -> append(v)
            is Long -> append(v)
            is Double -> if (v.isFinite()) append(formatNumber(v)) else append("null")
            is Float -> if (v.isFinite()) append(formatNumber(v.toDouble())) else append("null")
            is String -> appendJsonString(v)
            is Iterable<*> -> {
                append('[')
                var first = true
                for (item in v) {
                    if (!first) append(',')
                    first = false
                    appendJsonValue(item)
                }
                append(']')
            }
            else -> appendJsonString(v.toString())
        }
    }

    private fun formatNumber(d: Double): String {
        val clean = if (d == 0.0) 0.0 else d
        val asLong = clean.toLong()
        return if (clean == asLong.toDouble() && clean in -9e15..9e15) asLong.toString() else clean.toString()
    }

    private fun StringBuilder.appendJsonString(s: String) {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append(String.format(Locale.US, "\\u%04x", ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun append(level: String, message: String, error: Throwable?) {
        if (folder == null) return
        thread.execute { write(level, message, error) }
    }

    private fun write(level: String, message: String, error: Throwable?) {
        val dir = folder ?: return
        runCatching {
            val now = LocalDateTime.now()
            val today = now.toLocalDate()
            if (today != day) {
                val file = File(dir, "rephoto-$today.log")
                val nextOut = FileOutputStream(file, true).bufferedWriter()
                runCatching { out?.close() }
                out = nextOut
                day = today
                bytes = file.length()
                prune(dir, today)
            }
            val writer = out ?: return
            if (bytes > DAY_BYTES) return
            val body = buildString {
                append(now.format(TIME)).append(' ').append(level).append(' ').append(message).append('\n')
                if (error != null) append(StringWriter().also { error.printStackTrace(PrintWriter(it)) })
            }
            val bodyBytes = body.toByteArray(Charsets.UTF_8).size
            val text = if (bytes + bodyBytes > DAY_BYTES) {
                body + "Log full for today: nothing more until midnight.\n"
            } else {
                body
            }
            val chunkBytes = text.toByteArray(Charsets.UTF_8).size
            writer.write(text)
            writer.flush()
            bytes += chunkBytes
        }.onFailure { Log.w(TAG, "could not write the log file", it) }
    }

    private fun prune(dir: File, today: LocalDate) {
        val oldest = today.minusDays(KEEP_DAYS)
        dir.listFiles()?.forEach { file ->
            val date = NAME.matchEntire(file.name)?.groupValues?.get(1)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (date != null && date < oldest) file.delete()
        }
    }
}
