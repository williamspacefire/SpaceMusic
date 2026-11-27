# Subsonic / Navidrome catalogue and AudioMuse-AI recommendations

## Overview

BitChord can draw its entire browsable surface from a self-hosted
Subsonic-compatible server — Navidrome above all, but any server that speaks the
API (Airsonic, Gonic, LMS). An optional [AudioMuse-AI](https://github.com/NeptuneHub/AudioMuse-AI)
server layers sonic recommendations over the same library: radio, moods and
plain-language playlists computed from the user's own files.

With a library connected, YouTube Music becomes optional: the sources screen
gains a working off switch for it, and "off" is total — no resolution path, no
fallback and no catalogue request reaches YouTube while the switch says so.

The integration is deliberately small where it can be. A Subsonic source is one
more `MusicSource` in the existing ranked walk, so substitution, quality
upgrades, downloads and the cache work through the machinery that was already
there. The browsable surfaces (Home, search, Explore, Library) keep the app's
own shapes — a Subsonic album renders as the same `DetailPage` a YouTube album
does — so the screens that consume them change not at all, only where the rows
come from.

## Compatibility

The client speaks Subsonic API 1.16.1 with salted-token authentication
(`t = md5(password + salt)` — password first, per the 1.13.0 authentication
spec; salt-first is the form several third-party clients spread by copying each
other and it fails with error 40 on every real server). OpenSubsonic fields
(`bitDepth`, `samplingRate`) are read when present and defaulted elsewhere.

Endpoints used: `ping`, `getArtists`, `getArtist`, `getArtistInfo2` (with the
1-form fallback), `getAlbum`, `getAlbumList2`, `getPlaylists`, `getPlaylist`,
`getGenres`, `getSongsByGenre`, `search3`, `getSimilarSongs2` (with the 1-form
fallback), `getStarred2`, `star`, `unstar`, `scrobble`, `getSong`, `stream`,
`getCoverArt`, `createPlaylist`, `updatePlaylist`, `deletePlaylist`.

## User flow

1. Settings → Sources → **Add Navidrome / Subsonic**. The editor asks for the
   address, username and password; **Test** pings with exactly what was typed
   and reports the server's own version line, so a successful test confirms
   the login works, not just that something answered on that port.
2. **Save** stores the source (password in the encrypted credential store,
   keyed by source id — never in the config that a settings export can carry)
   and offers the catalogue switch.
3. **Use as catalogue** re-points Home, search, Explore and Library at the
   server. YouTube answers what the library doesn't hold — a search with no
   local hits still shows YouTube's rows.
4. Optional: the **AudioMuse-AI** section (shown once a Subsonic source exists,
   since its answers name that server's tracks) takes the analysis server's
   address and an optional API key.
5. Optional: switch **YouTube Music** off entirely. The switch appears on the
   YouTube row only once a complete Subsonic source can stand in for it.

## What each surface draws from the library

- **Home**: starred tracks, the server's playlists, recently added and recently
  played albums.
- **Search**: `search3`'s songs, albums and artists as the page's existing rows.
- **Explore**: the library's own genres, sized by how much of it they hold —
  or AudioMuse's mood clusters when it is configured, which say more about
  *this* collection than any public genre list can.
- **Library**: starred tracks in the liked slot, the server's playlists and
  artists, with no YouTube sign-in required.
- **Detail pages**: albums, artists and playlists under `ndal:` / `ndar:` /
  `ndpl:` browse-id prefixes, which is how the detail router tells a Subsonic
  page from a YouTube one without a second field.
- **Playback**: the file as stored, bit-exact — `stream.view` with no ceiling,
  which on a server like Navidrome is the FLAC itself (Stats for nerds reports
  the codec, bitrate, bit depth and sample rate the server sent).
- **Radio / AutoPlay**: a library track seeds the station from AudioMuse's
  sonic similarity when it is configured, the server's own
  `getSimilarSongs2` otherwise. A YouTube-id seed with YouTube switched off
  seeds nothing — the queue is left as it is.
- **Scrobbling**: `scrobble` with `submission=false` on the media-item
  transition (the server's now-playing list, announced before the first sample
  decodes) and `submission=true` at the next transition (the play count). The
  listener's own dashboard shows what BitChord is playing.

## The YouTube off switch

YouTube's row used to read "Always on" because it was true: the registry
refused to disable it, since nothing else supplied a home feed or radio. With
the user's own library as the catalogue, an off position becomes honourable:

- `SourceRegistry.youtubeDisablable()` — the switch appears only once a
  complete Subsonic source is enabled.
- `SourceRegistry.setEnabled` enforces the same rule for any caller, so the
  off cannot be reached in a state where nothing could play.
- Toggling off moves the catalogue mode to Subsonic at the same time (leaving
  the browsable screens pointed at a disabled YouTube would be a feed of
  errors); toggling back on restores YouTube as the catalogue.
- The off is enforced at every resolution path: the substitution race runs
  without its YouTube leg, direct-YouTube rollbacks and the source-failure
  fallback are refused, the wrong-length replacement declines, and AutoPlay
  seeds nothing from YouTube.

## Architecture notes

- `shared/data/subsonic/` holds the protocol: `SubsonicClient` (auth + calls),
  `SubsonicModels` (wire objects), `SubsonicSongs` (row conversion, including
  the packed `src:` track id every source shares). JVM-shared so the desktop
  player can speak the same protocol the phone does.
- `app/data/subsonic/` holds the app side: `SubsonicSource` (the
  `MusicSource` implementation the ranked walk consults),
  `SubsonicRepository` (the browsable catalogue + AudioMuse integration),
  `SubsonicScrobbler` (now-playing and play-count reports).
- `CatalogueMode` is the setting the surfaces read: `YOUTUBE` (default,
  historical) or `SUBSONIC`.
- AudioMuse answers are looked up fresh per track — the analysis' own copy of
  a title can differ from the library's, and the queue should carry the
  library's.

## Testing

Unit tests (MockWebServer) cover the authentication form (the spec order is
pinned explicitly, so the salt-first variant cannot come back), per-request
salts, error envelopes, non-API bodies, query shapes, repeated `songId`
params and the row mapping.

An opt-in live-server suite exercises the client against a real server:

```
SUBSONIC_TEST_URL=https://music.example.com \
SUBSONIC_TEST_USER=me SUBSONIC_TEST_PASSWORD=secret \
  ./gradlew :shared:jvmTest --tests "*.SubsonicLiveServerTest"
```

No credentials live in the repo; every test self-skips when unconfigured. The
case this suite exists for is the authentication order: the first version of
the client hashed `md5(salt + password)`, every unit test passed — the tests
hashed the same wrong formula on both sides of the assertion — and only a real
server answered the question that matters: whether the credentials this app
mints are the ones a server accepts.

The full flow was also driven on-device against a live Navidrome and
AudioMuse-AI: server setup, catalogue mode, playlist pages, FLAC playback,
search, radio seeding, mood playlists, scrobbling, and the YouTube switch with
zero `googlevideo`/`youtubei` requests in the log while off.
