package com.kasim.ninedrive

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private data class Item(
        val uri: Uri, val name: String, val size: Long,
        val modified: Long, val mime: String, val key: String, val folderPath: String = ""
    ) {
        /** Server duplicate identity: same name + same size anywhere in the pool. */
        val dupKey: String get() = "${name.lowercase(Locale.US)}|$size"
    }

    private data class ScanResult(val items: List<Item>, val errors: List<String>, val permissionDenied: Boolean)

    override suspend fun doWork(): Result {
        // Process-wide guard: a manual run and the weekly run (or a retry)
        // must never upload at the same time — that creates duplicates and
        // races the uploaded-keys set. The other run already covers the work.
        if (!runLock.tryLock()) return Result.success()
        try {
            return doWorkLocked()
        } finally {
            runLock.unlock()
        }
    }

    private suspend fun doWorkLocked(): Result {
        val ctx = applicationContext
        val apiKey = BackupSettings.apiKey(ctx)
        if (apiKey.isBlank()) {
            BackupSettings.setLastStatus(ctx, "No API key saved yet — paste one in the app.")
            return Result.failure()
        }
        if (!BackupSettings.anySourceSelected(ctx)) {
            BackupSettings.setLastStatus(ctx, "No folders selected — turn on at least one backup folder in the app.")
            return Result.failure()
        }
        // Permission first: without full media access MediaStore silently
        // returns only the selected subset (or nothing), which used to be
        // reported as "Up to date" while most photos were never scanned.
        if (!BackupSettings.mediaPermissionOk(ctx)) {
            BackupSettings.setLastStatus(
                ctx,
                "Permission missing — allow all photos and videos: " +
                    "Settings > Apps > 9Drive > Permissions > Photos and videos > Allow all (${now()})."
            )
            return Result.failure()
        }
        setForeground(foregroundInfo("Scanning for new files…"))

        val done = BackupSettings.uploadedKeys(ctx)
        val scan = scan(ctx)
        if (scan.permissionDenied) {
            BackupSettings.setLastStatus(
                ctx,
                "Permission missing — allow all photos and videos: " +
                    "Settings > Apps > 9Drive > Permissions > Photos and videos > Allow all (${now()})."
            )
            return Result.failure()
        }
        val scanned = scan.items
        // Within-run duplicates: same name+size twice on the phone is one
        // backup. Keep the first, remember the extras so they can be marked
        // done together with it (only once it is confirmed on the server).
        val extrasByKey = mutableMapOf<String, MutableList<String>>()
        val distinctPending = mutableListOf<Item>()
        val seenDupKeys = mutableSetOf<String>()
        for (item in scanned) {
            if (item.key in done) continue
            if (seenDupKeys.add(item.dupKey)) {
                distinctPending.add(item)
            } else {
                extrasByKey.getOrPut(item.dupKey) { mutableListOf() }.add(item.key)
            }
        }
        var pending: List<Item> = distinctPending

        // Keys confirmed on the server, persisted in batches (see flushMarks).
        val pendingMarks = mutableListOf<String>()
        fun queueMark(item: Item) {
            pendingMarks.add(item.key)
            extrasByKey[item.dupKey]?.let { pendingMarks.addAll(it) }
            if (pendingMarks.size >= MARK_BATCH_SIZE) {
                BackupSettings.markUploadedBatch(ctx, pendingMarks)
                pendingMarks.clear()
            }
        }
        fun flushMarks() {
            if (pendingMarks.isNotEmpty()) {
                BackupSettings.markUploadedBatch(ctx, pendingMarks)
                pendingMarks.clear()
            }
        }

        var skippedDuplicates = 0
        try {
            // Server-side duplicate prevention: same name+size anywhere in
            // the pool (any account) = already backed up. Skip + remember.
            // FAIL CLOSED: if the check cannot be completed we do not upload
            // blind — auth failure stops the run, anything else retries.
            if (pending.isNotEmpty()) {
                setForeground(foregroundInfo("Checking ${pending.size} files for duplicates…"))
                when (val check = checkDuplicates(apiKey, pending)) {
                    is DedupResult.Auth -> {
                        // Keep partial chunk results before stopping.
                        val (dupes, _) = pending.partition { it.dupKey in check.found }
                        dupes.forEach { queueMark(it) }
                        skippedDuplicates += dupes.size
                        BackupSettings.setLastStatus(
                            ctx,
                            "API key rejected (${now()}). Create a new key in 9Drive and paste it again."
                        )
                        return Result.failure()
                    }
                    is DedupResult.Unavailable -> {
                        val (dupes, fresh) = pending.partition { it.dupKey in check.found }
                        dupes.forEach { queueMark(it) }
                        skippedDuplicates += dupes.size
                        pending = fresh
                        if (pending.isNotEmpty()) {
                            BackupSettings.setLastStatus(
                                ctx,
                                "Duplicate check unavailable (${check.message}) — nothing uploaded, " +
                                    "will retry (${now()}). Is the UserLAnd server running?"
                            )
                            return Result.retry()
                        }
                    }
                    is DedupResult.Ok -> {
                        val (dupes, fresh) = pending.partition { it.dupKey in check.found }
                        dupes.forEach { queueMark(it) }
                        skippedDuplicates += dupes.size
                        pending = fresh
                    }
                }
            }
            if (pending.isEmpty()) {
                if (scan.errors.isNotEmpty()) {
                    // Partial scan: never claim "Up to date".
                    BackupSettings.setLastStatus(
                        ctx,
                        "Scan incomplete — ${scan.errors.first()} (${now()}). " +
                            "${scanned.size} files scanned; not everything could be checked."
                    )
                    return Result.failure()
                }
                BackupSettings.setLastStatus(
                    ctx,
                    "Up to date — checked ${now()}, ${scanned.size} files scanned" +
                        if (skippedDuplicates > 0) ", $skippedDuplicates duplicates skipped." else ", nothing new."
                )
                return Result.success()
            }

            var uploaded = 0
            var retryableFailed = 0
            var permanentFailed = 0
            var permanentMessage = ""
            var authFailed = false
            for (item in pending) {
                setForeground(foregroundInfo("Backing up ${uploaded + 1}/${pending.size}: ${item.name}"))
                val outcome = upload(ctx, apiKey, item)
                when (outcome.kind) {
                    UploadKind.OK -> {
                        queueMark(item)
                        uploaded++
                        skippedDuplicates += extrasByKey[item.dupKey]?.size ?: 0
                    }
                    UploadKind.DUPLICATE -> {
                        // 409: server already has name+size — that is done.
                        queueMark(item)
                        skippedDuplicates += 1 + (extrasByKey[item.dupKey]?.size ?: 0)
                    }
                    UploadKind.AUTH -> { authFailed = true }
                    UploadKind.PERMANENT -> {
                        permanentFailed++
                        if (permanentMessage.isBlank()) permanentMessage = outcome.message
                    }
                    UploadKind.RETRY -> retryableFailed++
                }
                if (authFailed) break
            }

            val scanNote = if (scan.errors.isNotEmpty())
                " Scan was incomplete (${scan.errors.first()}) — not everything could be checked." else ""
            BackupSettings.setLastStatus(
                ctx,
                when {
                    authFailed ->
                        "API key rejected (${now()}). Create a new key in 9Drive and paste it again.$scanNote"
                    permanentFailed > 0 && retryableFailed > 0 ->
                        "Backed up $uploaded, $permanentFailed rejected by server ($permanentMessage), " +
                            "$retryableFailed failed (${now()}). Will retry the failed ones.$scanNote"
                    permanentFailed > 0 ->
                        "Backed up $uploaded, $permanentFailed rejected by server: $permanentMessage (${now()}).$scanNote"
                    retryableFailed > 0 ->
                        "Backed up $uploaded, $retryableFailed failed (${now()}). " +
                            "Will retry — is the UserLAnd server running?$scanNote"
                    else ->
                        "Backed up $uploaded file(s)" +
                            (if (skippedDuplicates > 0) ", $skippedDuplicates duplicates skipped" else "") +
                            " — ${now()}.$scanNote"
                }
            )
            return when {
                authFailed -> Result.failure()
                retryableFailed > 0 -> Result.retry()
                permanentFailed > 0 || scan.errors.isNotEmpty() -> Result.failure()
                else -> Result.success()
            }
        } finally {
            flushMarks()
        }
    }

    private enum class UploadKind { OK, DUPLICATE, AUTH, PERMANENT, RETRY }
    private data class UploadOutcome(val kind: UploadKind, val message: String = "")

    private sealed class DedupResult {
        abstract val found: Set<String>
        data class Ok(override val found: Set<String>) : DedupResult()
        data class Auth(override val found: Set<String>, val message: String) : DedupResult()
        data class Unavailable(override val found: Set<String>, val message: String) : DedupResult()
    }

    /**
     * Returns lowercase "name|size" keys the server already has.
     * On failure, [DedupResult.found] still carries the chunks that were
     * confirmed before the failure, so those duplicates stay marked.
     */
    private fun checkDuplicates(apiKey: String, items: List<Item>): DedupResult {
        val found = mutableSetOf<String>()
        for (chunk in items.chunked(200)) {
            var conn: HttpURLConnection? = null
            try {
                val body = JSONObject().put(
                    "files",
                    JSONArray().also { arr ->
                        chunk.forEach { arr.put(JSONObject().put("name", it.name).put("size", it.size.toString())) }
                    }
                ).toString()
                conn = (URL(BackupSettings.SERVER_URL + "/api/v1/files/check-duplicates").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("ngrok-skip-browser-warning", "1")
                    setRequestProperty("User-Agent", "9DriveAndroid/1.0")
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val message = serverMessage(conn, code)
                    return if (code == 401 || code == 403) {
                        DedupResult.Auth(found, message)
                    } else {
                        DedupResult.Unavailable(found, message)
                    }
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val duplicates = JSONObject(text).optJSONArray("duplicates") ?: JSONArray()
                for (i in 0 until duplicates.length()) {
                    val d = duplicates.getJSONObject(i)
                    found.add("${d.optString("name").lowercase(Locale.US)}|${d.optString("size")}")
                }
            } catch (e: Exception) {
                return DedupResult.Unavailable(found, e.message?.take(120) ?: "network error")
            } finally {
                conn?.disconnect()
            }
        }
        return DedupResult.Ok(found)
    }

    private fun upload(ctx: Context, apiKey: String, item: Item): UploadOutcome {
        // Open the local file before connecting, so an unreadable file is a
        // clean permanent failure instead of a half-sent multipart body.
        val input = try {
            ctx.contentResolver.openInputStream(item.uri)
                ?: return UploadOutcome(UploadKind.PERMANENT, "Could not read ${item.name} on the phone")
        } catch (e: SecurityException) {
            return UploadOutcome(UploadKind.PERMANENT, "No permission to read ${item.name} on the phone")
        } catch (e: Exception) {
            return UploadOutcome(UploadKind.PERMANENT, "Could not read ${item.name} on the phone")
        }
        val boundary = "----9DriveBoundary" + System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(BackupSettings.UPLOAD_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 30_000
                readTimeout = 300_000
                setChunkedStreamingMode(64 * 1024)
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("ngrok-skip-browser-warning", "1")
                setRequestProperty("User-Agent", "9DriveAndroid/1.0")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            val meta = JSONArray().put(
                JSONObject()
                    .put("fieldName", "file-0")
                    .put("fileName", item.name)
                    .put("mimeType", item.mime)
                    .put("sizeBytes", item.size.toString())
                    .put("folderPath", item.folderPath)
            ).toString()

            conn.outputStream.use { out ->
                writePart(out, boundary, "filesMeta", null, null)
                out.write(meta.toByteArray(Charsets.UTF_8))
                out.write("\r\n".toByteArray())
                writePart(out, boundary, "file-0", item.name, item.mime)
                input.use { it.copyTo(out, 64 * 1024) }
                out.write("\r\n--$boundary--\r\n".toByteArray())
                out.flush()
            }
            when (val code = conn.responseCode) {
                in 200..299 -> UploadOutcome(UploadKind.OK)
                409 -> UploadOutcome(UploadKind.DUPLICATE, serverMessage(conn, code))
                401, 403 -> UploadOutcome(UploadKind.AUTH, serverMessage(conn, code))
                // 400/413/507 and every other 4xx: the server will keep
                // rejecting this file — retrying only loops. Report its words.
                in 400..499 -> UploadOutcome(UploadKind.PERMANENT, serverMessage(conn, code))
                // 5xx (and anything unexpected): transient, retry later.
                else -> UploadOutcome(UploadKind.RETRY, serverMessage(conn, code))
            }
        } catch (e: IOException) {
            // Network drop / timeout mid-upload: retry later.
            UploadOutcome(UploadKind.RETRY, e.message?.take(120) ?: "network error")
        } catch (e: Exception) {
            UploadOutcome(UploadKind.RETRY, e.message?.take(120) ?: "upload error")
        } finally {
            try { input.close() } catch (_: Exception) { }
            conn?.disconnect()
        }
    }

    /** Best-effort server error text: JSON message/error field, else raw body, else "HTTP <code>". */
    private fun serverMessage(conn: HttpURLConnection, code: Int): String {
        val raw = try {
            conn.errorStream?.bufferedReader()?.use { it.readText() }?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (raw.isBlank()) return "HTTP $code"
        val parsed = try {
            val json = JSONObject(raw)
            json.optString("message").ifBlank { json.optString("error") }
        } catch (_: Exception) {
            ""
        }
        return (parsed.ifBlank { raw }).take(200)
    }

    private fun writePart(out: OutputStream, boundary: String, name: String, fileName: String?, mime: String?) {
        val sb = StringBuilder()
        sb.append("--$boundary\r\n")
        sb.append("Content-Disposition: form-data; name=\"$name\"")
        if (fileName != null) sb.append("; filename=\"${fileName.replace("\"", "")}\"")
        sb.append("\r\n")
        if (mime != null) sb.append("Content-Type: $mime\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * Map a phone MediaStore relative path to ONE friendly 9Drive folder.
     * Never mirror raw chains like Android/media/com.whatsapp.w4b/... —
     * Kasim sees 'WhatsApp Images', not the package path.
     */
    private fun friendlyFolder(path: String, name: String, mime: String): String {
        val p = path.trim('/').lowercase(Locale.US)
        val n = name.lowercase(Locale.US)
        val segments = p.split('/').filter { it.isNotBlank() }
        return when {
            p.contains("whatsapp") -> when {
                segments.any { it.contains("video") } || mime.startsWith("video/") -> "WhatsApp Video"
                segments.any { it.contains("document") } -> "WhatsApp Documents"
                segments.any { it.contains("audio") || it.contains("voice") } -> "WhatsApp Audio"
                else -> "WhatsApp Images"
            }
            p.contains("telegram") -> "Telegram"
            p.contains("screenshot") || n.startsWith("screenshot") -> "Screenshots"
            p == "dcim/camera" || p.startsWith("dcim/camera/") -> "Camera"
            segments.firstOrNull() in setOf("download", "downloads") -> "Downloads"
            segments.firstOrNull() == "pictures" -> "Pictures"
            segments.firstOrNull() == "movies" || segments.contains("movies") -> "Movies"
            segments.firstOrNull() == "dcim" -> "DCIM"
            else -> {
                // Last meaningful segment only; drop Android/media/com.* chains.
                val meaningful = path.trim('/').split('/').filter { segment ->
                    val s = segment.lowercase(Locale.US)
                    s.isNotBlank() && s !in setOf(
                        "android", "media", "data", "obb", "storage", "emulated", "0"
                    ) && !s.startsWith("com.") && !s.startsWith("org.") && !s.startsWith("net.")
                }
                meaningful.lastOrNull()?.trim().orEmpty().ifBlank { "Phone Backup" }
            }
        }
    }

    private fun scan(ctx: Context): ScanResult {
        val items = mutableListOf<Item>()
        val errors = mutableListOf<String>()
        var permissionDenied = false
        val wantCamera = BackupSettings.camera(ctx)
        val wantShots = BackupSettings.screenshots(ctx)
        val wantDownloads = BackupSettings.downloads(ctx)
        val wantWhatsApp = BackupSettings.whatsapp(ctx)
        val wantTelegram = BackupSettings.telegram(ctx)
        val wantPictures = BackupSettings.pictures(ctx)
        val wantMovies = BackupSettings.movies(ctx)
        val wantAllMedia = BackupSettings.allMedia(ctx)

        fun collect(label: String, collection: Uri, pathFilter: (String, String) -> Boolean) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            try {
                val cursor = ctx.contentResolver.query(
                    collection, projection, null, null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )
                if (cursor == null) {
                    errors.add("$label could not be scanned")
                    return
                }
                cursor.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val modCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    val pathCol = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    while (c.moveToNext()) {
                        val path = if (pathCol >= 0) (c.getString(pathCol) ?: "") else ""
                        val displayName = c.getString(nameCol) ?: ""
                        if (!pathFilter(path, displayName)) continue
                        val id = c.getLong(idCol)
                        val size = c.getLong(sizeCol)
                        val modified = c.getLong(modCol)
                        if (size <= 0) continue
                        val uri = ContentUris.withAppendedId(collection, id)
                        items.add(
                            Item(
                                uri = uri,
                                name = displayName.ifBlank { "file-$id" },
                                size = size,
                                modified = modified,
                                mime = c.getString(mimeCol) ?: "application/octet-stream",
                                key = "$uri|$size|$modified",
                                folderPath = friendlyFolder(
                                    path,
                                    displayName,
                                    c.getString(mimeCol) ?: "application/octet-stream"
                                )
                            )
                        )
                    }
                }
            } catch (e: SecurityException) {
                permissionDenied = true
                errors.add("$label permission denied")
            } catch (e: Exception) {
                // Record it: a partial scan must never read as "Up to date".
                errors.add("$label could not be scanned (${e.message?.take(80) ?: "error"})")
            }
        }

        val mediaFilter: (String, String) -> Boolean = { path, name ->
            val p = path.lowercase(Locale.US)
            val n = name.lowercase(Locale.US)
            wantAllMedia ||
                (wantCamera && p.contains("dcim/camera")) ||
                (wantShots && (p.contains("screenshot") || n.startsWith("screenshot"))) ||
                (wantWhatsApp && p.contains("whatsapp")) ||
                (wantTelegram && p.contains("telegram")) ||
                (wantPictures && p.startsWith("pictures/") && !p.contains("screenshot")) ||
                (wantMovies && (p.startsWith("movies/") || p.contains("/movies/")))
        }
        if (wantAllMedia || wantCamera || wantShots || wantWhatsApp ||
            wantTelegram || wantPictures || wantMovies) {
            collect("Photos", MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaFilter)
            collect("Videos", MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaFilter)
        }
        if (wantDownloads && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            collect("Downloads", MediaStore.Downloads.EXTERNAL_CONTENT_URI) { _, _ -> true }
        }
        return ScanResult(items.distinctBy { it.key }, errors, permissionDenied)
    }

    private fun foregroundInfo(text: String): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "9Drive backup", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle("9Drive auto backup")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    private fun now(): String =
        SimpleDateFormat("d MMM, h:mm a", Locale.US).format(Date())

    companion object {
        private const val CHANNEL_ID = "ninedrive_backup"
        private const val NOTIF_ID = 9001
        private const val MARK_BATCH_SIZE = 25
        /** One backup run at a time, across manual + weekly + retries. */
        private val runLock = Mutex()
    }
}
