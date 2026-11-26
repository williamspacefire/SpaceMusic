package com.music.bitchord.data.sources

/**
 * The Subsonic servers' passwords, held in memory for the sources that need
 * them.
 *
 * The storage is the encrypted [AuthStore][com.music.bitchord.auth.AuthStore]
 * — see [SourceRegistry.init], which is the only writer: it publishes here on
 * init and whenever a Subsonic source's password changes, the same split the
 * WebDAV interceptor's credentials use ([com.music.bitchord.data.webdav.WebDavAuth]).
 * The source layer reads from here so it never touches the prefs itself and
 * a test can seed a password by writing this object.
 */
object SubsonicPasswords {

    @Volatile
    private var passwords: Map<String, String> = emptyMap()

    /** Publishes the whole map — one password per configured source id. */
    fun replace(with: Map<String, String>) {
        passwords = with
    }

    /** The password for [configId], or null when none is stored. */
    fun of(configId: String): String? = passwords[configId]
}
