package com.spacemusic.data.smartplaylist

/**
 * What a rule's field holds, which decides both which operators make sense
 * for it and what control the editor draws for its value.
 */
enum class RuleValueKind {
    /** One text — a title, a path. Compared as one string. */
    TEXT,

    /**
     * Texts that come as a list — a genre, a mood, a credit. A track may
     * carry several, and a condition holds when any one of them does.
     */
    TAG,

    NUMBER,

    /** A yes/no field: `is` true or false. */
    BOOLEAN,

    /** A calendar day, though the server may store the time of day with it. */
    DATE,
}

/** Where the editor's field list files a field. */
enum class RuleFieldGroup { TRACK, CREDITS, LISTENING, ALBUM, ARTIST, AUDIO, FILE, TAGS, MUSICBRAINZ, OTHER }

/**
 * One field a rule can name, as the server's smart-playlist grammar knows it.
 *
 * [id] is the key written in the rules JSON. [onDevice] says whether this
 * app can work the field out for itself, from the library it has synced: a
 * smart playlist the device evaluates (no server support behind it) can
 * only be built from these, while one the server evaluates may use any.
 */
data class RuleField(
    val id: String,
    val kind: RuleValueKind,
    val group: RuleFieldGroup,
    /** Spoken for in English; the app shows the translation it has, else this. */
    val label: String,
    val onDevice: Boolean = false,
    /** Whether `isMissing` / `isPresent` apply — the server allows them on a set list only. */
    val nullable: Boolean = false,
    /** The unit a number is counted in, as shown beside its field. */
    val unit: String? = null,
) {
    /** The operators that make sense for a field of this kind. */
    val operators: List<RuleOperator> = when (kind) {
        RuleValueKind.TEXT, RuleValueKind.TAG ->
            buildList {
                addAll(TEXT_OPERATORS)
                if (nullable || kind == RuleValueKind.TAG) addAll(PRESENCE_OPERATORS)
            }

        RuleValueKind.NUMBER ->
            buildList {
                addAll(NUMBER_OPERATORS)
                if (nullable) addAll(PRESENCE_OPERATORS)
            }

        RuleValueKind.BOOLEAN -> listOf(RuleOperator.IS, RuleOperator.IS_NOT)

        // `gt` and `lt` are `after` and `before` under other names, and a
        // plain equality against a stored time of day never holds — so the
        // calendar is asked about, not compared.
        RuleValueKind.DATE -> DATE_OPERATORS
    }

    /** The operators that work out on this device — the field's own, or none when the field itself can't. */
    val onDeviceOperators: List<RuleOperator> get() = if (onDevice) operators else emptyList()

    companion object {
        /**
         * A field the server knows and this list doesn't — a tag the
         * listener's own library carries. Everything the server stores as a
         * list of texts behaves as a tag, so that is the safest reading.
         */
        fun custom(id: String) = RuleField(
            id = id.trim().lowercase(),
            kind = RuleValueKind.TAG,
            group = RuleFieldGroup.OTHER,
            label = id.trim(),
            nullable = false,
        )

        private val TEXT_OPERATORS = listOf(
            RuleOperator.IS,
            RuleOperator.IS_NOT,
            RuleOperator.CONTAINS,
            RuleOperator.DOES_NOT_CONTAIN,
            RuleOperator.STARTS_WITH,
            RuleOperator.ENDS_WITH,
        )
        private val NUMBER_OPERATORS = listOf(
            RuleOperator.IS,
            RuleOperator.IS_NOT,
            RuleOperator.GREATER_THAN,
            RuleOperator.LESS_THAN,
            RuleOperator.BETWEEN,
        )
        private val DATE_OPERATORS = listOf(
            RuleOperator.AFTER,
            RuleOperator.BEFORE,
            RuleOperator.IN_THE_LAST,
            RuleOperator.NOT_IN_THE_LAST,
        )
        private val PRESENCE_OPERATORS = listOf(RuleOperator.IS_PRESENT, RuleOperator.IS_MISSING)
    }
}

/** Every field the server's grammar documents, in the order the editor lists them. */
object RuleFields {

    val all: List<RuleField> = listOf(
        // ── Track ──
        field("title", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Title", onDevice = true),
        field("album", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Album", onDevice = true, nullable = true),
        field("genre", RuleValueKind.TAG, RuleFieldGroup.TRACK, "Genre", onDevice = true),
        field("mood", RuleValueKind.TAG, RuleFieldGroup.TRACK, "Mood"),
        field("year", RuleValueKind.NUMBER, RuleFieldGroup.TRACK, "Year", onDevice = true),
        field("date", RuleValueKind.DATE, RuleFieldGroup.TRACK, "Recording date"),
        field("originalyear", RuleValueKind.NUMBER, RuleFieldGroup.TRACK, "Original year"),
        field("originaldate", RuleValueKind.DATE, RuleFieldGroup.TRACK, "Original date"),
        field("releaseyear", RuleValueKind.NUMBER, RuleFieldGroup.TRACK, "Release year"),
        field("releasedate", RuleValueKind.DATE, RuleFieldGroup.TRACK, "Release date"),
        field("tracknumber", RuleValueKind.NUMBER, RuleFieldGroup.TRACK, "Track number", onDevice = true),
        field("discnumber", RuleValueKind.NUMBER, RuleFieldGroup.TRACK, "Disc number", onDevice = true),
        field("discsubtitle", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Disc subtitle", nullable = true),
        field("catalognumber", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Catalog number", nullable = true),
        field("albumcomment", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Album comment", nullable = true),
        field("comment", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Comment", nullable = true),
        field("lyrics", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Lyrics", nullable = true),
        field("explicitstatus", RuleValueKind.TEXT, RuleFieldGroup.TRACK, "Explicit status", nullable = true),
        field("compilation", RuleValueKind.BOOLEAN, RuleFieldGroup.TRACK, "Part of a compilation"),
        field("hascoverart", RuleValueKind.BOOLEAN, RuleFieldGroup.TRACK, "Has cover art", onDevice = true),

        // ── Credits ──
        field("artist", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Artist", onDevice = true),
        field("albumartist", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Album artist"),
        field("composer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Composer"),
        field("lyricist", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Lyricist"),
        field("conductor", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Conductor"),
        field("arranger", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Arranger"),
        field("producer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Producer"),
        field("engineer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Engineer"),
        field("mixer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Mixer"),
        field("remixer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Remixer"),
        field("djmixer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "DJ mixer"),
        field("performer", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Performer"),
        field("director", RuleValueKind.TAG, RuleFieldGroup.CREDITS, "Director"),

        // ── Your listening ──
        field("loved", RuleValueKind.BOOLEAN, RuleFieldGroup.LISTENING, "Loved", onDevice = true),
        field("dateloved", RuleValueKind.DATE, RuleFieldGroup.LISTENING, "Date loved", onDevice = true),
        field("playcount", RuleValueKind.NUMBER, RuleFieldGroup.LISTENING, "Play count", onDevice = true),
        field("lastplayed", RuleValueKind.DATE, RuleFieldGroup.LISTENING, "Last played", onDevice = true),
        field("rating", RuleValueKind.NUMBER, RuleFieldGroup.LISTENING, "Rating"),
        field("daterated", RuleValueKind.DATE, RuleFieldGroup.LISTENING, "Date rated"),
        field("dateadded", RuleValueKind.DATE, RuleFieldGroup.LISTENING, "Date added", onDevice = true),
        field("datemodified", RuleValueKind.DATE, RuleFieldGroup.LISTENING, "Date modified"),

        // ── Album ──
        field("albumloved", RuleValueKind.BOOLEAN, RuleFieldGroup.ALBUM, "Album is loved", onDevice = true),
        field("albumdateloved", RuleValueKind.DATE, RuleFieldGroup.ALBUM, "Album date loved"),
        field("albumrating", RuleValueKind.NUMBER, RuleFieldGroup.ALBUM, "Album rating"),
        field("albumplaycount", RuleValueKind.NUMBER, RuleFieldGroup.ALBUM, "Album play count"),
        field("albumlastplayed", RuleValueKind.DATE, RuleFieldGroup.ALBUM, "Album last played"),
        field("albumdateadded", RuleValueKind.DATE, RuleFieldGroup.ALBUM, "Album date added", onDevice = true),
        field("albumdatemodified", RuleValueKind.DATE, RuleFieldGroup.ALBUM, "Album date modified"),
        field("albumdaterated", RuleValueKind.DATE, RuleFieldGroup.ALBUM, "Album date rated"),
        field("albumsongcount", RuleValueKind.NUMBER, RuleFieldGroup.ALBUM, "Album song count", onDevice = true),
        field("albumduration", RuleValueKind.NUMBER, RuleFieldGroup.ALBUM, "Album length", onDevice = true, unit = "sec"),
        field("albumsize", RuleValueKind.NUMBER, RuleFieldGroup.ALBUM, "Album size", unit = "bytes"),

        // ── Artist ──
        field("artistloved", RuleValueKind.BOOLEAN, RuleFieldGroup.ARTIST, "Artist is loved", onDevice = true),
        field("artistdateloved", RuleValueKind.DATE, RuleFieldGroup.ARTIST, "Artist date loved"),
        field("artistrating", RuleValueKind.NUMBER, RuleFieldGroup.ARTIST, "Artist rating"),
        field("artistplaycount", RuleValueKind.NUMBER, RuleFieldGroup.ARTIST, "Artist play count"),
        field("artistlastplayed", RuleValueKind.DATE, RuleFieldGroup.ARTIST, "Artist last played"),
        field("artistdaterated", RuleValueKind.DATE, RuleFieldGroup.ARTIST, "Artist date rated"),

        // ── Audio ──
        field("duration", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Length", onDevice = true, unit = "sec"),
        field("bitrate", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Bitrate", onDevice = true, unit = "kbps"),
        field("bitdepth", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Bit depth", onDevice = true, nullable = true, unit = "bit"),
        field("samplerate", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Sample rate", onDevice = true, unit = "Hz"),
        field("bpm", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "BPM", nullable = true),
        field("channels", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Channels"),
        field("codec", RuleValueKind.TEXT, RuleFieldGroup.AUDIO, "Codec"),
        field("rgtrackgain", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Track ReplayGain", nullable = true, unit = "dB"),
        field("rgtrackpeak", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Track peak", nullable = true),
        field("rgalbumgain", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Album ReplayGain", nullable = true, unit = "dB"),
        field("rgalbumpeak", RuleValueKind.NUMBER, RuleFieldGroup.AUDIO, "Album peak", nullable = true),

        // ── File ──
        field("filetype", RuleValueKind.TEXT, RuleFieldGroup.FILE, "File type", onDevice = true),
        field("filepath", RuleValueKind.TEXT, RuleFieldGroup.FILE, "File path", onDevice = true),
        field("size", RuleValueKind.NUMBER, RuleFieldGroup.FILE, "File size", onDevice = true, unit = "bytes"),

        // ── Tags ──
        field("releasetype", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Release type"),
        field("recordlabel", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Record label"),
        field("releasecountry", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Release country"),
        field("releasestatus", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Release status"),
        field("grouping", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Grouping"),
        field("key", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Key"),
        field("language", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Language"),
        field("media", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Media"),
        field("script", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Script"),
        field("subtitle", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Subtitle"),
        field("work", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Work"),
        field("movement", RuleValueKind.TAG, RuleFieldGroup.TAGS, "Movement"),

        // ── MusicBrainz ──
        field("mbz_album_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Album ID", nullable = true),
        field("mbz_album_artist_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Album artist ID", nullable = true),
        field("mbz_artist_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Artist ID", nullable = true),
        field("mbz_recording_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Recording ID", nullable = true),
        field("mbz_release_track_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Release track ID", nullable = true),
        field("mbz_release_group_id", RuleValueKind.TEXT, RuleFieldGroup.MUSICBRAINZ, "Release group ID", nullable = true),

        // ── Other ──
        field("sorttitle", RuleValueKind.TEXT, RuleFieldGroup.OTHER, "Sort title", nullable = true),
        field("sortalbum", RuleValueKind.TEXT, RuleFieldGroup.OTHER, "Sort album", nullable = true),
        field("sortartist", RuleValueKind.TEXT, RuleFieldGroup.OTHER, "Sort artist", nullable = true),
        field("sortalbumartist", RuleValueKind.TEXT, RuleFieldGroup.OTHER, "Sort album artist", nullable = true),
        field("library_id", RuleValueKind.NUMBER, RuleFieldGroup.OTHER, "Library"),
        // Sorting only — the server's one pseudo-field, accepted where a
        // sort key is named and nowhere else.
        field("random", RuleValueKind.TEXT, RuleFieldGroup.OTHER, "Random"),
    )

    /** The field a rules key names, or null — the lookup is as case-insensitive as the server's. */
    fun of(id: String): RuleField? = byId[id.trim().lowercase()]

    private val byId: Map<String, RuleField> = all.associateBy { it.id }

    private fun field(
        id: String,
        kind: RuleValueKind,
        group: RuleFieldGroup,
        label: String,
        onDevice: Boolean = false,
        nullable: Boolean = false,
        unit: String? = null,
    ) = RuleField(id, kind, group, label, onDevice, nullable, unit)

    /** `random` — a sort key that shuffles rather than orders. */
    const val RANDOM = "random"
}
