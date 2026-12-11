package com.kasim.ninedrive

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object BackupSettings {
    const val SERVER_URL = "https://whacky-dwindle-overfull.ngrok-free.dev"
    const val UPLOAD_URL = "$SERVER_URL/api/v1/uploads"

    private fun plain(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("backup_settings", Context.MODE_PRIVATE)

    private fun secure(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx,
            "backup_secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun apiKey(ctx: Context): String = secure(ctx).getString("api_key", "") ?: ""
    fun setApiKey(ctx: Context, key: String) =
        secure(ctx).edit().putString("api_key", key).apply()

    fun camera(ctx: Context) = plain(ctx).getBoolean("camera", true)
    fun screenshots(ctx: Context) = plain(ctx).getBoolean("screenshots", true)
    fun downloads(ctx: Context) = plain(ctx).getBoolean("downloads", false)
    fun whatsapp(ctx: Context) = plain(ctx).getBoolean("whatsapp", false)
    fun telegram(ctx: Context) = plain(ctx).getBoolean("telegram", false)
    fun pictures(ctx: Context) = plain(ctx).getBoolean("pictures", false)
    fun movies(ctx: Context) = plain(ctx).getBoolean("movies", false)
    fun allMedia(ctx: Context) = plain(ctx).getBoolean("all_media", false)
    fun wifiOnly(ctx: Context) = plain(ctx).getBoolean("wifi_only", true)
    fun chargingOnly(ctx: Context) = plain(ctx).getBoolean("charging_only", false)

    fun saveToggles(
        ctx: Context, camera: Boolean, screenshots: Boolean, downloads: Boolean,
        wifiOnly: Boolean, chargingOnly: Boolean,
        whatsapp: Boolean = false, telegram: Boolean = false,
        pictures: Boolean = false, movies: Boolean = false, allMedia: Boolean = false
    ) {
        plain(ctx).edit()
            .putBoolean("camera", camera)
            .putBoolean("screenshots", screenshots)
            .putBoolean("downloads", downloads)
            .putBoolean("wifi_only", wifiOnly)
            .putBoolean("charging_only", chargingOnly)
            .putBoolean("whatsapp", whatsapp)
            .putBoolean("telegram", telegram)
            .putBoolean("pictures", pictures)
            .putBoolean("movies", movies)
            .putBoolean("all_media", allMedia)
            .apply()
    }

    fun lastStatus(ctx: Context): String =
        plain(ctx).getString("last_status", "No backup yet.") ?: "No backup yet."

    fun setLastStatus(ctx: Context, status: String) =
        plain(ctx).edit().putString("last_status", status).apply()

    fun uploadedKeys(ctx: Context): MutableSet<String> =
        HashSet(plain(ctx).getStringSet("uploaded_keys", emptySet()) ?: emptySet())

    fun markUploaded(ctx: Context, key: String) = markUploadedBatch(ctx, listOf(key))

    /**
     * Persist many confirmed keys in one write. commit() (not apply()) so a
     * process kill right after cannot lose them and re-upload next run.
     */
    fun markUploadedBatch(ctx: Context, newKeys: Collection<String>) {
        if (newKeys.isEmpty()) return
        val keys = uploadedKeys(ctx)
        keys.addAll(newKeys)
        plain(ctx).edit().putStringSet("uploaded_keys", keys).commit()
    }

    /** True when at least one backup source toggle is on. */
    fun anySourceSelected(ctx: Context): Boolean =
        camera(ctx) || screenshots(ctx) || downloads(ctx) || whatsapp(ctx) ||
            telegram(ctx) || pictures(ctx) || movies(ctx) || allMedia(ctx)

    /** True when a selected source needs the photos/videos permission. */
    fun mediaSourceSelected(ctx: Context): Boolean =
        camera(ctx) || screenshots(ctx) || whatsapp(ctx) || telegram(ctx) ||
            pictures(ctx) || movies(ctx) || allMedia(ctx)

    /**
     * Full media access for the selected sources. Partial access
     * ("Select photos", Android 14+) leaves READ_MEDIA_IMAGES/VIDEO denied,
     * so it correctly counts as missing here — a partial scan must never
     * be reported as up to date. Downloads-only needs no media permission.
     */
    fun mediaPermissionOk(ctx: Context): Boolean {
        if (!mediaSourceSelected(ctx)) return true
        val needed = if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return needed.all {
            ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
