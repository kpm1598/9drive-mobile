package com.kasim.ninedrive

import android.Manifest
import android.os.Build
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin

@CapacitorPlugin(name = "NineDriveBackup")
class BackupPlugin : Plugin() {

    @PluginMethod
    fun getSettings(call: PluginCall) {
        val ctx = context
        val ret = JSObject()
        ret.put("hasApiKey", BackupSettings.apiKey(ctx).isNotBlank())
        ret.put("camera", BackupSettings.camera(ctx))
        ret.put("screenshots", BackupSettings.screenshots(ctx))
        ret.put("downloads", BackupSettings.downloads(ctx))
        ret.put("whatsapp", BackupSettings.whatsapp(ctx))
        ret.put("telegram", BackupSettings.telegram(ctx))
        ret.put("pictures", BackupSettings.pictures(ctx))
        ret.put("movies", BackupSettings.movies(ctx))
        ret.put("allMedia", BackupSettings.allMedia(ctx))
        ret.put("wifiOnly", BackupSettings.wifiOnly(ctx))
        ret.put("chargingOnly", BackupSettings.chargingOnly(ctx))
        ret.put("lastStatus", BackupSettings.lastStatus(ctx))
        ret.put("mediaPermissionOk", BackupSettings.mediaPermissionOk(ctx))
        call.resolve(ret)
    }

    @PluginMethod
    fun saveSettings(call: PluginCall) {
        val ctx = context
        val apiKey = call.getString("apiKey")?.trim().orEmpty()
        if (apiKey.isNotEmpty()) BackupSettings.setApiKey(ctx, apiKey)
        BackupSettings.saveToggles(
            ctx,
            camera = call.getBoolean("camera", true) ?: true,
            screenshots = call.getBoolean("screenshots", true) ?: true,
            downloads = call.getBoolean("downloads", false) ?: false,
            wifiOnly = call.getBoolean("wifiOnly", true) ?: true,
            chargingOnly = call.getBoolean("chargingOnly", false) ?: false,
            whatsapp = call.getBoolean("whatsapp", false) ?: false,
            telegram = call.getBoolean("telegram", false) ?: false,
            pictures = call.getBoolean("pictures", false) ?: false,
            movies = call.getBoolean("movies", false) ?: false,
            allMedia = call.getBoolean("allMedia", false) ?: false
        )
        BackupScheduler.schedule(ctx)
        call.resolve()
    }

    @PluginMethod
    fun backupNow(call: PluginCall) {
        BackupScheduler.backupNow(context)
        call.resolve()
    }

    @PluginMethod
    fun requestMediaPermissions(call: PluginCall) {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.READ_MEDIA_IMAGES)
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        activity?.requestPermissions(perms.toTypedArray(), 9002)
        call.resolve()
    }
}
