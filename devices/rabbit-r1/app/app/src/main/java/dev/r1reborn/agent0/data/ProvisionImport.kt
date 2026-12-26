package dev.r1reborn.agent0.data

import android.content.Context
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.ProvisionParser
import java.io.File

/**
 * Provisioning over adb: `adb push provision.json /sdcard/Android/data/dev.r1reborn.agent0/files/`.
 * The file holds the device token, so it is deleted right after it is read, valid or not.
 */
object ProvisionImport {
    const val FILE_NAME = "provision.json"

    sealed class Outcome {
        object None : Outcome()
        object Imported : Outcome()
        data class Rejected(val why: String) : Outcome()
    }

    fun runIfPresent(context: Context): Outcome {
        val dir = context.getExternalFilesDir(null) ?: return Outcome.None
        val f = File(dir, FILE_NAME)
        if (!f.isFile) return Outcome.None
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w("agent0", "provision read failed", e)
            null
        } finally {
            if (!f.delete()) Log.w("agent0", "could not delete $f")
        }
        if (text == null) return Outcome.Rejected("read")
        val app = App.get(context)
        return when (val r = ProvisionParser.parse(text)) {
            is ProvisionParser.Result.Bad -> Outcome.Rejected(r.why)
            is ProvisionParser.Result.Ok -> {
                val p = r.p
                if (!app.secrets.setToken(p.deviceToken)) return Outcome.Rejected("token_store")
                app.settings.bridgeUrl = p.bridgeUrl
                p.botId?.let { app.settings.selectedBot = it }
                p.videoWifiOnly?.let { app.settings.videoWifiOnly = it }
                p.video720p?.let { app.settings.video720p = it }
                p.retentionDays?.let { app.settings.retentionDays = it }
                app.uploader.settingsChanged()
                app.poller.kick()
                Outcome.Imported
            }
        }
    }
}
