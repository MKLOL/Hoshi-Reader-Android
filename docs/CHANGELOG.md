# Changelog

All notable user-visible changes to Seiun (an EPUB and manga fork of
[HuangAntimony / Hoshi-Reader-Android](https://github.com/HuangAntimony/Hoshi-Reader-Android))
are documented here. The format follows Keep a Changelog and release sections use
Semantic Versioning.

## [Unreleased]

### Added

- Skip an opening when the subtitles mark both ends of its music. Skip Intro stays visible for ten seconds during playback. Tap the player or pause to bring it back.
- Bookmark lessons from Recent subtitles. Tap a word in a sentence or vocabulary table to preview both sides of a Seiun card, then queue it for Anki or Book Sync.
- Open Saved study from Videos or the player to search lessons and add selected words with a frame and audio from each subtitle. Review the destination before switching libraries and repair missing clips in the original video. See how many cards you added today and track uploads as each card syncs. The screen stays awake during a batch, and rotating it keeps the batch running. Failed or unconfirmed words stay in the queue. Check the destination before retrying an unconfirmed add.
- Check listening time, transcript activity, goals and episode history in Podcasts. This device tracks podcast study separately from video starting with this update.
- Check pending uploads in Study, Saved study or Settings → Anki. Expand the counts to see example words that need attention and retry uploads.

### Changed

- Drag the Recent subtitles divider to adjust its width or double-tap to reset it. Recent subtitles and saved lessons follow the original video’s furigana setting. Vocabulary tables show verified dictionary forms such as 飼う and 来る while keeping the sentence intact. Ambiguous words keep the lesson’s wording. You can also tap words inside a longer phrase. Updating a translation keeps your bookmarks and queued words.
- New video bookmarks retain your crop for card previews and exports. Older bookmarks use the full frame. Saved study shows missing recordings and explains when your Anki template may differ from the preview.
- Video and podcast statistics follow your daily reset time, including after travel. Changing a goal preserves past streaks, even during a refresh. Studying a finished podcast counts toward study time without counting another completion. Only backward jumps count as replays. Video card totals include confirmed batch additions.

### Fixed

- Pausing a video as it opens keeps the first frame visible. Closing a panel restores playback unless you paused or disconnected headphones. Time spent waiting for audio or buffering no longer runs down Skip Intro.
- Book Sync picks up cards saved during an upload and checks for pending cards when you sign in again. For duplicates, keep both or discard just the local copy. If online pronunciation times out, Seiun tries local audio and on-device speech.

## [v1.2.11] - 2027-01-02

### Added

- Review Book Sync flashcards from the library. Vocabulary cards show the word and furigana. English prompts and kanji keywords stay on the question side. Choose readings, example sentences and duplicates in Study settings. Wait for **Ready offline** before disconnecting, then reopen Study when connected to sync saved answers.
- Open the three-dot menu in Study to report a bug with the current card attached. Check the screenshot before sending, then return to the same card.
- Choose Book Sync or your existing Anki setup under Settings → Anki. Book Sync cards can include a manga bubble or a video frame with sentence audio. Add cards offline and check waiting cards, duplicates or failed uploads in the same settings. Android retries queued uploads when connectivity returns.
- Tap the manga page counter to hide the controls. Tap outside a bubble or press Back to bring them back.
- Swipe a downloaded episode or open its menu to mark it watched or unwatched. A checkmark shows completed episodes. Removing an episode still requires confirmation.
- Preview recent Seiun events before sending or sharing a bug report. Uncheck **Attach logs** to leave them out.
- Attach a video from Photos or Files to a bug report. Preview the recording and its audio before sending. Seiun compresses it on your device.

### Changed

- Sign in to Book Sync with your username and password. Existing tokens still work in the password field. Already connected devices stay signed in and show your username when online. Custom servers keep their own settings.
- Book Sync, problem reports and optional usage statistics now use seiun.moe. Open About for support and the privacy policy.
- Translate sits at the lower right of the subtitle. Tap the same spot to close the translation. Recent subtitles include a preview of each saved translation.
- Grammar lessons show readings above the Japanese examples and let you scroll wide tables sideways.

### Fixed

- Highlighting a word in vertical manga leaves room for the furigana in the next column.
- After manually installing the Android app with or without video, future updates follow the installed edition. Change **Include the video player** in **Settings → About** to switch again.

- Video subtitles account for furigana when fitting long lines on narrow screens. Opening the keyboard keeps the translation and fullscreen progress bar in place.
- Generated readings distinguish standalone 私 from formal 私ども and respect explicit readings.

## [v1.2.10] - 2026-12-31

### Added

- From a screenshot preview, tap **Share → Seiun bug report** to attach the image, including any open popup. Review it, add an optional note and tap **Send with Book Sync** without leaving your place in the reader.
- Tap a grammar lesson below a translated video subtitle or a saved manga bubble translation to see how it applies to that line. The article opens over the translation so you can close it and return to the same line. Seiun shares an offline lesson library across episodes and volumes. Syncing recovers missing manga lessons even if the translations are unchanged. Repairing a video keeps its lessons when only the subtitle line endings differ.

### Changed

- Usage statistics are off by default, including when updating from a version that shared them by default. You can opt in under **Settings → Advanced → Share usage statistics**. Turning it off stops reporting and deletes the installation ID on this device, even after rapid taps. Sharing stays off after a transfer or damaged settings until you opt in again.

### Fixed

- Manga word highlights stay continuous where a character with furigana meets one without it, in both color and E-Ink mode. Tapping inside a word can select the whole dictionary match, even across a line wrap. Vertical dots take less space.
- Restoring a backup keeps an intact local book if its backup is missing a page or chapter. A backup with no readable books cannot replace a readable library. Books with similar names keep their own shelf assignments. Multi-volume manga imports match the text to the right scans.
- Book Sync rechecks deletions and shelf moves when a download finishes. Reselecting an EPUB checks the server copy even when the file is already installed. Book Sync warns about missing archives and missing or incomplete parts of large uploads.
- Loose subtitles that match several videos no longer attach to all of them. Choose the intended video to add the track.
- The dictionary refreshes a submitted search after dictionaries change. A loading EPUB page no longer counts as the end of a chapter.
- Translation requests show when an answer was cut short or declined. Incomplete replies stay out of saved translations.
- Anki uses one sound tag per clip, skips invalid recordings and warns if requested audio is unavailable.
- Original podcast recordings keep bookmarks beyond the estimated transcript length. Follow can return to the first line during opening silence and adjusts when the window changes size. A reopened audiobook at its end restarts on the first tap.

## [v1.2.9] - 2026-12-29

### Added

- In Video, open Recent subtitles or press X to review up to 36 lines without losing your place. Move with the arrow keys and press Enter to replay a line. Search imported translations across your library, export them as JSON or save the Japanese SRT.
- Read Japanese text from a paused frame. Drag to select an area, then copy or share the recognized text.
- Save a video frame, dialogue from your selected audio track, readings, translation and timestamp to Anki. The lookup stays open until the card is saved, for ten seconds at most. When no pronunciation recording is available, Seiun can use an installed Japanese voice. Existing field mappings are preserved.
- Video statistics show viewing time, pauses, time to first finish and study activity per episode. You can export or clear detailed history and turn it off.
- Import folders with matching subtitles, link videos on a drive without copying them, reconnect drives, choose show artwork and resume the most recently watched episode. Search by season and episode, such as S2 E4.
- Book Sync can share artwork, sync playback positions and queue uploads while you watch. When the server reports a storage limit, Seiun checks that the video and subtitles fit before sending them. Retries reuse matching parts and subtitles. You can cancel individual transfers. Unfinished uploads stop if you close the app process or change accounts.
- Open subtitle files from Files and preview translation cards in Video settings.
- In **Settings → Report an Issue**, capture a Seiun screen or choose a saved screenshot. In Video, you can attach a paused frame. Review the report, send it through Book Sync and copy the report ID for follow-up. Email and GitHub are also available.

### Changed

- Captions sit lower by default and use more of the screen. Seiun adjusts line breaks and fits short overflows on one line. The timing shortcut opens directly at subtitle delay. Next and Previous keep the caption, transcript and Recent subtitles on the same line, even when paused on a very short cue.

- Seiun suggests Anki fields when you first choose a deck or note type. It recognizes English definition fields and asks you to check the answer when it can only identify the word or metadata. **Fill empty fields** keeps your custom templates. If a field temporarily disappears, its template returns with it. Seiun waits for you to choose a replacement if your deck or note type disappears.
- After switching between AnkiDroid and AnkiConnect or changing the server address, tap **Fetch** in Anki settings before adding cards. Switching back before fetching restores the previous setup.
- Seiun’s new launcher icon shows 星雲 and its reading, せいうん, against a blue and violet nebula.

### Fixed

- Furigana sits closer to the kanji in vertical manga, so revealing a bubble covers less artwork. Tapping a kanji near a reading selects that character. Tapping the reading brings its word into view in a scrollable bubble.
- Book Sync keeps daily backups alongside monthly history and merges events when two uploads overlap. Statistics now reports failed usage syncs and protects existing history from incomplete server listings and oversized updates. The first download of a long history continues where it stopped, and lookups near midnight or after a change of time zone no longer count twice.
- Switching the Book Sync account and back no longer hides the lookups and reading time of your other devices when the first sync was interrupted.
- Manga statistics refresh when Book Sync brings in reading time, page turns or character counts from another device while the book is open.
- Quickly flipping through pages no longer inflates time to finish. Going back to the cover keeps your reading pace available for the estimate, and duplicate copies of a synced volume count only once in your reading history for estimates.
- EPUB and manga with very long titles, over about 85 Japanese characters, can be imported, and an iPhone backup that holds such a book can be restored.
- The Sasayaki switch in the EPUB settings works more than once without leaving the page.
- Back in Dictionary leaves the page again after you followed a link inside an entry and then switched tabs, rotated the screen or changed the theme.
- Turning the page with a key or button while text is selected no longer jumps to the next chapter. A book left near the end of a chapter opens at your page instead of the chapter’s last one. A highlight can start or end at a character that the book shows as a picture.
- Text skipped by a link or the table of contents no longer counts as read, and a character that a book writes as a code counts as one character.
- A book whose file names no title keeps the one shown on the shelf.
- A highlight that cannot be saved because the storage is full is reported and saved later. The app used to close, in sentence mode too.
- A finished audiobook stays paused when you move back in it and starts over when you press play. Moving on from a line you replayed no longer takes you back to where you were before it.
- Dictionaries can be deleted when the storage is full, and a change that cannot be saved is reported. The app used to close.
- A long AI reply has five minutes to arrive instead of 90 seconds.
- A shelf move can no longer restore a book deleted on another device. Book Sync retries interrupted deletions and shares the new import date immediately, even if you pick the same file. An open delete dialog can no longer remove a replacement book.
- Book Sync checks saved translations against the current EPUB, including when a new edition arrives during sync.
- Seiun follows changes to the field order in AnkiDroid, including when you rename one field. If the new first field is blank or several changed names make the match unclear, Seiun stops the save so you can refresh the note type and check your mappings. Characters such as `<` and `&` in a book or in selected dictionary text appear on the card as written.
- **Add to Anki** stays available when a word is already saved but your card starts with a reading, sentence or custom template. Anki checks the completed card for duplicates when you add it. Other AnkiConnect errors no longer mark words as saved.

## [v1.2.8] - 2026-12-24

### Fixed

- Manga pace includes your full reading time and shows how many page turns count toward progress. Time to finish now accounts for quick flips and the amount of text ahead. It gives wordless pages less weight and limits how much a dense credits page or an unusually slow book can change your forecast.

## [v1.2.7] - 2026-12-23

### Added

- Choose whether Seiun includes the video player. Turn off **Include the video player** in Settings → About for a smaller app, for example on an e-ink device. Books, settings and videos stay on the device, and you can switch back at any time.
- Books larger than 900 MB sync between Android and iPhone in parts, and interrupted transfers continue where they stopped. Large books that were already uploaded appear with the first sync after the update.
- Restoring a backup asks first and names the file. You can cancel it until your library is replaced.

### Changed

- HTTP Sync is now called Book Sync everywhere, and its settings ask before dropping an unsaved address or token.
- Before a book downloads, Seiun checks for free storage of about three times its size, and before an upload for its own size. A full device says so instead of failing halfway.
- When you update from 1.2.6 or earlier, a book you deleted without a connection just before the update can come back. Delete it again. Update all your devices around the same time if you sync very large books.

### Fixed

**Books, backup and sync**

- A book restored from a backup stays. Sync no longer deletes it again.
- Deleting books while signed out no longer deletes them from an account you connect later.
- Importing a book that sync had already added no longer makes a second copy, and deleting one copy no longer removes the book everywhere.
- A backup saved over a larger file can be restored. Backups with a damaged book restore everything else, and backups made on an iPhone are accepted.
- The shelf shows books that sync adds or removes without switching tabs.
- Books open without "Couldn't check your bookmark" when a bookmark on the server is damaged or comes from a newer version.
- If you close the app during the first sync of a large library, the next sync continues instead of starting over.
- Full storage or a wrong clock no longer closes the app or stops settings from syncing.
- Duplicate books left by older versions no longer keep open devices syncing without end, and a damaged shelf file no longer empties the shelves on other devices.

**Video**

- Opening a video from another app imports it once. It could import the same file again and again. A video that is already in your library opens without another copy.
- Replacing the Japanese subtitles keeps the translation and study notes. They return with the matching subtitles.
- A downloaded episode opens at the place you reached on another device, also offline, and no longer overwrites that place.
- Some videos jumped to the beginning when you skipped or reopened them. They no longer do, and Seiun keeps your place.
- A damaged video that stops early is no longer marked as watched. Seiun tells you and keeps your place.
- A paused video stays paused when you change the theme or language, or return after Android closed the app. A playing video goes on when you fold the phone, use split screen or change the theme.
- Videos whose Japanese audio your device cannot decode no longer play the English dub instead. Some videos now resume after a phone call and keep your audio track.
- Checking for black bars no longer cuts off the sides of some videos.
- Video downloads continue where they stopped after a lost connection, a restart or closing the app, and work on networks without internet access.
- A download that runs out of storage keeps what it received: free some space and tap **Retry**. A video that is damaged in Book Sync says so.
- Furigana appears together with the subtitles, words such as 一人, 王都 and 聖騎士 have the right readings, and subtitles use Japanese letter shapes in every app language.
- Grammar notes appear below the word table. Tapping punctuation no longer closes the card and resumes the video. Anki cards contain only the line you tapped.
- After you finish an episode, its show offers the next one. Large libraries load with their complete watch history.
- You can cancel an import from a cloud app, remove videos when storage is full, and remove or replace a damaged video.
- More subtitle files work, including translations that keep the numbers of the Japanese file. Invisible characters no longer show as empty lines.
- Opening subtitle files on their own adds what the video with the same name is missing. They never replace subtitles or notes it already has. A file ending in `.translated.srt` is always used as the translation.
- Names such as `05v2`, `[01]`, 第01話 and #01 are grouped into their show, and a film such as "Toy Story 3" is no longer listed as an episode.

**Dictionary and Anki**

- The app no longer closes when Android stops the web view behind a dictionary card, search results or a web page.
- You can keep reading and searching while a dictionary downloads, and an interrupted import no longer makes lookups crash.
- Storage Cleanup finds the files an interrupted dictionary import left behind.
- **Add to Anki** keeps the note when you close the card right away, and says why when a note could not be added.
- Manga cards follow your word audio settings, and notes from manga and sentence mode include the book cover.

**Web**

- Searches such as Re:ゼロ and 2.5次元 work. Pages that cannot open say why, and Back returns to the page you were on.
- The tapped word is visible in dark theme and E-ink Mode, pages follow the system font size, and long novels can be saved to Books.
- Links in other scripts, such as English, open normally while you look up linked words.
- Pages that fill the screen use its full height, and upload buttons explain that they are not supported.
- An article saved on two devices stays one book, and the open page returns after Android closes the app.

**App**

- Back returns to the previous word in a dictionary card, closes cards one at a time, then an open menu, before it leaves your book.
- The Podcasts tile says whether sync is not set up or the server cannot be reached, and lets you try again.
- Looking up selected text from another app works with quotation marks, half-width kana and amounts such as 1,000円.

## [v1.2.6] - 2026-12-22

### Fixed

- Up Next follows numbered episodes across seasons, even if you watched a bonus clip. Extras stay in the show folder after the episodes.
- Book Sync keeps videos available for download when watch history is offline and hides suggestions for affected shows until the next successful refresh.
- Imports recognize episode numbers in titles such as Mob Psycho 100 - S01E06.
- Dictionaries, news and audio download through proxies, on more mobile networks and with more VPN apps.
- Switching to dark mode no longer jumps to Dictionary, and reopening the app from Recents no longer opens an old shared link.

## [v1.2.5] - 2026-12-22

### Added

- Browse local and Book Sync videos by show. Choose a show or create one when uploading, and find the next episode using your watch history.
- Tap the download arrow for one episode. A progress ring shows the transfer while you browse, then turns into Play when the video and subtitles are ready.

### Fixed

- Highlighting words such as 近い now leaves the empty space above kana clear when nearby characters have furigana.
- Finished episodes stay marked as watched on your other devices and still replay from the beginning.

## [v1.2.4] - 2026-12-22

### Changed

- Translate now sits beside the Japanese subtitles, even with playback controls hidden. Tap it to read the translation for the current line.
- The Android download is smaller and keeps the same video format support. Installation uses more storage on your device.

### Fixed

- Looking up a word keeps furigana visible. Dictionary cards stay above the entire subtitle, including wrapped lines, and a failed lookup leaves the text in place.

## [v1.2.3] - 2026-12-22

### Added

- Pick up a video where you left off on another device using Book Sync, including when you rewind. Offline progress syncs when you reconnect and return to the app. Switching libraries keeps playback positions separate.

## [v1.2.2] - 2026-12-22

### Added

- Use **Full screen** in Web to hide the toolbar and app navigation. Tap the floating button or press Back to bring them back.
- In Web, choose **Download page** from the page menu. Save the article text to Books for offline dictionary lookups, or save the page layout and loaded images as a .mht web archive.
- Turn on **Look up linked words** on Web home or in the page menu to look up Japanese words inside links without opening them. Turn it off to follow links normally.

### Changed

- The main tabs are now **Books**, **Video**, **Extra** and **Settings**. Open **Extra** for News, Podcasts, Dictionary and Web.

### Fixed

- In Web, tap another word once to move the highlight and dictionary card to it. This also works with a stylus.

## [v1.2.1] - 2026-12-20

### Added

- Browse HTTPS pages or search with DuckDuckGo in **Web**. Tap Japanese text to open your usual dictionary cards, follow words inside a definition and add the sentence to Anki. Turn lookup off for ordinary browsing.
- Save bookmarks, revisit or clear the last 200 pages on this device and adjust page text size from the menu.
- Choose **Reader Mode** to save a text copy of an article to Books and read it offline. Your usual Book Sync settings apply.

## [v1.2.0] - 2026-12-20

### Changed

- **Sui Manga Reader is now Seiun – Japanese Immersion.** Look for Seiun and the 星雲 icon on your home screen. Your library, progress, settings and backups stay in place.

### Added

- Open **Video** to watch an episode with Japanese subtitles. Select the video, Japanese subtitles and translated SRT together or pick them from separate folders.
- Tap a word to look it up. Tap **Show translation** to pause and read the current line’s translation and study notes. Closing the sheet resumes playback only if you were already playing.
- Jump to a line in the subtitle list. Adjust furigana, timing, speed, crop and zoom. Seiun detects embedded black bars on first play and remembers your picture settings.
- Use **Book Sync** to transfer a video and both subtitle tracks together. Removing the local copy keeps your place.

### Fixed

- E-ink Mode now stays on each device. Turning it on for an e-reader leaves your phone and tablet unchanged.

## [v1.1.14] - 2026-12-18

### Fixed

- Fixed a hidden dictionary overlay that could block pen taps on manga bubbles after the dictionary loaded.

## [v1.1.13] - 2026-12-17

### Fixed

- Dictionary taps in books, manga and popups keep numbers like 2.5次元 and 1,000円 together across formatting changes. Text from a previous paragraph or speaker no longer affects the lookup.
- Tapping half-width kana such as ﾀｲﾌﾟ highlights the full word even when the study glossary uses タイプ. Manga lookups preserve the tapped sentence across wrapped lines.
- Name dictionaries use personal names for honorifics and keep unrelated words like 東京さんぽ separate.

## [v1.1.12] - 2026-12-17

### Fixed

- Decimal numbers and numbers with thousands separators stay together in dictionary lookups. Highlights include the original Japanese voicing marks.
- Dictionary taps preserve common readings around ちゃん and さん and explain more verb endings, including 食べなくって and 安心したんだ.

## [v1.1.11] - 2026-12-17

### Fixed

- Word taps in Sentence Reader and podcast transcripts stop at spaces and punctuation. Small popup result limits still allow the dictionary to find particles and conjugated verbs.
- Japanese names with honorifics use entries from your installed name dictionaries. Conjugation explanations follow the verb actually selected.
- When a word wraps across manga columns, the sentence saved to Anki keeps the selected sentence together and excludes neighboring sentences.

## [v1.1.10] - 2026-12-17

### Fixed

- Japanese word taps use nearby text to separate particles from neighboring words, even without a translation. The dictionary recognizes more spoken endings, polite expressions and names, and explains the conjugations and name suffixes it highlights. Manga lookups follow words across printed lines even when Study is unavailable. Translated manga also uses the word table to separate neighboring words and show a labeled study entry for missing names.

## [v1.1.9] - 2026-12-12

### Added
- Installed manga can now receive translation and Mokuro OCR corrections separately. Sync downloads only the changed bubbles and keeps the original page images. Reopen an active volume to see corrected OCR.
- Tap the cloud on the bookshelf to see which manga and EPUBs received updated translations and which manga received new OCR, including updates downloaded in the background.
- Long-press an installed book and choose **Book info** to check local update dates. Manga shows separate OCR and translation revisions. EPUBs show the offline sentence pack.
- Updated EPUB translations stay available in an open book. Changing accounts hides the previous account’s sync report.

## [v1.1.8] - 2026-12-12

### Fixed
- Japanese books with the same volume number keep separate bookmarks. Sync recognizes older copies so they do not appear twice or return after deletion. Restoring a backup also restores its saved pages, and the reader can retry a failed save.
- Sync retries failed page uploads and shelf changes, checks bookmarks before resuming, and respects newer book replacements and deletions. Editing the server address keeps credentials private until you confirm. Automatic Google Drive exports preserve newer reading positions.
- Restore checks that a backup contains the right collection before replacing anything. Export checks the same size limits as restore. Older books with titles starting with a dot stay visible and are included in backups.
- Repeated chapter jumps, page turns during resume, quick backward manga turns and audiobook previews behave more reliably.
- Dictionary updates protect other dictionaries. Damaged chat entries no longer hide the rest of a conversation, and late replies stay out of replacement books.
- Model edits save promptly. On-device translation stays on the device, and news translations use the model selected for that job.
- Interrupted app updates can be retried.

## [v1.1.7] - 2026-12-08

### Fixed
- Opening a book checks the latest reading position from your other devices. If a check takes time, you can wait for the synced page or choose to read from the saved page. Pending pages keep retrying after you leave the app.
- Previously opened manga words reappear with their matching highlights immediately, even when the dictionary is busy. A new uncached selection waits until its definition is complete.
- Following a link inside a dictionary definition keeps the current entry visible until the linked headword and glossary are ready.
- Changing the daily streak goal applies from the current reading day onward. Earlier days keep the goal they had when you read.

## [v1.1.6] - 2026-12-02

### Fixed
- The Recent sort follows the last book opened or read across synced Android devices, including books inside folders and on the Reading shelf.
- Tapping another manga word replaces the definition in the same tap. If a custom font is still loading, only the page is visible until the new word is ready. The headword, reading, first definition, and action icons appear together. More results load as you scroll. Play Audio and Add to Anki stay in place and act on the displayed word even when you tap several words quickly. A busy dictionary finishes the lookup in the background. The tablet reader uses the free space at the top for its controls and clears the camera where needed.
- Turning a manga page after zooming in opens the next page fitted to the screen. Text-size preview keeps the current zoom and pan when changing a preset or switching between Original and Adjusted.
- Importing an EPUB preserves other books whose titles map to the same folder name. Reimporting the matching EPUB keeps its bookmark. Library restore, concurrent book updates and storage cleanup preserve books and transfers in progress.
- Manga and EPUB readers reopen the current page after Android restarts the web renderer. An open EPUB dictionary card and its word highlight return after a chapter reload. EPUB chapters, news articles and AI history have tighter limits on scripts and network access. Japanese articles retain their declared text encoding, and news articles saved on this device can cache their illustrations for offline reading.
- Translation settings keep each provider’s API key when switching models or leaving the screen. Quoted Markdown tables render in replies. Offline model downloads can be canceled or resumed. Translation can use another installed model while a damaged download is replaced.
- Android cloud backup stores portable settings, including Anki templates. Full library backups remain available in Settings, and device-to-device transfers can carry downloaded books and dictionaries.
- Updates verify the downloaded app and its signing identity before offering installation. Sharing diagnostics uses a text attachment and removes credentials from reports.
- Unplugging headphones pauses audiobook playback and updates the player controls. Anki settings and the bookshelf stay responsive during dictionary imports. Subtitle timing, podcast downloads, dictionary audio and Anki duplicate checks in nested decks are more reliable. Reading statistics handle incomplete history and extreme chart values.
- Sharing a book or article into Hoshi no longer repeats the action after a rotation. System text lookups stay open during settings sync, and the language picker reflects the current selection.

## [v1.1.5] - 2026-11-17

### Fixed
- Manga estimates time to finish using the average after removing the fastest and slowest tenth of timed page turns. When the timed history is incomplete, it uses the book's recorded time and pages. The All Time section shows the pace used for the estimate.

## [v1.1.4] - 2026-11-16

### Fixed
- Manga fits the full window from the first page. The reader restores fullscreen after a late system-bar update without resizing or reloading the page.

## [v1.1.3] - 2026-11-15

### Fixed
- Manga returns to full screen when the reader window regains focus or Android hands it control of the system bars. The page and controls recover without reopening the book.
- Manga keeps its zoom and pan when the current page reloads after a viewport or text size change.
- Manga dictionary cards open beside speech bubbles. Translate and Copy stay on the opposite side when a lookup opens.

## [v1.1.2] - 2026-11-14

### Fixed
- Manga dictionary cards open next to the looked-up text. Translate and Copy move out of the card’s way when they overlap.

## [v1.1.1] - 2026-11-12

### Fixed
- Keep reading streaks and statistics through October 31, 2026 on their previous statistics clock (US Eastern by default). Starting November 1, reading counts on the clock where it happened.

## [v1.1.0] - 2026-11-12

### Added
- Preview and customize manga small-text enlargement in Settings → Manga. Choose a visual preset or adjust the enlargement amount and small-text cutoff, with live before/after examples. Open **Preview text size** from the manga reader to start on your current page, or choose a manga in Settings. The preview fills the same viewport as the reader, with transparent overlay controls you can hide and the current zoom preserved. Compare Original size and Adjusted, browse pages, and save or cancel without moving your reading position. The preview uses the same furigana layout as the reader. Smaller text may match but never overtake larger text. Choices sync between Android devices while iOS keeps separate preferences.

### Changed
- Reading streaks and statistics keep the local date where you read, even after you travel. Today follows your device's clock. The daily goal and reset hour still sync, and each recording uses the reset on its own clock. Older reading without a recorded time zone uses US Eastern. Statistics reuses settled days for faster refreshes and updates them when older reading arrives.

### Fixed
- Reading statistics and trends show elapsed seconds even for totals over an hour. Whole-minute totals display without an extra zero-second label. The streak countdown shows one second when less than a second remains.
- Manga dictionary lookups open opposite the Translate and Copy buttons when space permits. The popup keeps those buttons tappable on zoomed pages and near the screen edges.
- Manga pages stay still while you read instead of redrawing every second for hidden statistics, reducing unnecessary rendering work on e-ink devices while reading time and pace continue to be recorded.

## [v1.0.1] - 2026-11-01

### Fixed
- Manga time-to-finish estimates now remember your reading pace after closing the book or restarting the app, and sync it across devices. Estimates use the median time of completed pages so leaving a page open does not skew the pace; saved book totals appear first in Statistics.

### Changed
- Find reading options in dedicated **Manga** and **EPUB** settings. Manga furigana is first under Manga; EPUB text, layout and reading controls are together. Shared theme, e-ink and volume-button controls live in **App & reading**, and both readers link to the same **Popup Cards** editor. Existing choices are preserved. With HTTP sync set up, these preferences and Sasayaki reading options carry across your devices, including resetting a choice to its default; custom font files still need importing on each device.

## [v1.0.0] - 2026-10-29

### Added
- Show automatically generated furigana when revealing manga OCR text, with offline readings enabled by default and a **Manga: Show Furigana** toggle in Settings → Behavior.

## [v0.12.6] - 2026-10-26

### Added
- **Set up reading on first launch.** Enter a shared sync token to start syncing without creating an account, and download the default JMdict and Jiten dictionaries for word lookup. Both steps can be skipped, with directions to finish setup in Settings later. The dictionary download keeps going if you leave setup, and an app restored from a backup or moved to a new phone offers whichever step did not come back with it.
- **Choose a sentence reading layout.** Put Japanese and its translation above and below each other or side by side, with separate scrolling for long text. Sentence mode remembers the layout on this device.
- **Anonymous usage statistics.** At most once a day the app sends a random install ID, the app and Android version, your device model, screen size and language, how many books and dictionaries you have, and a few settings (whether sync is on, the reader layout). Reports omit names, book titles, sync tokens and server addresses. The first report waits a day after you install or update, so you can turn it off first in **Settings → Advanced → Share anonymous usage statistics**; turning it off deletes the install ID.

### Changed
- **Reading positions remember which device actually moved.** Each book keeps a timestamped position and recent navigation history from every device. Page turns are saved and queued for sync immediately; reopening an old position does not make it newer than your reading on another device. Deliberate backward movement is preserved, unsent changes survive restarts, and older app versions keep exchanging bookmarks through the existing formats.
- **EPUB pages finish at sentence boundaries.** Normal reading keeps Japanese words and their furigana together in horizontal and vertical text. Sentences move to the next page as a whole when they fit; a sentence longer than a page continues across pages. Publisher line breaks and inline illustrations keep their intended placement.
- **Dismiss a word lookup with one tap outside it.** Tapping another word, page controls, or reader chrome closes the popup before another action can happen.
- **Large manga pages prepare ahead of your next turn.** The reader prepares up to three upcoming and two previous page images in the background, caching original image bytes and asking WebView to decode nearby pages ahead of time. Preparation uses memory limits and cancels obsolete work during fast navigation; very large scans still receive file preparation when they cannot fit the decode budget.

### Fixed
- **Keep words and furigana together in sentence mode.** A word such as 大丈夫 and its complete reading move to the next line together, including partially annotated words and long sentences. Wide readings have their own space, and unusually wide groups shrink to fit the pane.
- **Look up the character you tap.** Tapping the right half of a character in sentence mode now selects that character instead of the next one, including characters under furigana.
- **Sentence reading counts toward your book and statistics.** Sentence turns update the same reading progress as the regular reader. Reading time, characters, and dictionary lookups appear in Statistics, background time is excluded, and **Finish book** after the last sentence records 100% completion. Sentence mode also refreshes bookmarks on opening and returning to the app, and uses the same HTTP and Drive sync as normal reading.
- **Keep imported reading history consistent across devices.** Importing the same ッツ history on several devices no longer counts it repeatedly, and importing while a reader is open no longer lets an older session overwrite the imported totals or position. Replacing cleared ッツ history also keeps it cleared after HTTP sync, and importing a finished book preserves 100% completion. Reading time synchronizes even when the bookmark has not moved or the book is still on its first page, and reading recorded while ッツ statistics sync is no longer lost.
- **Count reading time only while the reader is visible.** Finishing a slow book load after switching apps no longer starts a background reading session.
- **Import usable audiobook subtitle cues even if a block is malformed.** A broken timestamp no longer stops the whole subtitle import.
- **Keep audiobooks playing while your position syncs.** Returning to the app, or a newer position arriving from another device, no longer stops an audiobook that is playing.
- **Keep word mining responsive with audiobook audio.** Preparing an audio clip for an Anki card now runs in the background instead of freezing the reader.
- **Keep audiobook settings after quick changes.** Delayed saves no longer restore removed audio or older playback settings, including after reopening the same book.
- **Avoid a rare crash while a ChatGPT request runs.** Leaving the app just as a request starts, or reaching Android 15's daily limit for background work, no longer closes the app.
- **Preserve renamed manga titles during repair.** Rebuilding missing book information retains the title you chose.
- **Avoid accidental EPUB page turns.** Fast gestures that move mostly up or down no longer turn pages because of a small sideways movement.
- **Open external book links in your browser.** Following a web link no longer replaces the EPUB page inside the reader.

## [v0.12.5] - 2026-10-19

### Added
- **New manga wait in the cloud until you want them.** With HTTP sync, a manga that is on the server but not on this device (one added on another device, or your whole manga library on a new install) no longer downloads during sync. It appears on the shelf under **Not downloaded** with its cover and a cloud badge, and the sync result says how many arrived. Covers load faster on updated servers using small thumbnails; older servers still work. Tap one to download it: the cover fades and a ring fills as it downloads, and the book arrives with its reading position, chats, translations and statistics. A failed download stays in the folder so you can tap it again. Stopping the sync cancels the download, and one interrupted by closing the app resumes when you reopen it. EPUBs still download as before.

### Changed
- **Closing a translation no longer throws it away.** A tap outside the ChatGPT popup used to cancel the request you had already paid for. Now it keeps running in the background and the reply is saved to the ChatGPT history, even if you leave the manga or switch to another app. While it runs, a spinner next to the ⋯ button and at the top of the history shows it is still loading, and a dot tells you when the reply has arrived. A request that fails stays in the history with Retry. Tapping the same bubble again picks up the running request or its reply instead of asking again.

## [v0.12.4] - 2026-10-04

### Changed
- **Lookups, bubbles and translations from all your devices.** With HTTP sync set up, Today's lookups, repeated words, bubbles, translations and reading timeline, and the lookup and bubble trends, include what you did on every device, not just this one. Each device sends only its own log, compressed; history from before this update goes up once.

## [v0.12.3] - 2026-10-04

### Fixed
- **Every device counts the same days, whatever time zone it is set to.** A device left on another zone (for example a tablet on China time, 12 hours from New York, which a clock without AM/PM hides) recorded reading after midnight as noon, so another device counted it as today and both broke the streak. Statistics days are now Eastern Time days on every device, wherever you read, including reading recorded before this update; each day's characters follow the device that read them. The zone can be changed in the streak settings (to a device's own zone) and syncs like the goal and reset.

## [v0.12.2] - 2026-10-03

### Added
- **See how current your other devices' reading is.** With HTTP sync set up, Statistics says when it last checked your other devices, or why it couldn't (no connection, a server error, or reading it couldn't read), and opening Statistics or returning to the app checks them at once.

### Changed
- **The same streak goal and day reset on every device.** Changing the minimum minutes or the reset hour on one device applies it on your others, so they count the same streak and the same Today.

### Fixed
- **Every device shows the same reading statistics.** Today, the streak, the history and every total now include what you read on all your devices, including books a device never downloaded or is still downloading, and books deleted on any device: deleting a finished book no longer erases its days or breaks your streak, and its statistics page shows it is no longer on the device. A device updated later picks up the whole history on its first sync, and devices still on an older version keep exchanging statistics with updated ones.
- **Reading time reaches your other devices while you read.** Your time is sent at least every 30 seconds instead of only after you stop, and the session is delivered when you leave the reader even if Android stops the app right after; an open device shows it within seconds. Reinstalling a deleted book continues that day's reading time instead of starting it again.
- **Sync reports the bookmarks it actually moved.** "Bookmarks down" now counts books whose reading position changed; a sync no longer re-downloads every book's old position, and reading on one device no longer makes your devices run full syncs at each other.

## [v0.12.1] - 2026-10-01

### Added
- **Podcast transcripts.** Episodes the server has a transcript for offer Get transcript: the original recording (not the lesson) downloads with its timed Japanese transcript. The transcript screen highlights the line being spoken and keeps it in view; tap a word to pause and look it up in your dictionaries, tap a line's time to play from there, and show the English when you want it.

### Fixed
- **Statistics days start at your reset hour, not at midnight.** Every day in your statistics now runs from the reset hour (3 a.m. by default) to the same hour the next morning: Today, the streak, the day-by-day history, heatmap, weekday and trend charts, each book's days and the readers' Today sheets. Reading just after midnight stays with the night before instead of Today starting over while the streak still said the goal was reached.
- **Sync no longer waits forever without a connection.** Tapping Sync while offline reports that there is no network right away. Self-hosted servers on networks without internet access sync again, and a running sync can be stopped from HTTP Sync settings or the Books sync dialog.
- **Reclaim space from abandoned sync downloads.** A successful sync removes partly downloaded books that no sync has resumed for a week, and Storage Cleanup lists interrupted sync downloads.
- **Faster Books screen with many translated books.** The shelf appears without waiting for translation badges, and reloads no longer re-read unchanged translation files.

## [v0.12.0] - 2026-09-30

### Added
- **Spot pre-translated books and manga.** A small translation badge appears on covers, including collapsed shelf previews, when offline translations are available.
- **HTTP sync speed and ETA.** Book uploads and downloads show MB/s and estimated time remaining for the current file in sync progress and its notification.

### Changed
- **Faster EPUB opening.** Bookshelf navigation leaves parsing to the reader, which reuses valid cached chapter information and preserves existing cover files.
- **Lighter unchanged sync checks.** Idle sync reuses unchanged reading-history checks and avoids rewriting unchanged bookmark state and pending updates.

### Fixed
- **Keep downloading with the screen off.** Manual sync runs as an Android-managed transfer. Interrupted book downloads retain their progress and resume safely when the server supports partial downloads.
- **Keep newer reading progress during sync.** A page turn made while sync is waiting is preserved, and malformed remote bookmarks are reported without overwriting them.
- **Preserve reading history across overlapping syncs.** Downloading older history no longer assigns it to the receiving device, and simultaneous reading and manga updates keep both sync checkpoints.
- **Safer saved reading state and covers.** Failed file replacements preserve existing sidecars, temporary writes stay out of synced book content, and replacement books refresh their generated covers.
- **Reliable HTTP Sync settings input.** Fast typing no longer loses characters, Sync uses the visible connection details, and changing accounts resets the previous connection’s progress cursor.
- **More reliable Anki exports.** Invalid server responses no longer appear successful; equivalent Unicode text matches existing cards, and different audio or images no longer overwrite media with the same filename.
- **Broader import and ッツ sync compatibility.** Filenames containing `#` or `?` import correctly, and large signed ッツ progress IDs survive synchronization.
- **Safer storage cleanup.** Cleanup rechecks its preview so newly selected audio and needed recovery backups are retained; unreadable playback settings no longer make audiobooks eligible for deletion.
- **Cancel backup restoration safely.** A canceled restore stops before replacing the existing library and removes its incomplete staging files.

## [v0.11.22] - 2026-09-30

### Fixed
- **Recover missing reading statistics when syncing.** Manual and background sync retry reading history that never uploaded and restore history missing on another device, even when the sync cache previously marked it complete.
- **Faster sync for existing libraries.** Routine checks request changes since the last check and reuse unchanged book records and translations. Reading history for books already on the device is handled before unrelated book downloads, and manual sync displays progress when joining a background sync.
- **Consistent streaks across devices.** Older reading gets the same optimistic credit on every device; private activity logs no longer make one device show a shorter streak than another with the same history and settings.

## [v0.11.21] - 2026-09-29

### Added
- **Choose your streak goal and when the day ends.** Statistics now has a slider for a daily reading goal from 1 to 120 minutes and a choice of reset hour, defaulting to 3 a.m. Reading after midnight can count toward the previous day, so late-night study keeps your streak going.

### Changed
- **Existing streaks are recalculated automatically.** Changing the goal or reset hour rebuilds your history using recorded reading times. Older reading whose time cannot be recovered gets optimistic credit on either possible day. Total reading time and calendar-day statistics stay unchanged.

## [v0.11.20] - 2026-09-26

### Added
- **Tune dictionary and translation cards with a live preview.** Settings → Popup Cards (also under Behavior) offers separate width, height, content scale, and font-size controls, an actual-size preview, and a full preview. Changes save automatically; Reset restores the device defaults. BOOX keeps its larger defaults, and unfolded Galaxy Fold keeps its approved sizing.

### Fixed
- **Manga respects popup preferences.** Dictionary content scale, full width, action bar, swipe dismissal, and reduced-motion scrolling now follow the shared card settings.

## [v0.11.19] - 2026-09-26

### Added
- **Control manga text enlargement.** Settings → Behavior → Manga: Enlarge Small Text lets you turn off enlargement of revealed manga text and keep its original OCR size. It defaults on and is independent of translation and dictionary popup sizes.

### Changed
- **A smaller solo manga Translate button.** Without Copy, Translate is now only about 30% larger by area than its paired version.

### Fixed
- **Larger popup fonts on BOOX and other large tablets.** Translation text, word tables, grammar, dictionary headwords, furigana, and definitions are now 60% larger on tablet windows, including BOOX display settings where the previous change left them tiny. Popup panels grow to fit; unfolded Galaxy Fold sizing stays unchanged.

## [v0.11.18] - 2026-09-26

### Changed
- **More readable UI on large tablets.** App controls, dictionary popups, translation cards, and translation history grow with the window, including their text and buttons. Phones and smaller unfolded foldable windows keep their existing sizing.
- **A smaller solo Translate button on manga bubbles.** The single button takes less space; the optional Copy and Translate pair keeps its compact layout.

### Fixed
- **Manga translation buttons stay clear of the revealed text.** Placement now accounts for text that extends beyond the detected speech bubble, including when the buttons sit below it or the page is zoomed.

## [v0.11.17] - 2026-09-24

### Added
- **Podcast lessons show what the server is doing.** Preparing a lesson takes a while, and the screen now says which step it is on — transcribing, translating, choosing vocabulary, recording the voices — with a progress bar. When updates stop, the screen falls back to a plain wait; returning offline never presents old progress as current. Needs an updated server; against an older one it looks as it did before.

### Changed
- **Podcast failures explain when an administrator is needed.** Episodes that cannot be retried now direct the administrator to resolve the problem and reset them in Book Sync, instead of offering another unsuccessful preparation attempt.

### Fixed
- **Downloaded podcast lessons stay available offline.** Retrying a failed refresh cannot damage the saved listing, and archiving a show on the server keeps its downloaded lessons and show names on your device.

## [v0.11.16] - 2026-09-24

### Added
- **More podcasts than NHK.** The Podcasts tab now also lists four Nihongo con Teppei shows — for Beginners, the original archives, Z, and 波 — with a row of chips to pick one show or see them all. Each episode says which show it is from, and an episode whose feed gives no length shows its real length once the lesson is prepared. (Needs an updated server.)

### Changed
- **No repeated today numbers in Statistics.** The totals card under the streak now shows only all-time reading time and characters; today's figures live in the Today section at the top.

## [v0.11.15] - 2026-09-23

### Added
- **A Today section at the top of Statistics.** See today's reading time and characters, how many words you looked up, pages turned, reading sessions, bubbles revealed, bubble and screenshot translations, a timeline of when you read and for how long in which book, and the words you had to look up more than once. Lookups, bubbles and the timeline count this device.
- **Trend charts with a 3-day average.** A new Trends tab in Statistics charts, per day over the last 14, 30 or 90 days: reading time, characters read, words looked up, words looked up per manga bubble, translations pressed, and translations pressed per bubble, each with a line for the 3-day rolling average. Tap a day to see its value and average.
- **A private reading log.** To power Today and Trends, the app now keeps a timestamped record of reading sessions, page turns, the words you look up, and the manga bubbles you reveal, translate or copy (with their text). It stays on this device: it is not synced and not included in Android backups.

### Changed
- **A bigger Translate button on manga bubbles.** A revealed bubble now shows only the ✨ Translate button, drawn larger so it is easier to hit. To get the compact Copy and Translate pair back, turn on Settings → Behavior → Manga: Show Copy Button.
- **More complete manga translation explanations.** The built-in bubble prompt now asks for a natural English translation, a word-by-word table with furigana and romaji without skipped words, and concise grammar notes at the end. A ChatGPT setup that already saved its prompt keeps it.

## [v0.11.14] - 2026-09-21

### Added
- **NHK learning podcasts.** A validated book-sync token unlocks Podcasts: filter news by original length, prepare a shared Japanese/English lesson with vocabulary replay, download it, and listen with seeking, playback speed and lock-screen controls. Downloads and saved lessons remain available between visits. When something fails, the screen says which step failed and why, how many attempts remain, whether the server's worker is running, and why a download or playback failed.

### Changed
- **Pre-translate with your own instructions.** The pre-translate dialog has a field for your own task description for cloud models (for example literal translations with particle notes). It replaces the built-in wording, the reply format is added automatically, and the text is remembered for the next article. Leave it empty for the default.

### Fixed
- **News headlines keep their furigana.** An article saved from the News tab now shows the headline with the readings the site provides instead of plain text.
- **Numbers no longer lie on their side in vertical reading.** Japanese news articles are saved with full-width digits, so 4, 5, 6 and years stand upright when the reader is in vertical mode.

## [v0.11.13] - 2026-09-13

### Added
- **A Statistics screen, one tap from Books.** The chart button in the Books bar (also Settings → Statistics) shows a reading streak against a daily goal you choose (5, 10, 15 or 30 minutes), total and today's reading time and characters, a 16-week reading heatmap, time by weekday, and every book with its cover. Tap a book for when you started it, last read it and finished it, your reading speed, time per page, best day and a day-by-day history. A "By device" card on both pages shows how much you read on each device (phone, tablet, …); every day is recorded per device, so two devices reading the same day add up instead of overwriting each other.
- **Reading statistics sync between devices.** HTTP sync now merges each book's per-day reading time and characters (and manga pages) across devices, so a manga read on the phone shows the same numbers on the tablet. Each device's reading is kept separately, so two devices reading the same book on the same day add up. Reading recorded before this version counts for the device it is on; if you restored the same library onto a second device before upgrading, that older history is counted on both.

### Fixed
- **Manga and books open faster.** Opening a book no longer waits more than 1.5 seconds for the HTTP sync bookmark check; on a slow connection it opens on the local bookmark and jumps to a newer remote one if it arrives later. Opening a manga also stops re-reading and rewriting its sidecar files every time, and its first page is no longer loaded twice while the system bars hide.
- **Statistics always reflect what you just read.** The Statistics page could keep showing an old total after more reading; it now reloads whenever statistics change. The EPUB reader also saves the time spent on the last page when you close or background it, and manga pages and characters no longer count while tracking is paused or when jumping with "Go to page".

## [v0.11.12] - 2026-09-12

### Added
- **Manga statistics count characters too.** The reader's Statistics sheet and Settings → Statistics show how many characters of manga text you have read, next to the pages.

## [v0.11.11] - 2026-09-12

### Added
- **A Statistics page in Settings.** See your total and today's reading time, and how long you have spent in each book and manga.

### Changed
- **Reading statistics are always on.** Every book and manga session is tracked automatically, so there is no Enable switch or Autostart option to set.

## [v0.11.10] - 2026-09-12

### Fixed
- **Manga swipes work on pages with overflowing OCR text.** Invisible text and rounded starting zoom no longer make fitted pages act like they can be panned; pinch zoom and ordinary page turns keep their existing behavior.
- **News shows current articles first.** NHK Easier and Slow Communication provide dated easy-Japanese news, undated articles no longer jump to the top after refresh, and Watanoc's 2016 archive is now off by default (re-enable it under Sources).

## [v0.11.9] - 2026-09-10

### Added
- **Sync directly from Books.** Once an HTTP sync token is saved, a cloud button starts sync and shows progress, results, and errors. Sync continues when its status dialog is closed.
- **A News tab for easy Japanese.** Browse Watanoc and MATCHA Easy Japanese in one list, add your
  own RSS feeds, and switch sources on or off. "Want to read" saves an article to a News shelf as a
  book that opens in the regular reader with tap-to-look-up, furigana and sync. "Pre-translate"
  sends the article's sentences to the model you choose (cloud or on-device), shows the sentence
  count and an estimated cost first, then stores the translations with the article and shares them
  through sync so other devices show them like any pre-translated EPUB. An incomplete rerun
  keeps existing translations until its replacement is complete. NHK NEWS WEB EASY is
  included but off by default: its new site only serves the article list inside Japan.
- **Share a link to save it as an article.** Sharing an article URL from a browser to "Save as
  article" downloads it, puts it on the News shelf and opens it in the reader.

### Fixed
- **Books uploaded from iOS sync successfully again**, including ZIP64 archives with small files.
- **Repeated syncs leave unchanged shelf metadata alone**, avoiding unnecessary uploads.
- **EPUBs with encoded filenames and nested tables of contents open correctly.** Images, styles,
  chapter links, and links to specific passages resolve to the intended content.
- **Damaged backups leave your current library intact.** Restore checks file integrity before
  replacing books or dictionaries.
- **Interrupted audiobook imports preserve the previous audio file.**
- **Anki refresh removes outdated field mappings**, and duplicate checks recover when a note
  type keeps its name but changes its ID.
- **AI settings sync correctly across timestamp formats**, including fractional seconds and time zones.
- **Reading and syncing at the same time no longer lose AI chat history entries.**
- **Update checks handle malformed versions and incompatible APKs safely.**
- **Manga pages open fully zoomed out.** Opening a book or changing pages resets zoom and pan so the next swipe can turn the page immediately.
- **Tapping a word while dictionaries are reloading no longer freezes the reader.** The lookup
  waits in the background and the popup opens when it is ready; tapping elsewhere in the
  meantime discards it.
- **Looking up damaged text shared from another app no longer crashes the app.**
- **Starting the app is no longer delayed while a finished update download is verified.**
- **Cancel, Retry and Skip can no longer discard an update that had just finished downloading.**

## [v0.11.8] - 2026-09-08

### Added
- **About now links directly to the latest release for manual downloads.** The link stays
  available even when the built-in update check or download fails.

### Fixed
- **Updates no longer stay stuck on “downloading” after a failed or missing download.**
  About shows actual progress and waiting states, with retry and cancel controls. Retrying
  safely replaces the old transfer, and manually installing an update clears its old download.

## [v0.11.7] - 2026-09-08

### Fixed
- **Rapidly tapping words no longer crashes the dictionary popup.** Closing or replacing a
  popup now discards its pending updates and nested lookups, including while reading manga.
  Simultaneous dictionary refreshes and lookups are also protected against crashes.
- **Revealing manga text no longer freezes on certain bubble sizes.**
- **Looking up text with rare kanji no longer crashes when selection ends inside a character.**
  Reader and popup selections now keep each character intact.

## [v0.11.6] - 2026-09-06

### Changed
- **Sentence mode shows furigana.** Words that carry furigana in the book now show them above the
  text in sentence mode too, half-size like the reader, and the reader's "Hide furigana" setting
  applies there as well. Sentence addresses, word taps and translations are unaffected.
- **The Simplified Chinese app now covers more screens.** The ChatGPT settings, the offline
  translation section and the manga reader's menus and dialogs were showing in English; they are
  now translated.

### Fixed
- **Your library and reading data are safer if the app is killed while saving.** Bookmarks,
  metadata, shelves, statistics and highlights are now written atomically, so a crash or a full
  disk mid-save can no longer leave an empty file that reads back as lost data.
- **Long reading sessions no longer build up memory from the lookup popup.** Each dictionary
  popup is now released when it closes instead of being kept around for the whole session.
- **A word looked up from inside an open popup no longer briefly freezes the screen.**
- **The updater will not install an update whose bytes it cannot verify.** When a download comes
  from a mirror and carries no checksum, it is rejected instead of trusted.

## [v0.11.5] - 2026-09-04

### Added
- **Sentence mode for EPUBs (experimental).** From the reader menu, read one sentence at a time
  laid out horizontally. Swipe or use the arrows to move between sentences, tap a word for the
  dictionary popup, and expand the panel underneath to see the sentence's pre-translation when
  the book has one. Your place in sentence mode is remembered separately from the reader's
  bookmark.

### Fixed
- **The continuous reader no longer gets stuck after you scroll one way and then back.** Part of a
  swipe could be measured from the corner of the screen instead of from where your finger went
  down, so the reader stopped responding to drags in the other direction. Drags are now tracked
  from where they actually begin.
- **The AI translation popup's word-by-word breakdown now fits the card.** The table used to push
  the meaning column off the side of the popup behind a sideways scroll; its columns now share the
  card's width without splitting words in half, and the card is sized like the iOS one, with the
  title bar pinned while the reply scrolls under it.
- **A new install lands on your latest reading positions after a single Sync now.** The first
  sync on a fresh device imported the books and then showed the older position stored next to
  each book; the newest position from your other devices only arrived on a later background
  pass. Sync now applies it as soon as the books exist.
- **Devices no longer re-download a book they already hold just because another platform
  hashed it differently.** A disagreement about a book's content hash while the server still
  points at the same archive is now ignored. A book that was on the device before this version
  is checked against the server's archive once (one download that installs nothing) and
  remembered from then on, and a manifest is only corrected when nothing else changed it in the
  meantime.

## [v0.11.4] - 2026-09-04

### Fixed
- **Sync no longer rejects every downloaded book on a new device.** iOS builds through 0.11.3
  published a wrongly derived content hash for each synced book, so a freshly set-up phone failed
  the "sha256 check" on every archive it downloaded and nothing synced. The archive's own sha256
  remains the integrity check; a manifest whose content hash disagrees with the verified archive
  is now corrected on the server instead of aborting the import, and a book whose cached hash
  disagrees with the server is re-hashed from disk before any replacement download. A cover the
  app generates for a synced book no longer changes that book's hash either, which had made
  some synced books re-download on every sync.

## [v0.11.3] - 2026-08-26

### Fixed
- **HTTP bookmark sync no longer depends on a new server release.** Android and iOS use the
  existing generic KV API, batch every dirty EPUB/manga position within five seconds, pull before
  opening or resuming a reader and every five seconds while active, and finish an unchanged manual
  sync with one metadata request. All participating devices must run this map-capable release;
  legacy direct-key positions are imported during upgrade but are not dual-written afterward.
  Per-install bookmark-map shards prevent concurrent devices from overwriting each other; upgraded
  installs hash existing offline books once and defer changed payload replacement until readers close.

## [v0.11.2] - 2026-08-26

### Fixed
- **HTTP Sync is now immediate for unchanged libraries and continuously protects reading positions.**
  A single exchange compares the per-user BookID→SHA and BookID→bookmark maps instead of
  polling every book. Every EPUB or manga page-position change is durably batched within
  five seconds, and a stale device cannot move a newer reading position backwards. Older
  clients fall back to the existing generic KV storage during rollout.

## [v0.11.1] - 2026-08-23

### Fixed
- **HTTP Sync now transfers EPUB books and their offline sentence translations between
  iOS and Android.** Sync now downloads remote-only EPUBs, preserves their stable sync
  identity and reading data, and shows validated pre-translated sentences in the EPUB reader.

## [v0.11.0] - 2026-08-23

### Added
- **EPUB reading is available alongside mokuro manga again.** Import one or more EPUBs,
  recursively import an EPUB folder, or open an EPUB from Android's Open-with menu, then
  use the full text reader with dictionary lookup, highlights, Appearance controls,
  Sasayaki audiobook matching, ッツ-compatible Google Drive sync, and HTTP metadata and
  reading-state sync for EPUB copies already present on each device. HTTP book-file transfer
  remains mokuro-only; existing manga translation and manga reading remain available.

## [v0.10.0] - 2026-07-30

## [v0.9.9] - 2026-07-30

## [v0.9.8] - 2026-07-21

### Added
- **E-ink Mode toggle is back**, now under Settings → Behavior. It had been unreachable
  since the Appearance screen (its old home) was hidden in the manga fork, even though
  the mode still drives the black-&-white theme and disables the page-turn animation.

### Changed
- **HTTP sync auto-push is always on once configured.** The separate "Enabled" switch is
  gone — filling in the base URL and bearer token is all it takes. The offline circuit
  breaker still applies.

### Fixed
- **Dictionary popups stay clear of text whenever a usable gap is available.** Tall or
  zoomed bubbles no longer have the 120dp minimum forced into a smaller-but-usable gap,
  vertical-writing popups follow the same rule, and oversized full-width popups are capped
  to the inset-safe viewport instead of clipping off-screen.
- **Ambiguous mokuro page-image paths no longer import an arbitrary volume.** If a fallback
  path matches images in multiple folders, import now stops instead of silently choosing the
  lexicographically first file and potentially showing the wrong page or cover.

## [v0.9.7] - 2026-07-13

### Fixed
- **Dictionary popup no longer covers the top of a very tall or zoomed-in bubble.**
  0.9.6's popup min-size change could push the popup to the side with *less* room and
  clamp it onto the top of a screen-filling bubble; it now always opens on the side
  with more room.
- **Full-width dictionary popup no longer sits under the navigation bar** on screens
  with a bottom system inset.

## [v0.9.6] - 2026-07-13

### Fixed
- **Dictionary popup no longer covers the tapped word.** For bubbles whose revealed
  OCR text renders slightly taller than mokuro's detected box, trailing characters
  (e.g. ！？) spill just past the box edge; the popup positions itself clear of the
  box, so it used to sit on top of those spilled characters. It now clears the full
  painted text of the bubble.
- **Dictionary popup no longer collapses to an invisible sliver on bubbles that fill
  the screen.** A bubble tall enough to leave no room above/below (or wide enough, for
  vertical text, to leave no room beside it) — or any bubble zoomed until it fills the
  screen — used to shrink the popup to a 1px, effectively invisible strip. The popup now
  keeps a usable minimum size.
- **Importing a manga is more reliable when page images share a filename.** A mokuro
  archive whose pages reference the same image basename across folders could bind a page
  to an arbitrary image (the match depended on unspecified filesystem ordering); the
  resolution is now deterministic.

## [v0.9.5] - 2026-06-13

### Added
- **More cloud AI providers** — alongside ChatGPT/OpenAI you can now pick Anthropic (Claude),
  Google Gemini, DeepSeek, Qwen, and Kimi (Moonshot) for chat and bubble translation. Each
  provider keeps its own API key and model list, and you can still enter a custom
  OpenAI-style model id. The AI settings screen is now labelled "Translation model".

## [v0.9.4] - 2026-06-13

### Changed
- Renamed the app to **Sui Manga Reader** (kanji: 彗漫画) with a new launcher icon. The
  application id, `.hoshi` backup format, FileProvider authority, and in-app updater asset
  naming are all unchanged, so existing installs upgrade in place and keep their data.
  Credit to the upstream Hoshi Reader projects (HuangAntimony, Manhhao) is unchanged.
- HTTP Sync now pushes bookshelf imports, shelf moves, deletes, reading progress, and
  ChatGPT prompt changes sooner, and protects bookmark/metadata conflicts with per-item
  edit revisions so stale devices are less likely to overwrite newer sync state.

## [v0.9.3] - 2026-06-04

### Added
- **Offline on-device translation** — translate manga speech bubbles fully on-device via a
  downloadable model (llama.cpp), with no API key or internet, as an alternative to ChatGPT.
  Pick a fast translate-only model or a larger model that also explains grammar/vocabulary in
  Settings → ChatGPT; the reply popup shows a live tokens/sec counter. The model downloads in the
  background (keeps going with the screen off and resumes from where it left off if interrupted).
- The installed build's version + git commit are shown in Settings (the offline-translation
  section and Advanced), so a build can be identified at a glance.

## [v0.9.2] - 2026-06-03

### Changed
- **Merged upstream Hoshi Reader v1.1.3** (HuangAntimony/Hoshi-Reader-Android, six
  upstream releases). This is a maintenance sync that rebases the manga build on top of
  upstream's reworked reader and dictionary-lookup internals. Upstream's EPUB-reader
  additions (custom themes, full-screen mode, fullscreen image viewer, EPUB folder
  import) stay hidden in this manga-only build.

### Fixed
- **Dictionary lookup is more robust** thanks to upstream's in-WebView popup rework: the
  lookup popup now survives process recreation and e-ink mode toggles, dismisses
  correctly on stylus (S Pen) taps, and no longer freezes when mining a card.
- **EPUB/Calibre CSS sanitization** keeps publisher stylesheets from crashing the
  WebView (carried in for completeness; affects the hidden EPUB path).

### Added
- Optional **AnkiDroid auto-sync after adding a card** and **Opus/Ogg word-audio**
  support, carried in from upstream.

## [v0.9.1] - 2026-05-28

### Added
- **Dictionary lookup in the ChatGPT history** (reader's overflow ⋯ menu →
  "Past ChatGPT messages"). The history is now a tappable WebView; tapping a
  Japanese word in a response looks it up against your dictionaries, with the
  same popup, highlight, and nested-lookup behaviour as the reader.
- **Manga overflow-menu toggles moved to Settings → Behavior.** "Single-tap to
  look up" and "Use Noto Sans JP font" are durable preferences, not
  per-session knobs, so they now live alongside the other reader preferences
  (volume keys, keep screen on, etc.) instead of in the reader's ⋯ menu.

### Fixed
- **OCR text size no longer depends on character count.** Two speech bubbles
  whose drawn glyphs are the same size now reveal at the same OCR text size,
  regardless of how many characters fit beside them. The previous clamp scaled
  by box width ÷ character count, which made short bubbles look much larger
  than long ones at the same artwork scale. The new boost is purely a
  function of mokuro's reported drawn-glyph height: tiny artwork is bumped up
  toward a comfortably tappable target (~30 px), artwork already at or above
  the target reveals at mokuro's reported size, and there are no thresholds.
- **Wrap-fallback no longer fights the parser.** The runtime fallback that
  switches a tall narrow bubble to multi-row wrap mode used to re-fit nowrap
  too, which grew short bubbles past their parser size and shrank long ones.
  It now leaves the parser's size alone and only promotes to wrap when wrap
  gives a meaningfully larger glyph.

## [v0.9.0] - 2026-05-26

First batch of "**Hoshi Manga**" fork changes. Hoshi Manga is a manga-focused fork of
HuangAntimony's [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android),
which is itself a recreation of [Manhhao / Hoshi-Reader](https://github.com/Manhhao/Hoshi-Reader).

### Renamed
- Package display name is now **Hoshi Manga** (kanji: 星漫画). The "Books" bottom-nav
  tab, the bookshelf top-bar title, the import dropdown, the empty-state copy, the
  About card, the update notification, and the install-permission prompts all use the
  new name. The Android applicationId stays `moe.antimony.hoshi.debug` for now so
  existing installs auto-update in place.
- Launcher icon replaced with the manga speech-bubble artwork (`星漫画` + furigana on
  a dark sky background, adaptive icon).

### Removed (UI-only — data plumbing kept)
- EPUB import is no longer surfaced in the UI: the bookshelf hides any non-mokuro
  book and the import + button only accepts mokuro `.zip` / `.cbz` bundles. Existing
  EPUBs in app storage are **not** deleted but can no longer be opened from the
  bookshelf. (Restore them by reverting to upstream HuangAntimony/Hoshi-Reader-Android.)
- Settings → Appearance and Settings → Behavior screens (font picker, line height,
  vertical-text toggle, chapter swipe distance, page-turn animation toggle, etc.)
  are EPUB-only and have been removed from the Settings menu. Their underlying
  ReaderSettings fields and DataStore keys remain to keep migration safe.
- Settings → Advanced → "Sasayaki (Audiobooks)" row hidden. Sasayaki was an
  audiobook ↔ EPUB text matcher and isn't useful in a manga-only build.
- Settings → Advanced → "ッツ Sync" (TTU Google Drive sync) row hidden — TTU sync
  targets the ttu-reader webapp, which is EPUB-only.
- `application/epub+zip` VIEW intent-filter removed from the Android manifest so the
  app no longer claims to handle `.epub` files in Open-with menus.
- Bookshelf book context-menu "Match Sasayaki" item hidden (only ever appeared for
  EPUB books, which are now filtered out).

### Added
- **Per-bubble Noto Sans JP font toggle** (overflow menu in the reader).
- **Single-tap to look up** toggle (overflow menu): on by default the reader uses the
  upstream two-tap pattern (first tap reveals so the action buttons surface, second
  tap looks up); flipping the toggle merges both into one tap for users who don't
  use the bubble action buttons.
- **Go to page…** dialog in the reader's overflow menu — jump directly to any page
  by number instead of swiping repeatedly.
- **Adaptive font-size clamp** for the OCR overlay: mokuro's per-block `font_size` is
  OCR-derived and frequently overshoots actual glyph height; the parser now caps it
  at a fit-to-box value so revealed bubbles don't grow into giant white plates over
  the artwork. The clamp is permissive (1.5× safety) for small fonts and strict (1.0×)
  for large fonts, preserving the slight-zoom feel on small text.
- **Runtime wrap-fallback** on first reveal: when mokuro mistagged a tall narrow
  bubble as horizontal (so the text was a one-line strip overflowing the bubble),
  the JS now binary-searches the largest fitting nowrap and wrap font sizes and
  switches to wrap mode if it gets a meaningfully larger glyph. Ports the algorithm
  from [Gnathonic's mokuro-reader](https://github.com/Gnathonic/mokuro-reader).
- **`WebSettings.minimumFontSize = 1`** in the manga WebView so sub-8-px clamped
  fonts actually render at their requested size instead of getting bumped to 8.
- **WebView debugging** automatically enabled on debug builds (gated by
  `BuildConfig.DEBUG`) for easier `chrome://inspect` development.
- **About → Credits card** with attribution to HuangAntimony, Manhhao, mokuro,
  Gnathonic mokuro-reader, Yomitan, hoshidicts, and AnkiDroid, plus a GPLv3 link.
- **Yomitan-style lookup context in ChatGPT history**: speech-bubble chats now save and
  display the matching dictionary entries, glossaries, frequency, pitch, and deinflection
  context captured when the bubble was sent.

### Fixed
- Bookshelf import → file picker no longer offers EPUBs; the dropdown is now just
  "Manga file" + "Manga folder".
- Bookshelf displayed strings ("Sort books", "Move selected books", "Delete N book(s)?",
  "Shows books you've started…", backup section "Books", etc.) renamed to "manga".
- ChatGPT error popup: when the error is "Set your OpenAI API key", the dialog now
  shows a "Dismiss" button + a "Settings → ChatGPT" hint instead of an unhelpful
  "Retry" button.
- HTTP Sync description text no longer claims to work for EPUBs.
- `SasayakiPlaybackEngine` `when (playbackState)` block now covers `STATE_IDLE` and
  `STATE_BUFFERING` explicitly (lint `SwitchIntDef` cleanup).
- Dictionary panel reveal-swipe no longer recomposes every fling frame: the
  `requireOffset()` read moved from composition into the `Modifier.offset {}` lambda.
- New unit test `HoshiDictsNativeApiContractTest` reflection-checks that all 8 host
  Kotlin classes the native JNI bridge constructs match the C++ `<init>` signatures,
  so a future submodule rollback that broke the dictionary import crash will fail at
  test time instead of crashing at runtime.
- Manga reader page turns and OCR lookups no longer run the expensive WebView snapshot /
  dictionary lookup path on the main thread, avoiding ANRs during rapid page turns and
  bubble lookups on large screens.

### Migration notes for users coming from upstream 0.8.x
- Existing EPUBs on disk are not deleted — they just don't appear in the bookshelf
  anymore. If you want to keep reading EPUBs, install
  [HuangAntimony/Hoshi-Reader-Android](https://github.com/HuangAntimony/Hoshi-Reader-Android)
  instead (the upstream supports both formats).
- Existing reading progress on mokuro manga is preserved.
- Reader-settings fields (selected font, line height, chapter swipe distance, etc.)
  remain in your DataStore but are no longer reachable from the UI; they'll start
  working again if you switch back to upstream.
- HTTP sync and Google Drive sync still round-trip mokuro payloads; legacy EPUB
  sync entries are ignored.

## [v0.8.2] - 2026-05-22

### Added

- Add a per-file transfer progress bar for HTTP sync: payload uploads and downloads now report byte-level progress for the file in flight, not just an overall "book N of M" count.

### Fixed

- Stop manga screen taps forcing a full e-ink refresh: the manga page no longer flashes Chromium's tap-highlight, and a tap that selects nothing no longer mutates the document.

## [v0.8.1] - 2026-05-22

### Fixed

- Fix Samsung S Pen input being dead inside the reader: the lookup popup overlay (rewritten in v0.7.4) stayed full-screen on top of the reader even with no popup shown, and silently swallowed all S Pen touches bound for the reader WebView. It is now kept out of the input path entirely until a popup is actually shown.
- Fix tapping outside the lookup popup not dismissing it: the overlay now handles the outside press directly instead of relying on it falling through to the reader, which an S Pen press does not do.

## [v0.8.0] - 2026-05-21

### Added

- Add manga reading statistics from the manga reader overflow menu, with a page-based statistics sheet for session, today, and all-time progress plus optional tracking.
- Merge upstream Hoshi Reader through v1.0.1: Simplified Chinese localization, a Reader Appearance option to blur large reader images until tapped, a Dictionaries Low Memory Usage Mode import setting, Advanced AnkiConnect settings and mining support, iOS-style reader highlights with a Highlights sheet, jump-return controls, lookup popup font CSS and scale, book title renaming from the Books long-press menu, JMnedict in recommended downloads, deinflection explanation popups, dictionary archive type detection on import, and a Sasayaki setting to reverse the reader bottom skip buttons in vertical writing mode.

### Changed

- Smooth manga page turns by caching generated page HTML and preloading adjacent page images before navigation.
- Move ChatGPT settings (OpenAI API key, model, and prompts) into the main Settings tab so the key and prompts can be edited without opening a manga.
- Promote manga screenshot translation to its own button next to the manga reader ⋯ menu once a ChatGPT API key is configured, instead of keeping it inside the overflow menu.
- Merge upstream Hoshi Reader through v1.0.1: rewrite lookup popup presentation around a shared native Android overlay, and allow Sasayaki audiobook playback speed up to 2x.

### Fixed

- Merge upstream Hoshi Reader through v1.0.1: use the selected EPUB file name as the book title when metadata has none, keep editable text-field cursors visible in dark and E-ink themes, keep continuous reader backward chapter turns landing at the previous chapter end, allow AnkiconnectAndroid's Local Audio URL as an external audio source, harden Google Drive Device Code authorization, and assorted lookup popup rendering and alignment fixes.

## [v0.7.21] - 2026-05-18

### Fixed

- Fix manga screenshot translation after zooming and panning so the image sent to ChatGPT matches the visible page region.

## [v0.7.20] - 2026-05-18

### Added

- Save manga screenshot translation crops in ChatGPT history, so past image questions show the exact screenshot sent to ChatGPT.

## [v0.7.19] - 2026-05-17

### Changed

- HTTP Sync now runs on the new v3 engine by default. v3 is the deterministic plan-then-execute redesign documented in `docs/SYNC_REDESIGN.md` / `docs/SYNC_V3_SPEC.md`. The legacy v2 reconciler stays in the binary as a per-device rollback path (`useV3Sync = false` in DataStore).

### Fixed

- Fix nine v3-engine bugs surfaced by an external review: re-import after delete no longer wipes the live book; remote-only books on first import now honor the server's shelf placement; the per-book lock is held across `ApplyRemoteBookmark` so a page turn during sync can't be overwritten by an older remote bookmark; malformed remote blobs are surfaced as errors and never overwritten by local data; cross-content-type `syncId` collisions emit an error instead of corrupting remote metadata; fresh installs now pull existing remote AI chat settings; tombstone state survives concurrent user deletes during sync; `CancellationException` is rethrown so structured concurrency works.
- Fix the v2 reconciler losing a fresh delete: deleting a synced book and then immediately hitting `Sync now` could resurrect the book on every other device because the inbound pass re-imported the still-live remote payload before the outbound pass pushed the tombstone.
- Fix bookshelf covers showing blank after an HTTP Sync download. Both engines now resolve `metadata.cover` during the sync import itself, so the cover renders without the user opening the book.
- Fix re-importing a previously deleted book getting deleted again across devices. Both engines now compare the local `importedAt` against the remote `deletedAt` and keep / push the re-imported book when its import is newer than the tombstone.

## [v0.7.18] - 2026-05-17

### Fixed

- Fix HTTP Sync not downloading newly-uploaded books from another device when the receiving device's local sync cursor was ahead of the server-stamped upload time. Manual `Sync now` now always does a full listing pass, so server-state drift can't hide new manga.

## [v0.7.17] - 2026-05-17

### Changed

- Show live HTTP Sync progress while a manual sync is running, including the current phase and book/item counters for payload checks, reading data, chat history, and local uploads.
- Sync bookshelf shelf/folder placement and deletion markers over HTTP Sync, so moved or removed manga converge on another device.

### Fixed

- Fix HTTP Sync uploads for large manga payloads by splitting `payload.zip` into 64 MiB multipart upload parts, avoiding Cloudflare's per-request body limit.
- Exclude local OpenAI, HTTP Sync, and Google Drive credentials from Android app backup.

## [v0.7.16] - 2026-05-17

### Added

- Add manga screenshot translation from the reader overflow menu: draw a crop rectangle, send the selected image to ChatGPT, and customize the synced image-translation prompt separately from the speech-bubble prompt.

### Fixed

- Fix HTTP Sync out-of-memory failures when uploading or downloading large Mokuro manga payloads by streaming `payload.zip` through temporary files instead of holding the full zip in memory.

## [v0.7.15] - 2026-05-16

### Fixed

- Keep manga pages from being covered by the Boox/Onyx top system bar by entering immersive reader mode for manga, and keep the manga page viewport inset-safe if a device keeps system bars visible.

## [v0.7.14] - 2026-05-16

### Fixed

- Hide the top system status bar while reading on Boox/Onyx devices so manga pages keep the full viewport instead of sitting under a persistent strip.

## [v0.7.13] - 2026-05-15

### Fixed

- Fix mokuro manga zoom follow-up: zoomed pages pan without turning pages, OCR bubble taps follow the visible zoomed/panned position, and floating reader controls remain visible on white page artwork.

## [v0.7.12] - 2026-05-15

### Fixed

- Fix HTTP Sync so manual sync does not advance past retryable remote book, bookmark, or ChatGPT chat items; manga ChatGPT history skipped by an older bad cursor is backfilled, Japanese-only titles get stable sync IDs, newer remote bookmarks discovered during upload are applied locally, and sync URL encoding works on Android API 28+.
- Fix mokuro manga reader gestures and chrome: two-finger pinch gestures no longer turn pages, OCR bubble hit-testing and lookup anchors stay aligned while zoomed, transparent top and bottom controls no longer create full-width input bars, and the ChatGPT bubble button sits to the right of copy.

## [v0.6.3] - 2026-05-15

### Added

- Add a Behavior setting to keep the screen awake while reading books without Sasayaki audio.
- Add iOS-style dictionary update checks for installed updatable dictionaries, including revision comparison, download/install progress, preservation of dictionary order and enabled state, and Anki single-glossary field migration when a dictionary title changes.
- Add recommended dictionary downloads for JMdict, Jiten, and Jitendex, with each dictionary downloaded individually.

### Fixed

- Keep continuous-mode reader lookup popups aligned with selected text when reader padding is applied.
- Skip low-confidence short Sasayaki subtitle cues during matching, matching iOS behavior and avoiding poor read-along alignments.

## [v0.6.2] - 2026-05-14

### Added

- Read mokuro manga alongside EPUBs: import a mokuro `.zip`/`.cbz` bundle or a mokuro output folder from the bookshelf, then read it with the page artwork plus selectable OCR text wired to dictionary lookup. Turn pages with on-screen previous/next buttons, swipes, or the volume / hardware page keys (taps are reserved for word lookup so they never move the page); right-to-left reading order, per-page resume, and an e-ink-friendly high-contrast lookup highlight.
- Manga OCR text now stays hidden until you tap a speech bubble: the first tap reveals that bubble — on a solid white plate that grows to fully contain the text, with a white halo on the glyphs, so it stays legible even over solid-black artwork — and a second tap on the revealed bubble looks the tapped word up. Holding the lookup back to a second tap keeps the dictionary popup from covering the bubble's action buttons; tapping empty artwork hides the revealed bubbles again. A revealed bubble shows a small copy button that copies its whole text. Page turns play a right-to-left slide animation by default — a forward turn slides the page off to the right and brings the next page in from the left — and a right swipe moves forward while a left swipe moves back.
- Ask ChatGPT about a manga speech bubble: a revealed bubble shows a ChatGPT button next to the copy button that sends a configurable prompt plus the bubble's OCR text to OpenAI and shows the reply in a closable popup over the page, with the reply rendered as formatted Markdown. Set the API key, model, and prompt from the manga reader's overflow (⋯) menu, which also opens a per-manga history of past ChatGPT exchanges.
- Add a reader popup Reduced Motion Scrolling option that scrolls lookup popups by a configurable percentage of the current popup height.

### Changed

- Change GitHub release updates to automatically check only, prompt before downloading, support skipping a version, and clean up installed-version APKs.
- Draw reader lookup selection marks as close underlines in E-ink mode instead of filled highlights.
- Split manga page-turn animation from E-ink Mode: Behavior now has a Disable Page-Turn Animation toggle for instant page swaps without forcing black-and-white rendering.
- Gate the GitHub-release auto-updater behind a compile-time flag (`UpdateConfig.AUTO_UPDATE_ENABLED`, off by default) and route the GitHub owner/repo through the same config. While the flag is off the periodic update check, the "Update Downloaded" install prompt, and the "Automatically Check for Updates" toggle are all dormant; flipping the flag (and pointing the owner/repo at your fork) brings the original updater back online.

### Fixed

- Fix animated mokuro page turns shrinking the outgoing page mid-slide: the page now sizes its layout boxes from the host-provided viewport in definite pixels, instead of viewport-edge insets / JS that resolve against the WebView's layout viewport — which `WebView.draw()` was snapshotting at the wrong size and centring.
- Prevent the About update section from flashing stale default status while loading saved update state, and keep update prompt actions aligned on one row.
- Reuse a warm reader root lookup popup shell so repeated reader lookups avoid rebuilding the popup WebView.
- Keep reader popup internal dictionary redirects from rendering stale entries from the previous popup result.
- Synchronize popup-to-popup selection marks with child popup display and draw E-ink popup selections as underlines.
- Keep vertical lookup selection marks and popup placement aligned to one ruby-aware selection area so furigana is not covered.
- Keep reader progress counters from refreshing ahead of paginated page turns on slow E-ink screens by waiting for the WebView page state to be ready to draw.
- Synchronize reader lookup popup visibility with the selected-word highlight on slow E-ink screens, while keeping highlighted text readable.
- Prevent reader lookup popups from briefly showing a blank white shell while opening or dismissing on slow E-ink screens.

## [v0.6.1] - 2026-05-14

### Fixed

- Replace Google Drive sync authorization with user-configured Device Code flow so Android can use the same Google Cloud project as iOS/ッツ sync.

## [v0.6.0] - 2026-05-14

### Added

- Add iOS-compatible Google Drive sync with Advanced -> Syncing settings, Google Cloud OAuth setup guidance, bookshelf long-press manual sync, reader auto import/export triggers, statistics sync options, and Sasayaki playback-position sync.

### Fixed

- Keep the reader top title centered with the progress text when only one top chrome button is visible.
- Prevent paginated reader progress from moving backward on page turns when vertical text layout reorders text nodes across columns, while still updating and restoring progress inside large text nodes.
- Prevent books from shifting text after opening at positions with Sasayaki matches, without slowing reader restore.
- Align the Advanced Backup entry with iOS by moving it into its own section with a storage icon.
- Prevent Behavior, Statistics, Sasayaki, Audio, and other settings pages from briefly rendering default switch values before saved settings load.

## [v0.5.0] - 2026-05-13

### Added

- Add iOS-compatible reader reading statistics with Advanced settings, reader Statistics sheet, optional session toggle, bottom speed/time display, and per-book `statistics.json` sidecar storage.

### Changed

- Align the reader Statistics sheet and top-left statistics toggle with iOS by removing the sheet header close row and using a timer icon while tracking.
- Stabilize reader bottom sheets so Chapters, Appearance, Statistics, and Sasayaki open as a single 70%-height panel with a top dismiss area, and hand fast internal scrolling to their content instead of jittering between detents.
- Make reader sheets denser and smooth Appearance sheet scrolling by reducing row heights across Chapters, Appearance, Statistics, and Sasayaki, tightening Appearance rows, and preventing Appearance segmented controls from truncating labels or losing selected-state contrast in E-ink mode.
- Keep the reader Chapters sheet cover header while removing the extra large Chapters title and close button, and reduce boundary scroll jank in the chapter list.

### Fixed

- Pause active reader statistics tracking while the reader is backgrounded, persist the flushed values, and resume the active session on return so background time is not counted.

## [v0.4.4] - 2026-05-13

### Added

- Focus the Dictionary tab search field when opening it and hint Japanese input to installed keyboards.
- Add an optional Behavior setting that lets volume keys seek Sasayaki playback when the current book has an audiobook loaded.
- Add an Appearance switch for System theme to use Sepia as the light reader theme, matching iOS.

### Fixed

- Show clear AnkiDroid setup errors when fetching decks and note types fails, distinguish missing AnkiDroid from denied access, and offer a shortcut to app settings after permission denial.
- Keep reader popup appearance changes from rebuilding the open reader WebView, preserving continuous-mode scroll progress updates.

## [v0.4.3] - 2026-05-12

### Added

- Add an iOS-style reader focus mode that hides reader chrome and the Android status bar while keeping the reading layout stable.

### Changed

- Move the reader Sasayaki play/pause shortcut to the top-right chrome and let its visible state reserve top reader space like iOS.
- Turn on Sasayaki, the reader Sasayaki toggle, auto-scroll, and lookup auto-pause by default, and expose the reader Sasayaki toggle from Appearance settings.
- Add Sasayaki reader skip controls that can show bottom rewind/fast-forward buttons and choose whether all Sasayaki skip actions jump by cue or by 5, 10, 15, or 30 seconds.

## [v0.4.2] - 2026-05-12

### Fixed

- Keep the Dictionary tab search cursor visible in dark theme. #54
- Refresh Dictionary tab results and open reader lookup popups immediately when the app or reader theme changes. #55
- Keep the reader text area aligned with iOS when hiding the title or moving progress to the bottom, avoiding unused top space and progress text overlapping the book text.
- Shrink the reader bottom buttons and menu, keeping the reader text area and bottom menu aligned to the compact controls so the bottom progress text is not covered.
- Apply saved reader text layout settings such as Vertical Padding to already-open reader WebViews instead of leaving the text rendered with stale defaults.
- Make Continuous reader padding affect each visible viewport: Horizontal Padding in vertical writing and Vertical Padding in horizontal writing. #52
- Keep the Appearance Layout Mode control wide enough to show the Continuous label without truncation.

## [v0.4.1] - 2026-05-12

### Fixed

- Open dictionary definition web links in Android's external default browser, matching iOS popup behavior.
- Update the paginated reader's top progress counter on every page turn when the next page begins exactly at a text boundary.
- Let pitch dictionaries whose content banks have bad ZIP CRC metadata import successfully when their `index.json` is readable.

## [v0.4.0] - 2026-05-11

### Added

- Add iOS-style bookshelf management with custom shelves, a Reading shelf toggle, shelf previews, toolbar action grouping, single-book and batch moves, batch deletion, and Mark Read.
- Add iOS-compatible Books and Dictionaries backup restore in Advanced -> Backup using `.hoshi` archives.
- Add GitHub release update checks with automatic APK downloads, mirror fallbacks, Settings -> About manual checks, update-ready startup prompts, and Android package-installer handoff.
- Add a GitHub repository link to Settings -> About for starring this app's project.
- Add a Settings -> About storage cleanup tool that scans app-private leftovers by category and asks for confirmation before deleting them.
- Add e-ink-friendly blocking progress overlays for EPUB, dictionary, font, Sasayaki audio, local audio database, and backup file tasks, including current archive names during bulk dictionary imports.
- Let Books import multiple EPUB files in one picker session, with batch progress and automatic return to the bookshelf when finished.

### Changed

- Refresh the Android launcher icon with the iOS Hoshi artwork, circular-mask padding, and no bundled generated PNG assets.

### Fixed

- Show concrete Java crash stack traces in Settings -> Diagnostics after Hoshi restarts from an uncaught exception.
- Prevent reader lookup popups from crashing when the popup is taller than the available screen area.
- Make dictionary imports safer by staging data before committing it and skipping already-installed dictionary archives whose title and type already match an installed dictionary.
- Release persisted external Sasayaki audio permissions when deleting a book.

## [v0.3.4] - 2026-05-10

### Added

- Let selected or shared text from Android Translate and Share actions open directly in Hoshi's lookup popup.
- Add AnkiDroid duplicate checking settings for collection, deck, or deck-root scope and optional checks across all note models. #49

### Fixed

- Keep reader lookup popups responsive after configuring AnkiDroid by checking duplicate status asynchronously.
- Export Sasayaki sentence audio for Anki cards through Media3 Transformer, improving compatibility with `.m4b` audiobooks that Android's legacy extractor cannot parse.
- Export Sasayaki sentence audio for AnkiDroid as playable ADTS AAC, avoiding broken AAC-in-MP4 sentence clips and misleading `.mp3` filenames.

## [v0.3.3] - 2026-05-09

### Added

- Add Hoshi to Android's selected-text context menu so text selected in other apps opens a lookup popup over the current app.

## [v0.3.2] - 2026-05-08

### Added

- Add a Dictionary setting to stop lookup scanning at non-Japanese text, matching the latest iOS selection behavior.

### Changed

- Replace the old auto-collapse dictionary toggle with iOS-style Expand All, Collapse All, and Custom dictionary collapse modes.
- Match iOS Sasayaki subtitle matching by considering cue length in the search window and allowing a wider configurable matching window.

### Fixed

- Speed up paginated reader page turns by caching chapter page bounds after layout, triggering swipe page turns during quick drags or short fast flicks, updating visible progress from memory immediately, debouncing bookmark saves until page turning is idle, flushing pending page-turn saves before closing or backgrounding the reader, skipping no-op selection bridge calls, and avoiding bookshelf refresh invalidations while the reader is open.
- Speed up lookup popup rendering by fetching dictionary entries in small batches instead of one at a time.
- Keep lookup popups scrolled to the top after cross-reference redirects finish rendering.
- Let dictionary section headers expand and collapse without triggering a lookup or dismissing the popup.
- Preserve `em` sizing for structured glossary images after their natural dimensions load.

## [v0.3.1] - 2026-05-06

### Changed

- Raise the reader Appearance maximum font size to 60 for larger text. #46
- Move Sasayaki audiobook playback and dictionary word audio onto Media3 ExoPlayer for more consistent playback, seeking, speed control, and system media integration.

### Fixed

- Make paginated reader swipes match iOS text orientation: horizontal text advances on left swipe, while vertical text continues to advance on right swipe.
- Keep Sasayaki previous/next cue controls available from Android system media controls, and make paused cue seeks reveal the correct text without flickering back to the old highlight.
- Make dictionary word audio respect the Background Audio setting, so Interrupt can hand audio focus back afterward while Lower Volume uses Android's best-effort ducking request and Keep Volume keeps background audio playing.
- Let local audio `android.db` imports appear in stricter vendor Android file pickers while still rejecting non-database files after selection.

## [v0.3.0] - 2026-05-05

### Added

- Add the iOS-style reader continuous scroll mode with an Appearance layout toggle and chapter boundary swipe distance control.
- Add AnkiDroid mining from dictionary lookup results, including Lapis field defaults, iOS-compatible handlebars, duplicate checks, tags, and media export support.

### Fixed

- Keep dictionary popup entries readable when Android is in system night mode but Hoshi is using the light app theme.
- Make dictionary management reordering use an explicit drag handle and require tapping the revealed trash button after a left swipe, reducing accidental dictionary deletion.
- Keep repeated dictionary reordering aligned with the row being dragged when several dictionaries are installed, and prevent the release animation from snapping back before settling.
- Match the bookshelf cover loading placeholder to the shelf background, preventing white cover flashes when returning to Books from the bottom tab bar in dark mode.
- Wait for saved reader appearance settings and the first bookshelf load before drawing the app shell, avoiding light-theme empty-library flashes during dark-theme cold starts.
- Let the Android launch screen follow the system light or dark mode before the app UI is ready.
- Match the reader loading screen to the active reader background, preventing a white flash when opening books in dark mode.
- Keep the bookshelf visible while opening an existing book, preventing a brief loading-spinner flash before the reader appears.
- Refresh Settings detail controls immediately after toggles or option changes, and remove Navigation3 fade transitions so page switches are e-ink friendly.
- Keep external EPUB opens and Sasayaki media-control returns in the existing Hoshi task, and ignore duplicate EPUB import requests while an import is already running.

## [v0.2.1] - 2026-05-03

### Added

- Add Android system media controls for Sasayaki audiobook playback, including the current book cover, so play/pause, previous/next cue, and seeking can be controlled from the media controls area while reading.

### Fixed

- Keep the paged reader snapped to full pages while selecting text, so Android WebView selection handles no longer leave vertical text split between page offsets. #43
- Keep Sasayaki cue highlighting aligned after compatibility ideographs such as `猪`, so subsequent audiobook cues no longer drift by one character.
- Keep the reader open when returning from Android system media controls during Sasayaki audiobook playback, preventing overlapping audio from a second app entry.
- Keep the screen awake during Sasayaki audiobook playback only when Auto-Scroll is enabled, matching iOS and restoring normal sleep behavior when playback pauses or Auto-Scroll is off.
- Keep reader Appearance and Sasayaki sheets fixed at half height so their internal settings lists scroll without fighting bottom-sheet expansion gestures, while preserving drag-handle swipe-down dismissal and matching the Appearance handle background to the settings page. #42

## [v0.2.0] - 2026-05-03

### Added

- Add Sasayaki audiobook read-along support, including SRT matching, cue highlighting, audiobook playback controls, delay and speed adjustment, auto-scroll, and saved per-book playback state.
- Add Sasayaki controls in lookup popups and reader settings for replaying or continuing from the selected cue, pausing playback during lookup, and choosing whether audiobooks stay linked as external files or are copied into app storage.
- Add an Appearance option to invert Sepia reader pages in system dark mode.
- Add fixed Page Up/Page Down reader paging and a Settings -> Behavior page for optional volume-key paging with reversible direction.
- Add lookup popup link redirects with back/forward history, optional popup action bar controls, and a Compact Pitch Accents dictionary setting.

### Fixed

- Reject mismatched import files before reading them, so EPUB, Sasayaki SRT, Sasayaki audiobook, local audio database, dictionary, and reader font imports only accept their supported file extensions.
- Use the same compact Settings detail header for Dictionaries, Appearance, and Advanced so subpage content starts directly below a single top bar.
- Prevent dictionary lookups from starting when tapping links, ruby text, or popup cross-reference links, and align reader WebView text sizing with iOS.
- Keep reader progress and page turns in sync after tapping EPUB internal chapter links from the in-book table of contents. #39
- Keep lookup popup text, tags, and controls readable when E-ink Mode and Dark theme are both enabled. #37
- Let long Dictionary tab lookup results scroll normally after search. #40
- Keep Dictionary tab cross-reference links responsive after repeated redirects and fast when swiping back to prior results. #41

## [v0.1.6] - 2026-05-02

### Added

- Add a Settings -> Diagnostics page that shows Android process exit diagnostics, saves them as a `.txt` file, and shares them as text for issue reports.

### Fixed

- Reduce excess top spacing in Books, Settings, and the Advanced settings header so those screens use more visible space near the status bar. #36
- Make Android system Back return from Settings -> Diagnostics to Settings instead of closing the app.
- Render lookup popups in e-ink mode with high-contrast square black/white styling for dictionary tags, frequency labels, and popup controls.
- Fix Dictionary tab lookup results rendering blank after search in v0.1.5 by loading popup CSS and JavaScript from the shared WebView bridge regardless of the result page base URL. #33
- Render SVG dictionary media in lookup popups, restoring icons embedded in structured dictionary definitions. #35
- Fix a crash when opening `また、同じ夢を見ていた.epub` by normalizing EPUB-private CSS before Android WebView renders reader chapters. #34

## [v0.1.5] - 2026-05-02

### Added

- Add an Appearance e-ink mode that maps app chrome, reader surfaces, selected controls, and progress indicators to pure black/white colors for e-ink displays.

### Fixed

- Improve reader sheet contrast for e-ink displays: Chapters is opaque, Chapters and Appearance no longer dim the page behind them, and both use a visible top outline boundary.
- Restore readable selected Appearance segmented controls and their Material selected check indicator in e-ink light/dark reader settings.
- Keep dictionary imports from dimming the Dictionaries page while the import spinner is shown.
- Remove the outline from the reader bottom Back/Menu buttons in light and dark themes.
- Reduce extra top and bottom spacing in the reader so page content uses more of the visible reading area. #29
- Prevent the reader from briefly flashing the start of a chapter before restoring the saved reading position. #30
- Delay lookup popup display until its first rendered entry is ready, avoiding a blank white popup flash on slow-refresh e-ink screens.
- Speed up dictionary results and lookup popups by serving shared popup assets from the WebView bridge and fetching entries lazily instead of embedding every entry in the initial HTML.
- Reflow reader pages after device orientation changes so the chapter is rendered for the new screen ratio. #31

## [v0.1.4] - 2026-05-01

### Changed

- Redesign the Books, Dictionary, and Settings shell with Material 3 adaptive navigation, responsive bookshelf sizing, and constrained large-screen settings layouts.
- Tighten the Books screen chrome by reducing book title weight, compacting shelf and row spacing, matching the phone bottom navigation surface to the page background with a divider, disabling bookshelf overscroll stretch, and smoothing bookshelf scrolling by caching scaled cover thumbnails and loading reading progress outside each grid item.
- Reduce decorative shadows, elevation, transparency, and reader fade animation across the main shell, dictionary search/popup, reader chrome, and settings groups for lower-power e-ink devices, while keeping low-cost outline borders for visible control boundaries.
- Use full-width Material-style dividers between Settings entries instead of iOS-style inset separators.
- Remove the duplicate large-screen navigation rail inset so tablet and landscape layouts do not waste extra blank space beside the left navigation rail.
- Align the Books shelf content to the start of the large-screen content area instead of centering the constrained grid with a wide empty gutter.

### Fixed

- Fix EPUBs with XHTML self-closing script tags rendering blank in the reader by loading chapter XHTML directly before injecting reader assets, matching iOS image sizing, and skipping blank pages produced by malformed short/image chapters. #24
- Clear reader and nested popup word highlights when dismissing lookup popups, so tapping the same word again opens a fresh popup instead of only clearing stale highlight state. #25
- Replace iOS-only reader font presets with Android Japanese Mincho and Gothic system font presets so switching fonts changes reader rendering. #26
- Keep the reader open when the device display orientation changes, instead of returning to the bookshelf. #27
- Import large local audio databases in the background with progress, require deleting the existing `android.db` before importing another one, and explain the extra free-space requirement for the copied database. #28

## [v0.1.2] - 2026-04-30

### Fixed

- Preserve embedded cover image ratios for Calibre SVG cover wrappers instead of stretching the cover image. #4
- Make Android system Back return from Settings -> Appearance to Settings instead of closing the app. #21
- Let EPUB, dictionary, font, and local audio database imports show Android providers that appear under "Browse files in other apps".
- Make dictionary popup swipe-to-dismiss default on with a lower threshold range, tolerate natural diagonal horizontal swipes, and apply Appearance changes immediately inside an open reader.

## [v0.1.1] - 2026-04-30

### Fixed

- Fix the Settings `Report an Issue` link so it opens the Android issue tracker. #2
- Fix dark-mode readability across the app, reader, and settings surfaces. #1
- Fix release APK EPUB import and reader startup failures.
- Keep the Background Audio segmented control evenly sized when labels wrap. #3
- Disable the Android stretch effect when dragging past the edge of the reader or dictionary popups.

## [v0.1.0] - 2026-04-28

### Added

- Add EPUB import through Android DocumentsUI with multi-book bookshelf storage.
- Add bookshelf covers, title metadata, recent/title sorting, duplicate import handling, progress display, and single-book deletion.
- Add the reader with saved position restore, page and chapter navigation, vertical Japanese text support, cover/image page handling, and reader chrome.
- Add reader appearance controls for theme, text orientation, font size, spacing, line height, furigana visibility, progress/title display, popup sizing, and imported reader fonts.
- Add the reader Chapters sheet for table-of-contents navigation and full-book progress.
- Add text selection in the reader with dictionary lookup popup positioning and selection highlighting.
- Add Yomitan dictionary import and management for term, frequency, and pitch dictionaries.
- Add the Dictionary tab search experience with iOS-style result rendering, nested lookup popups, dictionary ordering, enable/disable, and swipe delete.
- Add dictionary settings for default tab behavior, lookup limits, scan length, dictionary collapse, compact glossaries, expression tags, harmonic frequency, pitch deduplication, and custom CSS.
- Add local and remote word audio playback from dictionary result audio buttons.

### Changed

- Align Books, Dictionary, Settings, reader chrome, Appearance, dictionary management, and lookup popups with the iOS user-visible behavior.
- Use Material icons and compact iOS-style controls across the main shell, search chrome, reader menu, and settings pages.

### Fixed

- Restore saved reader progress without briefly flashing the beginning of the chapter.
- Keep lookup popups correctly positioned below the top system area.
- Keep reader and dictionary popup interactions consistent for menus, nested lookups, scrolling, and tap-outside dismissal.
- Preserve dictionary result scroll position when opening nested lookups.
- Let long dictionary popup content scroll consistently.
- Keep popup backgrounds and dictionary text readable in light and dark themes.
- Apply reader popup sizing and swipe-dismiss settings consistently in both Reader and Dictionary flows.
- Improve reader and bookshelf chrome spacing.
- Polish popup audio button alignment and pressed feedback.
