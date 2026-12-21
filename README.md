# Tempo Player

A fast, remote-friendly IPTV player for Android TV and Fire TV. Sign in with the Xtream Codes
details your provider gave you (server address, username, password) and watch live TV, movies
and series.

Tempo Player is only a player. It comes with no channels, playlists or subscriptions, and it is
not affiliated with any IPTV provider or with any other player app.

## Features

- **Live TV** with a channel list over the video that can switch category without stopping
  what is playing, what is on now and the five programmes after it, number entry, last-channel button and a
  programme guide
- **Channel preview**: staying on a channel in the Live TV list plays it in a small picture
  beside the list; OK opens it full screen. Only one stream is ever open, and it can be turned
  off in Settings
- **Movies and series** with resume, next-episode autoplay and search
- **Catch-up** for channels whose provider keeps an archive. A recording that will not open is
  asked for again in the other forms panels serve them
- **Subtitles and audio tracks** that come inside a stream can be picked while watching: press
  MENU (or hold OK on live TV)
- **Search across everything**: one search from the Home screen covers Live TV, Movies and Series.
  It can be spoken instead of typed: with the Speak button on devices that have a speech
  recogniser (Android TV, Google TV), or on Fire TV by holding the microphone button while the
  keyboard is open
- **Multi-screen**: two, three or four live channels at once, from Home or from the player's
  MENU. The sound follows the highlight, OK makes a screen full size and back. Each screen is a
  stream of its own, so how many play depends on how many the provider lets the account open
- Handles large line-ups: lists are stored on the device with their totals worked out in
  advance, so Home, categories and long lists open without counting anything
- Favourites, recently watched, sorting, and hiding categories you never use, with search
- **Select several**: hold OK on a channel or title, choose *Select several*, tick as many as
  you like and add them to favourites, or remove them, in one go
- Several users on one device, each with their own favourites and resume positions
- Parental PIN to lock categories
- Falls back between MPEG-TS and HLS by itself when a channel will not start
- Notices a picture that has frozen while the sound carries on, reopens the stream, and moves
  to software video decoding if it freezes again
- Hands the hardware video decoder one whole picture at a time from MPEG-TS streams, including
  interlaced channels that send each picture as two fields
- Playback settings: buffer size, hardware or software video decoding, picture size, and
  preferred audio and subtitle languages
- Stream details while watching (codec, picture size, decoder in use, dropped pictures), for
  reporting a channel that does not play well
- **Picture enhancement (beta, off unless turned on)**: streams smaller than full HD, such as
  720p channels, can be sharpened, or enlarged with a finer filter and then sharpened, by the
  graphics chip. It makes what the provider sends look crisper; it cannot add detail or frames.
  It is left out for HDR and for interlaced channels, and on a device that starts dropping
  pictures it steps itself down, then off
- Changeable User-Agent for providers that expect a particular player name
- Can hand playback to another player such as VLC
- Checks for new versions and updates itself, after asking
- Settings in short sections (Library, Playback, Picture and sound, Guide, Connection, Parental
  control, Storage, Account, App), each explained as you move through it
- Clear cache in Settings, for stored logos, posters and update files
- Items can be removed from Continue watching: hold OK on one
- A series under Continue watching goes straight back to the episode it was left on, or the next one if that was finished
- **Next episode** button in the playback controls and in the MENU options; it carries on into the next season
- A saved user can be edited (server address, username, password) without removing it; everything stored for it is kept
- Any saved user can be removed from the user list with the ✕ beside it
- Cache can clear itself: after a chosen number of days, or when it passes a chosen size
- A refresh retries a list the provider refused, and Settings says which list failed and why
- Exit on the Home screen (or BACK there) closes the app completely, leaving no stream open
- Text fields tell the on-screen keyboard what they are for, so Fire TV's full-screen keyboard
  shows whether it is the server address, the username or the password being typed

## Install

You need an Android TV device or a Fire TV that runs Fire OS. Fire TV models that run
Vega OS (for example the Fire TV Stick 4K Select) cannot install apps from outside Amazon's store.

1. On the TV, install the **Downloader** app by AFTVnews from the app store.
2. Allow it to install apps. On Fire TV: *Settings › My Fire TV › Developer options ›
   Install unknown apps*. If Developer options is missing, open *My Fire TV › About* and
   press OK on the device name seven times.
3. In Downloader, enter this address, then choose Install:

   ```
   https://raw.githubusercontent.com/Panagiotis1226/Tempo/main/releases/TempoPlayer.apk
   ```

After that the app keeps itself up to date. The first time it updates, the TV asks you to
allow Tempo Player to install apps; that is a one-time step.

## Build from source

Requirements: JDK 17 and the Android SDK (platform 36). Then:

```bash
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/
./gradlew :app:testDebugUnitTest    # unit and screen tests, no device needed
./gradlew :app:assembleRelease      # shrunk build, ARM only; add -PallAbis for an emulator
```

A release build is signed with the debug key unless `keystore.properties` exists; see
`keystore.properties.example`. Android only installs an update over an existing app when both
are signed with the same key, so a build of your own cannot update an official install, and
the other way round. Uninstall first when switching.

## How updates work

A release build reads [`update.json`](update.json) from this repository when it starts, at
most twice a day, and from *Settings › Check for updates*. If `versionCode` there is higher
than its own, it offers the update, downloads the APK from `url`, checks it against `sha256`
and hands it to the system installer, which asks the user before installing.

To publish a version:

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts` and build the release.
2. Replace `releases/TempoPlayer.apk` with the new build.
3. Update `versionCode`, `versionName`, `sha256` and `notes` in `update.json`, and push both
   files together. `url` may be a file path beside `update.json`, as it is now, or a full
   address such as a GitHub release asset.

A fork that publishes its own builds should point `UPDATE_URL` in `app/build.gradle.kts` (or
`-PupdateUrl=...`) at its own `update.json`. An empty value turns the updater off.

## Status

Tested with unit tests and on an Android TV 9 emulator against a test server. Reports from
real devices and real providers are welcome in the issue tracker.

## Licence

Tempo Player is free software under the [GNU General Public License v3.0](LICENSE).

It uses AndroidX Media3, Leanback, OkHttp, Coil, Gson and Kotlin coroutines (Apache-2.0),
Material icons (Apache-2.0) and the Jellyfin build of the Media3 FFmpeg audio decoder (GPL-3.0),
which is why the app as a whole is GPL-3.0.
