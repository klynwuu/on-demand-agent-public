package dev.r1reborn.agent0.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import dev.r1reborn.agent0.core.BotChoice
import dev.r1reborn.agent0.core.BridgeConfig
import dev.r1reborn.agent0.core.ClipLength
import dev.r1reborn.agent0.core.PlayerRules
import dev.r1reborn.agent0.core.Protocol
import dev.r1reborn.agent0.core.ShotRoute
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Plain settings. The device token is not here: see [SecretStore]. */
class Settings(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var bridgeUrl: String
        get() = p.getString("bridge_url", "") ?: ""
        set(v) = p.edit().putString("bridge_url", v).apply()

    /** Language tag of the interface; null until one is chosen (see core.Language.fromTag). */
    var language: String?
        get() = p.getString("language", null)
        set(v) = p.edit().putString("language", v).apply()

    var videoWifiOnly: Boolean
        get() = p.getBoolean("video_wifi_only", false)
        set(v) = p.edit().putBoolean("video_wifi_only", v).apply()

    var video720p: Boolean
        get() = p.getBoolean("video_720p", false)
        set(v) = p.edit().putBoolean("video_720p", v).apply()

    /** The clip length chosen in the settings (spec 0.4.0 section 4.1); see [videoMaxMs]. */
    var clipSeconds: Int
        get() = ClipLength.sanitize(p.getInt("clip_seconds", ClipLength.DEFAULT_S))
        set(v) = p.edit().putInt("clip_seconds", ClipLength.sanitize(v)).apply()

    /** Read new replies aloud while headphones or a speaker are connected (spec 0.4.0 section 5). */
    var speakReplies: Boolean
        get() = p.getBoolean("speak_replies", true)
        set(v) = p.edit().putBoolean("speak_replies", v).apply()

    /**
     * "send shots to the bot" (spec 0.5.0 section 1): photos and clips from the home page go to the bot as in
     * 0.4.0. Off by default: they are only stored on the Mac. Means nothing with an older bridge.
     */
    var sendShotsToBot: Boolean
        get() = p.getBoolean("send_shots_to_bot", false)
        set(v) = p.edit().putBoolean("send_shots_to_bot", v).apply()

    /** The recording player's speed (spec 0.5.0 section 4), remembered: 1, 1.5 or 2. */
    var playerSpeed: Float
        get() = PlayerRules.known(p.getFloat("player_speed", 1f))
        set(v) = p.edit().putFloat("player_speed", PlayerRules.known(v)).apply()

    /** Whether a photo or clip taken now goes to the bot ([ShotRoute]). */
    fun shotToBot(duringRecording: Boolean): Boolean =
        ShotRoute.toBot(config?.storeOnly == true, sendShotsToBot, duringRecording)

    var retentionDays: Int
        get() = p.getInt("retention_days", 7)
        set(v) = p.edit().putInt("retention_days", v.coerceIn(0, 365)).apply()

    var selectedBot: String?
        get() = p.getString("bot_id", null)
        set(v) = p.edit().putString("bot_id", v).apply()

    var eventsCursor: Long
        get() = p.getLong("events_cursor", 0)
        set(v) = p.edit().putLong("events_cursor", v).apply()

    var configJson: String?
        get() = p.getString("config_json", null)
        set(v) = p.edit().putString("config_json", v).apply()

    var setupSeen: Boolean
        get() = p.getBoolean("setup_seen", false)
        set(v) = p.edit().putBoolean("setup_seen", v).apply()

    /** Settings.Global.BOOT_COUNT of the last lens resync, so the motor is resynced once per boot. */
    var lensSyncedBoot: Int
        get() = p.getInt("lens_synced_boot", -1)
        set(v) = p.edit().putInt("lens_synced_boot", v).apply()

    val config: BridgeConfig? get() = configJson?.let { Protocol.parseConfig(it) }

    /** The bot new content goes to (default `agent`, chosen at the top of the chat screen). */
    fun currentBot(): String = BotChoice.current(selectedBot, config?.bots.orEmpty())

    fun currentBotName(): String = BotChoice.displayName(currentBot(), config?.bots.orEmpty())

    fun maxChunkBytes(): Long = config?.maxChunkBytes ?: Protocol.DEFAULT_MAX_CHUNK

    /** How long a clip may be: the setting, or the bridge's `limits.video_max_ms` if that is lower. */
    fun videoMaxMs(): Long = ClipLength.effectiveMs(clipSeconds, bridgeVideoMaxMs())

    fun bridgeVideoMaxMs(): Long = config?.videoMaxMs ?: Protocol.DEFAULT_VIDEO_MAX_MS
}

/**
 * The device token, encrypted with an AES-GCM key that lives in the Android Keystore.
 * If the Keystore is broken on a GSI build, the token falls back to the app-private file and the
 * settings screen says so.
 */
class SecretStore(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    @Volatile
    private var cached: String? = null

    var usingFallback: Boolean = false
        private set

    fun token(): String? {
        cached?.let { return it }
        val enc = p.getString("token_enc", null)
        val iv = p.getString("token_iv", null)
        val plain = p.getString("token_plain", null)
        val v = when {
            enc != null && iv != null -> try {
                decrypt(Base64.decode(enc, Base64.NO_WRAP), Base64.decode(iv, Base64.NO_WRAP))
            } catch (e: Exception) {
                Log.w(TAG, "token decrypt failed", e)
                null
            }
            plain != null -> plain.also { usingFallback = true }
            else -> null
        }
        cached = v
        return v
    }

    /** Stores the token synchronously (the provisioning file is gone after this); false if it could not be written. */
    fun setToken(token: String?): Boolean {
        cached = null
        val e = p.edit().remove("token_enc").remove("token_iv").remove("token_plain")
        if (!token.isNullOrEmpty()) {
            try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, key())
                val ct = c.doFinal(token.toByteArray(Charsets.UTF_8))
                e.putString("token_enc", Base64.encodeToString(ct, Base64.NO_WRAP))
                e.putString("token_iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
                usingFallback = false
            } catch (ex: Exception) {
                Log.w(TAG, "keystore unavailable, storing token app-private", ex)
                e.putString("token_plain", token)
                usingFallback = true
            }
        }
        val written = e.commit()
        if (!written) Log.w(TAG, "token could not be written")
        cached = token?.takeIf { it.isNotEmpty() && written }
        return written
    }

    /** "••••abcd" for display; never the whole token. */
    fun masked(): String? = token()?.let { "••••" + it.takeLast(4) }

    private fun decrypt(ct: ByteArray, iv: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return String(c.doFinal(ct), Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val TAG = "agent0"
        const val ALIAS = "agent0_device_token"
    }
}
