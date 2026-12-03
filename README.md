# NewspapeRSS

Your own newspaper, on your e-reader.

NewspapeRSS turns the sites and links you choose into a finite edition
(say, *about 30 minutes, every morning at 6:30*) and delivers it as a clean
EPUB to your Kindle, Kobo, Boox, PocketBook or KOReader device. No
algorithm, no account, no endless feed: it arrives, it ends, you're done.

It's the app version of
[rss-to-e-reader](https://github.com/madCode/rss-to-e-reader), for people
who'd rather not set up Python, a server and a scheduler.

<p>
  <img src="docs/screenshots/01-onboarding-welcome.png" width="200" alt="Welcome screen">
  <img src="docs/screenshots/03-onboarding-sources.png" width="200" alt="Picking starter packs">
  <img src="docs/screenshots/05-today.png" width="200" alt="Today, with an edition ready to send">
  <img src="docs/screenshots/cover.png" width="170" alt="A generated edition cover">
</p>

## Getting started

Setup takes a couple of minutes, in four steps (five with a server or
another reader app's list):

1. **Where do you read?** Kindle, Kobo, Boox (or another Android e-reader),
   PocketBook, KOReader, or just the file. Each gets a tip on how editions
   reach it; KOReader asks for a folder that syncs to the device, and a
   Kindle can have editions emailed to its own address instead.
2. **Where do your feeds live now?** Pick sites yourself, use your own Tiny
   Tiny RSS server, or bring your list from another reader app as an OPML
   file.
3. **Your sites.** Starter packs of News, Science, Technology, Essays &
   ideas, Culture & curiosities, or any website. With a server, sign in to
   it instead; with an OPML file, import it first. Leaving Pocket or
   Instapaper? Import your saved links; they're enough on their own.
   - (**Also on this phone**, with a server.) Your reading list of shared
     links, and curated lists, which stay on the phone whatever the server
     does.
4. **How big, how often?** About 10 to 90 minutes of reading, and whether a
   new edition should be ready by a set time every day. **Make my first
   edition** starts it right away, with its progress on Today. Once it's
   ready, send it from there (or Read it on a Boox); with a folder, it's
   saved there for you.

## What it does

- **Pick what you read.** Starter packs of well-known sites, paste any
  website (the app finds its feed), import OPML from another reader, or
  connect a Tiny Tiny RSS account.
- **Save things to read later.** Share a link from any app to "Read in
  NewspapeRSS", to save it or subscribe to its site; import your Pocket or Instapaper export. Add curated lists
  like Arts & Letters Daily, which picks a few links a day.
- **A paper that ends.** Each edition fills a reading-time budget, taking
  turns between sites with at most one article from each (you can allow
  more), so no site drowns out the others. The full article is fetched and
  cleaned for e-ink when a site only sends summaries; the app works out
  which sites need that. A paid post, or one for subscribers who sign up
  for free, goes in as its open part, with a note saying which; a feed can
  skip posts with nothing free at all.
- **Ready when you are.** Set a "ready by" time; the app starts early so the
  paper is there when you wake.
- **A proper book.** A cover with the day's headlines, contents with
  reading times, bylines and a link to each original, images and comics
  sized for e-ink (with a comic's hover text as its caption), a still or a
  link for each video, footnotes that work, each article tagged with its
  language, and an end page with a question to think about. Preview any
  article in the app as your e-reader will show it, with a text size of
  your choice (from the preview or Settings) and pinch to zoom on comics.
- **Delivered your way.** Emailed straight to your Kindle (Send opens
  your mail app with everything filled in), a notification with a Send
  button (Kindle app, Dropbox for a Kobo, email), a synced folder
  (KOReader), or Read on a Boox. After a send with the Kindle app, the
  edition reminds you it can take a few minutes to show up. Articles are
  used up only once the edition is delivered: saved to your folder, sent
  through an app you pick, or read on a Boox. If one never arrives, mark
  it as not sent and its articles go back.
- **Star what you want next.** Star an article in a source's list, or one
  from an edition you didn't finish, and it goes first into the next
  edition. Tap an article's mark to say you've read it, and again to skip it. Each article says where it stands:
  waiting (and for how many more days), in Thursday's edition, sent
  Wednesday, read, skipped, or expired. An edition you read or skipped
  all of on the phone says so and stops asking to be sent. With tt-rss, read and unread stay in
  step both ways.
- **Listen to it.** **Listen** on an edition reads it aloud in your phone's
  own voice, article by article to its closing page, and keeps going with
  the screen off, from the lock screen and headphones. Take the phone out
  and it's on the article's text, the sentence being read tinted, its
  pictures in place; tap a sentence to hear it from there, or go back one.
  It remembers where you stopped, and offers to finish yesterday's paper
  before today's. Settings › Listening keeps your speed and has a sample.
- **Calm by design.** No unread counts, no infinite timeline, no
  animations to smear on an e-ink screen.

<p>
  <img src="docs/screenshots/05b-edition-detail.png" width="200" alt="Edition contents with a star to bring an article back">
  <img src="docs/screenshots/06-sources.png" width="200" alt="Sources">
  <img src="docs/screenshots/06b-source-detail.png" width="200" alt="One source's health and recent articles">
  <img src="docs/screenshots/07-settings.png" width="200" alt="Settings">
</p>

**Status:** early development, not yet released.

## Documentation

- [How it works](docs/DESIGN.md): the edition, delivery, what happens to articles, the architecture.
- [Architecture](docs/ARCHITECTURE.md): how the code is built, with diagrams.
- [Backlog](docs/BACKLOG.md): what's next, grouped by part of the app, and ideas not yet planned.
- [Devlog](docs/DEVLOG.md): what changed each work cycle, and why.
- [Releasing](docs/RELEASING.md): how a version reaches F-Droid and Google Play.
- [Privacy policy](docs/PRIVACY.md): nothing is collected; everything stays on your phone.
- Research: [persona audits](docs/research/personas.md) and
  [competitors](docs/research/competitors.md).

## Trying it

The newest debug build is always at
[newspapeRSS-debug.apk](https://github.com/Seafloor-Studio/newspaperss/releases/download/latest-debug/newspapeRSS-debug.apk)
(Android 8 or later), for 64-bit ARM: most phones and recent e-readers. An
older 32-bit e-reader needs `newspapeRSS-debug-armeabi-v7a.apk` from the same
page, which has everything but the natural voice (debug builds only, while it's tested for safe resource usage). It installs beside a release build, and Settings shows
which build it is. The [release page](https://github.com/Seafloor-Studio/newspaperss/releases/tag/latest-debug)
names the newest build, its commit and date, and has the same file under the
build's number. A merge that changes only docs, tests or tooling makes no new
build. After that the test build keeps itself current: it downloads
each newer build on Wi-Fi and installs it when the app isn't in use. Allow
"Install unknown apps" for it when Today asks, and confirm the first update
(Android asks once after a browser install, and every time before Android 12).
Once the release notes say the builds are signed with the debug channel's own
key, a test build from before still updates itself: the new key is rotated from
the shared one, which vouches for it. On Android 9 and later, one built with
`installDebug` can't then go over it; uninstall first (its editions and settings
go with it). Android 8 still sees the shared key.

## Building

JDK 21 and the Android SDK (API 37):

    ./gradlew build          # unit, Robolectric and Compose tests, lint
    ./gradlew installDebug

`:core` is plain Kotlin (feed parsing, the edition planner, extraction and
the EPUB writer) with fast JVM tests; `:app` is the Android app (Compose,
Room, WorkManager). Screenshots come from `ScreenshotTest`, which renders
each screen under Robolectric into `app/build/screenshots`.

## License

MIT: see [LICENSE](LICENSE).

The natural voice is in debug builds only while it's tested for safe
resource usage: making an edition's audio keeps several cores busy for an
hour or more, so heat, battery and storage are being checked on real phones
first. A release build reads aloud in the phone's own voice. Debug builds include
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)
(Apache 2.0) and [ONNX Runtime](https://github.com/microsoft/onnxruntime)
(MIT), which run it. That voice,
[Kokoro](https://huggingface.co/hexgrad/Kokoro-82M) (Apache 2.0), is
downloaded when chosen, with espeak-ng's pronunciation data (GPL 3.0);
the four voice samples shipped in the app were made with it. The page
turning in Listen's pause between articles is from Kenney's
[RPG Audio](https://kenney.nl/assets/rpg-audio) (CC0).
