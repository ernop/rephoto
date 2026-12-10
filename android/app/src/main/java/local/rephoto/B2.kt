package local.rephoto

import android.util.Base64
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Backblaze B2's native API, v4: a sign-in, kept for its day, and downloads by file ID. The key can only read the two
 * photo buckets. Each request sends the configured list User-Agent, so none names the app or the phone.
 */
class B2(private val key: B2Key, private val userAgent: String, private val sessionFile: File) {
    @Serializable
    private data class Session(val keyId: String, val token: String, val downloadUrl: String, val until: Long)

    private var session: Session? = null

    /** Downloads the file to [target], checking it is the photo the list says. [progress] gets bytes done and the
     * total, -1 when B2 does not say. */
    fun download(fileId: String, sha256: String, target: File, progress: (Long, Long) -> Unit) {
        for (attempt in 0..1) {
            val signedIn = session(fresh = attempt > 0)
            val id = URLEncoder.encode(fileId, "UTF-8")
            val connection = open("${signedIn.downloadUrl}/b2api/v4/b2_download_file_by_id?fileId=$id")
            connection.setRequestProperty("Authorization", signedIn.token)
            try {
                val code = connection.responseCode
                // An expired or revoked sign-in: sign in again, once.
                if (code == 401 && attempt == 0) continue
                if (code != 200) throw IOException("B2 answered $code: ${errorOf(connection)}")
                receive(connection, sha256, target, progress)
                return
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("B2 refused the key")
    }

    private fun receive(connection: HttpURLConnection, sha256: String, target: File, progress: (Long, Long) -> Unit) {
        val total = connection.contentLengthLong
        val digest = MessageDigest.getInstance("SHA-256")
        writeAtomically(target) { out ->
            connection.inputStream.use { input ->
                val buffer = ByteArray(1 shl 16)
                var done = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    done += n
                    progress(done, total)
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (got != sha256) throw IOException("Got a file with SHA-256 $got, not $sha256")
        }
    }

    @Synchronized
    private fun session(fresh: Boolean): Session {
        val now = System.currentTimeMillis()
        if (!fresh) {
            session?.takeIf { it.until > now }?.let { return it }
            saved()?.takeIf { it.until > now && it.keyId == key.keyId }?.let { return it.also { session = it } }
        }
        val connection = open("$API/b2_authorize_account")
        val basic = Base64.encodeToString("${key.keyId}:${key.applicationKey}".toByteArray(), Base64.NO_WRAP)
        connection.setRequestProperty("Authorization", "Basic $basic")
        val answer = try {
            val code = connection.responseCode
            if (code != 200) throw IOException("B2 sign-in answered $code: ${errorOf(connection)}")
            connection.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            connection.disconnect()
        }
        val body = Store.json.parseToJsonElement(answer).jsonObject
        val storage = body.getValue("apiInfo").jsonObject.getValue("storageApi").jsonObject
        val made = Session(
            keyId = key.keyId,
            token = body.getValue("authorizationToken").jsonPrimitive.content,
            downloadUrl = storage.getValue("downloadUrl").jsonPrimitive.content,
            until = now + SESSION_MS,
        )
        writeAtomically(sessionFile) { out ->
            out.write(Store.json.encodeToString(made).toByteArray(Charsets.UTF_8))
        }
        session = made
        return made
    }

    private fun saved(): Session? = runCatching {
        openReadable(sessionFile)?.inputStream()?.use {
            Store.json.decodeFromString<Session>(it.readBytes().decodeToString())
        }
    }.getOrNull()

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", userAgent)
        connectTimeout = 15_000
        readTimeout = 30_000
    }

    private fun errorOf(connection: HttpURLConnection): String =
        connection.errorStream?.use { it.readBytes().decodeToString().take(300) } ?: connection.responseMessage.orEmpty()

    private companion object {
        const val API = "https://api.backblazeb2.com/b2api/v4"
        // B2's sign-in lasts 24 hours; an hour less leaves room for clocks.
        const val SESSION_MS = 23 * 60 * 60 * 1000L
    }
}
