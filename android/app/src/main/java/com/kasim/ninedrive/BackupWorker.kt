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
import org.json.JSONArray
import org.json.JSONObject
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
    )

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val apiKey = BackupSettings.apiKey(ctx)
        if (apiKey.isBlank()) {
            BackupSettings.setLastStatus(ctx, "No API key saved yet — paste one in the app.")
            return Result.failure()
        }
        setForeground(foregroundInfo("Scanning for new files…"))

        val done = BackupSettings.uploadedKeys(ctx)
        val scanned = scan(ctx)
        var pending = scanned.filter { it.key !in done }

        // Server-side duplicate prevention: same name+size anywhere in the
        // pool (any account) = already backed up. Skip + remember locally.
        // If the check itself fails (server down/old backend), upload anyway —
        // the server also enforces duplicates on the upload path.
        var skippedDuplicates = 0
        if (pending.isNotEmpty()) {
            setForeground(foregroundInfo("Checking ${pending.size} files for duplicates…"))
            val existing = checkDuplicates(apiKey, pending)
            if (existing.isNotEmpty()) {
                val (dupes, fresh) = pending.partition { "${it.name.lowercase(Locale.US)}|${it.size}" in existing }
                dupes.forEach { BackupSettings.markUploaded(ctx, it.key) }
                skippedDuplicates = dupes.size
                pending = fresh
            }
        }
        if (pending.isEmpty()) {
            BackupSettings.setLastStatus(
                ctx,
                "Up to date — checked ${now()}, ${scanned.size} files scanned" +
                    if (skippedDuplicates > 0) ", $skippedDuplicates duplicates skipped." else ", nothing new."
            )
            return Result.success()
        }

        var uploaded = 0
        var failed = 0
        var authFailed = false
        for (item in pending) {
            setForeground(foregroundInfo("Backing up ${uploaded + 1}/${pending.size}: ${item.name}"))
            when (upload(ctx, apiKey, item)) {
                UploadResult.OK -> { BackupSettings.markUploaded(ctx, item.key); uploaded++ }
                UploadResult.AUTH -> { authFailed = true; failed++ }
                UploadResult.RETRY -> failed++
            }
            if (authFailed) break
        }

        val remaining = pending.size - uploaded
        BackupSettings.setLastStatus(
            ctx,
            when {
                authFailed -> "API key rejected (${now()}). Create a new key in 9Drive and paste it again."
                failed > 0 -> "Backed up $uploaded, $failed failed (${now()}). Will retry — is the UserLAnd server running?"
                remaining > 0 -> "Backed up $uploaded (${now()}). $remaining more queued for the next run."
                else -> "Backed up $uploaded file(s)" +
                    (if (skippedDuplicates > 0) ", $skippedDuplicates duplicates skipped" else "") +
                    " — ${now()}."
            }
        )
        return when {
            authFailed -> Result.failure()
            failed > 0 || remaining > 0 -> Result.retry()
            else -> Result.success()
        }
    }

    private enum class UploadResult { OK, AUTH, RETRY }

    /** Returns lowercase "name|size" keys the server already has. Empty on any failure. */
    private fun checkDuplicates(apiKey: String, items: List<Item>): Set<String> {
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
                if (conn.responseCode !in 200..299) return emptySet()
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val duplicates = JSONObject(text).optJSONArray("duplicates") ?: JSONArray()
                for (i in 0 until duplicates.length()) {
                    val d = duplicates.getJSONObject(i)
                    found.add("${d.optString("name").lowercase(Locale.US)}|${d.optString("size")}")
                }
            } catch (e: Exception) {
                return emptySet()
            } finally {
                conn?.disconnect()
            }
        }
        return found
    }

    private fun upload(ctx: Context, apiKey: String, item: Item): UploadResult {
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
                val input = ctx.contentResolver.openInputStream(item.uri)
                    ?: return UploadResult.RETRY
                input.use { it.copyTo(out, 64 * 1024) }
                out.write("\r\n--$boundary--\r\n".toByteArray())
                out.flush()
            }
            when (conn.responseCode) {
                in 200..299 -> UploadResult.OK
                401, 403 -> UploadResult.AUTH
                else -> UploadResult.RETRY
            }
        } catch (e: Exception) {
            UploadResult.RETRY
        } finally {
            conn?.disconnect()
        }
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

    private fun scan(ctx: Context): List<Item> {
        val items = mutableListOf<Item>()
        val wantCamera = BackupSettings.camera(ctx)
        val wantShots = BackupSettings.screenshots(ctx)
        val wantDownloads = BackupSettings.downloads(ctx)
        val wantWhatsApp = BackupSettings.whatsapp(ctx)
        val wantTelegram = BackupSettings.telegram(ctx)
        val wantPictures = BackupSettings.pictures(ctx)
        val wantMovies = BackupSettings.movies(ctx)
        val wantAllMedia = BackupSettings.allMedia(ctx)

        fun collect(collection: Uri, pathFilter: (String, String) -> Boolean) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            try {
                ctx.contentResolver.query(
                    collection, projection, null, null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { c ->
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
                                folderPath = path.trim('/')
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // Permission missing or collection unavailable — skip this source.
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
            collect(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaFilter)
            collect(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaFilter)
        }
        if (wantDownloads && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            collect(MediaStore.Downloads.EXTERNAL_CONTENT_URI) { _, _ -> true }
        }
        return items.distinctBy { it.key }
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
    }
}
