package com.spacemusic.data.sources

/**
 * The kinds of server this build knows how to play from.
 *
 * One so far. Another kind of server is an entry here and a [MusicSource] of
 * its own, which the registry then builds — see [SourceRegistry].
 *
 * What varies per *instance* — which address, whose account — is [SourceConfig].
 */
enum class SourceKind(val label: String) {
    /**
     * A self-hosted Subsonic-compatible server — Navidrome above all, but
     * any server that speaks the API: Airsonic, Gonic, LMS.
     *
     * It is the listener's own collection, and the app's whole catalogue: the
     * home, search and library screens draw from it directly.
     */
    SUBSONIC("Navidrome / Subsonic"),
}
