<div align="center">

<img src="app/src/main/res/drawable/app_icon.png" width="140" alt="Mp3Player icon: a neon music note">

# Mp3Player

**An Android music player that knows where the chorus is.**

[Get the app](#get-it-running) · [What it does](#what-it-does) · [How it works](#how-it-finds-the-chorus) · [Build it yourself](#build-it-yourself)

</div>

---

Some songs have a minute of intro you never want to hear. Some have a guest verse you always skip. Some are really just one great chorus with a song around it.

Mp3Player listens to your music, works out the structure of each song, and lets you decide which parts to play:

```text
  Before   │ Intro │ Verse 1 │ Chorus │ Verse 2 │ Chorus │ Bridge │ Chorus │ Outro │

  After            │ Verse 1 │ Chorus │                  │ Bridge │ Chorus │
```

The jumps are made to be hard to hear. The next part is lined up with the beat and blended in, and the cut moves by up to a second or so to avoid landing in the middle of a word. Your audio files are never changed, so you can always go back to the full song.

You can keep one version of a song for everywhere and another for a single playlist: the full track at home, only the choruses at the gym.

## What it does

**Plays songs your way**
- Pick, skip and reorder parts, or keep only the parts with a particular singer.
- Crossfade between songs for up to 15 seconds, and even out the volume so no track jumps out at you.
- Follow along with synced lyrics, tweak the equalizer, and skip the talking in music videos with SponsorBlock.

**Shuffles with some sense**
- Songs you keep skipping come up less often. Songs you skip *to* come up more.
- Recently played songs wait their turn before they return.
- Want to hear something more or less? Set its odds yourself, from 0.1× to 5×.

**Builds your library**
- Search for songs, artists and whole albums, and stream or download them.
- Bring your playlists along from a Spotify or YouTube link, or from a CSV or M3U file.
- Put your phone away while it works. Downloads carry on while it sleeps, and failed songs are tried again.
- Start a radio station from any song when you run out of ideas.

**Fits into your day**
- Say "go", "stop", "right" or "left" to control the music with your hands on the handlebars. The words are recognised on the phone itself.
- Use the home screen widgets, the lock screen or Android Auto.
- Save your playlists, statistics and song parts in one backup file, and restore them on a new phone.

> [!TIP]
> Spotify links only give the first 100 songs of a playlist. For longer ones, export the playlist as a CSV file with a tool like [Exportify](https://exportify.net) and import that instead.

## Get it running

There are two pieces: the app on your phone, and a small server at home that does the heavy lifting. The app plays music that is already on your phone without the server. Search, downloads, lyrics and song analysis need it.

### 1. Install the app

You need Android 8 or newer. Download `Mp3Player-Release.apk` from [Releases](https://github.com/UlrikTJ/Mp3Player/releases), open it on your phone, and allow the installation if Android asks.

### 2. Start the server

On an Ubuntu machine:

```bash
git clone https://github.com/UlrikTJ/Mp3Player.git
cd Mp3Player/server
bash setup_ubuntu.sh
source venv/bin/activate
python main.py
```

An NVIDIA graphics card is optional. Without one, songs are still split into parts, but the app is less certain about where the singing is and who is singing.

The [server guide](server/README.md) explains how to set up the graphics card and keep the server running around the clock.

### 3. Connect the two

Open **Settings** in the app and enter the server's address, such as `192.168.1.50`. To use it away from home, put the phone and the server on the same [Tailscale](https://tailscale.com) network and enter the server's Tailscale address.

> [!WARNING]
> The server has no password until you [set one](server/README.md#6-password). Set one if you share your Wi-Fi with others, and don't open the port to the internet either way.

Then open a playlist, tap **Find song parts for the whole playlist**, and let it work through your music.

## How it finds the chorus

1. **Find the beat.** Every cut has to land on it.
2. **Look for change.** A shift in sound or harmony usually means that a new part has started.
3. **Look for repeats.** Each part is compared with all the others. What keeps coming back is probably the chorus.
4. **Listen for the voice.** A small neural network marks where someone is singing, which is how cuts avoid the middle of a word.
5. **Tell the singers apart.** With a graphics card, the voice is first separated from the music and then matched to a voiceprint.

It's a good listener, not a perfect one. Songs with an unusual structure can still fool it.

```mermaid
flowchart LR
    A["Android app<br/>player, library, shuffle"] -- "a song" --> B["Your server"]
    B -- "its parts" --> A
    B --> C["Song analysis<br/>librosa, Demucs, ECAPA-TDNN"]
    B --> D["Search and downloads<br/>yt-dlp, ffmpeg"]
```

The app is written in Kotlin with Jetpack Compose, Media3 and Room. The server is Python with FastAPI. The most interesting places to start reading:

| If you're curious about | Look at |
|---|---|
| Splitting songs into parts | [`segmentation_engine.py`](server/segmentation_engine.py) |
| Hearing when someone sings | [`vocal_activity.py`](server/vocal_activity.py) |
| Cutting between words | [`SmoothCuts.kt`](app/src/main/java/com/mp3player/playback/SmoothCuts.kt) |
| Blending parts on the beat | [`SegmentBlend.kt`](app/src/main/java/com/mp3player/playback/SegmentBlend.kt) |
| Choosing the next song | [`ShuffleEngine.kt`](app/src/main/java/com/mp3player/playback/ShuffleEngine.kt) |

## Build it yourself

You need JDK 17 and the Android SDK.

```bash
./gradlew testDebugUnitTest   # run the tests
./gradlew assembleDebug       # app/build/outputs/apk/debug/Mp3Player-Debug.apk
```

GitHub also builds the app on every push to `main` and publishes it under Releases. A tag such as `v1.2.0` makes a proper release.

<details>
<summary><b>Signing builds in your own fork</b></summary>

<br>

Android only updates an app when the new version is signed with the same key as the old one. Add these repository secrets to sign with your own key:

- `RELEASE_KEYSTORE_BASE64`
- `RELEASE_KEYSTORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

Without them, every build gets a throwaway key, and you have to uninstall the app before each update. Save a backup in the app first.

</details>

## Good to know

This is a personal project, made for the fun of it and shared as is. Only download music that you have the right to download. Found a bug, or a song it gets hilariously wrong? [Open an issue](https://github.com/UlrikTJ/Mp3Player/issues).
