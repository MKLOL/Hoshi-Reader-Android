<div align="center">

# Seiun – Japanese Immersion

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/total?label=download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases)
[![Latest download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/latest/total?label=latest%20download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest)

**English** | [简体中文](README.zh-CN.md)

</div>

Seiun (星雲, Japanese for “nebula”) is a Japanese immersion app for Android. Read manga and
books, watch videos with Japanese subtitles, listen to podcasts, follow the news in easy
Japanese and browse the web. When you meet a word you don't know, tap it to see what it means
and save it to Anki.

It is free and open source. Once your dictionaries are downloaded, looking up words works offline.

<p align="center">
  <img src="Pictures/readme/library.jpg" alt="The library with manga and books" width="165">
  <img src="Pictures/readme/manga-lookup.jpg" alt="A word looked up in a manga speech bubble" width="165">
  <img src="Pictures/readme/book-vertical.jpg" alt="A book with vertical text and a dictionary card" width="165">
  <img src="Pictures/readme/web-lookup.jpg" alt="A word looked up on a web page" width="165">
</p>

**[Download the latest version](https://seiun.moe/android)** ·
[Which file do I need?](#install) · [First steps](#first-steps) · [What's new](docs/CHANGELOG.md)

## What you can do

### Read manga

- Tap a speech bubble to show its text in clear type, then tap a word to look it up. Seiun can
  add furigana to the text.
- Ask for a translation of a bubble, with the words and grammar explained. Crop any part of
  the page to translate text outside the bubbles.
- Pages turn from right to left. Pinch to zoom, enlarge small text, or jump to a page.

Seiun reads manga prepared with [mokuro](https://github.com/kha-white/mokuro), which finds the
text on each page. Import the `.zip`, `.cbz` or folder it makes. Plain scans without mokuro text
won't open.

### Watch videos

- Open your own videos (MP4, MKV, WebM and others) together with a Japanese subtitle file (SRT,
  ASS, SSA or WebVTT). Furigana is shown above the subtitles.
- Tap a word in the subtitles. The video pauses while you read the dictionary card.
- Add a translated SRT and keep it out of sight until you need it. **Show translation** opens the
  translation and notes for the current line.
- Search the subtitles, jump to any line, fix the timing, change the speed, or crop black bars.
- Keep episodes together by show and continue where you stopped. A subtitle file you open later is
  added to the video with the same name.

<p align="center">
  <img src="Pictures/readme/video-lookup.jpg" alt="A word looked up in the subtitles of a paused video" width="560">
</p>

### Read books

- Read EPUB books with vertical or horizontal text, page by page or in one long scroll.
- Choose the font, size, spacing and theme. Highlight passages in five colors.
- Use sentence mode to read one sentence at a time.
- Read along with an audiobook. Match a book with its SRT file and your MP3 or M4B, and Seiun
  highlights each sentence as it is spoken and turns the pages.

### Listen, follow the news and browse

- **Podcasts:** follow the Japanese transcript while an episode plays. Tap a word to pause and
  look it up, tap a time to hear a line again, and show the English only when you want it.
  To access podcasts on a [Book Sync](#sync-and-backup) server that offers them, sign in.
- **News:** read articles from NHK Easier, Slow Communication and MATCHA Easy Japanese, or add
  your own RSS feeds. Save an article to your library to read it like a book.
- **Web:** open a page or search the web, and tap Japanese text to look it up. Save an article to
  your library to read it offline.

### Look up words anywhere

- Seiun understands conjugated words, so tapping 食べなかった finds 食べる. Tap a word inside a
  definition to look that one up too.
- Import any Yomitan term, frequency or pitch accent dictionary. On first start, Seiun offers to
  download JMdict (Japanese to English) and Jiten (how common a word is).
- Hear words from online audio sources or from a local audio database.
- Select text in another app and send it to Seiun for the same dictionary card.

### Save words to Anki

- Add a word with its reading, meaning and sentence from the dictionary card. Cards can also hold
  pronunciation audio, pitch accent and word frequency. From manga and books, they can include the
  cover, and with an audiobook also the spoken sentence.
- Works with [AnkiDroid](https://github.com/ankidroid/Anki-Android) on the same device or with
  AnkiConnect. [Lapis](https://github.com/donkuri/lapis) note types are filled in for you, and
  Seiun checks for duplicates.

### See your progress

- Keep a reading streak with a daily goal you choose.
- See today's reading time, the words you looked up more than once, and how your reading changes
  over weeks and months.
- Get an estimate of the time left in the manga or book you are reading.

<p align="center">
  <img src="Pictures/readme/translation.jpg" alt="A translated speech bubble with its words explained" width="165">
  <img src="Pictures/readme/podcast-transcript.jpg" alt="A word looked up in a podcast transcript" width="165">
  <img src="Pictures/readme/statistics.jpg" alt="Today's reading time, sessions and repeated words" width="165">
  <img src="Pictures/readme/eink-mode.jpg" alt="A book in E-ink Mode" width="165">
</p>

### Read on an e-ink device

Turn on **E-ink Mode** for pure black and white without page animations. You can also let the volume
buttons turn the pages. There is a [smaller download](#install) without the video player.

## Install

You need Android 9 or later on a 64-bit ARM device. That covers most Android phones, tablets and
e-readers.

1. Choose whether to include the video player on the [Android download page](https://seiun.moe/android).
   You can also download either file from the [latest release](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest).
   - `Hoshi-Manga-vX.Y.Z.apk` has everything. Choose this one if you are not sure.
   - `Hoshi-Manga-vX.Y.Z-no-video.apk` is smaller and has no video player. It
     suits e-ink devices.
2. Open it. If Android asks, allow your browser or file manager to install apps.

Both files are the same app and install over each other. To switch later, turn **Include the video
player** on or off in **Settings → About**. Your library and settings stay in place. Future updates
follow the edition you installed until you change the checkbox or install the other APK.

## First steps

1. On first start, sign in to Book Sync or choose **Skip for now**.
   Then let it download the two dictionaries.
2. In **Books**, tap **+** to add manga or EPUB books. In **Video**, add a video and its subtitles.
   News, Podcasts, Dictionary and Web are under **Extra**.
3. Tap a word.
4. To save words, install AnkiDroid, open **Settings → Anki** and choose a deck and note type.

Translations are optional. In **Settings → ChatGPT**, enter your own API key for OpenAI, Anthropic,
Google, DeepSeek, Qwen or Kimi. You can also download a model and translate on the device without
an internet connection. That needs a recent device and gives simpler results.

### Sync and backup

- **Book Sync** keeps books, manga, reading positions, statistics and settings the same on all your
  devices, including the [iPhone and iPad app](https://github.com/MKLOL/Seiun-iOS). You can upload
  videos too. [Create or manage your account](https://seiun.moe/book-sync?tab=sync), then
  sign in under **Settings → Advanced → Book Sync**. Your username works with either your password
  or your existing library token. Devices that already use a token stay connected. You can also
  [run your own server](docs/HTTP_SYNC_KV.md).
- **ッツ Sync** shares reading progress and statistics for books with
  [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader) through your Google Drive.
- **Backup** saves all your books or all your dictionaries to one file. Backups from the iPhone and iPad
  app can be restored too.

## Problems and ideas

Open **Settings → Report an Issue**. Describe the problem, choose a saved screenshot, or tap
**Capture an app screen** and go to the screen you want to show. Tap **Capture** once. In Video,
you can attach the paused frame instead. Check the preview for private information and remove the
picture if needed. After sending with Book Sync, copy the report ID for follow-up.
For help with your account, visit [Book Sync support](https://seiun.moe/support).
You can also email us or
[open a public issue](https://github.com/MKLOL/Hoshi-Reader-Android/issues).

## Privacy

Your books, manga, videos, dictionaries, reading history and settings are stored **on your
device**. Seiun has no ads and works without an account. For details about the hosted service,
see the [Book Sync privacy policy](https://seiun.moe/privacy). The app goes online for these features.

- **Optional usage statistics** are off by default, including after an upgrade from the old
  default-on version or a device transfer. To help improve Seiun, turn on **Settings → Advanced →
  Share usage statistics**. After 20 hours, then at most once every 20 hours, Seiun can send a
  random installation ID, app and Android versions, device and screen details, language, library
  and dictionary counts, sync switches and reader layout to
  `https://seiun.moe/api/book_sync/v1/stats`. The ID links reports from the same installation.
  Reports are separate from your account and omit sync tokens, names, titles and reading history.
  The server keeps 90 days of activity and expires installation records after 90 days of inactivity.
  Turning sharing off stops reports and deletes the local ID. If you opt in again, Seiun uses a
  new ID. Neither the ID nor your opt-in is backed up.
- **Problem reports** go to Seiun support at `seiun.moe` only when you tap **Send with Book Sync**
  with that server configured. Reports include the area, description, app version, device model,
  Android version and any image or video you attach. **Attach logs** starts checked. You can preview
  recent app events and relative times or uncheck it before sending or sharing. The log stays in
  memory until you send it and excludes titles, text, account details and system logs. Seiun strips
  photo metadata. Support keeps reports for 30 days.
- **Update checks** read release information from `api.github.com`. Downloads can use a mirror.
  You can turn off automatic checks in **Settings → App & reading**.
- **Pages, articles and downloads you ask for.** Web, News and dictionary downloads connect to the
  sites they come from. Searches in Web go to DuckDuckGo. Playing a word's audio sends the word and
  its reading to the audio source you use.
- **Translation,** if you set it up. The text or the part of the page you chose, and your prompt, go
  straight to the provider you picked. Your API key stays on the device. With an on-device model
  nothing is sent.
- **Book Sync and ッツ Sync,** if you set them up. Book Sync sends your library, reading history and
  usage log to the server you entered. The usage log is a record of reading sessions, page turns,
  looked-up words and manga bubbles. It powers the Today and Trends statistics and is left out of
  Android backups.

## For developers

You need:

- JDK 21
- Android SDK with platform 36 and build-tools 36, NDK 28.2.13676358 and CMake 3.22.1
- Rust with `cargo-ndk`
- Git with submodules. The rules shared with the iOS app live in
  [Seiun Core](https://github.com/MKLOL/Seiun-Core).

```bash
git clone --recurse-submodules https://github.com/MKLOL/Hoshi-Reader-Android.git
cd Hoshi-Reader-Android
./bootstrap.sh                       # macOS with Homebrew: installs the tools above
source ./.bootstrap-env
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
                                     # add -PvideoPlayer=false to leave out the video player
```

On Linux, install the tools yourself. `./install.sh` builds the app and installs it on a connected
device.

Without a signing key, release builds use the Android debug key and the same package name as debug
builds, so each installs over the other. To sign with your own key, set `ANDROID_KEYSTORE_FILE`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`.

More documentation: [manga file format](docs/MOKURO_ZIP_FORMAT.md),
[sync protocol](docs/HTTP_SYNC_KV.md), [podcasts](docs/PODCASTS.md) and
[tests](docs/VALIDATION.md).

## Credits

Seiun is a fork of [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android) by
**HuangAntimony**, which brought [Hoshi Reader](https://github.com/Manhhao/Hoshi-Reader) by
**Manhhao** to Android. The book reader, audiobooks, highlights and much of the app's design come
from them. Thank you both.

It also builds on:

- [hoshidicts](https://github.com/Manhhao/hoshidicts) and
  [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge), which look up
  words in Yomitan dictionaries
- [Yomitan](https://github.com/yomidevs/yomitan), for the dictionary format and the popup
- [mokuro](https://github.com/kha-white/mokuro), which finds the text in manga pages
- [mokuro-reader, Gnathonic's fork](https://github.com/Gnathonic/mokuro-reader), for fitting text
  into speech bubbles
- [AnkiDroid](https://github.com/ankidroid/Anki-Android), for adding cards
- [AnkiConnect Android](https://github.com/KamWithK/AnkiconnectAndroid), for local audio and
  duplicate checks
- [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader), for progress sync and statistics
- [libVLC](https://code.videolan.org/videolan/libvlcjni) by VideoLAN and
  [AndroidX Media3](https://github.com/androidx/media), for video and audio
- [kuromoji](https://github.com/atilika/kuromoji), for furigana
- [llama.cpp](https://github.com/ggml-org/llama.cpp), for translation on the device

The suggested dictionaries are [JMdict](https://www.edrdg.org/wiki/index.php/JMdict-EDICT_Dictionary_Project)
by the Electronic Dictionary Research and Development Group and
[Jiten's frequency list](https://jiten.moe/frequency-dictionaries). Both are licensed under CC BY-SA 4.0.

The screenshots show works by other people that may be shared. See
[their authors and licenses](Pictures/readme/CREDITS.md).

## License

Seiun is free software under the **GNU General Public License v3.0**, like the Hoshi Reader
projects it is based on. See [LICENSE](LICENSE).
