package com.spacemusic.auth

import android.content.Context
import android.content.SharedPreferences

/**
 * Encrypted-at-rest storage for credentials.
 *
 * These are not passwords in the main: the Discord one is a bearer token read
 * out of a completed login session, and the server passwords are typed into
 * their own screens. But all of them grant access to something, so they don't
 * go in the plain prefs the settings file is.
 *
 * A restored file whose keyset this device can't unwrap is recreated, and a
 * Keystore that can't be used at all degrades to plain prefs rather than
 * crashing on launch; see [EncryptedPrefs]. Kept out of backups for the first
 * reason, in backup_rules.xml and data_extraction_rules.xml.
 */
class AuthStore(context: Context) {

    private val prefs: SharedPreferences =
        EncryptedPrefs.open(context, "spacemusic_auth", "spacemusic_auth_plain")

    /** The Discord account's bearer token. See DiscordRPC for why a user token. */
    var discordToken: String?
        get() = prefs.getString(KEY_DISCORD_TOKEN, null)
        set(value) = prefs.edit()
            .putString(KEY_DISCORD_TOKEN, value)
            .putBoolean(KEY_DISCORD_TOKEN_WEB_IDENTITY, value != null)
            .apply()

    /**
     * Whether [discordToken] was saved by a build that identifies to Discord as
     * its web client. Tokens from older builds were presented as the Android
     * app, and Discord revoked them for it; [AppSettings] drops one once.
     * Kept beside the token, not in the settings file, so a settings backup
     * can't bring the old state back.
     */
    val discordTokenHasWebIdentity: Boolean
        get() = prefs.getBoolean(KEY_DISCORD_TOKEN_WEB_IDENTITY, false)

    /**
     * A credential that belongs to a setting: a scrobbler session key, the
     * Spotify session cookie, a lyrics API key. Kept here, beside the other
     * credentials, rather than in the settings file — that file goes into
     * Android's Auto Backup, and this one never does. Prefixed so a settings
     * key can never collide with one of this store's own.
     */
    fun settingSecret(key: String): String? = prefs.getString(SETTING_PREFIX + key, null)

    fun setSettingSecret(key: String, value: String?) {
        prefs.edit().apply {
            if (value.isNullOrEmpty()) remove(SETTING_PREFIX + key) else putString(SETTING_PREFIX + key, value)
        }.apply()
    }

    fun hasSettingSecret(key: String): Boolean = prefs.contains(SETTING_PREFIX + key)

    /**
     * The WebDAV server password. Encrypted like every other credential here:
     * a backup export carries the server URL and username in plain prefs, but
     * never this.
     */
    var webdavPassword: String?
        get() = prefs.getString(KEY_WEBDAV_PASSWORD, null)
        set(value) = prefs.edit().putString(KEY_WEBDAV_PASSWORD, value).apply()

    /**
     * The SMB share password. Encrypted like every other credential here:
     * exports carry the server, share and username in plain prefs, but never
     * this.
     */
    var smbPassword: String?
        get() = prefs.getString(KEY_SMB_PASSWORD, null)
        set(value) = prefs.edit().putString(KEY_SMB_PASSWORD, value).apply()

    /**
     * The Subsonic server password, keyed by the source config's id: more than
     * one server can be configured, and each keeps its own credentials.
     *
     * The config itself — URL, username, label — lives in the sources store,
     * which a settings export can carry; the password lives here, which no
     * export ever does, exactly as WebDAV's and SMB's are split.
     */
    fun subsonicPassword(configId: String): String? =
        prefs.getString(KEY_SUBSONIC_PASSWORD_PREFIX + configId, null)

    fun setSubsonicPassword(configId: String, value: String?) = prefs.edit().apply {
        if (value.isNullOrEmpty()) remove(KEY_SUBSONIC_PASSWORD_PREFIX + configId)
        else putString(KEY_SUBSONIC_PASSWORD_PREFIX + configId, value)
    }.apply()

    companion object {
        private const val KEY_DISCORD_TOKEN = "discord_token"
        private const val KEY_DISCORD_TOKEN_WEB_IDENTITY = "discord_token_web_identity"
        private const val KEY_WEBDAV_PASSWORD = "webdav_password"
        private const val KEY_SMB_PASSWORD = "smb_password"
        private const val KEY_SUBSONIC_PASSWORD_PREFIX = "subsonic_password_"
        private const val SETTING_PREFIX = "setting."
    }
}
