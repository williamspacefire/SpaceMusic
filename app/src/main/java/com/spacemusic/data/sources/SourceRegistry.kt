package com.spacemusic.data.sources

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.spacemusic.auth.EncryptedPrefs
import com.spacemusic.data.TrackLog
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.util.UUID

/**
 * One configured server: which protocol, which address, whose account.
 *
 * Stored in encrypted prefs — [baseUrl] is the address of someone's own
 * server, not something to leave sitting in plain-text SharedPreferences on a
 * device someone else might get into.
 */
@Serializable
data class SourceConfig(
    val id: String = UUID.randomUUID().toString(),
    val kind: SourceKind,
    /** What the user called it. Blank falls back to the server's host, or the kind's own label. */
    val label: String = "",
    val baseUrl: String = "",
    val enabled: Boolean = true,
    /**
     * The account's username. The password never comes here — see
     * [AuthStore.subsonicPassword][com.spacemusic.auth.AuthStore.subsonicPassword].
     */
    val username: String = "",
) {
    /** What the sources screen and the player show. Never blank. */
    val displayName: String
        get() = label.ifBlank {
            baseUrl.takeIf { it.isNotBlank() }
                ?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                ?: kind.label
        }

    /** Whether this has enough filled in to be worth contacting at all. */
    val isComplete: Boolean
        get() = baseUrl.isNotBlank() && username.isNotBlank()
}

/** The user's servers, asked in the order they were added. */
object SourceRegistry {

    private const val TAG = "SpaceMusic"

    private lateinit var prefs: SharedPreferences

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Every configured source, enabled or not. */
    val configs = MutableStateFlow<List<SourceConfig>>(emptyList())

    /**
     * Whether a complete, enabled library is configured — [hasLibrary] as a
     * flow, restated on every publish. UI gates read this rather than polling
     * the configs: the server being the catalogue is one fact, published where
     * the configs it is read from are published.
     */
    val libraryConfigured = MutableStateFlow(false)

    /**
     * Built instances, keyed by config id, rebuilt whenever [configs] changes.
     *
     * Held rather than constructed per call so that a source keeps its client,
     * and the connection behind it, across tracks.
     */
    private var instances: Map<String, MusicSource> = emptyMap()

    /**
     * The application's encrypted credential store — the Subsonic passwords
     * live there, keyed by source id, and are published to
     * [SubsonicPasswords] here rather than held on the configs, which a
     * settings export can carry.
     *
     * Passed in rather than opened again: the credential store shares its
     * keystore master key with this object's own, and a second instance
     * would race the first on a fresh install's initial key creation.
     */
    private lateinit var authStore: com.spacemusic.auth.AuthStore

    fun init(context: Context, credentials: com.spacemusic.auth.AuthStore) {
        // Same repair and degradation as AuthStore; see EncryptedPrefs.
        prefs = EncryptedPrefs.open(context, "spacemusic_sources", "spacemusic_sources_plain")
        authStore = credentials
        val raw = prefs.getString(KEY_SOURCES, null)
        val stored = raw?.let(::decodeStored).orEmpty()
        // What an earlier build kept there and this one cannot read goes for
        // good: an addon's address may carry its owner's token.
        publish(stored, persist = raw != null && raw != encode(stored))
    }

    /** Which of the stored sources are Subsonic, and their passwords. */
    private fun publishSubsonicPasswords() {
        if (!::authStore.isInitialized) return
        val byId = configs.value
            .filter { it.kind == SourceKind.SUBSONIC }
            .mapNotNull { config ->
                authStore.subsonicPassword(config.id)?.let { config.id to it }
            }
            .toMap()
        SubsonicPasswords.replace(byId)
    }

    private fun encode(configs: List<SourceConfig>): String =
        json.encodeToString(ListSerializer(SourceConfig.serializer()), configs)

    /**
     * Decodes a stored source list one entry at a time rather than as a
     * single list, so one entry naming a kind this build no longer has — an
     * addon, JioSaavn — doesn't take the listener's own server down with it: a
     * strict `List<SourceConfig>` decode fails whole over one bad enum value.
     */
    internal fun decodeStored(raw: String): List<SourceConfig> {
        val elements = runCatching { json.parseToJsonElement(raw).jsonArray }
            .getOrElse { return emptyList() }
        return elements.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(SourceConfig.serializer(), element) }
                .onFailure { TrackLog.w(TAG, "dropping a stored source of a kind this build doesn't have") }
                .getOrNull()
        }
    }

    /** The enabled sources, in stored order. */
    fun active(): List<MusicSource> = enabledConfigs(configs.value).mapNotNull { instances[it.id] }

    /** The common eligibility gate used by playback and download. */
    internal fun enabledConfigs(configs: List<SourceConfig>): List<SourceConfig> =
        configs.filter { it.enabled && it.isComplete }

    fun instance(configId: String): MusicSource? = instances[configId]

    fun config(configId: String): SourceConfig? = configs.value.firstOrNull { it.id == configId }

    /**
     * Stores the password for the Subsonic source [configId] in the encrypted
     * credential store and republishes the sources, so the source instance
     * reads the new password on its next request without a restart.
     */
    fun setSubsonicPassword(configId: String, password: String) {
        if (!::authStore.isInitialized) return
        authStore.setSubsonicPassword(configId, password.ifBlank { null })
        publishSubsonicPasswords()
    }

    // ── Editing ─────────────────────────────────────────────────────────

    fun add(config: SourceConfig) = publish(configs.value + config)

    fun update(config: SourceConfig) =
        publish(configs.value.map { if (it.id == config.id) config else it })

    fun remove(configId: String) = publish(configs.value.filterNot { it.id == configId })

    /** Turns one source on or off. */
    fun setEnabled(configId: String, enabled: Boolean) =
        publish(configs.value.map { if (it.id == configId) it.copy(enabled = enabled) else it })

    /**
     * Whether a complete library is configured and switched on: with one, the
     * app has a catalogue.
     */
    fun hasLibrary(): Boolean = enabledConfigs(configs.value).isNotEmpty()

    private fun publish(next: List<SourceConfig>, persist: Boolean = true) {
        configs.value = next
        // One fact about the app, published beside the configs it is read
        // from: the screens gate on this, the server being the catalogue.
        libraryConfigured.value = hasLibrary()
        // The Subsonic passwords are read from the credential store, not
        // carried on the configs, so they need their own publish — otherwise
        // a password typed on the sources screen would not reach a source
        // instance until the next launch.
        publishSubsonicPasswords()
        // Rebuilt against the previous map so that an untouched source keeps
        // the instance it already had, rather than being replaced by an
        // identical-but-cold one every time an unrelated row is toggled.
        val previous = instances
        instances = next.associate { config ->
            config.id to (previous[config.id]?.takeIf { it.config == config } ?: build(config))
        }
        if (persist && ::prefs.isInitialized) {
            prefs.edit().putString(KEY_SOURCES, encode(next)).apply()
        }
    }

    /**
     * The already-configured source pointing at [url], if there is one.
     *
     * A trailing slash and a host in a different case are the same server.
     *
     * [exceptId] is the source being edited, which is not its own duplicate —
     * without it, saving an existing server without touching its URL would
     * refuse itself.
     */
    fun duplicateOf(url: String, exceptId: String? = null): SourceConfig? {
        val wanted = canonicalUrl(url)
        if (wanted.isEmpty()) return null
        return configs.value.firstOrNull { it.id != exceptId && canonicalUrl(it.baseUrl) == wanted }
    }

    /**
     * A URL reduced to the form two spellings of the same address share.
     *
     * Scheme and host are lowercased because they are case-insensitive; the
     * path deliberately is not. Falls back to the trimmed text when the URL
     * will not parse, so a malformed entry still compares equal to itself.
     */
    private fun canonicalUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed
        val path = parsed.encodedPath.trimEnd('/')
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return "${parsed.scheme}://${parsed.host}${if (parsed.port != defaultPort(parsed.scheme)) ":${parsed.port}" else ""}$path$query"
    }

    private fun defaultPort(scheme: String) = if (scheme == "https") 443 else 80

    private fun build(config: SourceConfig): MusicSource = when (config.kind) {
        SourceKind.SUBSONIC -> SubsonicSource(config)
    }

    // ── Track identity ──────────────────────────────────────────────────

    /**
     * A source-backed track's id, as it travels through the queue.
     *
     * Packed into the existing [Song.videoId][com.spacemusic.data.model.Song.videoId]
     * rather than added beside it: that field is the app's media id everywhere —
     * the queue, the notification, the history, the like state — and a second
     * identity field would have to be threaded through every one of them.
     */
    fun trackKey(configId: String, trackId: String) = "$PREFIX$configId$SEPARATOR$trackId"

    /** The `(configId, trackId)` inside a [trackKey], or null if this names no source's track. */
    fun parseTrackKey(key: String): Pair<String, String>? = SourceTrackKeys.parse(key)

    /** The playback URI for a source-backed track; [PlaybackService] resolves it at open time. */
    fun trackUri(configId: String, trackId: String): String =
        Uri.Builder()
            .scheme("spacemusic")
            .authority("source")
            .appendQueryParameter("s", configId)
            .appendQueryParameter("t", trackId)
            .build()
            .toString()

    private const val KEY_SOURCES = "sources"
    private const val PREFIX = "src:"
    private const val SEPARATOR = "::"
}
