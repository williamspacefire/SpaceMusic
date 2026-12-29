package com.spacemusic.data.albums

import com.spacemusic.data.albums.MusicBrainz.plain
import com.spacemusic.data.subsonic.SubsonicAlbum

/** What an album is called once the edition is taken off its name. */
object AlbumNames {

    /**
     * What names an edition. "Live", "Acoustic" and somebody's own "Version"
     * are not here: those are other recordings, and other albums.
     */
    private const val EDITION =
        "deluxe|edition|edição|edición|édition|edizione|expanded|remaster|remastered|remasterizado|remasterizada|" +
            "anniversary|aniversário|aniversario|bonus|bônus|special|limited|collector'?s|reissue|mono|stereo|" +
            "explicit|clean|super deluxe|hi-?res"
    // Not \b, which knows no accents on every Java.
    private const val WORD = "(?<![\\p{L}\\p{N}])(?:$EDITION)(?![\\p{L}\\p{N}])"
    private val bracketed = Regex("\\s*[(\\[][^()\\[\\]]*$WORD[^()\\[\\]]*[)\\]]", RegexOption.IGNORE_CASE)
    private val trailing = Regex("\\s+[-–—:]\\s+[^-–—:]*$WORD.*$", RegexOption.IGNORE_CASE)

    /** "Nevermind (30th Anniversary Super Deluxe)" is "Nevermind". */
    fun base(name: String): String =
        name.replace(bracketed, "").replace(trailing, "").trim().ifBlank { name.trim() }

    /** The same for every edition of one album. */
    fun key(album: SubsonicAlbum): String = "${album.artistId ?: album.artist.plain()}/${base(album.name).let { it.plain().ifEmpty { it } }}"

    /** The same for this edition alone, whatever id the server gives it. */
    internal fun exactKey(album: SubsonicAlbum): String =
        listOf(album.artist, album.name, album.version.orEmpty()).joinToString("/") { it.plain().ifEmpty { it.trim() } }
}
