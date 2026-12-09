<div align="center">

# SpaceMusic

**Your library, played properly.** A local-first Android player for self-hosted
music: point it at a Subsonic / Navidrome server and the whole surface — home
feed, artist pages, mixes, lyrics, scrobbling — runs off your own catalogue,
with optional AudioMuse-AI recommendations built in.

SpaceMusic is a fork of [BitChord](https://github.com/kushagrasinghx/BitChord)
that swapped YouTube Music for a self-hosted library. There is no YouTube in
it: no sign-in, no catalogue, no stream pipeline.

</div>

## Download

Grab the newest APK from the
[Releases](../../releases) page. `SpaceMusic-vX.Y.apk` is the
universal build and installs on any phone; the `_arm64-v8a` /
`_armeabi-v7a` / `_x86_64` files are the per-ABI splits, smaller at the cost
of picking the right one.

The app checks Releases on launch — a pop-up offers the update, downloads the
APK with a SHA-256 check and hands it to the installer. Updates never leave
the app. The up arrow on Home's top bar reopens that offer any time.

## Setup

- **Server (required):** onboarding asks for a Subsonic-compatible URL, user
  and password. Navidrome is what it's developed against; anything speaking
  the Subsonic API works. The whole library syncs to the device, so browsing
  and playback keep working offline.
- **AudioMuse-AI (optional):** set its URL during onboarding to light up the
  daily "Made for you" mixes, mood stations and the "fans also like" rails on
  artist pages.
- **Last.fm / ListenBrainz:** scrobbling and history import live in Settings
  → Accounts. Last.fm keys are baked into the APK at build time, so builds
  from this repo's Releases already carry them.

## What's here

- Whole-library offline sync — every screen reads the cache first, grayed
  rows tell you what's out of reach
- Home feed with recents, top picks, new-from shelves and daily AI mixes
- Full artist pages: discography, latest release, featured-on, AudioMuse
  "fans also like"
- Lyrics: synced, translated, shareable as a card or a video clip
- Automix (on-device beat-matched crossfades), year recap, Listen Together
  parties, Discord presence
- Quality and artwork preferences that know about metered networks

Deeper dives live in [docs/](docs/): the Subsonic/AudioMuse catalogue layer
and the lyrics translation pipeline.

## Building

```bash
# JDK 21, Android SDK 36+
./gradlew assembleProdRelease   # signed when keystore.properties exists
./gradlew assembleDevDebug      # com.dev.spacemusic, installs next to release
```

Signing is documented in [keystore.properties.example](keystore.properties.example)
— without it the release build comes out unsigned rather than failing.
`local.properties` (gitignored) can carry `LASTFM_API_KEY` / `LASTFM_SECRET`
(Last.fm login is baked at build time), `LISTEN_TOGETHER_SERVER`,
`ADDON_AUTH_SERVER` and `UPDATE_REPO` ("owner/name"; blank disables the
in-app update channel).

## Releasing

Bump `spacemusicVersionName` (and `spacemusicVersionCode`) in the root
`build.gradle.kts`, commit, and push a tag named after the version
(`v1.1`). The release workflow builds the signed APKs, refuses to run when
the tag and the version disagree, and publishes them to Releases.

## Credits & license

SpaceMusic is a fork of [BitChord](https://github.com/kushagrasinghx/BitChord)
by [@kushagrasinghx](https://github.com/kushagrasinghx) — thank you for the
foundation. Licensed GPL-3.0 like upstream; see [LICENSE](LICENSE).
