# CompactCast

A podcast player for the Light Phone III that does more of the listening for you, built with the
[Light SDK](https://github.com/lightphone/light-sdk) by Slow Pixels. It began as CompactCast for the Mudita Kompakt;
its engine (the library, feeds, transcripts and editing) came across nearly unchanged, and every screen was made again
from Light's own kit.

<p>
  <img src="assets/player.png" alt="The player on a made-up show, Bees, Explained: the chapter's name in a pill under the artwork, the chapter's timeline, and under it Skipped sponsor read · 1:32 with a Play anyway button" height="320">
  <img src="assets/chapters.png" alt="Chapters: each chapter with its length, the one playing underlined with its progress, and a small hatched box where a sponsor read falls inside a chapter" height="320">
  <img src="assets/transcript.png" alt="Transcript: speakers' names in small capitals over what they said, the sentence being spoken in full white and the rest quieter, with a bar beside it" height="320">
  <img src="assets/feed.png" alt="My Feed: each episode with its show's artwork, its title, how much time its edit saves and how long is left" height="320">
</p>

## A full podcast player, with no AI at all

- **Follow your shows** from Apple's podcast directory (with a look at a show before you add it), or bring them from
  another app as an OPML file put in CompactCast's Shows folder with Light's Tool Manager. Export them the same way.
- **New episodes download by themselves**, over Wi-Fi only unless you say otherwise, and wait in **My Feed**. **New**
  lists what your shows released in the last two weeks, newest first. **Shows**, **Downloads**, **Playlists** and
  **Snips** are the other lists; the title at the top chooses.
- **The show's own chapters and transcript**, when it publishes them (from its feed, or inside the MP3).
- **The player**: the timeline is the chapter you're in, so it's never a hair-thin line across three hours. Speed,
  skip lengths of your own, a sleep timer that can stop at the end of the chapter, and the lock screen's controls.
- **Smart Speed** shortens long pauses. **Voice Boost** is a gentle compressor that brings quiet voices up.
- **Snips**: keep the words of what you just heard, from the episode's transcript, to read later.
- **Search your shows**: every episode of every show you follow, by its title or its notes.
- Explicit episodes are marked, and hidden on a new install until you choose otherwise.

## And with two free keys of your own

Add a free key from Google (Gemini) and one from Groq, and it goes further. It asks before anything is sent, and says
exactly what goes (below). The keys are typed on LightOS's keyboard, or scanned as one code that slowpixels.com/setup
makes inside your own browser.

- **Chapters on every episode**, named for what's said in them.
- **It skips what you'd skip anyway.** Sponsor reads, plugs for other shows and theme songs are marked as the AI reads
  the transcript, and passed over as you listen. The audio file is never changed: each skip is a mark, shown on the
  timeline and in the chapters, with **Play anyway** beside it. Each show has switches for what to pass over, and a box
  for instructions of your own ("keep the cold open").
- **Read along.** Groq turns the episode into text with each word's time, so the transcript follows the voice, a
  sentence at a time, and a tap on a line plays from there.
- **Clean listening** mutes swear words, the word alone, a fraction of a second either side.
- **Scripture** on a Christian show (it asks first): the passages read aloud are listed and shown on a card.

## Privacy

No accounts, no analytics, and nothing is sent to Slow Pixels. Your shows, downloads, transcripts, snips and keys stay
in the tool's own storage, the keys sealed with a key that never leaves the phone's keystore (`model/Sealed.kt`). What
leaves the phone, and only for what you do:

- **Apple's podcast directory**: your search words and your country, when you search.
- **Each show's own server**: its feed, artwork and audio, as any podcast player fetches them.
- **Groq** (only with your own key, after you allow it): the audio of episodes that need a transcript.
- **Google's Gemini** (only with your own key, after you allow it): each episode's transcript, titles, show notes and
  chapters, your instructions, and the words of your snips (to title them).
- **The camera** (`CAMERA`) is used only on Scan setup QR, to read the code slowpixels.com/setup draws. Nothing is
  photographed or kept.

Settings › About › Privacy says the same on the phone. The prompts the AI is given are in `edit/AIEditor.kt`.

## How it fits LightOS

- Every screen is Light's kit: `LightTopBar` and `LightBottomBar` with Light's icons, Light's scroll rail, its type
  and its keyboard (`LightTextInputEditor`). The chosen row is underlined. Between them, a little line work of the
  Kompakt app's: dotted lines between rows, a rounded timeline, hatching for a skipped stretch.
- **Nothing asks to be checked.** No notifications, no recommendations, no endless list: your shows and their
  episodes. Nothing on the home screen ticks.
- **Our own player** (`play/Engine.kt`): Media3's extractors (MP3s seek by an index of their own frames, so a jump lands
  exactly), Android's decoder, then in the sound itself the skips (on the very sample), Clean listening's mutes, Smart
  Speed, the sleep timer's fade and Voice Boost, then `AudioTrack`. Beside it, Light's detached player
  (`capabilities = ["detached-audio"]`) plays a silent track as long as the episode (`play/Holder.kt`), so LightOS owns
  the foreground service, audio focus and the lock screen, with the episode's real title and progress. A phone call
  pauses it.
- Downloading, transcribing and editing run in the tool while it's open, and in Light's background jobs (`Jobs.kt`)
  when it isn't.
- `cleartext-http`: some shows still publish their feed or audio at a plain `http://` address. Nothing of yours goes
  over it; Groq and Gemini are reached over https only. `tool-manager-provider`: the Shows folder for OPML files.

## Building

This is a copy of Light's SDK (release 0.4.2, commit f43c5f5) with the tool in `tool/`. Build it as any Light tool:

```bash
./gradlew :tool:installDebug
```

To run it on the LightOS emulator, see [the emulator guide](docs/system_app/README.md). The tests (feeds, chapters,
transcripts, the editing queue, cuts and mutes, the player's edges, settings, search):

```bash
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true
```

Every sentence on screen is named, in `Txt.kt`, which `scripts/make_words.py` writes from the Kompakt app's English
and this tool's own (`scripts/light_words.xml`), so the Kompakt's other eight languages can follow by the same names.

## Licence

MIT, as the SDK is. See [LICENSE](LICENSE) for the SDK and [LICENSE-COMPACTCAST](LICENSE-COMPACTCAST) for the code in
`tool/`.
