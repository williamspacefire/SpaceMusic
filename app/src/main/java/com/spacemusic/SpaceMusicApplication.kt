package com.spacemusic

import android.app.Application
import androidx.annotation.OptIn
import androidx.compose.ui.ComposeUiFlags
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.media3.common.util.UnstableApi
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.OkHttpClient
import com.spacemusic.auth.AuthStore
import com.spacemusic.data.OneDownload
import com.spacemusic.data.DebugLog
import com.spacemusic.data.YouTubeThumbnailFallback
import com.spacemusic.data.lyrics.LyricsTranslation
import androidx.appcompat.app.AppCompatDelegate
import com.spacemusic.ui.player.AndroidPlayerHost
import com.spacemusic.ui.player.PlayerPlatform
import com.spacemusic.data.canvas.CanvasCache
import com.spacemusic.data.smb.SmbCoverFetcher
import com.spacemusic.data.webdav.WebDavCoilAuth
import com.spacemusic.data.canvas.SpotifyToken
import com.spacemusic.playback.AudioCache
import com.spacemusic.playback.LastPlayed
import com.spacemusic.playback.BoundedContextPersistence
import com.spacemusic.data.innertube.Innertube
import com.spacemusic.data.listentogether.ListenTogether
import com.spacemusic.data.scrobbling.LastFM
import com.spacemusic.data.scrobbling.ScrobbleRetry
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRecents
import com.spacemusic.data.subsonic.SubsonicScrobbler
import com.spacemusic.data.scrobbling.ScrobbleHistoryImporter
import com.spacemusic.data.subsonic.SubsonicSync
import com.spacemusic.data.settings.SearchHistory
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.stats.ArtistFacts
import com.spacemusic.data.stats.ListeningStats
import com.spacemusic.download.Downloads
import com.spacemusic.download.PlaylistSync
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

class SpaceMusicApplication : Application(), SingletonImageLoader.Factory, Configuration.Provider {

    init {
        // SLF4J (through Ktor) has no provider here and says so on System.err, which
        // R8's Log stripping cannot reach. Only errors from its own setup in a release
        // build. In the constructor, ahead of the content providers that can reach it first.
        if (!BuildConfig.DEBUG) System.setProperty("slf4j.internal.verbosity", "ERROR")
    }

    /** Asked for on first use rather than at launch; see [PlaylistSync.init]. */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    @OptIn(UnstableApi::class)
    @kotlin.OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate() {
        super.onCreate()
        // The player is drawn by the shared UI module; this is what it reads
        // underneath — settings, the Canvas decoder, outputs, the party.
        PlayerPlatform.install(AndroidPlayerHost(this))
        com.spacemusic.ui.AppUi.install(com.spacemusic.ui.AndroidAppUiHost)
        // The shared data layer (lyrics, the YouTube Music client) logs to
        // logcat on debug builds only, as the app's own DebugLog always has.
        if (BuildConfig.DEBUG) {
            DebugLog.sink = DebugLog.Sink { level, tag, message, error ->
                when (level) {
                    'D' -> android.util.Log.d(tag, message, error)
                    'I' -> android.util.Log.i(tag, message, error)
                    'W' -> android.util.Log.w(tag, message, error)
                    else -> android.util.Log.e(tag, message, error)
                }
            }
        } else {
            // R8 strips android.util.Log from a release build (proguard-rules.pro);
            // this stops Media3 composing the lines it would have handed it.
            androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
            // java.util.logging reaches logcat without android.util.Log, through
            // the handler Android installs on its root logger — the Discord
            // gateway's connection chatter went out that way.
            java.util.logging.LogManager.getLogManager().reset()
            java.util.logging.Logger.getLogger("").level = java.util.logging.Level.OFF
        }
        // Compose re-votes the window's frame rate from dispatchDraw on every
        // frame (API 35+), and Samsung's View logs each vote together with a
        // stack walk of its caller: measured on an S22, 8,000 lines in two
        // minutes, two stack traces built on the main thread per frame. The app
        // asks for its refresh rate itself (MainActivity.applyPerformanceMode),
        // so those votes buy nothing — and they kept resetting that request.
        ComposeUiFlags.isAdaptiveRefreshRateEnabled = false
        // The per-app language picker, which YouTube Music's `hl` follows.
        // Full tag (zh-Hant / zh-Hans preserved); Innertube maps to hl/gl.
        Innertube.appLanguage = { AppCompatDelegate.getApplicationLocales().get(0)?.toLanguageTag() }
        migrateScriptOnlyAppLocale()
        LyricsTranslation.cacheDir = cacheDir
        // PlaybackService shares this process; the credential store is passed
        // to what reads it (settings, the sources registry).
        val authStore = AuthStore(this)
        com.spacemusic.data.discord.SuperProperties.init(this)
        // Opened off the main thread, alongside everything below: none of these
        // reads a setting or the session, and between them they are the slowest
        // opens at startup — SourceRegistry's encrypted store most of all.
        // Started only once [AuthStore] exists, because both encrypted stores
        // share one keystore master key and a first launch must not have two
        // threads racing to create it. Joined before onCreate returns, so
        // nothing that runs after startup can see any of them half open.
        com.spacemusic.data.subsonic.SubsonicRepository.nameOfAuto = { com.spacemusic.ui.autoPlaylistName(this, it) }
        val backgroundInit = thread(name = "startup-init") {
            SourceRegistry.init(this, authStore)
            SubsonicRecents.init(this)
            com.spacemusic.data.subsonic.ServerPlays.init(this)
            com.spacemusic.data.subsonic.Suggestions.init(this)
            com.spacemusic.data.subsonic.AutoPlaylists.init(this)
            SubsonicScrobbler.init(this)
            com.spacemusic.data.scrobbling.PlayLedger.init(this)
            com.spacemusic.data.stats.ListenLog.init(this)
            ScrobbleHistoryImporter.init(this)
            SubsonicLibraryCache.init(this)
            com.spacemusic.data.subsonic.SubsonicCovers.init(this)
            com.spacemusic.data.smartplaylist.SmartPlaylists.init(this)
            // The offline library reads itself to memory beside the first
            // frame rather than in front of it: metadata is the fast part
            // and what Home first draws on; the songs follow.
            CoroutineScope(Dispatchers.IO).launch {
                SubsonicLibraryCache.ensureLoaded()
                SubsonicLibraryCache.ensureSongsLoaded()
            }
            // The offline library refreshes itself on the listener's
            // periodicity, whatever the process lives long enough to see.
            SubsonicSync.startAuto(this) { AppSettings.subsonicSyncPeriodicity.value.hours }
            // A configured library is the catalogue: the welcome screen,
            // whose whole offer is signing in to YouTube, has nothing left to
            // ask a listener who has a server.
            if (SourceRegistry.hasLibrary()) {
                AppSettings.setOnboardingComplete()
            }
            // Its own directory: canvas clips are looping video, not audio, and
            // belong in a cache AudioCache's own limit and eviction policy were
            // never sized for. See CanvasCache's doc for why this one exists at
            // all — it is the fix for canvas clips re-fetching the same few
            // seconds of video from the network on every loop.
            CanvasCache.init(this)
        }
        AppSettings.init(this, authStore)
        // The durable scrobble queue: it has to be open before the first listen
        // can be accepted, and delivery starts from the flush below.
        ScrobbleRetry.install(this)
        // After AppSettings: fetches Automix's models as soon as Automix is on,
        // rather than waiting for the first song it would mix.
        com.spacemusic.playback.smart.AutomixModels.install(this)
        com.spacemusic.data.ai.SongReader.install(this)
        com.spacemusic.data.ai.CloudTaste.init(this)
        // What an earlier build kept to sign in to addons.
        listOf("spacemusic_addon_auth", "spacemusic_addon_auth_secure", "spacemusic_tester", "spacemusic_tester_secure")
            .forEach(::deleteSharedPreferences)
        com.spacemusic.playback.audio.LosslessOutput.init(this)
        // Restores a party this device is still a member of, so a process death
        // mid-session is something the rest of the party never sees. The socket
        // and the clock offset are not restored — both are re-established on
        // the next connect, which is the only way to be sure they are current.
        ListenTogether.init(this)
        SearchHistory.init(this)
        LastPlayed.init(this)
        BoundedContextPersistence.init(this)
        com.spacemusic.playback.PartyPersonalQueueStash.init(this)
        // What's already saved to Downloads, and the playlist sync that reads
        // it. Both parsed on their own thread: [Downloads.init] decodes three
        // JSON blobs whose size follows the size of someone's download library,
        // and doing that between process start and the first frame is a cost
        // that only grows with use.
        //
        // Started here rather than in [backgroundInit] because PlaylistSync
        // reads a setting as well as the record, so it has to follow
        // [AppSettings.init] above; joined below, so everything after startup —
        // including the orphan reclamation, which treats the record as its list
        // of live files — still sees a fully loaded one.
        val recordInit = thread(name = "startup-records") {
            Downloads.init(this)
        }
        // The device's own listening record. Opened here rather than in
        // PlaybackService because the Replay page reads it from the UI side and
        // both live in this process — one owner, one directory.
        ListeningStats.init(this)
        // After AppSettings, whose switch decides whether half of it runs.
        ArtistFacts.init(this)
        // One cache directory can only be opened once per process, and
        // PlaybackService shares this one — so it's opened here, not there.
        AudioCache.init(this)
        // The offscreen WebView that mints a Spotify access token from the
        // listener's own session cookie needs a Context, and nothing in the
        // suspend call chain that reaches it (a track's canvas lookup) has
        // one to hand — see SpotifyToken's doc for why.
        SpotifyToken.init(this)
        // A sideloaded update is just a new APK over the old one, so app data —
        // including whatever the old build left in the image cache — survives
        // it untouched. Wipe that on the first launch of a higher versionCode so
        // a format change between builds can't serve stale bytes.
        //
        // The song cache is deliberately *not* wiped here any more. It is the
        // Cached songs folder and what plays offline, and clearing it on every
        // update is what made the whole folder disappear overnight whenever a
        // new build was installed. A build that really does change its keys or
        // its bytes says so through AudioCache's own cache format instead.
        if (AppSettings.consumeVersionUpdate(BuildConfig.VERSION_CODE)) {
            SingletonImageLoader.get(this).let { loader ->
                loader.memoryCache?.clear()
                loader.diskCache?.clear()
            }
        }
        recordInit.join()
        com.spacemusic.download.DownloadLyrics.init(this)
        // Deliberately still on the main thread: init registers a lifecycle
        // observer, and Android refuses addObserver off it. The join above is
        // what lets it read a record that is already loaded rather than racing
        // the decode.
        PlaylistSync.init(this)
        // Before anything could run a scheduled backup: its worker reads the
        // account and the schedule this loads.
        com.spacemusic.data.backup.DriveBackup.init(this)
        // Initialize LastFM with saved settings if available
        initLastfm()
        // On the main thread, for its lifecycle observer.
        com.spacemusic.data.scrobbling.HistoryImport.init(this)
        // The public "apps open right now" count; see Presence.
        com.spacemusic.data.presence.AndroidPresence.install(this)
        backgroundInit.join()
        // After the sources are loaded, and on the main thread: it registers a
        // lifecycle observer.
        com.spacemusic.data.subsonic.SubsonicReach.init(this)
        com.spacemusic.data.Favorites.init()
        // After the settings and the sources, which say whether there is
        // anything to watch for once the app is closed.
        com.spacemusic.data.albums.AlbumNotebook.init(this)
        com.spacemusic.data.albums.CollectionDiary.init(this)
        com.spacemusic.data.albums.CreditIndex.init(this)
        com.spacemusic.data.albums.LibraryWatch.init(this)
        // Offline packages no record points at are reclaimed away from the
        // startup path: a save interrupted by process death, or a re-download
        // whose directory moved, leaves the whole package — segments, lyrics
        // and cover — with nothing that will ever read it. Deliberately after
        // [Downloads.init] (the record is the reference) and off the joined
        // thread, because deleting files is not something the first frame should
        // wait for, and the age guard means nothing in flight can match.
        CoroutineScope(Dispatchers.IO).launch {
            Downloads.reclaimOrphanedPackages(this@SpaceMusicApplication)
            Downloads.reclaimOrphanedArtwork(this@SpaceMusicApplication)
        }
        // Listens queued before the app was killed go out now rather than
        // waiting for the next play to trigger a flush. Off the joined thread:
        // a service that is slow to answer must not delay the first frame.
        ScrobbleRetry.flushAsync()
    }

    /**
     * Coil's own transport, separate from [Http][com.spacemusic.data.Http]'s
     * playback-tuned client.
     *
     * Wikimedia (which serves signature art) answers generic clients with
     * HTTP 403 under its User-Agent policy, so every image request carries an
     * identifying agent. Anything else falls through to Coil's own fetchers.
     */
    private val coilHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header(
                            "User-Agent",
                            "SpaceMusic/${BuildConfig.VERSION_NAME} (Android)",
                        )
                        .build(),
                )
            }
            .build()
    }

    /**
     * Artwork loading, which was previously left entirely on Coil's defaults.
     *
     * The defaults aren't unreasonable, but the disk cache is sized at 2% of
     * free space — which on a full phone is the 10MB floor, a few screens of
     * covers, and covers are exactly the thing worth still having tomorrow.
     * Naming a directory alongside it keeps that cache somewhere identifiable
     * rather than in the process's temp dir.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            // Covers on the WebDAV server need the credential or every one
            // of them 401s — which reads as "this track has no artwork".
            // Coil's own transport never sees Http.client's interceptor, so
            // the header is attached per request instead. See WebDavCoilAuth.
            .components {
                add(WebDavCoilAuth())
                // A larger YouTube cover than the video has 404s; this
                // falls back to the size every video has. See the class.
                add(YouTubeThumbnailFallback())
                // Library covers that can't be loaded, from the copies the
                // sync keeps. See the class.
                add(com.spacemusic.data.subsonic.SubsonicCovers.Fallback())
                // Covers filed on the SMB share; anything else falls
                // through to Coil's own fetchers. See SmbCoverFetcher.
                add(SmbCoverFetcher.Factory())
                // Artist signatures are usually SVG, which Coil can't
                // decode without this. See ArtistSignatureRepository.
                add(SvgDecoder.Factory())
                // Wikimedia 403s Coil's default client; see [coilHttpClient].
                // One download per picture; see the class.
                add(OneDownload(OkHttpNetworkFetcherFactory(callFactory = { coilHttpClient })))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    // Covers are kept as the server has them, a few megabytes
                    // each: in 100 MB they pushed one another out within a few
                    // screens, only to be downloaded again.
                    .maxSizeBytes(512L * 1024 * 1024)
                    .build()
            }
            // Covers arriving with a hard cut read as the list flickering as
            // it scrolls; a short fade reads as them developing.
            .crossfade(200)
            .allowHardware(!emulatedGpu)
            .build()

    /**
     * Whether graphics here go through an emulator's GL translator rather than
     * a real GPU driver — see [newImageLoader].
     *
     * On BlueStacks (Android 9) uploading a hardware bitmap aborts the whole
     * process: the renderer turns a cover into a texture, the translator
     * answers GL_INVALID_ENUM, and hwui's own error check kills the app —
     * `glGenTextures error! GL_INVALID_ENUM`, from RenderThread, each time the
     * app came back to the foreground with a 640px cover to decode. Covers in
     * ordinary bitmaps never take that path.
     *
     * Asked of the driver on disk rather than of build properties, because
     * emulators spoof those — BlueStacks reports itself as a Qualcomm Galaxy
     * S22. `libEGL_emulation` is the AOSP emulator's translator, which no
     * phone ships.
     */
    private val emulatedGpu: Boolean by lazy {
        listOf("/vendor/lib64", "/vendor/lib", "/system/lib64", "/system/lib")
            .any { java.io.File("$it/egl/libEGL_emulation.so").exists() }
    }

    private fun initLastfm() {
        val sessionKey = AppSettings.lastfmSessionKey.value
        if (sessionKey.isBlank()) return
        val endpoint = AppSettings.lastfmEndpoint.value.ifBlank { LastFM.DEFAULT_API_ENDPOINT }
        val apiKey = AppSettings.lastfmApiKey.value.trim()
        val secret = AppSettings.lastfmSecret.value.trim()
        if (apiKey.isBlank() || secret.isBlank()) return
        LastFM.configure(
            endpoint = endpoint,
            apiKey = apiKey,
            secret = secret,
            sessionKey = sessionKey,
        )
    }

    companion object {
        /**
         * One-time move from region-less script tags to regional ones.
         *
         * Early builds of the Simplified/Traditional picker stored `zh-Hant` /
         * `zh-Hans`. Android Views resolve those (script qualifiers), but the
         * shared Compose resources only match language + region — so Settings
         * read Traditional while the player read Simplified. Regional tags
         * match on both systems. Bare `zh` is left alone: it historically
         * meant Simplified.
         */
        private fun migrateScriptOnlyAppLocale() {
            val current = AppCompatDelegate.getApplicationLocales().get(0)?.toLanguageTag()
            val replacement = when (current) {
                "zh-Hant" -> "zh-TW"
                "zh-Hans" -> "zh-CN"
                else -> return
            }
            AppCompatDelegate.setApplicationLocales(
                androidx.core.os.LocaleListCompat.forLanguageTags(replacement),
            )
        }
    }
}
