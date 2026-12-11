# CompactCast

A calm podcast player for the Light Phone III, built with the [Light SDK](https://github.com/lightphone/light-sdk) by
Slow Pixels. It began as CompactCast for the Mudita Kompakt; its library and feeds came across nearly unchanged, and
every screen was made again from Light's own kit. There's no AI in it: what you hear is what the show published.

<p>
  <img src="assets/player.png" alt="The player on a made-up show, Bees, Explained: its artwork, the chapter's name in a pill under it, the chapter's timeline, and back, play and ahead" height="320">
  <img src="assets/chapters.png" alt="Chapters: each chapter with its length, the one playing underlined with its progress" height="320">
  <img src="assets/transcript.png" alt="Transcript: speakers' names in small capitals over what they said, the sentence being spoken in full white and the rest quieter, with a bar beside it" height="320">
  <img src="assets/feed.png" alt="My Feed: each episode with its show's artwork, its title and how long it is" height="320">
</p>

## What it does

- **Follow your shows** from Apple's podcast directory (with a look at a show before you add it), or bring them from
  another app as an OPML file put in CompactCast's Shows folder with Light's Tool Manager. Export them the same way.
- **New episodes download by themselves**, over Wi-Fi only unless you say otherwise, and wait in **My Feed**. **New**
  lists what your shows released in the last two weeks, newest first. **Shows**, **Downloads** and **Playlists** are
  the other lists; the title at the top chooses. Every episode plays at once, streaming until it's downloaded.
- **The show's own chapters**, when it publishes them (a chapters file in its feed, or inside the MP3). Untick one to
  skip it. The timeline is the chapter you're in, so it's never a hair-thin line across three hours.
- **The show's own transcript**, when it publishes one. If it lines up with the sound it follows along, a sentence at a
  time, and a tap on a line plays from there. Many shows put different sound into each download (their sponsor reads),
  so the times in their transcript don't line up; then it's simply there to read. With neither, there's no Chapters or
  Transcript button at all.
- **The player**: speed (for all shows, or one), skip lengths of your own, the first or last seconds of a show always
  skipped if you like, a sleep timer that can stop at the end of the chapter, and the lock screen's controls.
- **Smart Speed** shortens long pauses. **Voice Boost** is a gentle compressor that brings quiet voices up. Both are
  plain sound processing.
- **Search your shows**: every episode of every show you follow, by its title or its notes.
- Explicit episodes are marked with an E, and Settings › My Feed can hide them.

## Privacy

No accounts, no analytics, no tracking, and nothing is sent to Slow Pixels. Your shows and downloads stay in the tool's
own storage. What leaves the phone, and only for what you do:

- **Apple's podcast directory**: your search words and your country, when you search.
- **Each show's own server**: its feed, artwork, audio, chapters and transcript, as any podcast player fetches them.

Settings › About › Privacy says the same on the phone.

## How it fits LightOS

- Every screen is Light's kit: `LightTopBar` and `LightBottomBar` with Light's icons, Light's scroll rail, its type
  and its keyboard. The chosen row is underlined. Between them, a little line work of the Kompakt app's: dotted lines
  between rows, a rounded timeline, hatching for a skipped stretch.
- **Nothing asks to be checked.** No notifications, no recommendations, no endless list: your shows and their
  episodes. Nothing on the home screen ticks.
- **Our own player** (`play/Engine.kt`): Media3's extractors (MP3s seek by an index of their own frames, so a jump lands
  exactly), Android's decoder, then in the sound itself the skips (on the very sample), Smart Speed, the sleep timer's
  fade and Voice Boost, then `AudioTrack`. Beside it, Light's detached player (`capabilities = ["detached-audio"]`)
  plays a silent track as long as the episode (`play/Holder.kt`), so LightOS owns the foreground service, audio focus
  and the lock screen, with the episode's real title and progress. A phone call pauses it.
- Downloads run in the tool while it's open, and in Light's background jobs (`Jobs.kt`) when it isn't.
- `cleartext-http`: some shows still publish their feed or audio at a plain `http://` address. Nothing of yours goes
  over it. `tool-manager-provider`: the Shows folder for OPML files. No permission beyond the internet, the network's
  state, and keeping the phone awake while a download finishes.

## Building

This is a copy of Light's SDK (release 0.4.2, commit f43c5f5) with the tool in `tool/`. Build it as any Light tool:

```bash
./gradlew :tool:installDebug
```

To run it on the LightOS emulator, see [the emulator guide](docs/system_app/README.md). The tests (feeds, chapters,
transcripts, downloads, the player's edges, settings, search):

```bash
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true
```

Every sentence on screen is named, in `Txt.kt`, which `scripts/make_words.py` writes from the Kompakt app's English
and this tool's own (`scripts/light_words.xml`), so the Kompakt's other eight languages can follow by the same names.

## Licence

MIT, as the SDK is. See [LICENSE](LICENSE) for the SDK and [LICENSE-COMPACTCAST](LICENSE-COMPACTCAST) for the code in
`tool/`.
