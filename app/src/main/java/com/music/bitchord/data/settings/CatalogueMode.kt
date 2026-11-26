package com.music.bitchord.data.settings

/**
 * Which catalogue the app draws its browsable content from.
 *
 * The app was built on YouTube Music, and everything upstream-facing — the
 * home feed, the mixes tab, the library — speaks YouTube. A listener whose
 * music lives on their own Subsonic server has a different relationship to
 * all three: their library *is* the catalogue, YouTube is the fallback for
 * what it doesn't hold, and a home feed of YouTube's recommendations is
 * somebody else's library.
 *
 * [YOUTUBE] is the historical behaviour and the default: unchanged in every
 * respect. [SUBSONIC] re-points the browsable surfaces at the user's own
 * server, in this order of precedence:
 *
 *  - the **first enabled** Subsonic source, when more than one is configured;
 *  - YouTube for everything the server can't answer (a search with no local
 *    hits still shows YouTube's; the sources walk still substitutes).
 *
 * The mode does not disable YouTube as a *stream source* — see
 * [SourceRegistry.setEnabled][com.music.bitchord.data.sources.SourceRegistry.setEnabled],
 * which is the user's own switch. A source disabled there is out of the
 * substitution walk entirely; this setting only says which catalogue drives
 * the screens.
 */
enum class CatalogueMode {
    /** YouTube Music's catalogue, as the app has always shown it. */
    YOUTUBE,

    /** The user's own Subsonic server, with YouTube answering what it can't. */
    SUBSONIC;

    val isSubsonic: Boolean get() = this == SUBSONIC

    companion object {
        fun of(name: String?): CatalogueMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: YOUTUBE
    }
}
