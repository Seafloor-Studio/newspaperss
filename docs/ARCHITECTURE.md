# newspaperss: architecture

How the code is built. What the app does, and why, is in
[DESIGN.md](DESIGN.md); this doc doesn't repeat the rules it describes
(how the planner picks, what counts as delivered). Paths are relative to
`app/src/main/java/com/app/newspaperss/` (`app/…`) and
`core/src/main/kotlin/com/app/newspaperss/core/` (`core/…`).

## Modules

Two Gradle modules (`settings.gradle.kts`), and a third, `:epubsink`, a
test-only app the device tests hand an edition to:

- **`:core`** is plain Kotlin on the JVM. It knows nothing about Android,
  Room or WorkManager: it takes values in and gives values back, so it's
  tested with plain JUnit.
- **`:app`** is the Android app. It stores things, runs things in the
  background, draws the screens and calls into `:core`.

```mermaid
flowchart TB
    subgraph app[":app (Android)"]
        ui["ui/: Compose screens + ViewModels"]
        work["work/: WorkManager workers, EditionScheduler,<br/>Connectivity (Today's online state)"]
        edition["edition/: EditionRun, EditionBuilder,<br/>ExtractorContentProvider, CoverRenderer"]
        data["data/: Room database, repositories, FeedSync"]
        delivery["delivery/: share, folder, sent callback"]
        settings["settings/: SettingsStore (DataStore)"]
        notify["notify/: Notifier"]
        listen["listen/: ListenPlayer, ListenService"]
        container["AppContainer"]
    end
    subgraph core[":core (JVM, no Android)"]
        feed["feed/: FeedParser, FeedFinder, OPML, imports"]
        plan["edition/: EditionPlanner, titles, schedule, Reflection"]
        extract["extract/: ArticleExtractor, PageExtractor, HtmlCleaner"]
        images["images/: ImageRules, ImageBudget,<br/>ArticleImages, ImageAllowance"]
        epub["epub/: EpubWriter, ArticleBody"]
        lists["lists/: curated-list scrapers"]
        ttrss["ttrss/: TtrssClient"]
        listenScript["listen/: ListenScript, Sentences"]
        net["net/: HttpClient (OkHttp), Urls"]
    end
    container --> ui & work & edition & data & delivery & settings & notify & listen
    ui --> data & settings
    work --> edition & data
    edition --> data & delivery & notify & plan & extract & images & epub
    listen --> data & listenScript
    data --> feed & lists & ttrss & net
    extract & feed & lists & ttrss --> net
```

`:core` gets its libraries from `core/build.gradle.kts`: jsoup,
Readability4J, kotlinx.serialization and OkHttp. The two things `:core`
can't do without Android are passed in as interfaces:

- `ImageEncoder` (`core/images/ImageRules.kt`), implemented by
  `app/edition/AndroidImageEncoder.kt` with Android's bitmap decoder.
- The cover, a `(CoverInfo) -> EpubImage?` function given to
  `EditionBuilder`, drawn on an Android `Canvas` by
  `app/edition/CoverRenderer.kt`.

## Wiring

- **`AppContainer`** (`app/AppContainer.kt`) builds one of each service for
  the app's lifetime, by hand: no Hilt or Dagger. Its constructor takes what tests swap: the
  HTTP client, database, cipher, worker-enqueuing functions and Listen's
  voice and service binding. Its `appScope` runs work nobody waits on,
  and logs a failure there rather than crashing.
- **`NewspaperssApp`** (`app/NewspaperssApp.kt`) creates the container,
  settles where the feeds live (`settleFeedsFrom`), resumes a feed move
  left part way, creates the notification channels, schedules the 12-hour
  sync and arms the edition timer.
- Everything else reaches services through `context.container`
  (`app/NewspaperssApp.kt`): workers, receivers, the listening service and
  the small activities.
- **Screens** are Jetpack Compose in one activity, `MainActivity`, with
  Navigation Compose. Each ViewModel is created with
  `viewModel { … }`, given the services it needs from the container, and
  exposes `StateFlow`s built from Room `Flow`s.

Entry points from outside the app (`app/src/main/AndroidManifest.xml`):

| Entry point | What it does |
|---|---|
| `MainActivity` | The app. |
| `ShareActivity` | Share target: asks Save, Subscribe or Both, hands the choice to `SharedLinks` in the app scope, and closes. |
| `OpenEditionActivity` | The notification's **Read** (Boox): opens the EPUB and marks it sent. |
| `SendEditionActivity` | The notification's **Send** with email to a Kindle: opens the mail app and marks it sent. |
| `EditionSentReceiver` | The share sheet reports which app was picked: marks the edition sent. |
| `ClockChangeReceiver` | Time or time zone changed: re-arms the edition timer. |
| `FileProvider` | Hands EPUB files to other apps by `content://` URI. |
| `ListenService` | Keeps an edition playing aloud with the screen off; Android's media controls talk to it. |
| `StopPodcastReceiver` | The "Making the audio" notification's **Stop**: stops making audio, keeping what's made. |

## Making an edition

One build runs in `EditionWorker` (`app/work/EditionWorker.kt`), which
calls `EditionRun.run` (`app/edition/EditionRun.kt`): sync, build, deliver,
notify.

```mermaid
sequenceDiagram
    participant W as EditionWorker
    participant R as EditionRun
    participant S as FeedSync
    participant B as EditionBuilder
    participant P as EditionPlanner
    participant C as ExtractorContentProvider
    participant E as EpubWriter
    participant DB as Room
    W->>R: run(scheduled, dueAt)
    R->>S: syncAll()
    S->>DB: insert new articles, expire old ones
    R->>B: build(settings, dueAt)
    B->>DB: fail BUILDING leftovers, release unsent READY editions
    B->>DB: insert edition (BUILDING), read candidates
    B->>P: order(candidates)
    B->>P: fill(ordered, rules, fetch)
    loop each candidate, until the budget is met
        P->>C: contentFor(article)
        C->>C: ArticleExtractor.extract, download images
    end
    B->>B: ImageBudget.fit in reading order, draw the cover
    B->>E: write(EditionDoc) to editions/
    B->>DB: one transaction: edition_articles, IN_EDITION, READY
    R->>R: deliver (folder) or notify (ready)
```

The steps, with where they live:

1. **Sync.** `FeedSync.syncAll` (`app/data/FeedSync.kt`) fetches every
   unpaused source except the reading list, four at a time. Feeds go
   through `FeedParser`, tt-rss through `TtrssClient`, curated lists
   through `CuratedLists`; once a day a tt-rss sync also asks for the
   account's whole feed list (`listTtrssFeeds`) to name its
   publications. Each new article keeps the audio file its feed attached,
   and `EpisodeDetector` (`core/episodes`) judges it beside the rest of its
   feed: an article, an episode's notes or transcript, or the audio version
   of another post. Nothing reads that yet. It then
   expires old waiting articles, forgets delivered links after a year and
   drops old feed text.
2. **Start.** `EditionBuilder.build` (`app/edition/EditionBuilder.kt`)
   marks any edition left `BUILDING` by a dead process as failed, and
   releases editions still `READY` (never sent) so their articles go back.
   It then inserts the new edition as `BUILDING` and reads the candidates
   (`ArticleDao.buildCandidates`, without the feed text), dropping left-out publications' unless starred.
3. **Order.** `EditionPlanner.order` (`core/edition/EditionPlanner.kt`)
   sorts candidates: stars first, then by turns across publications: a
   feed added here is one, and each of a tt-rss account's feeds is one. A
   publication's own cap replaces the edition's.
4. **Fill.** `EditionPlanner.fill` walks that order, fetching one article
   at a time through a callback, and stops when the time budget is met.
   Fetching inside the loop is what keeps a big pool cheap: articles
   after the budget are never fetched.
5. **Extract.** `ExtractorContentProvider.contentFor`
   (`app/edition/ExtractorContentProvider.kt`) runs `ArticleExtractor`
   (`core/extract/`), then downloads the images, four at a time, drawing
   on an `ImageAllowance` so images that can't fit aren't downloaded.
   Decoding is one at a time (a mutex) to bound memory. Which text to use
   is chosen per publication (`TextChoices` in `EditionBuilder`), below.
6. **Fit and write.** Articles are put in reading order (sources in list
   order, tt-rss last as on Sources, each feed's articles together), `ImageBudget.fit` settles the final image set,
   `CoverRenderer` draws the cover, and `EpubWriter` (`core/epub/`) writes
   the book to `files/editions/`.
   An article's HTML is cleaned twice on purpose: `HtmlCleaner` when it's
   extracted, and `ArticleBody` again as the book is written, since the
   writer can't assume what it's given is safe XHTML.
7. **Commit.** One Room transaction writes `edition_articles`, sets the
   articles to `IN_EDITION` and the edition to `READY`. Until then no
   article has changed state, so a failure leaves them all for next time.
   (The one exception: a paid post its publication skips becomes
   `EXPIRED` as soon as its fetch finds it, and stays so.)
8. **Deliver.** With folder delivery, `EditionRun` copies the file
   (`FolderDelivery`, through the Storage Access Framework) and marks it
   delivered. Otherwise a timed run posts the "ready" notification.
   Then, in debug builds, `AudioLengths` times the audio Listen may play in
   an article's place (an article's own, and the reading paired with one)
   from the first bytes of each file (`core/episodes/AudioLength.kt`), for
   at most 30 seconds, so the paper never waits for it.

Failures inside a build mark the edition `FAILED` with a reason the
reader can read; an exception never escapes as a crash
(`EditionBuilder.fail`, `EditionWorker.doWork`).

### Choosing an article's text

The rules are in DESIGN.md; the evidence and its arithmetic are in
`core/extract/FullTextCheck.kt`, recorded by `SourceRepository.recordFullText`.

```mermaid
flowchart TD
    A[Article in plan order] --> B{Reader chose a mode for its publication?}
    B -- yes --> M[Use it]
    B -- no --> C{Long item, publication due a check,<br/>fewer than 5 checks this edition?}
    C -- yes --> P[Read the page and compare]
    P --> E[Evidence for its publication]
    P --> T{Teaser?}
    T -- yes --> PG[Page text]
    T -- no --> FT[Feed text]
    C -- no --> L[The publication's learned mode,<br/>short items still read the page]
    E --> S[Three days the same way settles the publication]
```

## Delivery and what follows

Articles are only used up in `EditionRepository`'s private `deliver`
(`app/data/EditionRepository.kt`). Every delivery route ends there:

```mermaid
flowchart LR
    folder["EditionRun: folder copy succeeded"] --> md
    share["EditionSentReceiver: app picked in share sheet"] --> ms
    open["OpenEditionActivity / Read button (Boox)"] --> ms
    email["SendEditionActivity / Send button: mail app opened"] --> me
    me["markEmailedToKindle: as markSent"] --> d
    sent["Mark as sent (Today, Edition)"] --> ms
    ms["markSent: READY, or released as not sent while no build runs"] --> d
    md["markDelivered: only if still READY"] --> d
    d["deliver (one transaction)"]
    d --> arts["articles DELIVERED, stars cleared"]
    d --> urls["delivered_urls remembered"]
    d --> copies["copies in other sources used up"]
    d --> first["first delivery only: dismiss the ready notification"]
    d --> ttrss["TtrssMarkReadWorker, if it has tt-rss articles"]
```

- **Send** is `EditionIntents.send` (`app/delivery/EditionIntents.kt`).
  Usually it's the share sheet, a chooser intent with a callback
  (`EditionSentReceiver`). The callback also grants the chosen app read
  access to the file until reboot, because Send to Kindle reads it after
  its screen closes.
- **Email to a Kindle** aims an email intent at the chosen mail app
  (`MailApps` lists them; the manifest's `<queries>` make them visible).
  With no chooser to report back, launching it is what marks the edition
  sent: the screen's ViewModel does it in the app, and from the
  notification a small activity (`SendEditionActivity`) does, since a
  receiver can't start an activity from a notification. If the app is
  gone, or none was chosen, it's the share sheet with the same email.
- **Finishing** isn't a delivery and stores nothing: `finishOf`
  (`app/data/Entities.kt`) works out from a `READY` edition's articles
  whether none is still waiting, and so whether it says "Read" or
  "Skipped". `EditionRepository.observeAllWithFinished` gives Today the
  editions and how the ready ones finished from one query, so the two
  never disagree; the edition's page works it out from the contents it
  already has, and `AppContainer.dismissFinished` takes the Ready
  notification down. A row whose article is gone keeps an edition from
  finishing.
- **Sending** (`sendOut`, `app/data/ArticleMarks.kt`) marks sent only the
  articles still waiting: one already used up (read or heard on the
  phone) and a skipped one keep their rows as they are.
- **`markNotSent`** is the reverse: it puts the articles the send marked
  (`ending` `SENT`) back in the edition, forgets their delivered links and
  asks tt-rss to mark them unread.
- **Undo of a mark** (`EditionRepository.undoMark`) writes the article's
  row back from the copy `tapMark` took before the tap, in one
  transaction, and only while the edition is `READY` and the row is as the
  tap left it.
- **`KindleSends`** (`app/delivery/KindleSends.kt`) remembers recent sends
  to a Kindle, by the Kindle app or by email, in memory only, for the "can
  take a few minutes" note.

## Listening

Reading an edition aloud (`app/listen/`, `core/listen/`). The book is the
source: what's read is what the e-reader shows.

```mermaid
flowchart LR
    epub["Edition's EPUB"] --> book["ListenBook: a page at a time"]
    book --> script["ListenScript.parse: blocks, sentences"]
    script --> player["ListenPlayer"]
    player -->|"a line, and the next"| speaker["Speaker (the chain below)"]
    speaker -->|"started, done"| player
    player --> state["state: StateFlow"]
    state --> screen["ArticlePreviewScreen, PlayerDock, ListenButton"]
    state --> session["SessionPlayer (Media3) in ListenService"]
    session -->|"lock screen, headphones"| player
    player --> progress["ListenProgress (SharedPreferences)"]
    state -->|"each line"| places["ReadingPlaces (SharedPreferences)"]
    places --> screen
```

The `Speaker` the player holds is a chain, each handing on what isn't its
own (the first two in debug builds only; a release build starts at
`PodcastSpeaker`):

```mermaid
flowchart LR
    rs["ReadingSpeaker: an article's recording"] --> cs["ClipSpeaker: what's said around a recording, in the natural voice"]
    cs --> ps["PodcastSpeaker: an article made in the natural voice"]
    ps --> ss["SystemSpeaker: the phone's voice"]
```

- **`ListenScript`** (`core/listen/`) reads a book page into blocks (title,
  paragraphs, quotes, list items, tables, pictures) and splits them into
  lines: one sentence each (`Sentences`), or a picture's one-line
  description. A line is what ↶ goes back to and what the screen tints.
  Each block also holds what's shown: its text with bold, links and the
  like, a list item's number, and furniture that's never said (the
  byline's date, a footnote's marker, the "Next" line). Each sentence
  knows where it's shown, so one walk of the page serves both the eye
  and the voice. `PlatformCorpusTest` checks every word of each corpus
  page is held, in order.
- **`ListenPlayer`** is the one player, in `AppContainer`, made on first
  use. It gives the voice the line being read and the next, so there's no
  gap, and moves the position when a line starts. Each line's id carries a
  generation number, bumped by every pause and jump, so a late callback
  from the voice can't move it. Pages are read from the book when they're
  reached. Its speed is Settings' `listenSpeed`: it follows the store and
  saves changes made from its own controls there.
- **`Speaker`** is the voice. `SystemSpeaker` wraps Android's
  `TextToSpeech`; tests use a fake. Kokoro can't keep up live on a phone,
  so it makes audio ahead of time (below). The code calls that audio a
  podcast (`Podcasts`, `PodcastStore`, `ListenVoice.PODCAST`); the app
  says "audio" and "a natural voice", and stored keys keep the old name.
- **`PodcastSpeaker`** is the `Speaker` the player gets. When an article
  starts, it picks its voice: the podcast if that article is made and
  Kokoro is in use, else `SystemSpeaker`; the choice holds while the article
  plays on, and one in the phone's voice is chosen again at the next play
  or jump. A podcast plays through `Media3Audio`: an article's pieces as
  one list for a Media3 player, so they run on unbroken. From the player's
  piece and position, the speaker reports each line's start by the times
  kept with each piece, so the player tints and saves sentences the same way. Line ids
  (`LineId`) carry the edition, page and line, and the page's line count:
  a podcast made from other lines isn't used. Its `voice` is the name the
  player shows, and `instead` why an article of an edition with a
  podcast plays in the phone's voice.
- **`ArticleViewModel`** is what the article view reads about its edition:
  its contents, the edition, and what Listen would do with each page (for
  the banners). Marking an article finished and forgetting its place is
  `AppContainer.finished`, for the page's Next and for Listen alike.
- **`Readings`** finds an edition's recordings when its book is opened;
  what it finds is an `EditionReadings` the `ListenBook` carries. Listen's
  own `Readings` also keeps the last one (`of(editionId)`), for the player,
  which asks page by page long after the book was opened.
- **`ReadingSpeaker`** plays an article's recording in the voice's place
  where `Readings` finds one: the voice reads the heading and says what's
  coming, and the recording plays the rest. What it says itself (headings,
  "Now its recorded reading…") goes to **`ClipSpeaker`**, which plays the
  natural voice's clip of that sentence when that voice is in use and
  `PodcastMaker` has made one
  (`EditionReadings.spokenAround` lists them) and else hands it on.
- **`ReadingPlaces`** (`app/ui/edition/`) keeps where each article being
  read was left, by article id. The article view writes it as the reader
  scrolls, and `followTheVoice` (run by `AppContainer` beside the player)
  moves it onward as each line starts, so reading and listening carry on from
  the same place.
- **`Podcasts`** is how the rest of the app reaches podcasts. It shows
  the edition page which articles are made, followed through
  `PodcastStore.changes`. It asks for a podcast: a scheduled edition's
  from `EditionRun`'s `onBuilt`, or one made by hand from **Make the
  audio**. It starts the work again when Kokoro is turned back on, and
  deletes every podcast when Kokoro is removed.
- **`ListenService`** is a Media3 `MediaSessionService`. Its
  `SessionPlayer` (a `SimpleBasePlayer`) shows the player's state to
  Android, an article a track, and turns the lock screen's commands into
  the player's. It also asks for audio focus and pauses when headphones
  are unplugged. The app binds it (`ListenService.connect`) when Listen is
  first tapped, and Media3 makes it a foreground service while it plays.
- When an edition's book is deleted (the edition, or old files pruned),
  `EditionRepository`'s `onFileGone` tells the player, which lets the book
  go if it's the one loaded; the player isn't made just to be told. Its
  podcast is deleted too.
- **`PodcastSetup`** gets Kokoro onto the phone for the podcast.
  `KokoroWorker` runs `KokoroDownload`, which fetches the files
  the manifest `assets/kokoro/files.tsv` pins (a Hugging Face revision,
  each file's size and hash) eight at a time, resuming a stopped file
  and checking each, into `files/kokoro`; then it times `KokoroEngine`
  (sherpa-onnx, in the debug source set only; a release build's `kokoroEngine`
  refuses) making a paragraph and keeps the pace in Settings. The
  setup reads its state back from WorkManager and the files.
- **`PodcastMaker`** makes the podcasts `Podcasts` asked for, run by
  `PodcastWorker` while the phone charges. It reads the book a page at a time (articles, then
  the closing page), says each line with `KokoroEngine`, and encodes it
  with `AacEncoder` (AAC in MP4, through `MediaCodec`).
  - `PodcastStore` keeps a page in pieces of about 2 minutes (or 4 minutes'
    work; 75 s of work in the background), each whole or not at all, with
    each line's start time. A stop (unplugged, heat, Android's limits, the
    9-minute guard) keeps the piece under way, the line Kokoro was saying
    included, so the next run carries on from the line after. Keeping it
    can't be cancelled, but the run waits only 5 s for it; the next run
    waits for the rest.
  - In the background the worker tells the maker how long it has before
    9 minutes, counted from the start of the work. No line starts without
    3 minutes left (or the slowest of the last 20 lines, if longer), plus
    the 5 s keeping may take: the maker keeps what's made and stops, and
    the worker queues itself again.
  - `KokoroEngine` says a line too long for Kokoro in pieces (`KokoroText`
    in `:core`, about 250 characters, with digits, symbols, addresses and
    words spelt out letter by letter counting for the sounds they become),
    cut between words at a `;`, `:`, dash or comma if it can, the last cut
    near the middle so no piece is a scrap, and joins them with 0.12 s of
    quiet into the line's audio.
    sherpa-onnx 1.13.8 ends the process on a sentence whose phonemes come
    to exactly Kokoro's 510 tokens; its 2.0 drops espeak, and with it every
    word not in its lexicon. A shorter line is one call.
  - A page not in English, or with a line Kokoro fails on, is left to the
    phone's voice. So is one where the app died twice saying the same line:
    a crash in Kokoro's native code would otherwise repeat on every charge.
    A death counts when Android's record (`ProcessDeaths`) says the app
    fell over: a crash, a native crash, not responding, a signal other
    than SIGKILL, or the app ending itself with a non-zero exit code, which
    only native code calling exit() does (sherpa-onnx and espeak-ng do on
    some errors). Android ending it (memory, SIGKILL), the reader closing
    it, an update or an exit code of 0 don't count. Only a record made
    after the line began (the marker holds its time) is judged; with none,
    below Android 11 or an older record, the death counts.
  - A full disk stops the run without settling the page, so it's tried
    again with the next edition. Any other failure is too, but after three
    runs failing on one page it's left to the phone's voice.
  - Android takes encoders back from apps in the background, or refuses one
    (`AacEncoder` throws `EncoderLost`: a `MediaCodec` reclaimed, transient
    or recoverable error, one released under it, or none to be had). The
    piece in it is lost and the run stops, keeping the pieces before it,
    and runs again in 5 minutes. The page isn't counted as failing until
    the eleventh loss on it with nothing of it kept between. A loss on a
    clip stops the run the same way, so the edition isn't finished
    without it.
  - The newest edition goes first. A podcast keeps the voice it started in.
  - A page that says exactly what another edition's made page says, in the
    same voice (`PodcastMaker.saidKey`), takes its audio (`PodcastStore.reuse`:
    hard-linked, or copied where the phone can't link) instead of being made.
    Each time an edition comes up, every such page is taken first, without
    Kokoro, then the rest are made in order: a page that fails or takes the
    app down every run doesn't keep the pages after it from audio that's
    already there. A page whose book can't be read in that pass is left for
    its turn. The same pass runs as a podcast is asked for
    (`Podcasts.request`, `PodcastMaker.takeMadeNow`), before the run is
    queued behind the charger: it loads no Kokoro. It does nothing while a
    run is under way, which has the pages' files to itself.
  - A page Listen plays a recording for, or passes over, is left to it.
    Each time an edition comes up the maker asks a `Readings` of its own
    which pages those are (`leftToRecordings`, from the same `load` Listen
    runs), marks each (`PodcastStore.leaveToRecording`, a `<page>.recorded`
    file) and makes none of it: its heading is among the clips. A marked
    page is settled but not `made`, so `PodcastSpeaker` doesn't play it as
    a page and `reuse` doesn't pass it on; whatever was made of it before
    stays. A page the reader turned back to the voice (`ReadingChoices`)
    isn't marked. `PodcastStore.wantWhole` takes the mark and the
    edition's `finished` away, so the next run makes the page: from
    `Podcasts.voiceChosen` when the reader picks the voice (off the main
    thread: the maker can hold the store's lock for a file copy), and from
    `Podcasts.settleRecordings` when Listen opens an edition whose marked
    page no longer plays a recording. Both queue the work. `resume`
    (Kokoro turned on) and `request` do the same for pages the reader
    turned to the voice while Kokoro was off. A recording that fails to
    play asks for nothing.
  - `PodcastStore.finish` refuses while a page is neither made, left to
    the phone's voice nor marked: a mark taken away while later pages were
    made brings the edition up again in the same run. `settleRecordings`
    un-finishes a podcast that says it's finished with such a page.
  - A lookup that fails (`Readings.leftToRecordings(editions, id)` throws
    what `ListenBook.open` would only log) is logged, and the pages are
    made.
  - `KokoroEngine.lock` keeps one Kokoro loaded at a time, the speed check
    included: a stopped run's native code runs on until its sentence ends.
  - `KokoroThread` runs all of Kokoro's native calls on one thread at
    low priority (just short of Android's background group); the threads
    Kokoro starts inherit it, so the rest
    of the phone (the network included) isn't starved while it makes.
  - Turning Kokoro off stops the making after the current page; removing it
    deletes the podcasts.
  - Each finished podcast with 10 minutes of speech or more teaches the
    phone's pace: all the time it took, over every run (loading Kokoro,
    encoding, files), per second of speech. The pace sets how early
    scheduled editions start (`PodcastPace.earlier`).
- **`PodcastLog`** records what the making did: each run's start, whether
  it got the foreground, why it stopped, each piece kept (seconds of audio
  and of work), lines over 30 s or that sound wrong (`SpeechCheck`), and
  where a stop left off. A process that ended badly gets a line: Android's
  reason (with the exit code, when it ended itself), when, its memory, and Android's description, on one line of at
  most 200 characters with any address's sign-in and query cut. A line
  counted as taking the app down is logged with its length and the
  characters in it beyond ASCII, as code points, never its words. 90 s
  after a run that asked for the foreground (or later, if the process
  slept: the line gives the real time since), the log says whether
  WorkManager's `SystemForegroundService` has stopped, is still running,
  or is still in the foreground (which would use up Android's daily
  foreground time); a run that finds it already in the foreground as it
  starts, more than 10 s after the last ended, says so too. Playing adds where each play started
  and which piece failed. It
  keeps a file a day for 14 days in `files/podcast-logs/`, the newest 400
  entries of which Settings › Listening shows and shares, and writes the same to logcat (`PodcastLog`).
- **Downloaded recordings** (debug builds). `RecordingDownloads` fetches
  what `EditionReadings.recordings` says Listen would play for each edition with
  a book, with `HttpClient.download` (the app's client and its rule that
  only the web is fetched; a size cap, a look at the content type, and
  `Range` with `If-Range` to carry on a part, by a strong ETag and the
  file's length only; it stops if its file is deleted). `RecordingStore` keeps the
  files by edition: a `.part` becomes `.audio` only when whole, and only
  while the edition's folder exists, so a delete during a download leaves
  nothing behind. An edition that needs an address another already has
  hard-links its file. `ReadingSpeaker` asks the store for a whole file
  as a recording starts and plays that, else the address; a file that
  fails falls back to the address before the voice. `AppContainer` asks
  for a run after each edition is built, and deletes an edition's folder
  in `onFileGone`, with its book.
- **`ListenProgress`** keeps where each of the ten most recent editions
  was left, and which were heard to the end, in SharedPreferences
  (`listening`).

## Background work

All background work is WorkManager. Unique names keep work from running
twice.

| Work | Started by | Unique name, policy | Notes |
|---|---|---|---|
| `EditionWorker` | "Make an edition", the timer | `edition-build`, KEEP (REPLACE for a timed run when none is running) | One build at a time: a timed run takes the place of a manual one that hasn't started. Needs a connection. A timed run that reaches no source retries twice (5, then 10 min). After 8 minutes it stops fetching and writes the edition with what it has, short of WorkManager's 10-minute limit. |
| `EditionScheduler.Timer` | `EditionScheduler.reschedule` | `edition-schedule`, REPLACE (re-armed) / APPEND_OR_REPLACE (the next, from the running timer) | One-off timer 30 min before the due time (`lead`: more with the podcast); it starts a build and arms the next timer. |
| `SyncWorker` (periodic) | App start | `sync-periodic-12h`, KEEP | Every 12 h, connected, battery not low. Only keeps the Sources screen fresh. |
| `SyncWorker` (now) | Adding a source, refresh | `sync-now`, APPEND_OR_REPLACE | Appended so a new source isn't missed by a sync already running. |
| `TtrssMarkReadWorker` | Delivery, mark not sent; an article marked sent on its own, or brought back | `ttrss-mark-read-<edition>`, `ttrss-mark-article-<article>`, REPLACE | Up to 4 attempts, after 2 minutes, so a change undone in that time never reaches tt-rss. Reads the edition's or article's state when it runs. |
| `ReadingListTitleWorker` | New untitled links | `reading-list-titles`, APPEND_OR_REPLACE | Batches of 20, one batch at a time. |
| `ReadingTimeWorker` (periodic) | App start | `reading-times-12h`, KEEP | Every 12 h, Wi-Fi, charging. Measures the next 20 saved links with no reading time (`ReadingTimes`). |
| `MoveFeedsWorker` | Moving phone feeds to tt-rss; app start, if a move is stored | `move-feeds`, APPEND_OR_REPLACE | Connected. Runs `FeedMoves.run`; what's left is in DataStore, so a run stopped part way carries on in the next. Appended so a run finishing up can't swallow a new move. |
| `RecordingWorker` (debug builds) | An edition built; a change to Download recordings or to which recordings play | `recordings`, KEEP (REPLACE when the network setting changed, APPEND_OR_REPLACE behind a run under way) | Wi-Fi, or any connection if the reader chose mobile data. Runs `RecordingDownloads.run`: every edition with a book, newest first, and folders of editions without one swept. A part-fetched file carries on with `Range` and `If-Range`; retries back off from 2 minutes, and a recording is given up after 4 tries that got nowhere. |
| `KokoroWorker` | Settings › Listening, picking **A natural voice** | `kokoro`, REPLACE | Downloads Kokoro on Wi-Fi (any connection if the reader chose mobile data), then the speed check. Resumes across WorkManager's 10-minute limit; gives up after 6 failures with nothing arriving between them. |
| `PodcastWorker` | A scheduled edition built with Kokoro in use; turning Kokoro back on | `podcast`, APPEND_OR_REPLACE | Only while charging: a no-op `WaitForCharger` ahead of it carries the charging constraint, because once the maker is in the foreground WorkManager checks constraints in the app and counts a phone holding its charge at 80% as not charging. Runs in the foreground with a quiet notification, so past WorkManager's 10-minute limit, where Android allows it: before Android 12, with battery use Unrestricted, or with the app on screen. Otherwise it doesn't ask (asked and refused, WorkManager would ignore unplugging), and runs as background work, stopped at 10 minutes and rationed. Refused anyway, it stays in the background for an hour; after Android 15's 6 hours a day, for 12. It checks for itself every 30 s that the phone is plugged in, and, not really in the foreground, stops at 9 minutes and queues itself again: work WorkManager thinks is foreground but Android doesn't would otherwise never be stopped. Not in the foreground, the maker stops itself sooner, before a line that might not end in time (see `PodcastMaker`), and it's queued again the same way. Unplugged, it stops and carries on from the last piece kept when it runs again. Appended so a run finishing up can't swallow a new edition. |

Timed editions use a chain of one-off timers, not periodic work, because
periodic work can't say "6:30 on weekdays" and its start time drifts
(`app/work/EditionScheduler.kt`). The decision to keep, cancel or re-arm
a timer is pure logic in `ScheduleTimer` (`core/edition/Schedule.kt`).
The pending and last due times are kept in SharedPreferences
(`edition-schedule`), with when the pending timer fires: the podcast's
pace can move the start of an edition whose due time stays put, which
re-arms it. The app re-arms whenever the lead changes. The last edition
started isn't armed again while it's being made: from when its timer
fired (kept as `LAST_START`) until as long after it was due as it started
before, so turning the podcast off or moving the time during a long lead
doesn't make a second paper.

## Data model

Room database `newspaperss.db` (`app/data/AppDatabase.kt`, entities in
`app/data/Entities.kt`, queries in `app/data/Daos.kt`). Schemas are
exported to `app/schemas/`, and each version step has a `Migration`.

```mermaid
erDiagram
    sources ||--o{ articles : "has (cascade delete)"
    sources ||--o{ publications : "carries (cascade delete)"
    sources ||--o{ ttrss_stars : "has seen (cascade delete)"
    editions ||--o{ edition_articles : "contains (cascade delete)"
    articles |o--o{ edition_articles : "set null on delete"
    sources {
        long id PK
        enum kind "FEED, READING_LIST, TTRSS, LIST"
        string url UK
        enum contentMode "PAGE for kinds with no feed text"
        bool paused
        instant feedsListedAt "tt-rss: last full feed list"
        bool takeTtrssStars "tt-rss: stars there go in the paper"
    }
    publications {
        long sourceId PK
        string key PK "empty for its source's own, else the tt-rss feed id"
        enum chosenMode "the reader's article text"
        enum contentMode "what the check learned"
        int maxArticles
        bool leftOut
        bool skipPaidPosts
        bool recordingsOff "Listen's voice reads its posts"
        string title "tt-rss"
        string feedUrl "tt-rss"
        string category "tt-rss"
        bool listed "tt-rss: in the latest list"
        bool outsideCategory "tt-rss: in the account, outside Articles from"
        bool awaitingFirstFetch "tt-rss: not fetched there yet"
    }
    articles {
        long id PK
        long sourceId FK
        string guid "unique with sourceId"
        string url
        string viaUrl "link posts"
        string feedHtml
        enum state
        instant starredAt
        string originId "tt-rss feed"
        string audioUrl "the feed's audio attachment"
        int audioSeconds "how long it plays, from the feed or measured"
        enum episodeKind "notes, transcript, audio version"
    }
    editions {
        long id PK
        string title
        enum status
        string fileName
        instant deliveredAt
    }
    edition_articles {
        long id PK
        long editionId FK
        long articleId FK
        int position
        string title "copied"
        string sourceTitle "copied"
        enum stateBefore
        enum endingBefore
    }
    delivered_urls {
        string url PK
        instant deliveredAt
    }
    ttrss_stars {
        long sourceId PK
        long articleId PK "a tt-rss star already taken, or kept"
    }
```

- **Sources carry, publications write.** A source is how articles arrive
  (a feed address, a tt-rss account, the reading list, a curated list):
  sync, read sync, sign-in and Pause are per source. A publication is who
  wrote them, and holds the settings about the writing: article text, cap,
  left out, Skip posts with nothing free, its recordings in Listen. A feed added here and a feed in tt-rss differ
  only in which source carries them. An article's publication is
  `(sourceId, originId ?: "")` (`PublicationEntity.keyOf`).
- **A publication's row** is written only once there's something to keep;
  no row means the defaults. Every read-modify-write of one runs in a
  transaction (`SourceRepository.editPublication`, `recordFullText`,
  `setFeedInPaper`, `listTtrssFeeds`), so none drops another's fields.
- **`sources` keeps some unused columns** (`section`, `maxArticles`,
  `contentModeChosen`, the old check state): dropping a column means
  rebuilding the table, and with foreign keys on that would delete every
  article.

- **`delivered_urls`** stands alone, with no foreign key, so a delivered
  link is remembered even after its source is removed.
- **`edition_articles`** copies the title and source name, so an
  edition's contents survive its source being removed.
- **A star** is the `starredAt` column, not a state.

An article's `state` moves like this (the queries are in `ArticleDao`):

```mermaid
stateDiagram-v2
    [*] --> NEW: FeedSync inserts it
    NEW --> IN_EDITION: build commits
    IN_EDITION --> DELIVERED: markDelivered
    IN_EDITION --> NEW: release (never sent)
    DELIVERED --> IN_EDITION: markNotSent
    IN_EDITION --> DELIVERED: read or heard on the phone
    NEW --> DELIVERED: marked read on its source's page
    DELIVERED --> SKIPPED: its mark tapped again
    NEW --> SKIPPED: skipped, or read in tt-rss
    NEW --> EXPIRED: too old, or a skipped paid post
    SKIPPED --> NEW: marked not done
    EXPIRED --> NEW: marked not done
    DELIVERED --> NEW: marked not done
```

The state says whether an article is done; `ending` (`ArticleEnd`) says how
a done one ended, and so which mark its row shows: `SENT`, `READ_HERE`,
`HEARD_HERE` and `READ_ELSEWHERE` reached the reader (`✓`), `SKIPPED` and
`EXPIRED` didn't (`○`). A tap on the mark steps it round (`stepMark` in
`ArticleMarks.kt`), the same on a source's page and in an edition. It's null on an article done before version 20
of the database, which the rows word by its state alone.

Marking one done (`markDone`) uses up the waiting copies of its link, each
noted with the article that did it (`usedUpBy`), and remembers the link in
`delivered_urls` if nothing had, noting when (`rememberedAt`). Skipping it
takes back exactly those: the copies it used up, and a memory it made.

A starred `DELIVERED`, `SKIPPED` or `EXPIRED` article is a candidate too,
so it can go straight to `IN_EDITION`; if that edition is never sent, it
returns to the state saved in `edition_articles.stateBefore`, ended as
`endingBefore` says.

An edition's `status` is `BUILDING`, then `READY` or `FAILED` (with
nothing new, the row is deleted instead); `READY`
becomes `DELIVERED` (or `FAILED` when a newer build releases it, its
`released` column saying how it stood: `GAVE_BACK`, or `READ` / `SKIPPED`
for one that had finished on the phone, with the note for the reader in
`error`; a
build releases an unfinished one as it starts, and a finished one only in
the transaction that makes its own edition `READY`), and
`DELIVERED` goes back to `READY` when marked not sent. A deleted edition
stays as a `DELETED` row to keep its title taken.

## Other storage

| What | Where | Code |
|---|---|---|
| Settings | DataStore (Preferences) | `app/settings/SettingsStore.kt` |
| tt-rss account | Its own DataStore; the password encrypted with an Android Keystore AES-GCM key, excluded from backups | `app/data/TtrssAccountStore.kt`, `app/data/SecretCipher.kt` |
| A move of phone feeds to tt-rss, and moved feeds still kept | Its own DataStore, `feed_moves` | `app/data/FeedMoves.kt` |
| Timer state | SharedPreferences `edition-schedule` | `app/work/EditionScheduler.kt` |
| Where listening stopped | SharedPreferences `listening` | `app/listen/ListenProgress.kt` |
| Where each article being read was left (the newest 200) | SharedPreferences `reading-places` | `app/ui/edition/ReadingPlaces.kt` |
| Which recordings the reader chose the voice for | SharedPreferences `reading-choices` | `app/listen/ReadingSpeaker.kt` |
| Which saved links' reading times were tried | SharedPreferences `reading-times` | `app/data/ReadingTimes.kt` |
| Kokoro, the podcast's voice (384 MB) | `files/kokoro`, checked files in `.verified` | `app/listen/Kokoro.kt` |
| Downloaded recordings (debug builds) | `files/recordings/<edition>/`: `<hash of the address>.audio` when whole, `.part` and its `.tag` while fetching, `.tries`, `.skip`; `removed` beside them, the newest edition whose downloads the reader deleted | `app/listen/RecordingStore.kt` |
| Podcasts, about 7 MB per 30 minutes | `files/podcasts/<edition>/`: each page's pieces (`<page>-<first line>.m4a` and `.starts`) and per-page markers, the voice, what making it cost, `finished` | `app/listen/PodcastStore.kt` |
| EPUBs | `files/editions/`; only the newest `Settings.keepEditions` (7, 14 or 30) keep their file (unsent ones always do); an edition's audio goes with it, through `onFileGone` | `EditionRepository.pruneFiles` |
| HTTP cache | `cache/http`, used to revalidate feeds | `AppContainer`, `core/net/HttpClient.kt` |

Auto Backup leaves out the EPUBs, Kokoro, podcasts, downloaded recordings, the podcast's run logs, the timer state and the tt-rss account
(`app/src/main/res/xml/backup_rules.xml`).

**Where the feeds come from** is the setting `feedsFrom` (`PHONE` or
`SERVER`), never guessed after it's set. It's unset only until the app's
first start after the upgrade that added it: `AppContainer.settleFeedsFrom`
sets it to `SERVER` if a tt-rss source exists, else `PHONE`; until then
screens read it the same way (`Settings.feedsFrom(hasServer)`). `SERVER`
with no working account (no tt-rss source, or a password the phone can't
read, e.g. after a restore) is a state of its own, `TtrssStatus`, which
Sources and Settings show as "Sign in to your tt-rss". Sources reads the
setup too: with `SERVER` it shows the account only as a banner when it has
a problem, then the reading list, the phone feeds still to move, the
account's feeds by `publications.category`, and curated lists; with
`PHONE` nothing of tt-rss. Its rows, the tt-rss part and the sign-in state load as one
value (`SourcesViewModel.screen`), so nothing lands above rows already
shown. The once-a-day feed list (`listTtrssFeeds`, in `FeedSync.kt`) marks feeds in the
chosen category `listed` and, with a category chosen, asks for the rest
and marks them `outsideCategory`: that's "Not in your paper". Both flags
are cleared and redrawn together, and ignored while `feedsListedAt` is
null after the category changes. Leaving the server
is `TtrssRepository.signOut`: the login and the tt-rss source go, and with
it, by cascade, its articles.

**Adding a site with a server** subscribes in tt-rss rather than adding a
phone feed. The phone finds the feed (`FeedFinder`), `TtrssRepository.feedAt`
checks the account's listed feeds with `sameFeed`, and
`TtrssRepository.subscribe` calls `TtrssClient.subscribeToFeed`, then lists
the feeds at once (`listTtrssFeeds`, outside the daily gate, which keeps
`feedsListedAt` set), so the row shows and Undo has the feed id even from
a tt-rss too old to return it. tt-rss downloads the feed before it answers,
so `TtrssSubscriptions` runs the request in the container's `appScope`:
closing the dialog or leaving Sources doesn't cancel it, and the outcome
waits in its `results` until Sources shows it, in the dialog if it's still
open on that feed, else as a snackbar. A worker would survive the process
dying, but an answer it got couldn't reach an open dialog or offer Undo;
a subscribe cut off that way is in tt-rss anyway, and the next daily list
shows it. The list after subscribing runs only if the same login is still
signed in, and from a tt-rss that doesn't return the id, Undo's id is a
feed new since the subscribe. Undo (`TtrssRepository.unsubscribe`, for
that login only) unsubscribes, leaves the feed out and expires its waiting
articles (a sync may have brought some, or still be bringing them), and
lists again. A snackbar waits while an Add dialog is open, so its Undo
can be reached. A feed tt-rss hasn't fetched yet (`last_updated` 0) is
`awaitingFirstFetch` until a sync sees unread articles from it or the
next list. The last category used is the setting `lastCategoryId`.

**Moving phone feeds to tt-rss** (`FeedMoves`, run by `MoveFeedsWorker`;
the sheet and banner are `PhoneFeedMover` in `ui/sources/MoveFeeds.kt`).
`start` stores the batch in its DataStore: the source ids still to ask
about, the category, the login signed in, and the account's feed keys as
listed then. `run` takes the queue in Sources' order. A feed `feedAt`
finds (by `sameFeed`) isn't subscribed again; any other goes through
`TtrssRepository.subscribeForMove`, whose "already subscribed" (code 0)
counts as there too. Each answer is stored before the next feed, so a run
stopped by the app dying or WorkManager's time limit picks up after the
last answer; the feed it was asking about is asked again, which tt-rss
answers with code 0. A different login, or none, stops the rest; so does
tt-rss not answering. Once the queue is empty the feeds are listed once
(`listFor`, only under the same login), and each moved feed's tt-rss
publication is found (`movedFeedAt`: the id tt-rss gave; on old servers
the feed new since the batch began, at that address, never one listed
before). The settings are copied from `(phoneSourceId, "")` onto
`(ttrssId, feedId)` and the phone source paused in one transaction; the
fields `listTtrssFeeds` owns (title, address, category, the list flags)
are left to it.

**Retiring a moved phone feed:** deleting a source cascades to its
articles, starred ones too, so a moved feed is paused and kept in
`FeedMoves`' `retiring` set instead, which Sources hides (only while it's
paused: resumed from its page it's a phone feed again). `EditionBuilder`
takes `retiring` sources' articles though they're paused, so stars and
waiting articles still reach the paper. `FeedMoves.tidy`, after each
periodic sync and each move, deletes them with `SourceDao.deleteSpent`,
one statement that checks nothing starred, waiting or `IN_EDITION` is
left, and nothing in an edition delivered in the last 14 days, which Mark
as not sent could give back with its stars. Delivered links are in
`delivered_urls`, and at the move the feed's links the reader marked read
are added there too (`ArticleDao.rememberRead`), so tt-rss's copies of
neither go in the paper. Leaving the server, or signing in as another
user (`FeedMoves.restore`), unpauses the ones still kept and drops a move
under way. A worker that keeps failing (three tries) gives what's left
back to the banner (`FeedMoves.giveUp`).

## Doing things safely at the same time

- **One build at a time:** the build's unique work name with KEEP; a timed
  run replaces one made by hand only while that one hasn't started.
- **No changes under a build:** unstarring and marking read are refused in
  SQL while an edition is `BUILDING` (`ArticleDao.unstar`,
  `markReadAll`); starring is still allowed.
- **Re-check inside transactions:** `markDelivered` and the builder's
  `release` re-read the edition's status inside their transaction, since
  a send and a build can race.
- **Timer changes are serialized** by a mutex in `EditionScheduler`.
- **Cancellation:** a stopped build marks its edition `FAILED` in
  `NonCancellable` before rethrowing.
- **Short-lived callers hand off:** receivers use `goAsync()` and the
  container's `appScope`, and work that may be slow (tt-rss) goes to a
  worker. Subscribing in tt-rss is the
  exception, in `appScope`, since its answer goes back to the screen.
- **One move at a time:** `FeedMoves.start` refuses a batch while one is
  stored, checked inside the DataStore edit, and each step of a batch
  writes only if its batch is still the stored one.
- **One subscribe per feed at a time:** `TtrssSubscriptions` won't ask
  tt-rss about a feed it's already asking about, so a double tap sends one
  request.

## Tests and CI

Every automated check, and when it runs. What only a person can check is in
[DELIVERY-CHECKS.md](DELIVERY-CHECKS.md); what a local session drives on an
emulator is in [EMULATOR-CHECKS.md](EMULATOR-CHECKS.md).

On every PR and on main (`build-and-test.yml`, the required `build` check):

- `./gradlew build` and Kover's 93% line-coverage check, then the debug
  APKs, one per ABI, published from main.
- `:core`: plain JUnit, including `EpubCheckTest`, which runs W3C epubcheck
  on books made from the platform corpus.
- `:app`: Robolectric and Compose UI tests against a real Room database,
  `MigrationTest` for schema steps, and `ScreenshotTest`, which draws every
  screen (not counted in coverage).

On a PR that touches what they cover:

- **Device tests** (`device-tests.yml`, delivery, screens or the book; and on
  every push to main), on an emulator:
  - `EditionReachesAnotherAppTest` hands an edition to `:epubsink` in
    another process.
  - `ArticlePreviewRenderTest` draws the edition's own EPUB in the preview on
    a real screen, with real fonts.
  - `AccessibilityChecksTest` runs Google's accessibility checks on every
    screen a new reader meets, then Today, Sources and Settings again at 200%
    text. Under Robolectric those checks check nothing, so they live here.
- **Book checks** (`book-checks.yml`, the EPUB writer and extraction): Ace
  by DAISY on the books `EpubCheckTest` writes.
- **Emulator scripts** (`emulator-scripts.yml`, `tools/emulator/`): smoke
  and Doze commands, then a real edition from live feeds saved to Downloads,
  a timed edition through deep sleep and the edition opened in KOReader,
  with screenshots kept. A `low-end` job prints cold start, first-edition
  time and memory on Android 8, 32-bit, with 2 GB. A `journeys` job makes
  two editions, sends one from its notification after Android ended the
  app, shares a page and a site in, saves to a folder and starts Listen. A
  `release-build` job runs onboarding, an edition and a send in the release
  build. Also weekly, so an app change that breaks one shows up.
- **Security scan** (`security-scan.yml`, workflows and build files):
  zizmor and OpenSSF Scorecard; also weekly.
- **Attribution** (`attribution.yml`): a PR from madCode's account says at
  the top when Claude wrote it.

On a clock:

- **tt-rss** (`ttrss-live.yml`, daily and on client changes):
  `TtrssLiveTest` against the latest tt-rss image in Docker.
- **Live check** (`live-check.yml`, daily): each curated list's live page.
- **Recurring review** (`recurring-review.yml`, 1st and 15th): two
  whole-codebase review passes, filed as issues. The agent that reads the
  tree has no access to GitHub: steps before it fetch the practice and the
  titles of open `audit` issues, it writes one findings file, and a second
  job with no agent opens the issue from that file.
- **Red main** (`red-main.yml`): a failure on main files an issue.
