package io.github.vquand.anddiary

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.DigestInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.withLock

internal data class SyncCredentials(
    val endpointUrl: String,
    val bearerToken: String,
)

internal data class RemoteDay(
    val date: String,
    val updatedAt: Long,
    val syncedAt: Long,
    val deleted: Boolean,
    val inkR2Key: String?,
    val inkSha256: String?,
    val itemsJson: String?,
    val itemsSha256: String?,
    /**
     * updatedAt of the last write by an app. A web companion write keeps it and changes only `text`
     * items. Null: only a browser has written the day. [UNKNOWN]: the Worker predates the web companion.
     */
    val appUpdatedAt: Long? = UNKNOWN,
) {
    companion object {
        const val UNKNOWN = Long.MIN_VALUE
    }
}

internal data class RemotePin(
    val date: String,
    val pinCode: Int?,
    val updatedAt: Long,
    val syncedAt: Long,
    val deleted: Boolean,
)

internal data class RemoteMedia(
    val date: String,
    val filename: String,
    val sha256: String,
    val updatedAt: Long,
    val syncedAt: Long,
    val deleted: Boolean,
)

internal data class RemoteSettings(
    val payload: String,
    val updatedAt: Long,
    val syncedAt: Long,
)

internal data class RemoteChanges(
    val cursor: Long,
    val days: List<RemoteDay>,
    val pins: List<RemotePin>,
    val settings: RemoteSettings?,
)

/** A PUT either stored our row or lost to a newer server row (HTTP 409). */
internal sealed class PutResult<T> {
    data class Applied<T>(val row: T) : PutResult<T>()
    data class Conflict<T>(val server: T) : PutResult<T>()
}

internal interface SyncTransport {
    fun health(credentials: SyncCredentials)
    fun fetchChanges(credentials: SyncCredentials, sinceCursor: Long): RemoteChanges

    /** Returns the R2 key of the stored ink blob. */
    fun uploadDayInk(credentials: SyncCredentials, date: String, sha256: String, file: File): String
    fun downloadDayInk(credentials: SyncCredentials, date: String, destination: File): Boolean
    fun putDay(
        credentials: SyncCredentials,
        date: String,
        updatedAt: Long,
        deleted: Boolean,
        inkR2Key: String?,
        inkSha256: String?,
        inkBytes: Long,
        itemsJson: String?,
        itemsSha256: String?,
        baseUpdatedAt: Long?,
    ): PutResult<RemoteDay>

    fun uploadMedia(
        credentials: SyncCredentials,
        date: String,
        filename: String,
        updatedAt: Long,
        sha256: String,
        contentType: String,
        file: File,
    ): PutResult<RemoteMedia>

    /** False only when the server has no such file (404); other failures throw. */
    fun downloadMedia(
        credentials: SyncCredentials,
        date: String,
        filename: String,
        destination: File,
    ): Boolean

    fun deleteMedia(credentials: SyncCredentials, date: String, filename: String, updatedAt: Long)

    fun putPin(
        credentials: SyncCredentials,
        date: String,
        updatedAt: Long,
        deleted: Boolean,
        pinCode: Int?,
    ): PutResult<RemotePin>

    fun putSettings(
        credentials: SyncCredentials,
        updatedAt: Long,
        payload: String,
    ): PutResult<RemoteSettings>
}

/** Merging text typed in the web companion into a page this device changed meanwhile. */
internal object WebTextMerge {
    /**
     * The server copy is the app write this device is based on plus browser changes, which the Worker
     * limits to `text` items. Both null: no app has written the day yet.
     */
    fun applies(local: LocalDayMeta, remote: RemoteDay): Boolean =
        !remote.deleted && remote.appUpdatedAt != RemoteDay.UNKNOWN && remote.appUpdatedAt == local.baseAppUpdatedAt

    /**
     * Local items win, except text: its words, style and size come from the browser, its place and
     * turn from here. Text missing from [remote] was deleted in the browser. Text deleted here
     * while the browser edited the day comes back.
     */
    fun merge(local: List<PaperItem>, remote: List<PaperItem>): List<PaperItem> {
        val remoteText = remote.filter { it.kind == PaperItemKind.TEXT }.associateBy { it.id }
        val kept = local.mapNotNull { item ->
            if (item.kind != PaperItemKind.TEXT) item
            else remoteText[item.id]?.copy(x = item.x, y = item.y, rotation = item.rotation)
        }
        val localIds = local.mapTo(HashSet()) { it.id }
        return kept + remoteText.values.filter { it.id !in localIds }
    }
}

/** The web companion's sign-in QR code: `diary-pair:` and 32 hex digits (sync-worker/src/web.ts). */
internal object WebPairing {
    private val QR = Regex("diary-pair:([0-9a-f]{32})")

    fun codeFrom(raw: String?): String? = raw?.trim()?.let { QR.matchEntire(it)?.groupValues?.get(1) }

    /** The same short code the browser prints under its QR code. */
    fun checkCode(code: String): String = code.take(6).uppercase()
}

internal object SyncUrlValidator {
    fun normalizeAndValidate(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        // https only: the app ships no network security config, so Android blocks cleartext HTTP anyway.
        if (scheme != "https" || uri.host.isNullOrEmpty()) return null
        return trimmed
    }

    fun isSafeFilename(filename: String): Boolean {
        if (filename.isEmpty() || filename.length > 180) return false
        if (filename == "." || filename == ".." || filename.contains("..")) return false
        return filename.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-'
        }
    }

    fun parseCanonicalDate(value: String): LocalDate? {
        if (value.length != 10) return null
        val parsed = runCatching { LocalDate.parse(value) }.getOrNull() ?: return null
        return if (parsed.toString() == value) parsed else null
    }
}

internal class SyncHttpException(message: String) : IOException(message)

internal object HttpSyncTransport : SyncTransport {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    override fun health(credentials: SyncCredentials) {
        requestJson(credentials, "GET", "/v1/health", null)
    }

    override fun fetchChanges(credentials: SyncCredentials, sinceCursor: Long): RemoteChanges {
        val json = requestJson(credentials, "GET", "/v1/changes?since=$sinceCursor", null)
        val daysArr = json.optJSONArray("days") ?: JSONArray()
        val pinsArr = json.optJSONArray("pins") ?: JSONArray()
        val settingsObj = json.optJSONObject("settings")
        return RemoteChanges(
            cursor = json.optLong("cursor", sinceCursor),
            days = List(daysArr.length()) { i -> parseDay(daysArr.getJSONObject(i)) },
            pins = List(pinsArr.length()) { i -> parsePin(pinsArr.getJSONObject(i)) },
            settings = settingsObj?.let(::parseSettings),
        )
    }

    override fun uploadDayInk(
        credentials: SyncCredentials,
        date: String,
        sha256: String,
        file: File,
    ): String = uploadBinary(
        credentials = credentials,
        pathAndQuery = "/v1/days/${encodeSegment(date)}/ink?sha256=${encodeSegment(sha256)}",
        contentType = "application/octet-stream",
        sha256 = sha256,
        file = file,
    ).json.getString("r2Key")

    override fun downloadDayInk(credentials: SyncCredentials, date: String, destination: File): Boolean =
        downloadBinary(credentials, "/v1/days/${encodeSegment(date)}/ink", destination)

    override fun putDay(
        credentials: SyncCredentials,
        date: String,
        updatedAt: Long,
        deleted: Boolean,
        inkR2Key: String?,
        inkSha256: String?,
        inkBytes: Long,
        itemsJson: String?,
        itemsSha256: String?,
        baseUpdatedAt: Long?,
    ): PutResult<RemoteDay> {
        val payload = JSONObject()
            .put("updatedAt", updatedAt)
            .put("deleted", deleted)
            .put("inkR2Key", inkR2Key ?: JSONObject.NULL)
            .put("inkSha256", inkSha256 ?: JSONObject.NULL)
            .put("inkBytes", inkBytes)
            .put("itemsJson", itemsJson ?: JSONObject.NULL)
            .put("itemsSha256", itemsSha256 ?: JSONObject.NULL)
            .put("baseUpdatedAt", baseUpdatedAt ?: JSONObject.NULL)
        val (status, json) = requestJsonAllowConflict(
            credentials,
            "PUT",
            "/v1/days/${encodeSegment(date)}",
            payload.toString(),
        )
        return conflictOrApplied(status, parseDay(json.row("day")))
    }

    override fun uploadMedia(
        credentials: SyncCredentials,
        date: String,
        filename: String,
        updatedAt: Long,
        sha256: String,
        contentType: String,
        file: File,
    ): PutResult<RemoteMedia> {
        val path = "/v1/media/${encodeSegment(date)}/${encodeSegment(filename)}?updatedAt=$updatedAt&sha256=${encodeSegment(sha256)}"
        val (status, json) = uploadBinary(credentials, path, contentType, sha256, file)
        return conflictOrApplied(status, parseMedia(json.row("media")))
    }

    override fun deleteMedia(credentials: SyncCredentials, date: String, filename: String, updatedAt: Long) {
        // A 409 means a newer upload replaced the file; nothing left to delete.
        requestJsonAllowConflict(
            credentials,
            "DELETE",
            "/v1/media/${encodeSegment(date)}/${encodeSegment(filename)}?updatedAt=$updatedAt",
            null,
        )
    }

    override fun downloadMedia(
        credentials: SyncCredentials,
        date: String,
        filename: String,
        destination: File,
    ): Boolean =
        downloadBinary(
            credentials,
            "/v1/media/${encodeSegment(date)}/${encodeSegment(filename)}",
            destination,
        )

    override fun putPin(
        credentials: SyncCredentials,
        date: String,
        updatedAt: Long,
        deleted: Boolean,
        pinCode: Int?,
    ): PutResult<RemotePin> {
        val payload = JSONObject()
            .put("updatedAt", updatedAt)
            .put("deleted", deleted)
            .put("pinCode", pinCode ?: JSONObject.NULL)
        val (status, json) = requestJsonAllowConflict(
            credentials,
            "PUT",
            "/v1/pins/${encodeSegment(date)}",
            payload.toString(),
        )
        return conflictOrApplied(status, parsePin(json.row("pin")))
    }

    override fun putSettings(
        credentials: SyncCredentials,
        updatedAt: Long,
        payload: String,
    ): PutResult<RemoteSettings> {
        val body = JSONObject()
            .put("updatedAt", updatedAt)
            .put("payload", payload)
        val (status, json) = requestJsonAllowConflict(
            credentials,
            "PUT",
            "/v1/settings",
            body.toString(),
        )
        return conflictOrApplied(status, parseSettings(json.row("settings")))
    }

    /** Lets the browser that shows [code] read the diary (read-only session cookie). */
    fun approveWebPairing(credentials: SyncCredentials, code: String, density: Float) {
        val body = JSONObject().put("code", code).put("density", density.toDouble())
        requestJson(credentials, "POST", "/v1/web/approve", body.toString())
    }

    fun signOutWebSessions(credentials: SyncCredentials) {
        requestJson(credentials, "DELETE", "/v1/web/sessions", null)
    }

    private fun JSONObject.row(name: String): JSONObject =
        optJSONObject(name) ?: throw SyncHttpException("Server reply has no $name row")

    private fun <T> conflictOrApplied(status: Int, row: T): PutResult<T> =
        if (status == 409) PutResult.Conflict(row) else PutResult.Applied(row)

    private fun openConnection(credentials: SyncCredentials, pathAndQuery: String, method: String): HttpURLConnection {
        val conn = URI("${credentials.endpointUrl}$pathAndQuery").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.useCaches = false
        conn.setRequestProperty("Authorization", "Bearer ${credentials.bearerToken}")
        conn.setRequestProperty("Accept", "application/json")
        return conn
    }

    private fun requestJson(
        credentials: SyncCredentials,
        method: String,
        pathAndQuery: String,
        jsonBody: String?,
    ): JSONObject {
        val (status, json) = requestJsonAllowConflict(credentials, method, pathAndQuery, jsonBody, allowConflict = false)
        if (status !in 200..299) {
            throw SyncHttpException("HTTP $status")
        }
        return json
    }

    private fun requestJsonAllowConflict(
        credentials: SyncCredentials,
        method: String,
        pathAndQuery: String,
        jsonBody: String?,
        allowConflict: Boolean = true,
    ): Pair<Int, JSONObject> {
        val conn = openConnection(credentials, pathAndQuery, method)
        try {
            if (jsonBody != null) {
                val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            // getInputStream() throws for any status >= 400, so a 409 body is only on errorStream.
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299 && !(allowConflict && status == 409)) {
                throw SyncHttpException(extractErrorMessage(status, text))
            }
            val parsed = if (text.isBlank()) JSONObject() else JSONObject(text)
            return status to parsed
        } finally {
            conn.disconnect()
        }
    }

    private data class BinaryUploadResponse(val status: Int, val json: JSONObject)

    private fun uploadBinary(
        credentials: SyncCredentials,
        pathAndQuery: String,
        contentType: String,
        sha256: String,
        file: File,
    ): BinaryUploadResponse {
        val conn = openConnection(credentials, pathAndQuery, "PUT")
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("X-Content-Sha256", sha256)
            val length = file.length()
            conn.setFixedLengthStreamingMode(length)
            file.inputStream().buffered().use { input ->
                conn.outputStream.buffered().use { output ->
                    input.copyTo(output)
                }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299 && status != 409) {
                throw SyncHttpException(extractErrorMessage(status, text))
            }
            return BinaryUploadResponse(status, if (text.isBlank()) JSONObject() else JSONObject(text))
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadBinary(credentials: SyncCredentials, pathAndQuery: String, destination: File): Boolean {
        val conn = openConnection(credentials, pathAndQuery, "GET")
        conn.setRequestProperty("Accept", "*/*")
        try {
            val status = conn.responseCode
            if (status == 404) return false
            if (status !in 200..299) {
                val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw SyncHttpException(extractErrorMessage(status, err))
            }
            destination.parentFile?.mkdirs()
            val tmp = File(destination.parentFile, "${destination.name}.tmp")
            val expectedSha = conn.getHeaderField("X-Content-Sha256")?.lowercase(Locale.US)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(conn.inputStream, digest).use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output)
                        output.flush()
                        output.fd.sync()
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!expectedSha.isNullOrEmpty() && expectedSha != actualSha) {
                    throw IOException("Downloaded file failed its checksum")
                }
                if (!tmp.renameTo(destination)) {
                    tmp.copyTo(destination, overwrite = true)
                    tmp.delete()
                }
            } catch (error: Exception) {
                tmp.delete()
                throw error
            }
            return true
        } finally {
            conn.disconnect()
        }
    }

    private fun extractErrorMessage(status: Int, body: String): String {
        val serverMsg = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
        return when {
            status == 401 -> "Authentication failed (check Bearer token)"
            status == 503 -> "Worker SYNC_TOKEN is not configured"
            serverMsg.isNotBlank() -> "HTTP $status: $serverMsg"
            else -> "HTTP $status"
        }
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseDay(obj: JSONObject): RemoteDay = RemoteDay(
        date = obj.getString("date"),
        updatedAt = obj.getLong("updatedAt"),
        syncedAt = obj.getLong("syncedAt"),
        deleted = obj.optBoolean("deleted", false),
        inkR2Key = obj.optString("inkR2Key", "").takeIf { it.isNotEmpty() && !obj.isNull("inkR2Key") },
        inkSha256 = obj.optString("inkSha256", "").takeIf { it.isNotEmpty() && !obj.isNull("inkSha256") },
        itemsJson = obj.optString("itemsJson", "").takeIf { it.isNotEmpty() && !obj.isNull("itemsJson") },
        itemsSha256 = obj.optString("itemsSha256", "").takeIf { it.isNotEmpty() && !obj.isNull("itemsSha256") },
        appUpdatedAt = when {
            !obj.has("appUpdatedAt") -> RemoteDay.UNKNOWN
            obj.isNull("appUpdatedAt") -> null
            else -> obj.getLong("appUpdatedAt")
        },
    )

    private fun parsePin(obj: JSONObject): RemotePin = RemotePin(
        date = obj.getString("date"),
        pinCode = if (obj.isNull("pinCode")) null else obj.optInt("pinCode"),
        updatedAt = obj.getLong("updatedAt"),
        syncedAt = obj.getLong("syncedAt"),
        deleted = obj.optBoolean("deleted", false),
    )

    private fun parseMedia(obj: JSONObject): RemoteMedia = RemoteMedia(
        date = obj.getString("date"),
        filename = obj.getString("filename"),
        sha256 = obj.getString("sha256"),
        updatedAt = obj.getLong("updatedAt"),
        syncedAt = obj.getLong("syncedAt"),
        deleted = obj.optBoolean("deleted", false),
    )

    private fun parseSettings(obj: JSONObject): RemoteSettings = RemoteSettings(
        payload = obj.getString("payload"),
        updatedAt = obj.getLong("updatedAt"),
        syncedAt = obj.getLong("syncedAt"),
    )
}

internal data class LocalDayMeta(
    val updatedAt: Long,
    val dirty: Boolean,
    val deleted: Boolean,
    val inkSha256: String? = null,
    val itemsSha256: String? = null,
    /** Size and mtime of both files when the hashes were taken; unchanged means skip re-hashing. */
    val fingerprint: String? = null,
    /** The server updatedAt this device last applied or pushed; a push based on anything else is a conflict. */
    val baseUpdatedAt: Long? = null,
    /**
     * That server version's [RemoteDay.appUpdatedAt]. A newer server copy with the same value differs
     * only by browser text, so [WebTextMerge] can fold it in.
     */
    val baseAppUpdatedAt: Long? = null,
)

internal data class LocalPinMeta(
    val updatedAt: Long,
    val dirty: Boolean,
    val deleted: Boolean,
    val pinCode: Int? = null,
)

internal data class LocalMediaMeta(
    val sha256: String,
    val uploaded: Boolean,
)

internal data class LocalSettingsMeta(
    val updatedAt: Long = 0L,
    val dirty: Boolean = false,
    val sha256: String? = null,
)

/** One shared instance per directory, so the sync thread and UI-thread dirty marks use one lock and one cache. */
internal class SyncMetaStore private constructor(filesDir: File) {
    private val metaFile = File(filesDir, "sync_meta.json")
    private val lock = Any()
    private var cached: Snapshot? = null
    private var pendingWrite = false

    data class Snapshot(
        var cursor: Long = 0L,
        val days: MutableMap<String, LocalDayMeta> = LinkedHashMap(),
        val pins: MutableMap<String, LocalPinMeta> = LinkedHashMap(),
        val media: MutableMap<String, LocalMediaMeta> = LinkedHashMap(),
        var settings: LocalSettingsMeta = LocalSettingsMeta(),
    )

    /**
     * Mutates the shared snapshot. `durable = false` defers the fsync'd file write to the next
     * durable update or [flush]; a crash before then only re-pulls rows, which is idempotent.
     */
    fun <T> update(durable: Boolean = true, block: (Snapshot) -> T): T = synchronized(lock) {
        val snap = snapshotLocked()
        val result = block(snap)
        if (durable) writeLocked(snap) else pendingWrite = true
        result
    }

    /** Reads under the lock without copying; [block] must not keep references to the maps. */
    fun <T> peek(block: (Snapshot) -> T): T = synchronized(lock) { block(snapshotLocked()) }

    /** A copy, safe to iterate while other threads update the store. */
    fun read(): Snapshot = synchronized(lock) {
        val snap = snapshotLocked()
        snap.copy(
            days = LinkedHashMap(snap.days),
            pins = LinkedHashMap(snap.pins),
            media = LinkedHashMap(snap.media),
        )
    }

    fun flush() = synchronized(lock) {
        if (pendingWrite) cached?.let(::writeLocked)
    }

    fun reset() = synchronized(lock) {
        cached = null
        pendingWrite = false
        if (metaFile.exists()) {
            metaFile.delete()
        }
    }

    private fun snapshotLocked(): Snapshot = cached ?: readFileLocked().also { cached = it }

    private fun readFileLocked(): Snapshot {
        if (!metaFile.isFile) return Snapshot()
        val text = runCatching { metaFile.readText(Charsets.UTF_8) }.getOrNull() ?: return Snapshot()
        return runCatching {
            val root = JSONObject(text)
            // Files before META_VERSION 2 have no per-day baseUpdatedAt: re-pull everything once so
            // every day learns its server version.
            val cursor = if (root.optInt("version", 1) < META_VERSION) 0L else root.optLong("cursor", 0L)
            val snap = Snapshot(cursor = cursor)
            root.optJSONObject("days")?.let { daysObj ->
                for (key in daysObj.keys()) {
                    val o = daysObj.getJSONObject(key)
                    snap.days[key] = LocalDayMeta(
                        updatedAt = o.optLong("updatedAt", 0L),
                        dirty = o.optBoolean("dirty", false),
                        deleted = o.optBoolean("deleted", false),
                        inkSha256 = o.optString("inkSha256", "").takeIf { it.isNotEmpty() },
                        itemsSha256 = o.optString("itemsSha256", "").takeIf { it.isNotEmpty() },
                        fingerprint = o.optString("fingerprint", "").takeIf { it.isNotEmpty() },
                        baseUpdatedAt = if (o.has("base") && !o.isNull("base")) o.getLong("base") else null,
                    ).let { meta ->
                        // Saved before the web companion: every base so far was an app's own write.
                        meta.copy(
                            baseAppUpdatedAt = when {
                                !o.has("baseApp") -> meta.baseUpdatedAt
                                o.isNull("baseApp") -> null
                                else -> o.getLong("baseApp")
                            },
                        )
                    }
                }
            }
            root.optJSONObject("pins")?.let { pinsObj ->
                for (key in pinsObj.keys()) {
                    val o = pinsObj.getJSONObject(key)
                    snap.pins[key] = LocalPinMeta(
                        updatedAt = o.optLong("updatedAt", 0L),
                        dirty = o.optBoolean("dirty", false),
                        deleted = o.optBoolean("deleted", false),
                        pinCode = if (o.isNull("pinCode")) null else o.optInt("pinCode"),
                    )
                }
            }
            root.optJSONObject("media")?.let { mediaObj ->
                for (key in mediaObj.keys()) {
                    val o = mediaObj.getJSONObject(key)
                    snap.media[key] = LocalMediaMeta(
                        sha256 = o.optString("sha256", ""),
                        uploaded = o.optBoolean("uploaded", false),
                    )
                }
            }
            root.optJSONObject("settings")?.let { s ->
                snap.settings = LocalSettingsMeta(
                    updatedAt = s.optLong("updatedAt", 0L),
                    dirty = s.optBoolean("dirty", false),
                    sha256 = s.optString("sha256", "").takeIf { it.isNotEmpty() },
                )
            }
            snap
        }.getOrElse { Snapshot() }
    }

    private fun writeLocked(snap: Snapshot) {
        val root = JSONObject().put("version", META_VERSION).put("cursor", snap.cursor)
        val daysObj = JSONObject()
        for ((date, d) in snap.days) {
            daysObj.put(
                date,
                JSONObject()
                    .put("updatedAt", d.updatedAt)
                    .put("dirty", d.dirty)
                    .put("deleted", d.deleted)
                    .put("inkSha256", d.inkSha256 ?: JSONObject.NULL)
                    .put("itemsSha256", d.itemsSha256 ?: JSONObject.NULL)
                    .put("fingerprint", d.fingerprint ?: JSONObject.NULL)
                    .put("base", d.baseUpdatedAt ?: JSONObject.NULL)
                    .put("baseApp", d.baseAppUpdatedAt ?: JSONObject.NULL),
            )
        }
        root.put("days", daysObj)

        val pinsObj = JSONObject()
        for ((date, p) in snap.pins) {
            pinsObj.put(
                date,
                JSONObject()
                    .put("updatedAt", p.updatedAt)
                    .put("dirty", p.dirty)
                    .put("deleted", p.deleted)
                    .put("pinCode", p.pinCode ?: JSONObject.NULL),
            )
        }
        root.put("pins", pinsObj)

        val mediaObj = JSONObject()
        for ((key, m) in snap.media) {
            mediaObj.put(
                key,
                JSONObject()
                    .put("sha256", m.sha256)
                    .put("uploaded", m.uploaded),
            )
        }
        root.put("media", mediaObj)

        root.put(
            "settings",
            JSONObject()
                .put("updatedAt", snap.settings.updatedAt)
                .put("dirty", snap.settings.dirty)
                .put("sha256", snap.settings.sha256 ?: JSONObject.NULL),
        )

        writeBytesAtomically(metaFile, root.toString().toByteArray(Charsets.UTF_8))
        pendingWrite = false
    }

    companion object {
        private const val META_VERSION = 2
        private val stores = HashMap<String, SyncMetaStore>()

        fun forDir(filesDir: File): SyncMetaStore = synchronized(stores) {
            stores.getOrPut(filesDir.absolutePath) { SyncMetaStore(filesDir) }
        }

        fun writeBytesAtomically(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            try {
                FileOutputStream(tmp).use { output ->
                    output.write(bytes)
                    output.flush()
                    output.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (error: Exception) {
                tmp.delete()
                throw error
            }
        }
    }
}

internal data class SyncOutcome(
    val pulledDays: Int,
    val pulledPins: Int,
    val pulledSettings: Boolean,
    val pushedDays: Int,
    val pushedPins: Int,
    val pushedSettings: Boolean,
    /** First per-item push failure; other items still synced. */
    val firstError: Exception? = null,
) {
    val changedLocalData: Boolean
        get() = pulledDays > 0 || pulledPins > 0 || pulledSettings
}

/**
 * Lets sync replace the day whose page is open, while that page holds nothing that is not on disk.
 * Without one, an open day is only pulled after its page closes.
 */
internal interface OpenDayGuard {
    /** Cheap check before downloading: could the open page take a pulled version now? */
    fun mayPull(date: LocalDate): Boolean

    /** Right before the write: true if the page is still untouched, and it now ignores input until [release]. */
    fun claim(date: LocalDate): Boolean

    /** After a claimed write, or a pull that failed after the claim: the page reloads from disk. */
    fun release(date: LocalDate)

    companion object {
        val NONE = object : OpenDayGuard {
            override fun mayPull(date: LocalDate) = false
            override fun claim(date: LocalDate) = false
            override fun release(date: LocalDate) = Unit
        }
    }
}

internal class CloudflareSyncEngine(
    private val filesDir: File,
    private val transport: SyncTransport = HttpSyncTransport,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val openDay: OpenDayGuard = OpenDayGuard.NONE,
    /** Called after a pulled day is written to disk, so an attached sheet can reload it. */
    private val onDayApplied: (LocalDate) -> Unit = {},
) {
    private val entriesDir = File(filesDir, "entries")
    private val pinsDir = File(filesDir, "pins")
    private val mediaRootDir = File(filesDir, "media")
    private val settingsFile = File(filesDir, "settings.txt")
    private val conflictsDir = File(filesDir, "sync_conflicts")
    private val metaStore = SyncMetaStore.forDir(filesDir)

    fun markDayDirty(date: LocalDate, deleted: Boolean = false) {
        val dateKey = date.toString()
        val now = nowMs()
        metaStore.update { snap ->
            val prev = snap.days[dateKey]
            val ts = maxOf(now, (prev?.updatedAt ?: 0L) + 1L)
            snap.days[dateKey] = LocalDayMeta(
                updatedAt = ts,
                dirty = true,
                deleted = deleted,
                inkSha256 = if (deleted) null else prev?.inkSha256,
                itemsSha256 = if (deleted) null else prev?.itemsSha256,
                baseUpdatedAt = prev?.baseUpdatedAt,
                baseAppUpdatedAt = prev?.baseAppUpdatedAt,
            )
        }
    }

    fun markPinDirty(date: LocalDate, pinCode: Int?) {
        val dateKey = date.toString()
        val now = nowMs()
        metaStore.update { snap ->
            val prev = snap.pins[dateKey]
            val ts = maxOf(now, (prev?.updatedAt ?: 0L) + 1L)
            snap.pins[dateKey] = LocalPinMeta(
                updatedAt = ts,
                dirty = true,
                deleted = pinCode == null,
                pinCode = pinCode,
            )
        }
    }

    fun markSettingsDirty() {
        val now = nowMs()
        metaStore.update { snap ->
            val ts = maxOf(now, snap.settings.updatedAt + 1L)
            snap.settings = snap.settings.copy(updatedAt = ts, dirty = true)
        }
    }

    fun reconcileLocalFiles() {
        val now = nowMs()
        val diskDates = LinkedHashSet<String>()
        entriesDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val stem = when {
                file.name.endsWith(".ink") -> file.name.removeSuffix(".ink")
                file.name.endsWith(".items") -> file.name.removeSuffix(".items")
                else -> return@forEach
            }
            if (SyncUrlValidator.parseCanonicalDate(stem) != null) {
                diskDates.add(stem)
            }
        }

        val diskPins = LinkedHashMap<String, Int>()
        pinsDir.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.endsWith(".pin")) return@forEach
            val stem = file.name.removeSuffix(".pin")
            if (SyncUrlValidator.parseCanonicalDate(stem) == null) return@forEach
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@forEach
            if (bytes.size == 1) {
                val code = bytes[0].toInt() and 0xff
                if (code in 1..13) {
                    diskPins[stem] = code
                }
            }
        }

        val settingsText = if (settingsFile.isFile) {
            runCatching { settingsFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            null
        }
        val settingsHash = settingsText?.let { sha256Hex(it.toByteArray(Charsets.UTF_8)) }

        metaStore.update(durable = false) { snap ->
            val allDates = LinkedHashSet<String>(diskDates.size + snap.days.size)
            allDates.addAll(diskDates)
            allDates.addAll(snap.days.keys)

            for (dateStr in allDates) {
                val date = SyncUrlValidator.parseCanonicalDate(dateStr) ?: continue
                val inkFile = File(entriesDir, "$dateStr.ink")
                val itemsFile = File(entriesDir, "$dateStr.items")
                val state = DayState.of(date)
                val prev = snap.days[dateStr]
                var fingerprint = ""
                val (inkHash, itemsHash, latestMtime) = state.lock.withLock {
                    fingerprint = fingerprintOf(inkFile, itemsFile)
                    val mtime = maxOf(
                        if (inkFile.isFile) inkFile.lastModified() else 0L,
                        if (itemsFile.isFile) itemsFile.lastModified() else 0L,
                    )
                    if (prev != null && !prev.deleted && prev.fingerprint == fingerprint) {
                        Triple(prev.inkSha256, prev.itemsSha256, mtime)
                    } else {
                        val iHash = if (inkFile.isFile && inkFile.length() > 0L) sha256File(inkFile) else null
                        val itHash = if (itemsFile.isFile && itemsFile.length() > 0L) sha256File(itemsFile) else null
                        Triple(iHash, itHash, mtime)
                    }
                }
                val existsOnDisk = inkHash != null || itemsHash != null

                if (prev == null) {
                    if (existsOnDisk) {
                        snap.days[dateStr] = LocalDayMeta(
                            updatedAt = if (latestMtime > 0L) latestMtime else now,
                            dirty = true,
                            deleted = false,
                            inkSha256 = inkHash,
                            itemsSha256 = itemsHash,
                            fingerprint = fingerprint,
                        )
                    }
                } else if (!existsOnDisk) {
                    if (!prev.deleted && !prev.dirty) {
                        snap.days[dateStr] = LocalDayMeta(
                            updatedAt = maxOf(now, prev.updatedAt + 1L),
                            dirty = true,
                            deleted = true,
                            baseUpdatedAt = prev.baseUpdatedAt,
                            baseAppUpdatedAt = prev.baseAppUpdatedAt,
                        )
                    }
                } else if (prev.deleted || prev.inkSha256 != inkHash || prev.itemsSha256 != itemsHash) {
                    snap.days[dateStr] = LocalDayMeta(
                        updatedAt = maxOf(now, maxOf(latestMtime, prev.updatedAt + 1L)),
                        dirty = true,
                        deleted = false,
                        inkSha256 = inkHash,
                        itemsSha256 = itemsHash,
                        fingerprint = fingerprint,
                        baseUpdatedAt = prev.baseUpdatedAt,
                        baseAppUpdatedAt = prev.baseAppUpdatedAt,
                    )
                } else if (prev.fingerprint != fingerprint) {
                    snap.days[dateStr] = prev.copy(fingerprint = fingerprint)
                }
            }

            val allPinDates = LinkedHashSet<String>(diskPins.size + snap.pins.size)
            allPinDates.addAll(diskPins.keys)
            allPinDates.addAll(snap.pins.keys)
            for (dateStr in allPinDates) {
                val diskCode = diskPins[dateStr]
                val prev = snap.pins[dateStr]
                if (prev == null) {
                    if (diskCode != null) {
                        val mtime = File(pinsDir, "$dateStr.pin").lastModified()
                        snap.pins[dateStr] = LocalPinMeta(
                            updatedAt = if (mtime > 0L) mtime else now,
                            dirty = true,
                            deleted = false,
                            pinCode = diskCode,
                        )
                    }
                } else if (diskCode == null) {
                    if (!prev.deleted && !prev.dirty) {
                        snap.pins[dateStr] = LocalPinMeta(
                            updatedAt = maxOf(now, prev.updatedAt + 1L),
                            dirty = true,
                            deleted = true,
                            pinCode = null,
                        )
                    }
                } else if (prev.deleted || prev.pinCode != diskCode) {
                    snap.pins[dateStr] = LocalPinMeta(
                        updatedAt = maxOf(now, prev.updatedAt + 1L),
                        dirty = true,
                        deleted = false,
                        pinCode = diskCode,
                    )
                }
            }

            if (settingsHash != null && settingsHash != snap.settings.sha256) {
                val mtime = settingsFile.lastModified()
                snap.settings = LocalSettingsMeta(
                    updatedAt = maxOf(if (mtime > 0L) mtime else now, snap.settings.updatedAt + 1L),
                    dirty = true,
                    sha256 = settingsHash,
                )
            }
        }
    }

    fun sync(
        credentials: SyncCredentials,
        isActiveOpenDate: (LocalDate) -> Boolean = { false },
    ): SyncOutcome = try {
        syncLocked(credentials, isActiveOpenDate)
    } finally {
        metaStore.flush()
    }

    private fun syncLocked(
        credentials: SyncCredentials,
        isActiveOpenDate: (LocalDate) -> Boolean,
    ): SyncOutcome {
        reconcileLocalFiles()

        var pulledDays = 0
        var pulledPins = 0
        var pulledSettings = false
        var pushedDays = 0
        var pushedPins = 0
        var pushedSettings = false

        // Each item is isolated: one failing day or push (e.g. an oversized video) must not block the rest.
        var firstError: Exception? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (error: Exception) {
                if (firstError == null) firstError = error
            }
        }

        val changes = transport.fetchChanges(credentials, metaStore.peek { it.cursor })
        var holdCursorBefore = Long.MAX_VALUE

        for (remoteDay in changes.days) {
            val date = SyncUrlValidator.parseCanonicalDate(remoteDay.date) ?: continue
            val local = metaStore.peek { it.days[remoteDay.date] }
            // This exact server version is already here (applied earlier, or our own push coming back).
            if (local != null && remoteDay.updatedAt == local.baseUpdatedAt) continue
            // Our last pushed version plus browser text: keep the local edits and fold the text in.
            if (local != null && local.dirty && WebTextMerge.applies(local, remoteDay)) {
                var merged = false
                attempt { merged = mergeBrowserText(date, remoteDay, isActiveOpenDate) }
                if (merged) pulledDays++ else holdCursorBefore = minOf(holdCursorBefore, remoteDay.syncedAt)
                continue
            }
            // Unknown base (state from an older build): decide once by timestamp, so edits made before
            // the upgrade and not yet pushed are not lost. The push then carries the learned base.
            if (local != null && local.baseUpdatedAt == null && local.dirty && local.updatedAt >= remoteDay.updatedAt) {
                metaStore.update(durable = false) { snap ->
                    snap.days[remoteDay.date]?.let { snap.days[remoteDay.date] = it.copy(baseUpdatedAt = remoteDay.updatedAt, baseAppUpdatedAt = remoteDay.appUpdatedAt) }
                }
                continue
            }
            // Any other server version wins; unsynced local edits are copied to sync_conflicts/ first.
            // A day that is open, or fails (offline, unreadable items), holds the cursor and retries.
            var applied = false
            attempt { applied = applyRemoteDay(credentials, date, remoteDay, isActiveOpenDate) }
            if (applied) pulledDays++ else holdCursorBefore = minOf(holdCursorBefore, remoteDay.syncedAt)
        }

        for (remotePin in changes.pins) {
            val date = SyncUrlValidator.parseCanonicalDate(remotePin.date) ?: continue
            val local = metaStore.peek { it.pins[remotePin.date] }
            if (local == null || remotePin.updatedAt > local.updatedAt) {
                applyRemotePin(date, remotePin)
                pulledPins++
            }
        }

        changes.settings?.let { remoteSettings ->
            val local = metaStore.peek { it.settings }
            if (remoteSettings.updatedAt > local.updatedAt) {
                applyRemoteSettings(remoteSettings)
                pulledSettings = true
            }
        }

        // Durable checkpoint: persists the pulled rows' meta together with the new cursor.
        metaStore.update { snap ->
            val targetCursor = if (holdCursorBefore < Long.MAX_VALUE) {
                minOf(changes.cursor, holdCursorBefore - 1L)
            } else {
                changes.cursor
            }
            if (targetCursor > snap.cursor) {
                snap.cursor = targetCursor
            }
        }

        val dirtyDays = metaStore.read().days.entries
            .filter { it.value.dirty }
            .map { it.key to it.value }
        for ((dateStr, dayMeta) in dirtyDays) {
            val date = SyncUrlValidator.parseCanonicalDate(dateStr) ?: continue
            // The open sheet holds this day in memory, so a losing push must not overwrite it on disk;
            // it stays dirty and resolves (with a conflict backup) once the sheet closes.
            attempt {
                when (pushDay(credentials, date, dayMeta, isActiveOpenDate)) {
                    PushOutcome.PUSHED -> pushedDays++
                    PushOutcome.PULLED -> pulledDays++
                    PushOutcome.HELD -> Unit
                }
            }
        }

        val dirtyPins = metaStore.read().pins.entries
            .filter { it.value.dirty }
            .map { it.key to it.value }
        for ((dateStr, pinMeta) in dirtyPins) {
            val date = SyncUrlValidator.parseCanonicalDate(dateStr) ?: continue
            attempt {
                if (pushPin(credentials, date, pinMeta)) pushedPins++ else pulledPins++
            }
        }

        val settingsMeta = metaStore.peek { it.settings }
        if (settingsMeta.dirty && settingsFile.isFile) {
            attempt {
                val payload = settingsFile.readText(Charsets.UTF_8)
                val hash = sha256Hex(payload.toByteArray(Charsets.UTF_8))
                when (val res = transport.putSettings(credentials, settingsMeta.updatedAt, payload)) {
                    is PutResult.Applied -> {
                        metaStore.update(durable = false) { snap ->
                            snap.settings = LocalSettingsMeta(
                                updatedAt = res.row.updatedAt,
                                dirty = false,
                                sha256 = hash,
                            )
                        }
                        pushedSettings = true
                    }
                    is PutResult.Conflict -> {
                        applyRemoteSettings(res.server)
                        pulledSettings = true
                    }
                }
            }
        }

        return SyncOutcome(
            pulledDays = pulledDays,
            pulledPins = pulledPins,
            pulledSettings = pulledSettings,
            pushedDays = pushedDays,
            pushedPins = pushedPins,
            pushedSettings = pushedSettings,
            firstError = firstError,
        )
    }

    private fun fingerprintOf(inkFile: File, itemsFile: File): String =
        "${inkFile.length()}:${inkFile.lastModified()}:${itemsFile.length()}:${itemsFile.lastModified()}"

    /**
     * Writes a server version of a day to disk. Returns false, leaving the disk untouched, when the
     * day is open on screen; throws when it cannot be applied safely (offline, missing ink, item
     * kinds this build cannot read). Either way the caller holds the cursor so it is retried.
     */
    private fun applyRemoteDay(
        credentials: SyncCredentials,
        date: LocalDate,
        remote: RemoteDay,
        isActiveOpenDate: (LocalDate) -> Boolean,
    ): Boolean {
        // An open day is pulled only through the guard, which freezes its page around the write.
        val openAtStart = isActiveOpenDate(date)
        if (openAtStart && !openDay.mayPull(date)) return false
        val dateStr = date.toString()
        val inkFile = File(entriesDir, "$dateStr.ink")
        val itemsFile = File(entriesDir, "$dateStr.items")
        val dayMediaDir = File(mediaRootDir, dateStr)
        val state = DayState.of(date)

        if (remote.deleted || (remote.inkR2Key == null && remote.itemsJson.isNullOrEmpty())) {
            if (openAtStart && !openDay.claim(date)) return false
            try {
                state.lock.withLock {
                    // A day opened while we worked is held; one open from the start was claimed above.
                    if (!openAtStart && isActiveOpenDate(date)) return false
                    backupIfLocallyChanged(date, inkFile, itemsFile, dayMediaDir)
                    if (inkFile.exists()) inkFile.delete()
                    if (itemsFile.exists()) itemsFile.delete()
                    if (dayMediaDir.isDirectory) dayMediaDir.deleteRecursively()
                    state.clearGen.incrementAndGet()
                    state.diskRev.incrementAndGet()
                }
                metaStore.update(durable = false) { snap ->
                    snap.days[dateStr] = LocalDayMeta(
                        updatedAt = remote.updatedAt,
                        dirty = false,
                        deleted = true,
                        baseUpdatedAt = remote.updatedAt,
                        baseAppUpdatedAt = remote.appUpdatedAt,
                    )
                    snap.media.keys.removeAll { it.startsWith("$dateStr/") }
                }
                onDayApplied(date)
                return true
            } finally {
                if (openAtStart) openDay.release(date)
            }
        }

        // Unknown item kinds (a newer app version) throw here, before anything is downloaded or deleted.
        val itemsList = remote.itemsJson?.let { PaperItemsStore.decodeItemsJson(it) } ?: emptyList()

        val currentMeta = metaStore.peek { it.days[dateStr] }
        val inkTmp = if (remote.inkR2Key != null && remote.inkSha256 != currentMeta?.inkSha256) {
            val tmp = File(entriesDir, "$dateStr.ink.sync.tmp")
            if (!transport.downloadDayInk(credentials, dateStr, tmp)) {
                tmp.delete()
                throw SyncHttpException("Ink for $dateStr is missing on the server")
            }
            tmp
        } else {
            null
        }

        var claimed = false
        try {
            // Download referenced media before committing .items so the page renders cleanly.
            // Network or checksum errors throw; a 404 means the uploader never sent it (over the size limit).
            val referencedRefs = LinkedHashSet<String>()
            for (item in itemsList) {
                if (!isMediaBackedKind(item.kind)) continue
                if (!SyncUrlValidator.isSafeFilename(item.ref)) continue
                referencedRefs.add(item.ref)
                val localFile = File(dayMediaDir, item.ref)
                if (localFile.isFile) continue
                val tmpMedia = File(dayMediaDir, "${item.ref}.sync.tmp")
                try {
                    if (!transport.downloadMedia(credentials, dateStr, item.ref, tmpMedia) || !tmpMedia.isFile) {
                        continue
                    }
                    val mediaSha = sha256File(tmpMedia)
                    if (!tmpMedia.renameTo(localFile)) {
                        tmpMedia.copyTo(localFile, overwrite = true)
                    }
                    metaStore.update(durable = false) { snap ->
                        snap.media["$dateStr/${item.ref}"] = LocalMediaMeta(sha256 = mediaSha, uploaded = true)
                    }
                } finally {
                    tmpMedia.delete()
                }
            }

            val appliedInkHash: String?
            val appliedItemsHash: String?
            val fingerprint: String
            if (openAtStart) {
                if (!openDay.claim(date)) return false
                claimed = true
            }
            state.lock.withLock {
                // Re-checked under the lock: the user may have opened the day while we downloaded.
                if (!openAtStart && isActiveOpenDate(date)) return false
                backupIfLocallyChanged(date, inkFile, itemsFile, dayMediaDir)
                if (remote.inkR2Key == null) {
                    if (inkFile.exists()) inkFile.delete()
                    appliedInkHash = null
                } else if (inkTmp != null) {
                    entriesDir.mkdirs()
                    if (!inkTmp.renameTo(inkFile)) {
                        inkTmp.copyTo(inkFile, overwrite = true)
                    }
                    appliedInkHash = sha256File(inkFile)
                } else {
                    appliedInkHash = if (inkFile.isFile) sha256File(inkFile) else null
                }

                if (remote.itemsJson.isNullOrEmpty()) {
                    if (itemsFile.exists()) itemsFile.delete()
                    appliedItemsHash = null
                } else {
                    val bytes = remote.itemsJson.toByteArray(Charsets.UTF_8)
                    SyncMetaStore.writeBytesAtomically(itemsFile, bytes)
                    appliedItemsHash = sha256Hex(bytes)
                }

                // Same rule as MediaPrune: keep referenced files, and files an import or contour save
                // still in flight has protected.
                val keep = referencedRefs + state.protectedSnapshot()
                dayMediaDir.listFiles()?.forEach { f ->
                    val temp = f.name.endsWith(".tmp") || f.name.endsWith(".new") || f.name.endsWith(".bak")
                    if (f.isFile && f.name !in keep && !temp) f.delete()
                }
                if (dayMediaDir.isDirectory && dayMediaDir.list().isNullOrEmpty()) {
                    dayMediaDir.delete()
                }
                fingerprint = fingerprintOf(inkFile, itemsFile)
                state.diskRev.incrementAndGet()
            }

            metaStore.update(durable = false) { snap ->
                snap.days[dateStr] = LocalDayMeta(
                    updatedAt = remote.updatedAt,
                    dirty = false,
                    deleted = false,
                    inkSha256 = appliedInkHash,
                    itemsSha256 = appliedItemsHash,
                    fingerprint = fingerprint,
                    baseUpdatedAt = remote.updatedAt,
                    baseAppUpdatedAt = remote.appUpdatedAt,
                )
                snap.media.keys.removeAll { it.startsWith("$dateStr/") && it.removePrefix("$dateStr/") !in referencedRefs }
            }
            onDayApplied(date)
            return true
        } finally {
            inkTmp?.delete()
            if (claimed) openDay.release(date)
        }
    }

    /**
     * Copies the day aside before a server version replaces it, when the disk holds anything this
     * device has not synced: a dirty mark, or a write (e.g. a background merge) not yet marked.
     * Caller holds the day lock.
     */
    private fun backupIfLocallyChanged(date: LocalDate, inkFile: File, itemsFile: File, dayMediaDir: File) {
        val meta = metaStore.peek { it.days[date.toString()] }
        val changed = meta == null || meta.dirty || meta.fingerprint != fingerprintOf(inkFile, itemsFile)
        if (changed) backupLocalDay(date, inkFile, itemsFile, dayMediaDir)
    }

    /** Copies a day's files to `sync_conflicts/<date>/<timestamp>/`, outside the calendar's `entries/` scan. */
    private fun backupLocalDay(date: LocalDate, inkFile: File, itemsFile: File, dayMediaDir: File) {
        DayState.of(date).lock.withLock {
            if (!inkFile.isFile && !itemsFile.isFile) return
            val dateDir = File(conflictsDir, date.toString())
            val target = File(dateDir, nowMs().toString())
            target.mkdirs()
            if (inkFile.isFile) inkFile.copyTo(File(target, inkFile.name), overwrite = true)
            if (itemsFile.isFile) itemsFile.copyTo(File(target, itemsFile.name), overwrite = true)
            if (dayMediaDir.isDirectory) dayMediaDir.copyRecursively(File(target, "media"), overwrite = true)
            // Keep the newest few per date so repeated conflicts on a video-heavy day do not pile up.
            dateDir.listFiles()
                ?.sortedByDescending { it.name.toLongOrNull() ?: 0L }
                ?.drop(MAX_CONFLICT_BACKUPS_PER_DAY)
                ?.forEach { it.deleteRecursively() }
        }
    }

    private enum class PushOutcome { PUSHED, PULLED, HELD }

    private fun pushDay(
        credentials: SyncCredentials,
        date: LocalDate,
        dayMeta: LocalDayMeta,
        isActiveOpenDate: (LocalDate) -> Boolean,
    ): PushOutcome {
        val dateStr = date.toString()
        val inkFile = File(entriesDir, "$dateStr.ink")
        val itemsFile = File(entriesDir, "$dateStr.items")
        val dayMediaDir = File(mediaRootDir, dateStr)

        var fingerprint = ""
        val snapshot = DayState.of(date).lock.withLock {
            fingerprint = fingerprintOf(inkFile, itemsFile)
            val inkBytes = if (!dayMeta.deleted && inkFile.isFile && inkFile.length() > 0L) {
                inkFile.length()
            } else {
                0L
            }
            val inkSha = if (inkBytes > 0L) sha256File(inkFile) else null
            val itemsText = if (!dayMeta.deleted && itemsFile.isFile && itemsFile.length() > 0L) {
                itemsFile.readText(Charsets.UTF_8)
            } else {
                null
            }
            val itemsSha = itemsText?.let { sha256Hex(it.toByteArray(Charsets.UTF_8)) }
            Triple(inkBytes to inkSha, itemsText, itemsSha)
        }
        val (inkLenAndSha, itemsText, itemsSha) = snapshot
        val (inkBytes, inkSha) = inkLenAndSha

        if (dayMeta.deleted || (inkBytes == 0L && itemsText == null)) {
            // The worker drops the day's media rows and blobs along with the tombstone.
            val res = transport.putDay(
                credentials = credentials,
                date = dateStr,
                updatedAt = dayMeta.updatedAt,
                deleted = true,
                inkR2Key = null,
                inkSha256 = null,
                inkBytes = 0L,
                itemsJson = null,
                itemsSha256 = null,
                baseUpdatedAt = dayMeta.baseUpdatedAt,
            )
            return when (res) {
                is PutResult.Applied -> {
                    metaStore.update(durable = false) { snap ->
                        snap.days[dateStr] = LocalDayMeta(
                            updatedAt = res.row.updatedAt,
                            dirty = false,
                            deleted = true,
                            baseUpdatedAt = res.row.updatedAt,
                            baseAppUpdatedAt = res.row.appUpdatedAt,
                        )
                        snap.media.keys.removeAll { it.startsWith("$dateStr/") }
                    }
                    PushOutcome.PUSHED
                }
                is PutResult.Conflict -> resolveConflict(credentials, date, res.server, isActiveOpenDate)
            }
        }

        // Upload referenced media files before committing day metadata. Items this build cannot read
        // (null) are still pushed as-is, but then no media is uploaded or treated as removed.
        val items = itemsText?.let { runCatching { PaperItemsStore.decodeItemsJson(it) }.getOrNull() }
        val referencedRefs = LinkedHashSet<String>()
        if (items != null) {
            val currentMediaMeta = metaStore.read().media
            for (item in items) {
                if (!isMediaBackedKind(item.kind)) continue
                if (!SyncUrlValidator.isSafeFilename(item.ref)) continue
                referencedRefs.add(item.ref)
                val mediaFile = File(dayMediaDir, item.ref)
                // shortcut: files over the Worker body limit stay local-only; upgrade to R2 multipart if videos need sync.
                if (!mediaFile.isFile || mediaFile.length() > MAX_UPLOAD_BYTES) continue
                val sha = sha256File(mediaFile)
                val metaKey = "$dateStr/${item.ref}"
                val prevMedia = currentMediaMeta[metaKey]
                if (prevMedia != null && prevMedia.uploaded && prevMedia.sha256 == sha) {
                    continue
                }
                val mediaRes = transport.uploadMedia(
                    credentials = credentials,
                    date = dateStr,
                    filename = item.ref,
                    updatedAt = dayMeta.updatedAt,
                    sha256 = sha,
                    contentType = contentTypeFor(item.kind, item.ref),
                    file = mediaFile,
                )
                // On conflict the server already has newer media metadata; record it and continue.
                val stored = when (mediaRes) {
                    is PutResult.Applied -> mediaRes.row
                    is PutResult.Conflict -> mediaRes.server
                }
                metaStore.update(durable = false) { snap ->
                    snap.media[metaKey] = LocalMediaMeta(sha256 = stored.sha256, uploaded = true)
                }
            }
        }

        val inkR2Key = if (inkSha != null && inkFile.isFile) {
            transport.uploadDayInk(credentials, dateStr, inkSha, inkFile)
        } else {
            null
        }

        val res = transport.putDay(
            credentials = credentials,
            date = dateStr,
            updatedAt = dayMeta.updatedAt,
            deleted = false,
            inkR2Key = inkR2Key,
            inkSha256 = inkSha,
            inkBytes = inkBytes,
            itemsJson = itemsText,
            itemsSha256 = itemsSha,
            baseUpdatedAt = dayMeta.baseUpdatedAt,
        )
        return when (res) {
            is PutResult.Applied -> {
                // Media this day no longer uses (a removed photo) is deleted on the server too.
                val orphans = if (itemsText != null && items == null) {
                    emptyList()
                } else {
                    metaStore.read().media.keys
                        .filter { it.startsWith("$dateStr/") && it.removePrefix("$dateStr/") !in referencedRefs }
                }
                for (key in orphans) {
                    transport.deleteMedia(credentials, dateStr, key.removePrefix("$dateStr/"), dayMeta.updatedAt)
                }
                metaStore.update(durable = false) { snap ->
                    snap.days[dateStr] = LocalDayMeta(
                        updatedAt = res.row.updatedAt,
                        dirty = false,
                        deleted = false,
                        inkSha256 = inkSha,
                        itemsSha256 = itemsSha,
                        fingerprint = fingerprint,
                        baseUpdatedAt = res.row.updatedAt,
                        baseAppUpdatedAt = res.row.appUpdatedAt,
                    )
                    orphans.forEach { snap.media.remove(it) }
                }
                PushOutcome.PUSHED
            }
            is PutResult.Conflict -> resolveConflict(credentials, date, res.server, isActiveOpenDate)
        }
    }

    /** The server changed since this device's base: its version wins and local edits go to sync_conflicts/. */
    private fun resolveConflict(
        credentials: SyncCredentials,
        date: LocalDate,
        server: RemoteDay,
        isActiveOpenDate: (LocalDate) -> Boolean,
    ): PushOutcome {
        val local = metaStore.peek { it.days[date.toString()] }
        // Merged text is pushed by the next sync, so the day stays dirty: HELD.
        if (local != null && WebTextMerge.applies(local, server)) {
            mergeBrowserText(date, server, isActiveOpenDate)
            return PushOutcome.HELD
        }
        return if (applyRemoteDay(credentials, date, server, isActiveOpenDate)) PushOutcome.PULLED else PushOutcome.HELD
    }

    /**
     * Folds the browser's text items from [remote] into the local page and keeps every local edit.
     * The page stays dirty, now based on [remote], so the next push carries both. A day deleted
     * here stays deleted. False when the open sheet is busy; the caller retries later.
     */
    private fun mergeBrowserText(
        date: LocalDate,
        remote: RemoteDay,
        isActiveOpenDate: (LocalDate) -> Boolean,
    ): Boolean {
        val dateStr = date.toString()
        val local = metaStore.peek { it.days[dateStr] } ?: return false
        if (!local.deleted) {
            val openAtStart = isActiveOpenDate(date)
            if (openAtStart && !openDay.mayPull(date)) return false
            val remoteItems = remote.itemsJson?.let { PaperItemsStore.decodeItemsJson(it) } ?: emptyList()
            val inkFile = File(entriesDir, "$dateStr.ink")
            val itemsFile = File(entriesDir, "$dateStr.items")
            if (openAtStart && !openDay.claim(date)) return false
            try {
                val state = DayState.of(date)
                val (itemsSha, fingerprint) = state.lock.withLock {
                    if (!openAtStart && isActiveOpenDate(date)) return false
                    val localItems = if (itemsFile.isFile) {
                        PaperItemsStore.decodeItemsJson(itemsFile.readText(Charsets.UTF_8))
                    } else {
                        emptyList()
                    }
                    val merged = WebTextMerge.merge(localItems, remoteItems)
                    val sha = if (merged.isEmpty()) {
                        itemsFile.delete()
                        null
                    } else {
                        val bytes = PaperItemsStore.encodeItemsJson(merged).toByteArray(Charsets.UTF_8)
                        SyncMetaStore.writeBytesAtomically(itemsFile, bytes)
                        sha256Hex(bytes)
                    }
                    state.diskRev.incrementAndGet()
                    sha to fingerprintOf(inkFile, itemsFile)
                }
                metaStore.update(durable = false) { snap ->
                    snap.days[dateStr] = local.copy(
                        dirty = true,
                        itemsSha256 = itemsSha,
                        fingerprint = fingerprint,
                        baseUpdatedAt = remote.updatedAt,
                        baseAppUpdatedAt = remote.appUpdatedAt,
                    )
                }
                onDayApplied(date)
            } finally {
                if (openAtStart) openDay.release(date)
            }
        } else {
            metaStore.update(durable = false) { snap ->
                snap.days[dateStr] = local.copy(baseUpdatedAt = remote.updatedAt, baseAppUpdatedAt = remote.appUpdatedAt)
            }
        }
        return true
    }

    private fun applyRemotePin(date: LocalDate, remote: RemotePin) {
        val dateStr = date.toString()
        val pinFile = File(pinsDir, "$dateStr.pin")
        val code = remote.pinCode
        if (remote.deleted || code == null || code !in 1..13) {
            if (pinFile.exists()) pinFile.delete()
            metaStore.update(durable = false) { snap ->
                snap.pins[dateStr] = LocalPinMeta(
                    updatedAt = remote.updatedAt,
                    dirty = false,
                    deleted = true,
                    pinCode = null,
                )
            }
        } else {
            SyncMetaStore.writeBytesAtomically(pinFile, byteArrayOf(code.toByte()))
            metaStore.update(durable = false) { snap ->
                snap.pins[dateStr] = LocalPinMeta(
                    updatedAt = remote.updatedAt,
                    dirty = false,
                    deleted = false,
                    pinCode = code,
                )
            }
        }
    }

    /** Returns true when our pin was stored, false when a newer server pin was applied instead. */
    private fun pushPin(credentials: SyncCredentials, date: LocalDate, pinMeta: LocalPinMeta): Boolean {
        val dateStr = date.toString()
        val pinFile = File(pinsDir, "$dateStr.pin")
        val diskCode = if (!pinMeta.deleted && pinFile.isFile && pinFile.length() == 1L) {
            val b = pinFile.readBytes()[0].toInt() and 0xff
            if (b in 1..13) b else null
        } else {
            null
        }
        val deleted = pinMeta.deleted || diskCode == null
        return when (val res = transport.putPin(credentials, dateStr, pinMeta.updatedAt, deleted, diskCode)) {
            is PutResult.Applied -> {
                metaStore.update(durable = false) { snap ->
                    snap.pins[dateStr] = LocalPinMeta(
                        updatedAt = res.row.updatedAt,
                        dirty = false,
                        deleted = res.row.deleted,
                        pinCode = res.row.pinCode,
                    )
                }
                true
            }
            is PutResult.Conflict -> {
                applyRemotePin(date, res.server)
                false
            }
        }
    }

    private fun applyRemoteSettings(remote: RemoteSettings) {
        val bytes = remote.payload.toByteArray(Charsets.UTF_8)
        SyncMetaStore.writeBytesAtomically(settingsFile, bytes)
        metaStore.update(durable = false) { snap ->
            snap.settings = LocalSettingsMeta(
                updatedAt = remote.updatedAt,
                dirty = false,
                sha256 = sha256Hex(bytes),
            )
        }
    }

    private fun isMediaBackedKind(kind: PaperItemKind): Boolean = kind.isMediaBacked

    private fun contentTypeFor(kind: PaperItemKind, filename: String): String = when (kind) {
        PaperItemKind.PHOTO -> "image/webp"
        PaperItemKind.CONTOUR, PaperItemKind.SONG -> "application/json; charset=utf-8"
        PaperItemKind.VIDEO -> if (filename.endsWith(".webm", true)) "video/webm" else "video/mp4"
        PaperItemKind.AUDIO -> if (filename.endsWith(".mp3", true)) "audio/mpeg" else "audio/mp4"
        else -> "application/octet-stream"
    }

    companion object {
        /** Cloudflare's request body limit on the Free and Pro plans. */
        const val MAX_UPLOAD_BYTES = 100L * 1024 * 1024
        private const val MAX_CONFLICT_BACKUPS_PER_DAY = 3

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

internal object SyncConfigStore {
    private const val PREFS_NAME = "diary_sync_config"
    private const val KEY_URL = "endpoint_url"
    private const val KEY_TOKEN = "bearer_token"
    private const val KEY_LAST_SUCCESS_MS = "last_success_ms"
    private const val KEY_LAST_ERROR = "last_error"

    fun loadCredentials(context: Context): SyncCredentials? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, "")?.let(SyncUrlValidator::normalizeAndValidate) ?: return null
        val token = bearerToken(context).trim()
        if (token.isEmpty()) return null
        return SyncCredentials(url, token)
    }

    /** Cheap check for the UI thread: no Keystore decrypt. */
    fun isConfigured(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SyncUrlValidator.normalizeAndValidate(prefs.getString(KEY_URL, "").orEmpty()) != null &&
            !prefs.getString(KEY_TOKEN, "").isNullOrEmpty()
    }

    fun endpointUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_URL, "").orEmpty()

    fun bearerToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_TOKEN, "").orEmpty()
        if (stored.isEmpty()) return ""
        if (!TokenCipher.isEncrypted(stored)) {
            // Migrate a token saved in plaintext by an earlier build.
            runCatching { prefs.edit().putString(KEY_TOKEN, TokenCipher.encrypt(stored)).apply() }
            return stored
        }
        return TokenCipher.decrypt(stored).orEmpty()
    }

    fun saveCredentials(context: Context, endpointUrl: String, bearerToken: String) {
        val normalizedUrl = SyncUrlValidator.normalizeAndValidate(endpointUrl)
            ?: throw IllegalArgumentException("Invalid sync URL")
        val trimmedToken = bearerToken.trim()
        require(trimmedToken.isNotEmpty()) { "Bearer token cannot be empty" }
        val prevUrl = endpointUrl(context)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, normalizedUrl)
            .putString(KEY_TOKEN, TokenCipher.encrypt(trimmedToken))
            .putString(KEY_LAST_ERROR, "")
            .apply()
        if (prevUrl != normalizedUrl) {
            SyncMetaStore.forDir(context.filesDir).reset()
        }
    }

    fun clearCredentials(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_URL)
            .remove(KEY_TOKEN)
            .remove(KEY_LAST_SUCCESS_MS)
            .remove(KEY_LAST_ERROR)
            .apply()
        SyncMetaStore.forDir(context.filesDir).reset()
    }

    fun recordSuccess(context: Context, timestampMs: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SUCCESS_MS, timestampMs)
            .putString(KEY_LAST_ERROR, "")
            .apply()
    }

    fun recordError(context: Context, message: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_ERROR, message.take(180))
            .apply()
    }

    fun statusSummary(context: Context, syncingNow: Boolean): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!isConfigured(context)) {
            return context.getString(R.string.sync_status_not_configured)
        }
        if (syncingNow) {
            return context.getString(R.string.sync_status_syncing)
        }
        val err = prefs.getString(KEY_LAST_ERROR, "").orEmpty()
        if (err.isNotEmpty()) {
            return context.getString(R.string.sync_status_error, err)
        }
        val lastMs = prefs.getLong(KEY_LAST_SUCCESS_MS, 0L)
        if (lastMs <= 0L) {
            return context.getString(R.string.sync_status_ready)
        }
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        return context.getString(R.string.sync_status_synced, fmt.format(Date(lastMs)))
    }
}

internal object CloudflareSyncManager {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DiaryCloudSync").apply { isDaemon = true }
    }
    private val syncLock = Any()

    @Volatile
    private var activeOpenDate: LocalDate? = null

    @Volatile
    private var syncingNow = false

    private var pendingDebounce: ScheduledFuture<*>? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** The open page answers on the main thread, where touches arrive, so no touch slips between check and write. */
    private val openDayGuard = object : OpenDayGuard {
        override fun mayPull(date: LocalDate) = onMain { InkSheet.DiskEvents.mayReplaceOpenDay(date) }
        override fun claim(date: LocalDate) = onMain { InkSheet.DiskEvents.claimOpenDay(date) }
        override fun release(date: LocalDate) {
            mainHandler.post { InkSheet.DiskEvents.releaseOpenDay(date) }
        }
    }

    /** Runs [block] on the main thread and returns its answer, or false if it has not started within 2 s. */
    private fun onMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val started = AtomicBoolean(false)
        val done = CountDownLatch(1)
        var result = false
        val posted = mainHandler.post {
            if (started.compareAndSet(false, true)) {
                try {
                    result = block()
                } finally {
                    done.countDown()
                }
            }
        }
        if (!posted) return false
        // A late block must not freeze the page after we gave up, so it only runs if it starts in time.
        if (!done.await(2, TimeUnit.SECONDS) && started.compareAndSet(false, true)) return false
        done.await()
        return result
    }

    fun setActiveOpenDate(date: LocalDate?) {
        activeOpenDate = date
    }

    fun markDayDirty(context: Context, date: LocalDate, deleted: Boolean = false) {
        val appContext = context.applicationContext
        CloudflareSyncEngine(appContext.filesDir).markDayDirty(date, deleted)
        scheduleDebouncedSync(appContext)
    }

    fun markPinDirty(context: Context, date: LocalDate, pinCode: Int?) {
        val appContext = context.applicationContext
        CloudflareSyncEngine(appContext.filesDir).markPinDirty(date, pinCode)
        scheduleDebouncedSync(appContext)
    }

    fun markSettingsDirty(context: Context) {
        val appContext = context.applicationContext
        CloudflareSyncEngine(appContext.filesDir).markSettingsDirty()
        scheduleDebouncedSync(appContext)
    }

    fun scheduleDebouncedSync(context: Context, delayMs: Long = 2_500L) {
        val appContext = context.applicationContext
        if (!SyncConfigStore.isConfigured(appContext)) return
        synchronized(syncLock) {
            pendingDebounce?.cancel(false)
            pendingDebounce = executor.schedule(
                { runSyncInternal(appContext, requireNetworkPrecheck = true, onDone = null) },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    fun syncNowAsync(context: Context, onDone: ((Result<SyncOutcome>) -> Unit)? = null) {
        val appContext = context.applicationContext
        executor.execute {
            runSyncInternal(appContext, requireNetworkPrecheck = false, onDone = onDone)
        }
    }

    fun testAndSaveAsync(
        context: Context,
        rawUrl: String,
        rawToken: String,
        onDone: (Result<SyncOutcome>) -> Unit,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val normalizedUrl = SyncUrlValidator.normalizeAndValidate(rawUrl)
            if (normalizedUrl == null) {
                onDone(Result.failure(IllegalArgumentException(appContext.getString(R.string.sync_invalid_url))))
                return@execute
            }
            val token = rawToken.trim()
            if (token.isEmpty()) {
                onDone(Result.failure(IllegalArgumentException(appContext.getString(R.string.sync_empty_token))))
                return@execute
            }
            val creds = SyncCredentials(normalizedUrl, token)
            try {
                HttpSyncTransport.health(creds)
                SyncConfigStore.saveCredentials(appContext, normalizedUrl, token)
                runSyncInternal(appContext, requireNetworkPrecheck = false, onDone = onDone)
            } catch (error: Exception) {
                val msg = error.message?.take(180) ?: "Connection failed"
                SyncConfigStore.recordError(appContext, msg)
                onDone(Result.failure(error))
            }
        }
    }

    /** Runs a web companion call off the main thread; [onDone] runs on the executor thread. */
    fun webAsync(
        context: Context,
        call: (SyncCredentials) -> Unit,
        onDone: (Result<Unit>) -> Unit,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val creds = SyncConfigStore.loadCredentials(appContext)
            onDone(
                if (creds == null) {
                    Result.failure(IllegalStateException(appContext.getString(R.string.sync_status_not_configured)))
                } else {
                    runCatching { call(creds) }
                },
            )
        }
    }

    fun statusSummary(context: Context): String =
        SyncConfigStore.statusSummary(context.applicationContext, syncingNow)

    private fun runSyncInternal(
        appContext: Context,
        requireNetworkPrecheck: Boolean,
        onDone: ((Result<SyncOutcome>) -> Unit)?,
    ) {
        val creds = SyncConfigStore.loadCredentials(appContext)
        if (creds == null) {
            // The shell shows "Syncing…" optimistically on Sync now; refresh it or it stays stuck.
            DiaryActivity.notifySyncStatusChanged()
            onDone?.invoke(Result.failure(IllegalStateException(appContext.getString(R.string.sync_status_not_configured))))
            return
        }
        if (requireNetworkPrecheck && !isNetworkConnected(appContext)) {
            return
        }
        // No lock: the executor has one thread, so syncs never overlap. Holding syncLock here
        // would block the UI thread in scheduleDebouncedSync for the whole network round-trip.
        syncingNow = true
        try {
            val outcome = CloudflareSyncEngine(
                filesDir = appContext.filesDir,
                onDayApplied = { date -> mainHandler.post { InkSheet.DiskEvents.dayChanged(date) } },
                openDay = openDayGuard,
            ).sync(
                credentials = creds,
                isActiveOpenDate = { date -> activeOpenDate == date },
            )
            val partialError = outcome.firstError
            if (partialError == null) {
                SyncConfigStore.recordSuccess(appContext, System.currentTimeMillis())
            } else {
                SyncConfigStore.recordError(appContext, partialError.message?.take(180) ?: "Sync failed")
            }
            if (outcome.changedLocalData) {
                DiaryActivity.notifySyncApplied(outcome.pulledSettings)
            } else {
                DiaryActivity.notifySyncStatusChanged()
            }
            onDone?.invoke(if (partialError == null) Result.success(outcome) else Result.failure(partialError))
        } catch (error: Exception) {
            val msg = error.message?.take(180) ?: "Sync failed"
            SyncConfigStore.recordError(appContext, msg)
            DiaryActivity.notifySyncStatusChanged()
            onDone?.invoke(Result.failure(error))
        } finally {
            syncingNow = false
        }
    }

    private fun isNetworkConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

/** AES-GCM with a non-exportable Android Keystore key, so the token is not readable from a prefs file copy. */
internal object TokenCipher {
    private const val KEY_ALIAS = "diary_sync_token"
    private const val PREFIX = "ks1:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + b64(cipher.iv) + ":" + b64(sealed)
    }

    /** Null when the key is gone (e.g. app data restored elsewhere); the user re-enters the token. */
    fun decrypt(stored: String): String? = runCatching {
        val (iv, sealed) = stored.removePrefix(PREFIX).split(":", limit = 2)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, unb64(iv)))
        String(cipher.doFinal(unb64(sealed)), Charsets.UTF_8)
    }.getOrNull()

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
