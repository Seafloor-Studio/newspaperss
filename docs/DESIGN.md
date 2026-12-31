# newspaperss: design

> Your own newspaper, on your e-reader. You pick the sources and the size;
> it arrives on schedule, it ends, and nobody's algorithm is involved.

newspaperss is an Android app that brings the ideas behind
[rss-to-e-reader](https://github.com/madCode/rss-to-e-reader) to people who
don't write code or run servers. You subscribe to feeds and save links, and
the app puts together a finite *edition* (for example "about 30 minutes,
ready by 6:30 every morning"), turns it into a clean EPUB and delivers it to
your Kindle, Kobo, Boox, PocketBook or KOReader device.

This document describes how the app works today. What's planned is in
[BACKLOG.md](BACKLOG.md); what changed and why is in [DEVLOG.md](DEVLOG.md).

## 1. Principles

1. **An edition that ends.** The unit of the app is the edition, not a feed.
   It has a reading-time budget, a clear last page ("That's all for
   today") and no unread counts anywhere.
2. **You are the editor.** Only sources you chose, ordered by rules you can
   see (take turns between sources, at most N per source). No
   recommendations, no ranking by engagement.
3. **Read somewhere calmer.** The app is where you *edit* your paper, not
   where you read it. You can preview an article, and a Boox can read the
   edition on the device, but there's no endless in-app timeline.
4. **Works for non-coders in two minutes.** From install to first edition:
   pick your device, pick some sources, make the edition. Advanced knobs
   (tt-rss, per-source article text) exist, out of the way.
5. **Nothing is lost on failure.** Articles are only used up once the
   edition is delivered. Failures are loud, successes are quiet.
6. **Private by default.** No account, no analytics, no server. Everything
   stays on the phone except the fetches it makes to your sources and the
   delivery you choose.

## 2. Who it's for

- **The Kindle reader who doomscrolls:** wants a few sites as a morning paper on the Kindle.
- **The ex-Pocket or Omnivore user:** wants links shared from anywhere to turn up in the next edition.
- **The RSS veteran:** already runs tt-rss or FreshRSS, wants those subscriptions as a well-made EPUB.
- **The Boox owner:** installs the app on the reader itself and reads the edition there.

## 3. Core concepts

| Concept | What it is |
|---|---|
| **Source** | Where articles come from: an RSS, Atom or JSON feed; the **reading list** (links you shared or saved); a tt-rss account; or a **curated list**, a page that picks a few links a day (Arts & Letters Daily). |
| **Publication** | Who wrote a source's articles, as against how they arrive: a feed added here is one, each feed inside a tt-rss account is one, and the reading list is one (your picks). Takes turns in the paper and holds the settings about the writing: article text, cap, left out, skipping posts with nothing free. |
| **Edition settings** | One recipe: size (minutes), per-source cap, order (take turns / in order / shuffle), and the time and days it should be ready. |
| **Edition** | One built issue: a dated title ("Tuesday Morning Edition, Sep 29"), its articles, the EPUB and its status: building, ready, delivered, failed or deleted. |
| **Article state** | `NEW`, then `IN_EDITION`, then `DELIVERED`; or `SKIPPED` (taken out of the paper), or `EXPIRED` (older than the source keeps articles). |
| **Where it stands** | Five words, for an article and an edition alike. `●` **Waiting**: still to reach you (`NEW`, `IN_EDITION`). `✓` **Sent** in an edition, or **Read**: read or heard on the phone, or read in tt-rss. `○` **Skipped** or **Expired**: it never reached you. The app records which of these ended an article (read, heard and read in tt-rss apart, for what tt-rss is told), but a row says only the five. A tap on the mark steps it round, `●` to `✓` to `○` and back. |
| **Star** | "Put this in my next edition." A flag beside the state, not a state: unstarring leaves the article as it was. |

## 4. Making an edition

```
Sync feeds ─► Plan ─► Extract ─► Write the EPUB ─► Deliver ─► Mark delivered
```

The pipeline follows the Python library's shape, in the pure-JVM `:core`
module so it's all unit-tested without Android.

- **Plan.** Starred articles and saved links (the reading list's) go first, taking turns between the sources
  that have them (oldest star first within a source). Then everything
  else: take turns between sources, at most one article each by default,
  until the reading-time budget is reached. A star uses one of its
  source's slots, ahead of unstarred articles; a source's own cap still
  holds, and stars that don't fit wait for the next edition. When the same
  link waits in two sources, the starred copy goes in. Articles are fetched in plan
  order, so an edition goes over by at most one article. If a turn-taking
  pass leaves time unfilled, a second pass adds more from sources whose own
  cap allows it. Turns start with the source featured longest ago (a tt-rss
  feed counts as a source), so with more sources than fit, the next edition
  picks up the ones the last one left out. An edition that's never sent
  doesn't count as its sources' turn, except for an article in it the
  reader marked sent anyway (read or heard on the phone); one finished on
  the phone moves the turns along as a sent one does. Taking turns, each source's turn
  comes a random few editions later (up to half as many as the turns span),
  so the sources of one edition don't come back together as a group every
  cycle. A source whose waiting articles would all expire before the next
  scheduled edition keeps its strict turn, since put off it would lose them.
- **Extract.** Use the feed's own text when it's the full article;
  otherwise fetch the page, remove cookie banners and run Readability4J
  (Firefox's Reader View). schema.org JSON-LD is used instead when it has
  much more text, which usually means Readability only saw a paywall
  preview. If the page can't be fetched (or is over 5 MB, too big to parse
  on a phone), the feed's text goes in with a note saying so; an article that fails entirely still goes in, so a broken
  source gets noticed.
- **Posts on a shared page.** An item linking to its spot on a page
  (`05.html#a1`, one of a day's posts on a blog), or whose address
  redirects up its own path to a page holding all the posts (a microblog's
  `/d/1291` to `/d`), is just its feed text, when the page has the item's
  text: the page holds the other posts too. Where a feed links every item
  to that one page and gives each its own address only as its id, the id
  is the item's address.
- **Paid posts.** A post for paying subscribers goes in as its free part,
  with a note saying so. It's known by what the platform puts on the page
  in place of the rest: Ghost's upgrade box, Substack's paywall, the sales
  pitch of MemberPress (a WordPress plugin) or of Passport (Stratechery's),
  or a sign-in form inside the article beside an offer to subscribe or buy
  (a magazine's own paywall, like New Left Review's). Those two pitches are
  removed before Readability runs, and when Readability then misses the
  text just above the pitch, that text is the article. Not
  schema.org's `isAccessibleForFree`: metered news sites set it to false
  and serve the whole story. A feed text ending in "Read more" back to the
  post (Substack's paid openings, excerpt feeds) counts as an excerpt
  however long, so the page is fetched; that link and the pitch over the
  paywall are removed. One with next to nothing free (under 50 words: a
  title and a picture) can be left out instead, per publication, with
  **Skip posts with nothing free** in its page's settings: a feed's or a curated
  list's page, or each tt-rss feed's page. That switch is always there,
  so it can be set before the first paid post arrives; it is off until
  turned on, and says how many it has skipped. Only a first find is skipped: it counts as not picked
  ("Skipped: nothing free") and isn't fetched again. Starring it or marking it unread asks for it, so it goes
  in. An edition whose every new article was skipped is nothing new, not
  a failure.
- **Posts for subscribers.** A Substack post for free subscribers, whose
  rest opens with an email sign-up and no payment, is known by the
  "Subscribe for free to continue reading" box in place of the rest. Its
  open part goes in with a note of its own ("signing up is free"), not the
  paid one, and the box is taken out of the article. Otherwise it's a paid
  post: with next to nothing open, the same switch skips it.
- **Embeds.** A player can't play in a book: a video's poster frame stands
  in for it, and a YouTube or Vimeo player becomes a link to the video
  (with YouTube's thumbnail). Any other audio or video, or a known audio
  or video site's player (Spotify, SoundCloud, Pocket Casts…), leaves a
  line where it was ("Listen on Spotify"), so a lead-in isn't left over
  nothing. These lines don't count as the article's words. Looping muted
  videos (today's GIFs) and other sites' iframes go. tt-rss passes no
  players on, so a caption left without its video becomes a plain
  paragraph.
- **Link posts.** Some feeds mostly pitch stories on other sites
  (Longreads' picks: a few paragraphs, then "Read the story" at
  `equator.org/…?src=longreads`). A feed or tt-rss item counts as a link
  post when its own text is under 500 words and it links to another site
  with a referral tag naming its own site (`src=`, `ref=`, `source=`,
  `via=`, `utm_source=`), and to only one such page: that's the story.
  (Some platforms tag every outbound link, so a short post linking to
  several isn't a pointer.) Nothing is set up per site.
  - The article is stored as the story's address, so the same story from
    two sources goes out once, and a delivered story isn't stored again.
    The feed's guid is kept, so the pitch isn't offered twice.
  - The edition fetches the story's page, with the usual paywall, bot
    check and size rules. It replaces the pitch only if it's clearly the
    story: at least half the words of the item's title are in the page's
    title or address (pointer sites title a pick with the story's
    headline), and it has twice the pitch's words.
  - The story goes in credited to both ("Equator via Longreads"), with
    the story's own author, and "Read the original" links the story.
  - A page that's too short (a paywall preview) or can't be fetched leaves
    the pitch, with a note, still credited to both. So does a pick of a
    comic or image post: the image rules above don't apply to link posts.
  - A page titled for something else means the post wasn't a pointer (a
    short commentary post with one tagged link): the post goes in as
    itself, credited to its source, with its own page as the original.
    Until it's picked it waits under the linked address, so two such posts
    about the same page, or the page itself from another source, can't go
    in the same edition; once it goes in, it's the post's own page that
    counts as delivered.
  - Only "Feed's text", chosen by the reader, always keeps the pitch.
  - Link posts aren't evidence for the source's article text: a Longreads
    source is judged by its own full-text posts.
- **Tracking.** `utm_*`, click ids and a referral tag naming the source's
  own site are removed from stored feed, tt-rss and curated-list links,
  so one story compares equal wherever it came from. The link as fetched
  is still checked against delivered links. The guid is left as the feed
  gave it. Saved links are kept as the reader saved them.
- **One story, one delivery.** When a link goes out, its waiting copies
  in other sources are used up, tt-rss ones included; those are marked
  read on the server along with the edition's own tt-rss articles.
- **Comics and image posts.** A feed item that's just an image counts as
  content. When a page's text is clearly not the article, the page's main
  image is used, and a webcomic's own comic (all its panels) beats the
  feed's thumbnail. An image's title text (xkcd's hover joke) becomes a
  caption under it, unless it only repeats the image's description or file
  name, or the article already shows it.
- **Which text to use, per publication.** A publication is who wrote the
  articles: a feed added here, or one feed inside a tt-rss account, each
  learning on its own. Each article whose page was read is evidence:
  - a page with twice the feed's words, or with pictures the feed's copy
    lacks, means the feed is a teaser;
  - a feed of 300+ words whose page has no more, or a site that blocks
    fetching, means the feed is enough.
  Three days pointing the same way set the publication to that; the reader
  can override it on its page, a tt-rss feed's included ("Article text:
  Automatic / Feed's text / Full page").
  - A short item, or one ending in "Read more", always has its page read. A long one is taken from the feed,
    so it only counts once checked: each edition reads the pages of up to 5
    long items, one per publication, from publications still being worked
    out, or settled on the feed's text and not checked for 14 days (daily
    once a check finds a teaser, so it can switch in three days).
  - A check that finds a teaser uses the page in that edition already;
    otherwise the article is as it would have been without one. A page with
    pictures counts only if it has all of the feed's text.
- **Language.** Each article is tagged with its language (`xml:lang`, and
  `dir="rtl"` for right-to-left scripts) so e-readers hyphenate and lay it
  out correctly. The text decides; the page's declared language breaks ties.
  Reading time counts Chinese and Japanese by character, since they have no
  spaces between words.
- **The EPUB.** Built to be accepted by Send to Kindle:
  - strict XHTML, EPUB 3 nav *and* NCX in the same order, the cover in the
    spine;
  - a generated cover image (masthead, a large date, first headlines) so
    library thumbnails show which day's edition it is;
  - "In this edition" contents with each article's reading time, in one
    list: no section headings, since a 30-minute paper is often 8 articles. Kindle opens the book here, like a paper's front page;
  - each article: source, headline, "By … · date · N min read",
    the body, an end mark, "Read the original at site", and, after a read of
    5 minutes or more, a "Next" link with the next one's source and time (a
    pause after a long piece; after a short one, turning the page is enough);
  - footnotes that work in the book, even from tt-rss, which strips the
    ids they point at (they're paired up again by number). A marker points
    at the whole footnote, so a Kindle's popup shows its text, and markers
    side by side are split with a comma ("3, 4"). Notes a page keeps in a
    `<footer>` or `<aside>` come along when the text links to them. Notes a
    writer numbered by hand, with no links (a plain superscript 1, 2, 3… in
    the text and paragraphs starting with the same numbers below), are
    linked up too. Substack
    Notes quoted where the post embeds them, galleries as a figure of their
    pictures and caption, and @-mentions keep the name the page's script
    would have filled in. tt-rss strips all three, so a
    Substack post from tt-rss with an embed gone is read from the post's
    page, which carries the whole post in its data (one page fetch; not
    for a paid post, whose page has only the free part);
  - "That's all for today", a chapter in the contents, with the day's
    totals and a question to think about, one of a short list of open
    questions that suit any paper ("What surprised you?"). It usually differs from
    one edition to the next;
  - for screen readers: EPUB Accessibility 1.1's metadata (what the book
    needs and offers; pictures count as described only when every one has
    the alt text its site gave), each article's headings going down one
    level at a time under its title, and images keeping their alt text.
    It passes EPUBCheck and Ace by DAISY;
  - styles Kindle's conversion keeps: plain class selectors, relative
    sizes, no side margins, headings aligned explicitly;
  - images as JPEG up to 1200px, about 15 MB in all including the cover, up
    to 20 per article. The budget goes to articles in reading order, and an
    image that can't fit isn't downloaded;
  - a unique title ("… Sep 29", then "… (2)"), because Send to Kindle
    silently drops a title it has seen before. The file is named after it,
    since Send to Kindle's form titles the book after the file's name.
- **One build at a time.** Builds are unique WorkManager work, so a timed
  build and "Make an edition now" can't race.

## 5. Timing and background work

- **Timed editions start early.** The time you set is when the edition
  should be *ready*. A chain of one-off timers fires 30 minutes early,
  because Android's Doze can hold background work; the delay then eats lead
  time, not your morning. A clock or time-zone change re-arms the timer.
- **With a natural voice, they start earlier still** (debug builds): by the
  time this phone takes to make your paper's audio, × 1.25 for room to
  spare, in whole 5 minutes, up to 3 hours. Once real audio has timed
  the phone (each finished one moves the pace halfway to its own), the margin is × 1.1.
  The start shows under Ready by on Schedule ("Starts at 4:50 AM, for the
  audio", how long that is before the ready time, and to leave the phone
  charging), in the Schedule summary, in
  Today's next-edition line and in the speed check's verdict.
- **Feeds sync right before each build,** and in the background every 12
  hours when the battery isn't low.
- **One build at a time.** A timed edition takes the place of one made by
  hand that is still waiting for a connection, so it comes with its Ready
  notification, audio and retries; one already being made is left to finish.
- **No edition is never silent.** A timed run with nothing new sends a quiet
  "No new edition"; if every source failed, it's retried twice, then reported
  as a failure pointing to Sources. A build waiting for a connection says so.
  An edition finished on the phone is an edition like one that was sent: a
  reader who never sends is told "Nothing new to read since your last
  one.", not to add sources, and not at all within 12 hours of it.
- **Fetching is polite and cheap.** An HTTP cache revalidates every feed
  (If-None-Match / If-Modified-Since), so an unchanged feed costs a small
  "not modified" reply. Requests use a browser-like mobile user agent.
- **A feed over 10 MB is read up to 10 MB.** Some static sites put every
  post they ever wrote in one feed, newest first; its start is plenty. The
  last item before the cut may be only part of one, so it's left out. The
  feed says it's too large instead when its start is its oldest posts (new
  ones would never come), when nothing whole fits, or when it's a JSON Feed,
  which can't be read in part. A page that big is refused. Reading stops at
  the limit without storing the feed in the HTTP cache, which it would
  overfill.

## 6. Delivery

| Device | How it gets there | Unattended? |
|---|---|---|
| Kindle | Email it to the Kindle's own address: Send opens your mail app with everything filled in, and you tap Send | One tap, then Send in the mail app |
| Kindle, without email | Share to the Kindle app, one tap from the "ready" notification. It goes to the cloud library, or straight to the Kindle with "Add to your library" turned off in its form (then it doesn't sync) | One tap |
| Kobo | Share to Dropbox, into the folder the Kobo syncs (`Apps/Rakuten Kobo`) | One tap |
| PocketBook | Share to an email app, to your `@pbsync.com` address | One tap |
| KOReader | Save to a folder that syncs to the device (Syncthing) | Yes |
| Boox | Open it in the device's reader, from the app or the notification | Yes |
| Anything else | The share sheet | One tap |

**Email to a Kindle.** Each Kindle has its own Send-to-Kindle address
(…@kindle.com), and a book emailed there is delivered to that device by
itself. The app doesn't send mail: Send opens the mail app chosen in
setup, straight to a compose screen with the Kindle's address, the
edition's title as the subject and the EPUB attached. The body lists the
edition's articles, so your Sent folder shows what each one held (Amazon
ignores it). "Ask each time", or
a chosen app that's been uninstalled, opens the share sheet with the same
email instead. Android can't choose the "From" account for another app,
so the address you send from has to be on Amazon's approved list
(Personal Document Settings), and setup says so. The notification's Send uses the
settings as they are when it's tapped. The app's mail apps are
the ones that both write mail and take an EPUB.

Folders use Android's folder picker. Google Drive and Dropbox don't offer
whole folders to other apps that way, so cloud delivery goes through a
share.

**A save to your folder that fails** (the folder's access is gone, the
cloud folder can't be reached) leaves the edition ready and says why in a
notification, on the edition's card on Today and on its page, with **Save
to folder again**. Nothing tries again by itself, and Send is still there
to send it by hand. The reason goes once the edition is sent, and isn't
shown once editions no longer go to a folder.

**When is an edition delivered?** Saving it to your folder; choosing an app
in the share sheet (Android reports the choice back, from the notification
too); opening the mail app to email it to a Kindle; or **Read** on a Boox. **Mark as sent** covers any other route, and
**Send again** (in a sent edition's ⋮ menu) is there if a send didn't arrive. An edition still "ready"
when the next one is built was never sent: it's marked not sent and its
articles go back, keeping their stars, before the new one is planned,
and its Ready notification comes down. While its file is here its ⋮ menu
still has **Send**, and its page **Mark as sent** for one sent some
other way, and a send
from a share sheet or Send left open counts too: its articles are used
up, even any taken into the newer edition since. Neither counts while an
edition is being made, which may be taking those articles: Mark as sent is
greyed out meanwhile, saying "Unavailable while a new edition is being
made", and records it afterwards. Editions released under the note's
older wording are treated the same.

**An edition finishes by itself.** A ready edition whose articles have all
been read, heard or skipped on the phone has nothing left to send, so it
stops asking to be sent:

| The edition says | When |
|---|---|
| Ready to send | at least one of its articles is still `●` |
| Sent | it was sent, or **Mark as sent** was tapped |
| Read | no `●` is left and at least one of its articles is `✓` |
| Skipped | no `●` is left and every one is `○` |

- It's worked out from its articles each time, not stored: put one back to
  `●` and the edition is ready to send again, its button back.
- Finishing marks nothing as sent: not the edition, not its articles, and
  tt-rss hears only what each article's own mark tells it. It only ever
  says "Sent" if it left the phone, or you said so.
- It can still be sent: **Send**, **Mark as sent** and the rest are in its
  ⋮ menu, read or skipped alike, and sending it makes it "Sent" like any
  other. Its articles keep how they ended (see "What sending marks").
- Its Ready notification comes down, as a sent one's does.
- An edition with an article whose source was since removed doesn't
  finish: that article is in the book, has no mark to say it was read, and
  only sending the book gets it to you. It stays ready to send.
- A finished edition stays as it is until a new edition takes its place.
  A timed run with nothing new, or a build that fails, leaves it ready and
  saying "Read" or "Skipped", its book kept as a ready one's is.
- When a new edition is made, the finished one is let go and gives nothing
  back. It still looks finished, not failed: it says "Read" or "Skipped",
  **Mark as sent** stays in its ⋮ menu while its book is here (greyed out
  while an edition is being made), and there's no "Sent it another way?"
  line. Its page adds, in small print, "Everything in this one was read or
  skipped, so nothing went back for your next edition.": unlike a ready
  one, a mark put back to `●` there waits for the next edition. Its book
  stays while it's among the newest.
- An edition let go as not sent catches up. Once every article it gave
  back has been read, heard or skipped, with none still `●`, it says "Read"
  or "Skipped" too, on its page and in Today's list, and its small print
  reads "Its articles went back for a later edition, and have all been read
  or skipped since." It's worked out from its articles each time, so a mark
  put back to `●` makes it "Not sent" again. One with an article that went
  out in a later edition stays "Not sent": that article was sent, not read.
  So does one with a starred article, which is on its way back into an edition.

**What sending marks.** Sending an edition, or marking it sent, marks sent
only the articles still `●`. One already `✓` on the phone keeps "Read"
(it doesn't become "Sent"), and a skipped one stays "Skipped", though both
were in the book. So a sent edition's rows say what happened to each
article, and marking it as not sent takes back only the send.

**Send to Kindle is slow.** A book can take a few minutes to reach a
Kindle, so for half an hour after a send the edition (on Today and its own
page) says so: "Sent to Kindle. It can take a few minutes to show up in
your library." after the Kindle app, or "Emailed to your Kindle. It can
take a few minutes to arrive; it shows up by itself." after an email. Both
add "Not there after 20 minutes? Use ⋮ to mark it as not sent." (TalkBack
reads ⋮ as "More options"). Any
other delivery, or marking it as not sent, takes the note away. It's only
remembered while the app is running.

**A send that didn't arrive can be undone.** A failed Send to Kindle still
counts as sent, because Android only reports the app you chose.
**Didn't arrive? Mark as not sent**, in a sent edition's ⋮ menu (while its
file is still here), asks first, then takes the send back:
- the articles it sent go back into it, `●` again, with the stars they
  went in with;
- their links are no longer remembered as delivered;
- those from tt-rss are marked unread on the server again;
- what was read, heard or skipped on the phone before it went stays as it
  was. So the edition is ready to send again if anything went back, and
  "Read" or "Skipped" again if you had finished it on the phone.

Send it again, or leave it and the next edition takes its articles, like any
unsent one. Other copies of its links that delivery used up stay used. An
article brought back into a newer edition since stays in that one.

**The app you send to can read the book after its screen closes.** A share
only lets the receiving screen read the file, and Send to Kindle uploads
after its form closes. So the Kindle app, the mail app that emails it, and
whichever app you pick, are allowed to read that edition's file until the
phone restarts.

## 7. What happens to articles you didn't read

- **Delivered means done.** An article appears in one edition. Delivered
  links are remembered for a year, so a source removed and added again, or
  the same story in two sources, isn't delivered twice.
- **Stars.** Starring an article puts it in the next edition, whatever its
  state: waiting, delivered (this is how you bring one back), skipped
  or expired. Stars never expire. Delivery clears them, on every copy
  of the link; an edition that's never sent gives its articles back with
  their stars, each in the state it had before (a starred delivered article
  goes back to delivered), except one skipped while in it, which stays
  skipped. A star on a source left out of the paper still goes in;
  removing a source removes its stars.
- **The mark steps round.** A tap on a waiting article's `●` says you've
  read it: `✓` "Read". It never goes in an edition, its star
  goes, its link is remembered as sent and other waiting copies of it are
  used up, as when an edition goes out. A second tap skips it instead:
  `○` "Skipped" (`SKIPPED`), which takes all of that back except the
  star, so a skip reached this way is the same as one from selection. A
  third puts it back to waiting, or back in its unsent edition.
  - Skipping takes back only what that article's own `✓` did. The copies
    it used up come back, found again now like any article marked not
    done. Its link is forgotten only if that `✓` is what remembered it: a
    link that went out before keeps its memory, and the day it went.
  - A copy that another article's `✓` used up shows the same `✓`. Tapping
    it skips that copy alone: the article you read stays read, and its
    link stays remembered.
  - An article in an unsent edition steps round the same way: its book
    can't change, but done or skipped it won't come back for another.
  - If the edition is then sent, a skipped article in it stays skipped
    (`○`), not sent, and so does a waiting copy of its link in another
    source. Its link is remembered, since the book carried it. Tapping it
    back to `●` afterwards (or an Undo that lands after the send) is asking
    for it: it waits again and can go out again.
  - One that was sent in an edition only goes between `✓` and `●`: what
    went to the e-reader was never skipped. Tapped back to `✓`, it says
    "Sent" again with the day it went, however it's marked done: by its
    mark, or by reading or hearing it to the end. So do expired ones go
    between `○` and `●`. One read in tt-rss can be skipped.
  - Not done, it waits its turn with the others, unlike ★, which
    puts it in the next edition. It counts as found again, so it gets a week
    before it expires.
  - A batch skipped from selection has one Undo.
- **How it ended** is kept with each done article: sent, read on the
  phone, heard on the phone, read elsewhere, skipped or expired. The row
  says "Sent", "Read" (for read, heard and read elsewhere alike),
  "Skipped" or "Expired"; the finer record is for what tt-rss is told.
  Bringing it back clears it. An article starred from done
  and taken into an edition gets it back with its state if that edition
  is never sent. Articles done before the app recorded this say what
  can still be told: one that was in a sent edition says "Sent", one
  finished in an edition never sent says "Read", and one that
  was skipped, read in tt-rss or expired as read says "Skipped".
- **While an edition is being made** you can star articles but not unstar
  them, nor change the mark of one the build may be taking (a waiting one,
  or a starred one that's done): it may already have put them in
  the book. A batch is held whole, never half done.
- **Everything else expires.** Unplanned articles older than the source's
  keep window (7 days for news feeds, never for the reading list) quietly
  go. Curated lists keep only their newest 12 unread links.
- **Titles for curated picks.** A list that gives only a teaser (Arts & Letters
  Daily) has each pick's title looked up from its page in the background, as
  saved links do, retried for two days; a bot-check page's title is never taken.
- **Two setups, never mixed.** Your sites come from this phone, or from
  your own RSS server (tt-rss). The reading list and curated lists stay on
  the phone in both. It's chosen in onboarding and changed in Settings.
- **tt-rss:** each sync takes up to five unread articles from every feed, so a
  feed that posts monthly isn't crowded out by busy ones. Articles are marked
  read on the server a couple of minutes or more after delivery (and unread
  again if the edition is marked as not sent), so a send to the wrong app,
  marked as not sent straight away, usually never reaches tt-rss. A sync in
  those minutes marks it read only if tt-rss still offers it among its
  feed's newest five unread. One category can be taken instead of all unread,
  chosen in Settings › Where your feeds live; a new account starts
  with all.
  - **Starred in tt-rss goes in the paper** (off by default): what you star
    in tt-rss goes in your next edition, the way a star here does. One way
    only: there a star usually means "keep this", so delivering or
    unstarring here never touches it in tt-rss.
    - Each star goes in once. One kept for months isn't sent again, and nor
      is one you unstar here; unstarred and starred again in tt-rss, it is.
    - Stars already there when it's turned on are kept stars and stay out.
    - From any feed, left out or outside the category: a star is asked for.
      Not an article already delivered: starred after it went out, it's
      being kept.
    - tt-rss lists stars by the article's date, not when it was starred, so
      each sync lists them all, up to 10,000; past that, none are taken.
      It takes up to 50 new ones a sync.
    - One in an edition not yet sent is starred once that edition goes back
      (Mark as not sent, or replaced by a new one).
  - **Sync read status with tt-rss** (on by default) keeps done here and
    read there in step, the newest change winning. tt-rss doesn't say when a
    flag changed, so each sync works it out from what changed since the
    last one:
    - tt-rss hears "read" only of what reached you (`✓`): sent, or read or
      heard on the phone. A skipped or expired article (`○`) tells it
      nothing and stays unread there; here it stays skipped, though each
      sync finds it unread again. Not done (`●`) is unread there.
    - A sent edition tells tt-rss itself, two minutes after it goes (so
      "Mark as not sent" can come first), and tries four times. What that
      never told (tt-rss unreachable throughout) a sync tells, once the
      send is an hour old, for editions sent in the last week. The
      source's note that they weren't marked goes once nothing is left
      to tell. A sent edition deleted before tt-rss was told has its
      articles told one by one.
    - The one exception: moving a feed from the phone to tt-rss marks its
      skipped links read there whatever the switch below says. They arrive
      in tt-rss unread, and would otherwise all come back into the paper.
    - Changes made here go out first and are read back from tt-rss; only
      what it confirms counts as done. Where a mark stands at the sync is
      what counts: one stepped to `✓` and on before a sync is never told as
      read.
    - Marking an article not done tells tt-rss it's unread, once,
      whatever tt-rss was last told. A skipped article isn't asked about,
      so it may have been read there since (in tt-rss itself, or by
      **Start fresh**), and a sync that only found that out would take it
      straight back out of the paper.
    - Skipping an article that was read or heard here, and reported so,
      makes it unread in tt-rss again. Not when skips are marked read
      there, and not one you read in tt-rss yourself and then skip here
      (unless you tapped it back to `●` in between, which asks for unread).
      A skip reported while the switch was on stays read there after it's
      turned off.
    - Both are a note on the article to tell tt-rss "unread" once
      (`articles.tellUnread`), kept apart from what tt-rss last confirmed.
      The note goes when tt-rss confirms it, and when it no longer holds:
        - the article is marked `✓` again or sent, and is told as read like
          any other. One that had already gone out in a sent edition keeps
          what tt-rss last had, since only its edition tells tt-rss of it;
        - its unsent edition is let go;
        - it's skipped again: told as read if skips are read there, and
          otherwise left unread there;
        - the switch for skips is turned on: the skip is told as read;
        - read sync is turned off or on. Nothing is noted while it's off.
          Turning it on still tells tt-rss "unread" for a waiting article
          it last had as read, as it always has.
    - An article tt-rss can't be asked about (from before feeds were
      recorded on articles, or its feed gone from the account) is told
      "unread" once and taken on trust.
    - An article in an unsent edition that was reported read and then
      marked not done on its source's page stays read in tt-rss until the
      edition is sent or let go.
    - A sync tells tt-rss of what was marked on the phone: read or heard
      there. Sent articles are left to the marking that follows their
      edition, so Mark as not sent keeps its couple of minutes; articles
      sent before the app recorded endings aren't told at all, so turning
      read sync on doesn't mark years of them read.
    - An article tt-rss can't be asked about (its feed unsubscribed
      there, going by the last feed list) isn't told: it could never be
      confirmed, and would be told again at every sync.
    - Read in tt-rss while waiting here: done here too, so it stays out of
      the paper. Not if it's starred here (a star is deliberate; a read in
      tt-rss may just be opening it), nor if it's in an unsent edition.
    - **Read in tt-rss counts as** (shown with read sync on) says how such
      an article shows: **Read** (the default), `✓` "Read", or
      **Skipped**, `○` "Skipped", for a reader who marks things read there
      to be rid of them. It's for reads that arrive from then on; what's
      already recorded stays. Either way tt-rss has it read, so it isn't
      told again, and marking it not done here makes it unread there.
    - Marked unread in tt-rss after it went out: waiting here again, once
      it's among that feed's newest five unread.
    - Changed on both sides between two syncs: the change made here wins.
    - Off, nothing flows either way: tt-rss and the app keep their own.
    - **Mark skipped and expired articles read in tt-rss** (off by
      default, shown with read sync on): what you skip here is marked read
      in tt-rss at the next sync, skips from before it was turned on
      included, and an article that waits its week out without going in an
      edition is marked read rather than expiring, so the next sync marks
      it read in tt-rss too. Turned off, what hasn't been told yet stays
      untold; a skip from before the app recorded endings is still told,
      as it was made when every skip was. One published more than a week ago is marked
      read as it arrives: otherwise a never-picked feed's backlog would come
      through five at a time as each five went (a feed that dates its new
      posts in the past loses them this way). Marked not done, it waits its
      week like any other. It shows as "Expired". Only by
      age, and not while the account is paused: leaving a feed out or
      changing the category also drop waiting articles, and those stay
      unread there.
  - **The feed list.** Once a day a sync asks tt-rss for every feed the
    account takes articles from (in its category, if it has one), read ones
    too, with each feed's name, address and category. Until the first list,
    the feeds seen in the last month stand in. A failed list waits for the
    next sync; the sync itself has still succeeded. Changing the category
    lists the feeds again, and so does a feed sending articles that the
    last list didn't have (subscribed since), so it shows under its category
    at once rather than Uncategorized until the next day.
  - **Each feed is a publication** with its own page: leave it out or bring
    it back, its article text and cap, and its own recent
    articles. A feed left out isn't fetched, and its waiting articles go
    too, except starred ones. It stays in tt-rss and on the Left out list,
    so it can come back. Signing in as another user clears
    every feed's settings and the first user's articles, stars included,
    as signing in to another server does: feed ids belong to each tt-rss
    user. The same user signing in again keeps them.
  - **Start fresh** ("Back after a break?" in Settings › Where your feeds
    live), after a
    confirmation, marks everything that reached tt-rss more than two weeks
    ago read there (in the source's category, if it has one), starred ones
    included. Articles already waiting in the app aren't touched by it;
    with read sync on, any it marked read leave at the next sync. It
    needs tt-rss API level 15 (2020) or later: older servers ignore the two
    weeks and would mark everything read, so the app refuses and says so.
- **Housekeeping.** Only the newest editions keep their files on the
  phone: 14 of them, or the 7 or 30 chosen in Settings › Your edition.
  One number covers everything stored for an edition: its EPUB, and with
  it the natural voice's audio and the reader's choices in Listen. Older
  editions stay in the list but can't be opened, sent or listened to. One
  still ready to send always keeps its files, and one being made is left
  alone. The rest are cleared out after each edition is made, and at once
  when the reader chooses a smaller number. Listen lets go of an edition
  whose book goes while it plays. An article's feed text is dropped a month
  after it's delivered or expires; its row stays, so it's never re-offered.
  Feed text is kept to 500,000 characters, well under the 2 MB Android
  reads a row through: a bigger item loses its inlined pictures, or else
  its text, and its page is fetched instead. For the same reason a feed's
  titles are cut to 1,000 characters and an author to 300, and a post
  whose link or guid is over 4,000 characters (a `data:` link, say) isn't
  kept, since a cut link would lead somewhere else.
- **Deleting an edition** removes its file and contents. One that was ever
  delivered, or released as not sent (it could have gone out while its
  file was here), keeps its title reserved, since Send to Kindle would
  drop a repeat. One deleted while ready and never sent gives its title to
  the next edition. A ready edition's articles go back to the pool; a
  delivered one's stay used.

## 8. Onboarding (target: first edition in under two minutes)

1. **Welcome.**
2. **Where do you read?** Kindle, Kobo, Boox, PocketBook, KOReader, or
   "just the file". This picks the delivery method; KOReader asks for its
   folder. Kindle sets up email to the Kindle: its address (Next waits for
   one that looks like an email address, and an address not at kindle.com
   or kindle.cn gets a warning), the mail app to send with, and a reminder
   to approve the sending address on Amazon. **Use the Kindle app
   instead** shares to the Kindle app, with a short how-to: the Kindle app
   on the same Amazon account, the form's device and "Add to your library",
   and Library › Docs on the Kindle. Under each device's tip (and in
   Settings under **Send it myself**) a line says when an edition counts as
   sent and that **Didn't arrive? Mark as not sent** undoes it.
3. **Where do your feeds live now?** Three cards; tapping one answers and
   moves on, with no Next:
   - **I'll pick some sites** ("Newspapers, magazines, blogs, newsletters.
     Most people start here."): this phone's sources step.
   - **On my own RSS server** ("Tiny Tiny RSS. Your feeds stay there; the
     paper is made from them."): sign-in.
   - **In another reader app** ("Feedly, Inoreader and others: bring your
     list as a file."): this phone too, starting with the import step.

   Each card is a full-width bordered button with an arrow, one TalkBack
   button read as its title and description, with no selected state to
   show in colour. Below: "You can change this later in Settings." With
   sites already added on this phone, the server card asks first: "Remove
   the 3 sites you added?", **Remove and use my server** or **Keep them**.
   The answer is saved as the tap moves on. "Step N of M"
   follows the path: 4 steps for picking sites, 5 for a server or another
   reader app.
4. **From another reader app, bring your list:** "In Feedly or Inoreader,
   look for Export or OPML in settings. Save the file, then choose it
   here." **Choose the file** opens the system file picker; the step then
   says "Added 42 sites", what was there already, or a plain error with
   **Try again**. **Skip** (Next once sites are in) goes on to the sources
   step below, which the import counts towards. The result survives the app
   being closed in the picker.
5. **With this phone, pick your sources:** starter packs of well-known
   public feeds; paste any website (the app finds its feed, or, with none,
   offers to save the page to the reading list instead; TalkBack hears
   "Checking…", then what was found or why nothing was); import an OPML
   file (its folders are ignored: the paper has no sections; it's the
   import step's import: a file that can't be read or adds nothing says
   so above the count of what's added, and the button and Next wait while
   a file is read); or import
   saved links from Pocket or Instapaper, which alone are enough to start.
6. **With a server, sign in**, then see what's there: the address,
   username and password on the step itself, one message per cause when it
   fails (API off, wrong password, can't reach it), with what was typed
   kept, and **Use this phone instead**. tt-rss turns every sign-in away
   for 5 seconds after a wrong password, so one refused that soon after
   another says to wait 5 seconds and try again. Signed in, the same step says
   "Found 58 feeds in 7 categories"; the paper takes from all of them, and
   one category can be chosen later in Settings. Then **Also on this
   phone:** the reading list (with Pocket and Instapaper import) and curated
   lists. No starter packs. Going back to the question and choosing this
   phone signs out, so no half-made account is left; going back from this
   phone's sources and choosing the server removes the sites added there,
   and the question asks first. Back waits while signing in, and an import
   still reading stops before anything is removed.
7. **How much, and when?** A 10–90 minute slider, "A new edition every
   day", and a "Ready by" time.
8. **The first edition** builds right away, with its progress on Today.

Tap cards are for a single choice that moves you forward with nothing else
to set on the page; multiple choices are checkboxes; a choice with a usual
default on a page with more to set stays a radio group (Where do you read?,
whose Kindle and KOReader answers ask for more on the same page).

## 9. Screens

- **Today** (home): when the next edition is due, how many starred articles
  will go in the next one (only when some will), and the latest edition's
  card. Tapping anywhere on the card opens the edition.
  - On a debug build from CI (the live channel), a line under the masthead
    says when a newer test build is out. The app asks GitHub when it comes
    to the front and every six hours in the background, at most every three
    hours; a local or release build never asks.
  - The live build then updates itself:
    - it downloads its own ABI's APK into its cache, on Wi-Fi or another
      unmetered network only (about 50 MB);
    - it checks the file before anything else: the same package, a newer
      build and version code, and signed with the same key as the running
      app. A file that fails is deleted, and that build isn't fetched again;
    - it installs with Android's PackageInstaller once no edition, audio,
      natural voice download or feed move is running, Listen isn't
      playing and the app isn't open; otherwise it tries again later;
    - a picker the app opened (import, export, Save to, the delivery
      folder) counts as open: the app waits for its answer, through a
      rotation or Android ending it meanwhile. Starting the app afresh, from
      anywhere, lets go of a picker that was never answered;
    - a phone too full for Android's copy isn't the build's fault: it tries
      again on a later check, once storage isn't low, and never gives up on
      it. Tapped, Today says it installs once the phone has room;
    - Android asks the reader to confirm the first time after a browser
      install, and every time before Android 12: a notification, "Build N
      is ready. Tap to install.", opens the question;
    - it needs "Install unknown apps" allowed for NewspapeRSS; without it a
      notification and the line say so and open that setting;
    - a build that can't be downloaded, or fails to install three times,
      is given up on until a newer one is out.
  - So the line reads "Downloading test build N", "Test build N downloads
    on Wi-Fi. Download it now", "Test build N is ready. Install it" (tap
    installs now, unless an edition, audio or Listen is under way), or
    "Test build N is ready. Allow installing it". With none of those, it is
    the browser link: "Test build N is out. Download it".
  - Release builds have none of this: the code and the install permission
    are in the debug source set only, and `check` fails if a release's
    merged manifest asks to install apps.
  - The card previews what's inside, as the book's contents page opens: the
    first three headlines in order, each with its source (★ if you starred
    it) and reading time, then "and N more". A failed edition shows none:
    its articles went back to wait.
  - Every card has at most one button, the next step:
    - ready: **Send**, or **Read** on a Boox, where reading it the first
      time is the delivery; under it, "Sent it another way? **Mark as sent**";
    - read or skipped (finished on the phone, see section 6): none, as for
      a sent one. Its line says "8 articles · about 33 min · read", the
      build status and **Make another edition** take the lead as after a
      send, and TalkBack says the change if it happens while Today is up.
      The same once a newer edition has let it go: headlines, no note, and
      **Mark as sent** in its ⋮ menu;
    - sent: **Read** on a Boox. Everyone else reads it on their e-reader,
      so the card has no button and its last line is a link: "and 5 more ›".
  - The rest is in a ⋮ menu at the card's top right ("More options for" the
    edition's title, for TalkBack), shown only when it has something:
    **Open on this phone** (not for Kindle or Kobo, who get the book by
    sending it), **Send** on a Boox, **Send another way** (the share sheet,
    when Send emails a Kindle), and once sent **Send again**, **Didn't
    arrive? Mark as not sent** and **Open the Kindle app**. A finished
    edition's has everything a ready one offers: **Read** (on a Boox),
    **Send**, **Open on this phone**, **Send another way** and **Mark as
    sent**.

  **Make an edition now** is the main button only before the first edition;
  after that it's a quiet **Make another edition**, since today's paper is
  done. A failed build or edition offers **Try again** after saying what
  went wrong. One released as not sent wasn't a failure: its card offers
  **Mark as sent**, and **Send** in its ⋮ menu, while its book is here, as its page does, and **Make
  another edition** below. Earlier editions are listed below.
- **Edition:** the same button as Today's card, and its contents. Its
  status line ("Ready to send", "Sent", "Read", "Skipped", "Not sent", or
  "Couldn't be made" for a build that failed) is
  said by TalkBack when it changes. The tap in the contents that leaves
  nothing waiting says so in a snackbar, "Edition read: nothing left to
  send" or "Edition skipped: nothing left to send", with **Undo**; TalkBack
  hears it once, from the snackbar, and finished from anywhere else, from
  the status.
  - **Undo** puts that article back exactly as it was, its star included.
  - It's there only while the tap can be taken back: once the edition is
    sent or let go, or the article is marked again from anywhere, the
    snackbar goes, and a tap that still reaches it does nothing.
  Under them, **Listen · about 9 min** reads the edition aloud (see
  Listening, below). Its ⋮
  menu has the card's menu, then **Save a copy…** while the book is on the
  phone (Android's save dialog, to keep the EPUB itself where you pick; the
  share sheet often has no Files), above **Delete edition**. Tap an article to preview it, read
  straight from the EPUB with nothing fetched from the network, and drawn by
  the app: bold, links, numbered lists,
  tables, code and pictures, close to the e-reader's page (each e-reader sets
  its own fonts and margins; `tools/render-epub.sh` draws the book itself).
  Text is at **Aa**'s size, on top of Android's own font size. **Aa** in the top bar sets
  its text size (Small to Largest), the same size as Settings › Article
  text size, so changing either changes both. At Larger and up (or as large
  through Android's font size), paragraphs are left-aligned rather than
  justified, so a narrow screen doesn't open wide gaps between words; a
  change applies to the page on screen without losing the reader's place.
  Every article ends in a quiet "Next: *title* · *source* · *minutes* →" line like the
  book's, short ones too (the book has it only after long ones, and without the arrow),
  and the last in "That's all for today." The whole line is the link. It opens the next
  article in place; the title and **Share** follow the page on screen.
  **An article left part way keeps its place.** The paragraph at the top of
  the screen is remembered as the page scrolls, for the 200 articles most
  recently read in, and the article opens there the next time, after the app
  has been closed too, with a line in the margin beside that paragraph until
  the page moves. Its row on the edition's page says what's left ("11 min left
  of 24 min", a half-filled dot and a line showing how far through). The place
  goes by the article, so it follows one that goes back into a later edition.
  Back at the top, read to the end ("Next" followed) or heard to the end,
  it's forgotten. An article marked done another way opens at its top and
  shows no place, which comes back if the mark is undone.
  The headphones in the top bar (**Listen from here**) start Listen at the
  article on screen, from the paragraph at the top of the page (its beginning
  when it hasn't been scrolled), in the same view: the player comes
  up under the page, with ✕ (**Stop listening**) at its bottom right, which
  takes the player away and leaves the page to read. While Listen has this edition,
  the sentence being read is tinted and underlined and the page follows it
  (scrolling away stops that, until **Back to where it's reading**). While the
  voice reads an article, the screen on or off, the article's place moves on
  with the voice: stopped, the article opens where the voice got to. Only
  onward: a voice behind where the reader has read to leaves their place, and
  an article opened at that place doesn't scroll back to a paused voice (it
  does once the voice plays). While the voice plays an article the place is
  the furthest it has been heard or read to, and scrolling doesn't move it. A
  transcript's guessed line (no timings) is no place: there the scrolling is. A tap on
  a sentence reads from it while it plays, and does nothing but links while
  paused. The page and the voice stay on one article: the voice going on
  turns the page, and "Next" or a link to another article moves the voice.
  **Share** in the top bar sends the article's original link to Android's share sheet;
  it's hidden when an article has no web link. Selected text shared from the
  page (long-press, then **Share** in the selection menu) carries that link
  too, on its own line under the quote, with the article's title as the
  subject. A footnote's marker goes to its note.
  **Go to *Quanta Magazine*** in the top bar's ⋮ opens the page of where the
  article came from — a tt-rss feed's own page, the reading list, or the
  source's — which is where its cap, its article text, leaving it out and
  marking it read or unread are. It names the article on screen and follows
  it, as Share does, so a "Next" changes which source it offers. It isn't
  there for an article whose source has since been removed, nor for a tt-rss
  article that doesn't name its feed, an account having no page of its own,
  nor for a phone feed on its way to tt-rss, which Sources hides as well.
  A feed is named as the account lists it now, so a feed renamed there is
  offered under its new name.
  **Send for a look…** in the top bar's ⋮ (also
  only with a web link) is for an article that came out wrong: it first says the
  report is a public GitHub issue, then opens GitHub's new-issue form in the
  browser with "Extraction: *title*", the article's address and the app's version
  filled in, for the issue check to compare with the page. In debug builds, an
  article whose site turned the app away (a refusal or a bot check) also carries
  what the site answered the last time: the status, every header's name, the
  values of a few that name a blocker or cache or give the blocker's own score,
  which cookies it set (not their values), and the start of the block page, with
  anything shaped like a network address taken out; and how often that site
  turned the app away in the last 7 days ("example.com, last 7 days: turned away
  3 of 12 times"), counted only for pages asked for and either read or refused.
  The dialog says so. The app keeps the last 20 such answers, and two weeks of
  counts by site, on the phone; only the reported article's site goes in the issue.
  On a post the episode
  detector judged (debug builds), it first asks what's wrong: "The article came
  out wrong", or "It's labelled “Episode notes”, and it's…" with the other kinds
  to pick from. A wrong label opens "Episode label: *title*" with the post's
  address, the label it got and the one picked, so the post can become a case in
  the episode corpus. Large pictures that stand
  alone fill the width (small ones keep their size).
  **Delete edition** is in the ⋮ menu, and asks by name, saying what happens
  to the articles (an unsent edition's go back for the next one; a
  finished one has none left to go back). An article that went in because it was starred says
  "You starred it". On delivered editions each article has a trailing **☆** to
  bring it back ("Didn't get to one? Tap ☆ to bring it back.").
- Each article in an edition's contents has the same mark as on a
  source's page (`●` waiting, `✓` sent or read, `○` skipped or expired), and a tap steps it
  round the same way. On `●` it marks the article **done on its own**: read
  on the phone in this edition.
  It won't come back, its link is remembered as sent,
  and tt-rss marks it read, whether or not the edition is ever sent; if a
  newer edition lets this one go, only its `●` articles go back. The next
  tap skips it, and the one after brings it back: into this edition while
  it's unsent, otherwise for
  the next. In a sent edition the articles that went with it only go
  between `✓` and `●`; one read on the phone before it went steps round
  like any other read one. A done row says how it ended in place of its source and
  minutes ("Read", "Skipped"); in a sent
  edition only the rows that didn't go with it do. In a ready edition, done
  rows are dimmed so what's left
  stands out; in a sent one, where nearly every row is `✓`, only a `○`
  one is. A waiting
  article (its edition let go) can't be marked while an edition is being
  made, which may be taking it: the tap says so ("Your edition is being
  made, so nothing was changed…"), as on a source's page. The app marks an article done this way
  itself when it's finished on the phone: Listen plays it to its end (not
  ⏭, and not when the voice couldn't say a line of it), or its "Next" line
  is followed in the article view: either way it's "Read". The last article has no
  "Next" line, so
  it ends in **Mark as read** in its place, which says "Read ✓"
  once it has reached you. One you skipped hasn't: it still offers
  **Mark as read**, and tapping that, following "Next" or hearing it through
  makes it read or heard on the phone after all. Never the other way:
  going back to one doesn't bring it back. tt-rss hears about only the article tapped, so a read
  or unread made there since the last sync stays. Sending the edition
  makes "Sent" only the articles still waiting in it: one already read or
  heard keeps that, and one you skipped stays skipped (see "What sending
  marks" in section 6). Marking a whole sent
  edition as not sent brings back all the articles that went with it.
- **Episode labels** (debug builds): a post the episode detector judged to be
  more than an article says so under its title, in an edition's contents and a
  source's newest articles: "Episode notes", "Transcript of …", "Audio version of
  “October 15”", or "Has an audio version" on the post a reading belongs to. The
  article screen has a banner at the top of the page, for the article on screen, saying
  what Listen does with it. It and Listen's notes ("Playing its episode", the
  voice's note) are the page's first row and scroll away with it, so the
  screen is the article's; an error and "You've heard the whole edition." stay
  put. It comes from the choices Listen makes as it opens the
  edition (its Settings › Listening ticks, the source's switch, the audio's
  length, a recording already played by another post), worked out again when the
  article screen opens or the ticks change; none shows until then. So:
  - "Episode notes. The episode itself plays after the edition.", or why not: "No
    episode audio found.", "Its transcript, “…”, plays the episode in its place.",
    "Its episode already plays after the edition, with “…”."
  - "Transcript of “…”. Listen plays the episode in its place.", or why Listen
    reads it: no audio, a 5-min preview, a length that isn't known or doesn't
    match, or "Its episode plays with “…”."
  - "Has an audio version, “…”." or, for an article whose own audio is a reading of
    it, "Has a recorded reading.", then "Listen plays it in its place."
  - Switched off in Settings, a banner says so with a link: "To play the episode
    itself after the edition, turn on Episode notes in Settings › Listening."
    Switched off for the source: "You've turned off episode audio for this source.",
    "this source" a link to its page.
  - An audio version (a narration posted beside its post): "Listen plays it with
    that post." when its post is in the edition and plays it, and Listen passes over
    its page, which counts no time of its own; "Listen plays it here." when its post
    isn't, and its page plays the recording after its heading, as a narrated article
    does. Switched off, or with no audio, it says so, and the voice reads its page.
  - A page with nothing to say is passed over the way the listener was going: ⏮
    goes on back past it.
  A pair's title is cut to about 45 characters, so the banner fits.
  If those choices can't be worked out (the edition's book can't be read),
  there's no banner: nothing is guessed from the post's kind.
  A source that posts episodes says how often, among its newest judged posts, in
  its settings sheet: "Posts episodes: 9 of the last 17 posts". Release builds
  never judge posts, so show none of this. See [episodes-design.md](research/episodes-design.md).
- **Listening:** an edition read aloud by the phone's own text-to-speech
  voice, made for a walk with the phone in a pocket and the odd glance at
  it.
  - What's read: each article's source, title and author, then its text
    and the closing page, in book order. A picture is one line from its
    caption or alt text ("Image: Tait's table of knots"), or "An image."
    The date, reading time, link to the original and "Next" line aren't
    read; nor are footnote markers.
  - **Recorded readings** (debug builds): an article with a recording of
    itself plays it in its place. That's an audio version posted beside it,
    or its own audio when that's within a quarter of its text read aloud
    (an hour's episode isn't a reading of ten minutes' text). The voice
    reads the source, title and author, says "Now its recorded reading,
    12 minutes.", and the recording plays the rest: from the phone once
    it's downloaded (see below), streamed until then. Sentences are
    tinted as it reaches about their share of it, and a tap plays from about
    there. A pause, a call or a speed change plays on from where it got;
    ↶ goes back to the sentence's start. Above the page: "Playing its recorded reading · 12 min" with
    **Have the voice read it instead** (paused, "Paused in its recorded reading", the switch still there, and a choice made then waits for Play), kept for that article, and back with
    **Play its recorded reading**. The podcast log records each switch, how
    far each recording got when it stopped or ended, and, as an edition
    opens, which pages play a recording, and why each transcript the voice
    reads has no episode to play. A recording that won't play (offline,
    gone) hands back to the voice from where it got. See
    [episodes-design.md](research/episodes-design.md).
  - **Which recordings play** (debug builds) is set in Settings ›
    Listening under Recordings: a tick for each kind of post, all ticked by
    default, named as its banner names it: **Transcripts** (play the episode
    in the transcript's place), **Narrated articles** (play the narration in
    the article's place: the article's own, or its audio version's), and
    **Episode notes** (read the notes, then play the episode after the
    edition). None ticked, the voice reads everything. The section's line
    says a recording that needs a subscription or a sign-in can't be
    reached, so the voice reads that post: the app can't tell every such
    case, so it says the rule once. A change is used from the next edition
    opened in Listen; one already open carries on as it started, so the
    voice doesn't change part way through.
  - **Its recordings in Listen**, a switch in a source's settings (debug
    builds), shows on a source with a recent post that could play one (a
    reading, its audio version, or a transcript with an episode), or while
    it's off. Off, the voice reads that source's posts, readings and
    episodes alike, and its notes posts' episodes don't play after the
    edition; on a tt-rss account it's each feed's own. It's read
    each time an edition opens in Listen, so one already open carries on
    as it started. The per-article choice above stays for "not this one".
  - **Transcripts** (debug builds) play their episode in their place the
    same way: its own audio, or else its notes post's. The voice says "Now
    the episode itself, 1 hour 27 minutes.", and the note above the page
    reads "Playing its episode · 1 hr 27 min". Only when the episode's
    length is known and is half to twice the transcript read aloud:
    shorter is a preview, longer a transcript of part of it. Listen's
    times count the episode's length, not the transcript's. Each
    recording plays once an edition; a second post with the same one is
    read by the voice. Past its heading, the page doesn't tint or follow
    a line while the episode plays: where it is can only be guessed from the transcript's
    length, which intros, ads and edits put tens of seconds out, so a note
    says the transcript has no timings. A tapped line still plays from
    about there.
  - **Episode notes** (debug builds) are read by the voice in their place,
    with "The episode itself plays after the edition." after their title
    (once, and in the natural voice too), and their episode plays once the
    edition is over: after "That's all
    for today", each on a page of its own, in book order. The first starts
    with "After the edition, 2 episodes." (the closing page sounds like the
    end). The voice reads the show and the episode's title, says "Now the
    episode itself, 38 minutes.", and the episode plays. An
    episode a transcript already plays in its place isn't played again.
  - **Recordings are downloaded** (debug builds) once an edition is made,
    so Listen needs no connection: the ones Listen would play for it, by
    the settings above. Settings › Listening has **Download recordings**:
    **All** (the default), **Only those that replace an article**
    (not the episodes after the edition) or **Never**; and **Download over
    mobile data**, off by default, so they wait for Wi-Fi. A change is
    caught up for every edition that still has its book, newest first.
    With no kind of recording ticked under Recordings, these are greyed,
    keeping their choice, under "No kind of recording is ticked above, so
    nothing is downloaded."
    - Until one is downloaded, or if it can't be, it streams as before.
      Only a whole file is played: a part-fetched one waits under another
      name, and carries on from where it stopped if the server names the
      file exactly (a strong ETag and a length); otherwise it starts
      over. One that won't play
      falls back to the stream from where it got, then to the voice.
    - A download is its edition's: it goes when the edition's book goes
      (as many keep theirs as **Keep on this phone** says: 7, 14 or 30)
      or the edition is deleted, and not
      before, heard or not. Two editions with the same recording each
      keep it, stored once.
    - Never stops new downloads; the ones already here stay and are
      still played. Part of one that's no longer wanted is deleted.
    - Not downloaded: an address that isn't on the web, a file over
      500 MB, what's plainly not audio (a web page, JSON, XML, a
      picture, a playlist), one the
      server refuses, or one that failed four times. With under 100 MB
      that would be left free, downloads wait.
    - The section shows the space they take. **Delete all audio** deletes
      them along with the natural voice's audio, and its line gives both
      sizes; without the natural voice it's on Listening itself as
      **Delete downloaded recordings**. Deleted ones aren't downloaded
      again (they stream); later editions' are.
  - **In the natural voice**, what's said around a recording (its heading,
    "Now the episode itself…", "After the edition…") isn't a line of a page,
    so Kokoro makes it as short clips once an edition's pages are made, and
    Listen plays a clip wherever there is one. Without one (not made yet,
    not English, or one that took the app down twice running while made,
    as for a line), the phone's voice says it.
  - **A page that plays a recording isn't made in the natural voice**
    beyond that: nobody hears a two-hour transcript read under its episode,
    and making one took Kokoro longer than the episode runs. An audio
    version that's passed over has nothing made either. The edition's audio
    is ready without them, and their pieces of its bar are filled.
    - **Have the voice read it instead** is the phone's voice at first, and
      asks for the page: it's made the next time the phone charges, and the
      natural voice reads it from then. Chosen before the audio is made, or
      while the edition's other pages are being made, the page is made with
      the rest. Back with the recording, what was made stays. Until it's
      made the quiet line says the audio hasn't reached the article yet.
    - A page that no longer plays its recording when the edition is opened
      in Listen (its kind unticked, its source's recordings switched off)
      is treated the same: the phone's voice, and made at the next charge.
    - With the natural voice turned off, neither asks for anything. A page
      turned to the voice then is asked for when the natural voice is
      turned on, or the edition's audio asked for; the other when the
      edition is next opened in Listen.
    - An edition's audio is finished only when every page is made or left
      out. One said to be finished with a page that's neither stops being
      finished when the edition is opened in Listen, and the page is made
      at the next charge.
    - A recording that won't play is read on by the phone's voice, with
      "From here, your phone's voice: the audio left this article to its
      recording." Nothing is made for that: the connection may be back
      tomorrow.
    - Audio made before this stays. A page that was part-made isn't
      carried on unless the voice is chosen.
    - If the maker can't find which pages play a recording, it makes them
      as any other page (all but those already left to a recording) and
      looks again the next time the edition comes up: audio nobody may
      hear, rather than a page without any. A page too deep or too large
      to read is just not known to play one.
    - The audio log says which pages were left to a recording, why one
      was made after all, and when the recordings couldn't be found.
    - The page shows a mark every 30 seconds ("0:00", "0:30"), tinted as
      the episode reaches it: a pause, a call or a speed change plays on
      from where it got, ↶ goes back to the last mark, ↷ skips 30 seconds,
      and a tapped mark plays from there. An episode's length comes from its feed, or from its file's
      first bytes when the edition is made; without one, a single line.
    - They aren't the edition's: the contents list them as "Episode", the
      player says "Episode 1 of 2", and the edition's times
      leave them out. The edition's bar shows them after a gap, a short
      piece each whatever their length, so an hour's episode doesn't
      flatten the articles. In the edition, "Then 2 episodes ›" under the
      bar goes to the first. On one, the times are its own ("Episode 1 of
      2 · 12 min in · 46 min left"), and "Tap a time to play from there."
      sits above the marks. Past "That's all for today", reached from the
      last article, the edition counts as heard; an episode played on its
      own, or ⏮ back from one, leaves the edition's place alone.
    - Each episode keeps its own place (by its audio's address), apart
      from the edition's: run on into from the one before, it carries on
      from there, and heard to its end it's marked heard (⏭ past it
      isn't hearing it). The edition's page lists them under **After the
      edition**, with how far each got ("23 min of 58 min heard",
      "Heard", nothing until its audio has played); a tap on the row
      plays one from its place, straight from the page. Picked from the
      contents, "Then 2 episodes ›" or a car's list, it's from its place too.
    - There's no switch back to the voice, which has nothing to read for
      them. One that won't play (offline, gone): "The episode won't play
      right now.", and on to the next.
  - Between one article and the next, in either voice, a pause of about
    4 seconds: a moment's quiet, a soft breath of sound with a page
    turning, then the next article, so the listener can change contexts.
    Skipping with ⏭ has no pause. During it, ↶ goes back to the end of
    the article just heard and ↷ starts the next at once; pausing stops
    it, and Play starts the next article.
  - It reads a sentence at a time. ↶ goes back to the start of the
    sentence, or the one before if it has only just started; ↷ skips one;
    ⏮ ⏭ move by article (⏮ restarts the article after its first few
    sentences). Speed steps through 1×, 1.2×, 1.5× and 0.8×, and is kept:
    it's the same speed as Settings › Listening.
  - There is no separate playing screen: Listen plays in the article view
    (see the article preview above), the player under the page. Tables are
    read a row at a time, the row being read tinted. The page moves a
    screen at a time: a sentence already on screen leaves it where it is,
    and one that isn't turns the page to put it near the top, as each
    move redraws an e-ink screen. Heard to the end, the page says "You've
    heard the whole edition." The bar under it is the edition, one piece
    per article.
  - It keeps playing with the screen off, with Android's media controls on
    the lock screen, headphones and in the car: there back and forward move
    by a sentence, as a podcast app's skip a few seconds, and the media
    notification's second pair of buttons by article. A call or another app's
    audio pauses it; after a short interruption it carries on. Unplugging
    headphones pauses it.
  - While an edition is open in Listen, playing or paused and not yet
    heard to its end, a bar along the bottom of every screen, over the
    tabs, says what it's reading ("Listening · Quanta Magazine" and the
    title) with play and pause, and ✕ to stop listening, which puts it
    away and keeps the place. A tap opens the article the voice is on, the
    player under it (see the article preview above), on the tab it was
    tapped from; the bar isn't shown over that edition's articles. So do
    the media notification and the edition's Listen. There the closing page
    and the episodes after the edition are drawn too (an edition heard
    through has finished by itself; one with an article still waiting
    stays ready to send), and **Contents** in
    the top bar lists the edition: picking one moves the page and the
    voice. After an error the bar goes: the article view says what's wrong. While an edition opens, as when
    switching to another, it stays and says "Opening the edition…" with a
    still hourglass. No progress bar or spinner, as each redraw
    flashes on e-ink. It appears once Listen has been used since the app
    started: showing it never starts the voice.
  - It stops at "That's all for today", not running on into anything.
  - Where it stopped is kept for the ten most recent editions: the
    edition's button says **Resume · 3 min left**. Listening to a newer
    edition with an older one left part way asks "Finish Wednesday Morning
    Edition first?"
  - An article in a language the phone has no voice for is read in the
    phone's own, with a note offering Android's download of that voice.
  - Listening doesn't count as delivering the edition.
- **Sources:** one plain list, ruled between rows. Nothing on it moves by
  itself, so e-ink doesn't redraw it, and TalkBack can jump by heading.
  Only a tt-rss category folds, when its heading is tapped.
  Tapping a row opens its page; a row has nothing else to tap.
  - **Without a server:** the reading list, then each source in your order
    with its health ("Full articles", "Summaries only", "Site blocks
    fetching", "Failing for N days"). No headings, and nothing about servers.
  - **With a server**, one list, not split into tt-rss and this phone:
    nearly everything on it is tt-rss's, and the account's settings are in
    Settings. Top to bottom:
    - **Only when something needs doing**, a banner above the list (so one
      that appears later isn't scrolled out of sight; at most a third of
      the screen, scrolling within it, with TalkBack hearing it as a
      heading and when it appears): **Sign in to your
      tt-rss** with no working account; otherwise what's wrong in words
      ("⚠ Couldn't reach tt-rss. Since 6:10 AM. Showing what it last
      listed.", or that it's left out of your paper) with **Settings**, which opens
      Settings › Where your feeds live. Nothing when all is well.
    - **The reading list.**
    - **Still on this phone**, a heading, only while there are phone feeds
      in the paper (one left out waits on the Left out page, and isn't
      counted or offered for moving until it's brought back):
      a banner, "8 feeds are fetched by this phone, not your tt-rss", with
      **Move them to tt-rss** (only with a working account), then those
      feeds. Above the server's feeds, since it asks for something; it goes
      once they're moved.
    - **Moving them:** a sheet lists every phone feed, ticked. One tt-rss
      already has at the same address says "Already in your tt-rss: just
      removed here". One category for the new ones (the paper's, else the
      last used; a different one is warned about), and "Their settings here
      come along". **Move N** starts it in the background; the banner then
      shows stepped lines, "✓ Aeon · subscribed", then "Moving 5 of 8 ·
      Quanta Magazine", changing once per feed. At the end a snackbar says
      "Moved 8 feeds to your tt-rss". If some couldn't move, the banner says
      "Moved 5 of 8", why each other one didn't, and **Move the other 3**,
      which opens the sheet with just those ticked. If tt-rss stops
      answering, the rest stop with it rather than each waiting in turn.
    - **What a move does:** each feed is subscribed in tt-rss (or found
      there), then its settings are carried onto its tt-rss feed: article
      text, the cap, Skip posts with nothing free, its recordings in Listen, left out,
      and what the text check learned. A feed left out on the phone stays left out in tt-rss. The phone
      feed stops fetching and leaves Sources at once, but it's only deleted
      when nothing starred, waiting or in an unsent edition is left in it:
      until then editions still take from it (only its stars, if it was
      left out before the move), so stars are kept, and for
      two weeks after an edition with its articles is delivered, so Mark as
      not sent still brings them back. A link already delivered, or marked
      read on the phone, isn't delivered again when tt-rss brings it.
      Signing in as another tt-rss user makes feeds still kept phone feeds
      again, to move into that account if wanted.
    - **The server's feeds:** each category a heading with its count and
      an arrow ("News, 9 feeds, Expanded" to TalkBack), pinned at the top
      while its feeds scroll by; its feeds A to Z under it. Tapping the
      heading folds the category to just that line, and folded categories
      stay folded, kept by name in the app's settings. Feeds with
      no category go under **Uncategorized**, last. A line under a feed only
      when it says something: "tt-rss couldn't fetch it last time" for a feed
      tt-rss's own fetcher failed on, "Not fetched by tt-rss yet" for a feed
      just added, "Never fetched by tt-rss" once that has lasted a day (tt-rss
      records a failed fetch as an error, so a feed never tried most likely has
      its updates turned off; its page says so, with **Its settings in tt-rss ↗**
      opening the feed's settings in tt-rss's preferences), "Nothing new in 3
      weeks" for one that has stopped posting
      (in months past two), or its own settings ("Feed's text", "Full page",
      "At most 2", "Skips posts with nothing free"). For the quiet line, each sync looks
      at every article in the account since the last one it saw, read or
      not, in one request (the first looks back over the newest thousand):
      a feed read on the laptop still counts as posting. tt-rss deletes old
      articles, so a feed with none seen counts from when the app started
      watching it, and says so only three weeks after that. Each opens its own page (its settings end with
      "In your tt-rss · category News"), which for a feed tt-rss couldn't fetch says that if
      this stays the feed may have moved or closed, with tt-rss's own words
      ("HTTP Code: 404"). "Last time", as tt-rss reports even a one-off
      timeout. A left-out feed doesn't say it: it isn't fetched for the paper.
    - **Feeds tt-rss couldn't fetch** are also named in a banner above the list
      ("⚠ tt-rss couldn't fetch 2 of your feeds last time it tried: Aeon and
      Wired. If this stays, check their addresses in tt-rss."), as their rows
      can be under folded categories. It's a heading, not announced as it
      changes.
      tt-rss fetches its feeds itself, so without this a dead feed just goes
      quiet. The error comes from tt-rss's feed list (once a day) and is
      updated at each sync for feeds with new articles, so a fixed feed
      stops showing as soon as it has posts. Right after Articles from changes,
      until the next check lists the new category, it says "Your feeds in
      Science show here after the next check" instead.
    - **Curated lists**, a heading, when there are any. They and the
      reading list stay on the phone in both setups, and are never moved.
    - **Not in your paper**, a heading, when either of these is there:
      **Outside News** ("43 feeds") when the paper takes from one category,
      whose page lists the other categories with their feeds, with
      **Change what goes in your paper** (the setting, in Settings › Where
      your feeds live). A row there doesn't open: such a feed has nothing
      to set. Its page, reached from an old edition's article, says "Not in
      your paper · outside the category your paper comes from" with the
      same link, and no settings; and **Left out** ("2 feeds", or "3
      sources" with a curated list among them), in the phone setup too.
      Its page lists everything left out, the phone's feeds and curated
      lists and then the account's feeds (under **On this phone** and **In
      your tt-rss** when there are both), each opening its page to bring
      it back. What's left out isn't in the lists above.
    - Every group (the reading list, Still on this phone, each category,
      Curated lists, Not in your paper) has the same heading, semibold
      serif in black like Settings' own (rust is for what you tap), and
      ends with a rule across the page. Shorter rules, starting at the
      text, divide the rows within one.
  - A source's page answers "what has it done for my paper?" first, then
    lists its newest articles; its settings are behind one row above them.
    Its ⋮ menu has **Open feed** (the feed's own address, unless the site
    link already opens it) and **Remove source**; with neither, there's no
    ⋮. A tt-rss account has no page of its own: its settings, and leaving
    it, are in Settings, and each of its feeds has a page.
  - **Top to bottom**, the same for a phone source and a tt-rss feed: the
    site's address as an underlined link (↗) under the title; the paper
    line; small notes; at most one action; the settings row; one rule.
  - **The paper line** is the first that applies: "Left out of your
    paper", the problem, "Not fetched by
    tt-rss yet", "Checking…", "2 articles in Tuesday's edition, not sent
    yet", "Last sent Sunday · 2 articles" (every article sent that day),
    "Waiting for your next edition", "Nothing sent from here yet", or "No
    articles yet". It never counts what's waiting. What went out, and what's
    in an unsent edition, are read from the editions' contents for this
    source (or tt-rss feed), not from the listed articles or their states:
    a busy feed's last delivery counts even when it's older than every
    listed article, another source's copy of the same link doesn't, and
    marking an article read or unread later changes nothing. An article
    marked sent by hand was in no edition, so it isn't counted.
  - **A tt-rss feed's page** also says what its account is doing: "Your
    tt-rss is left out of your paper · nothing new comes in" with **Bring
    back** (for an account an older version paused), or the account's
    problem when it's failing. Left
    out comes before both: it's the feed's own choice, and a left-out feed
    isn't fetched either way.
  - **A problem** (a failing feed, tt-rss couldn't fetch it, or never
    fetched it) has a mark, a heavier weight and red, so it reads on e-ink.
    Its notes say how long it has failed, what it means for the paper, and
    tt-rss's own words; a failing feed's notes start with its last delivery.
  - **The notes** say only what's worth saying about how it's doing: how
    recently it posted ("New articles today", "Nothing new in 5 weeks"), and
    "Last checked" only when there's a problem, nothing listed or the check
    wasn't today. What reads like a setting (summaries only, how often it
    posts episodes) is in the settings row and sheet instead. TalkBack reads
    the line and its notes as one.
  - **Leave out of my paper** is the one way to stop a source without
    removing it, the same for a phone feed, a curated list and a tt-rss
    feed. It asks first, saying what happens: the source stays (under
    Left out on Sources, or in your tt-rss) and isn't fetched, and its waiting
    articles go, except starred ones, which still go in your paper. Ones
    held by an edition not yet sent stay in it, and go too if that edition
    is let go (deleted, or replaced by a newer one). Left
    out, its page says "Left out of your paper" and offers only **Bring
    back**, which fetches it at once. On Sources it moves to the Left out
    page, whichever kind it is and whatever its category.
  - **The action**: **Bring back** on a source or feed left out, **Its settings in tt-rss ↗** when tt-rss can't or
    never fetched it.
  - **The settings row** is a tune icon, the rule in force, and ›: "1
    article an edition, more if there's room", or the site's own "At most 2
    articles an edition". Under it, small, only what else differs, in the
    sheet's order: "Summaries only", "Full page (your choice)", "Skips posts
    with nothing free", "Recordings off". Paused and left out are on the page instead.
    TalkBack reads it as "This site's settings: 1 article an edition, more
    if there's room, button" ("This list's settings" on a curated list).
    A left-out feed has no
    row: Bring back is all its sheet would hold, so leaving a feed out
    closes the sheet.
  - **Tapping it opens a sheet**, "This site's settings", fully open and
    scrolling at large text. In order, where each applies: **Leave out of
    my paper** (see below),
    **Article text ›** ("Automatic · full articles", "Automatic · summaries
    only", "Automatic · summaries only: the site blocks fetching the full
    page", "Automatic · still checking", "Feed's text" or "Full page"; a
    chooser of Automatic, the feed's text or the full page), the article
    limit with − and +, **Skip posts with nothing free**, and **Its
    recordings in Listen**. Then, small, how often it posts episodes, if it
    does: under the recordings switch, or on its own where a source's
    episodes have nothing to play in place. A tt-rss feed's sheet ends with
    "In your tt-rss · category Science". The sheet stays open across a rotation.
  - The app learns a tt-rss feed's site from the unread articles it
    fetches, so a feed left out, or one with nothing unread since, may not
    have one yet. Until the app knows a feed's site, the link at the top is
    the feed's front page (example.com for example.com/feed.xml).
  - These links open only web addresses. With no browser to take one, or
    on a long press, the address is copied and a snackbar says so.
  The list is headed **Newest articles**, with no count (it stops at the
  newest 30), and **Select** beside it, or under it at large text. With
  nothing to list, there's no heading: one line says "No articles from here
  yet.", or nothing when the paper line has said it.
  On a source's or feed's page, each article row is a status mark (`●` waiting, `✓` sent or read, `○`
  skipped or expired), the title, a details line and a trailing **☆**; tapping the row
  opens the original. The details line starts with where the article came
  from on a page that mixes them (a curated list, a tt-rss account), but
  not on a tt-rss feed's own page, whose title already says it. Two
  toggles, one per question:
  - The status mark steps round with each tap: `●` → `✓` (read)
    → `○` (skipped) → `●`; a sent article's only `✓` → `●`.
    Further taps undo it, so there's no Undo. It has no
    outline; a legend under the last row says what the marks mean, that
    they can be tapped, and how long an article waits before it
    expires (7 days; a curated list's legend adds that it keeps its newest 12). Its
    touch area is 48dp, though the mark is narrower so titles line up.
  - The star (a 48dp target) puts the article in the next edition and
    turns into **★** on an outlined disc.
  A row already in an unsent edition can still be marked read or skipped: its book
  can't change, but if that edition is never sent the article doesn't
  come back for the next one, and put back to waiting it's back in the edition.
  It has no star (it's already going), but keeps the slot so titles line
  up.
  Done rows, whatever their mark, have a dimmed title, in a lighter weight
  as well as a muted colour so it shows on e-ink, so what's still to come
  stands out. A starred one isn't dimmed: it's going out again.
  The details line ends with where the article stands: "Waiting, N days
  left" (it expires 7 days after it was found; curated lists and saved
  links just say "Waiting"), "In your next edition" (starred, from a source left
  out too), "In Thursday's edition", "Sent Wednesday"
  (when its link last went out), "Read" (read or heard on the phone, or
  read in tt-rss), "Skipped", "Expired" (it waited a
  week, or the list moved on), or "Skipped: nothing free".
  - **Select** (or pressing and holding a row) enters selection mode:
    checkboxes take the status marks' place, the top bar says "N
    selected", and a bar at the bottom has **☆ Next edition** and
    **Skip N** (counting waiting articles and those in an unsent
    edition). One Undo covers
    the whole batch. Back or ✕ leaves without changing anything.
  - With TalkBack, the mark is its own button, named by what the next
    tap does ("Mark <title> read", "Skip <title>", "Put <title> back to
    waiting"), with the row's word as its state ("Waiting", "Sent",
    "Read", "Skipped", "Expired"; "Skipped" for a paid post left out with
    nothing free, as its row says).
  - Nothing moves: a row marked stays in place, and
    entering or leaving selection doesn't shift the list, so e-ink
    doesn't redraw it.
  - **Without a server**, **Add a source** finds a site's feed and adds it
    to the phone, offers the curated lists, or saves a page with no feed to
    the reading list. The ⋮ menu imports or exports OPML; an import says
    what it added and how many were there already, in onboarding's words.
  - **The finder** looks for a feed in turn: the address itself, the feeds
    the page advertises, feed links on the page, the usual feed addresses,
    and, from a site's front page, the feeds advertised by the section most
    of its links go into (a HubSpot magazine's `/news`), if that section
    stays on the site and isn't a year, a language, a shop or a podcast.
  - **With a server**, **Add a site** puts the site into tt-rss, so other
    reader apps get it too:
    - The phone finds the feed first, with the same finder (and "Which
      part of this site?").
    - Already in tt-rss (matched by address): "Already in your tt-rss",
      "Quanta Magazine is in Science.", and nothing else.
    - Otherwise **Subscribe in your tt-rss**, with a **Category** picker:
      the category used last, else the one the paper takes articles from,
      else Uncategorized. "To add a category, make it in tt-rss first":
      tt-rss's API can't make one.
    - **Asking tt-rss to subscribe…**, in plain text with no spinner. It
      can take half a minute, as tt-rss downloads the feed first. Closing
      the dialog doesn't stop it.
    - Then a snackbar, "Added to your tt-rss, in Science.", with **Undo**,
      which unsubscribes it. The feed's row appears at once, waiting for
      tt-rss's first fetch.
    - tt-rss refusing (it couldn't download or read the feed, an old
      server, a read-only account) says why in plain words, and offers
      **Save this page to your reading list** when the address typed was an
      article.
    - A site with no feed: "No feed on this site", with **Save this page to
      your reading list**, or **Add Arts & Letters Daily** when the site is
      one of the curated lists, which stay on the phone.
    - If the dialog was closed, the answer comes as a snackbar when Sources
      is open and on screen: one that arrives, or is showing, while the app
      is in the background waits for it to come back, Undo and all.
    - The ⋮ menu has **Where your feeds live** instead of OPML import:
      feeds are added in tt-rss, which imports OPML itself. **Export your
      sites (OPML)** stays: the tt-rss feeds as last listed, each in a
      folder named for its category there, and any still on the phone. No starter packs are offered.
  Getting or leaving a server is in Settings.
- **Sharing a link to the app** asks at once, before anything is fetched:
  **Save to your reading list**, **Subscribe to this site** or **Both**.
  A site's front page (an address with no path, or `/index.html`) leads
  with Subscribe; anything else leads with Save. Subscribe finds the feed
  after the tap, as Add does, and adds it on the phone or in tt-rss,
  whichever your sites come from (tt-rss: the category last picked in
  Add). Of several feeds it takes the whole site's, nearest the root. With
  no feed to follow, or one tt-rss refuses, the page is saved instead and
  a toast says so, so a share is never lost. A site already followed says
  so (and Both still saves). Cancel, or tapping outside, does nothing.
- **Reading list:** links you shared into the app, each with its title,
  site and reading time (looked up in the background). They go first in
  the next edition, oldest saved first, as stars do. How many go in each
  edition is set at the top of the list, as on any source's page: the
  edition's number, which gives way when there's room, or the list's own,
  a firm limit. A link saved when there was no lookup, or imported
  with its title, gets its reading time later: up to 20 a time, twice a
  day, only on Wi-Fi while charging. A page that won't load is tried on
  three passes through the list, then left without a time; a link saved
  later gets passes of its own, at least one. Import and export as a Markdown
  checklist (compatible with the library); Pocket and Instapaper exports
  import too. **✕** removes a link at once, with **Undo** in a snackbar, since
  removing is routine and a confirm would only be tapped through. Leaving
  the screen or the app settles a removal still waiting for Undo.
  A link that can never be read in an edition (not a web page, such as a
  PDF or a video; a page gone, 410; or one too large to read) says so in
  place of "Waiting": "Can't go in your paper: … Tap to open it, or remove
  it." Editions leave it out and it isn't counted as waiting. The lookup
  when it's saved finds most; the first edition to try it finds the rest.
  Saving it again looks again, for a page fixed since.
- **Settings** is a summary: one row per page, each with a line saying
  how it's set now ("About 30 minutes · 1 per source · take turns",
  "Ready by 6:30 AM, weekdays", "Kindle · emailed to …", "Off"), then the
  app's version. Tapping a row opens its page, with a back arrow. Anything
  that needs fixing (no days picked, notifications off, a folder it can't
  reach, a Kindle address missing) also shows on the row in red, so it
  isn't a tap away. The pages:
  - **Your edition:** size, how many from each source, order. At large
    text sizes, the − and + for the per-source count go below its words.
    Last, **Keep on this phone**: the last 7, 14 or 30 editions, as radio
    rows (see Housekeeping). Choosing fewer says what goes ("3 editions'
    files will be removed from this phone. They stay in your list.") and
    asks first, then removes them at once; with nothing to remove it
    doesn't ask. Choosing more brings nothing back: it holds from then on.
  - **Schedule:** on or off, the time and the days. With notifications off, a warning for every delivery:
    a shared or emailed edition's Send is in its notification, and a
    folder save that fails is told there (the edition's card says so too,
    once the app is opened).
  - **Article text size** (its row names the size): how big articles are
    in the app's preview, on top of Android's font size. A sample line
    drawn at that size, then Small, Default, Large, Larger and Largest
    (85% to 175%) as radio rows; the preview's **Aa** sets the same size.
    The rest of the app follows Android's font size, and the EPUB the
    e-reader's own settings.
  - **Listening** (its row says "Your phone's voice · 1×", or "No voice on
    this phone", which isn't shown as a problem: many e-readers have none):
    the speed first, as one row of four buttons, 0.8× to 1.5×, the same one
    the player's speed button sets; in debug builds, Recordings and
    Download recordings (see Listening); then the voice, longest and least often changed: the phone's
    text-to-speech engine by name with **Hear it**, a sample line
    at the chosen speed (it pauses an edition that's playing), and under it
    **Change the phone's voice ›**, which opens Android's text-to-speech
    settings. A voice, language or engine
    changed there is heard from the next start or jump.
    A speed asked for by a car or watch becomes the nearest of these.
    Without an engine the page says so and offers Speech Services by Google.
    Debug builds make the voice a choice of two: **Your phone's voice**, which
    starts now (its detail reads "Starts now ·" and the engine), or
    **A natural voice**, Kokoro, made ahead while the phone charges (see the backlog). Picking it downloads
    384 MB, asking first when not on Wi-Fi ("Wait for Wi-Fi" starts it on
    the next Wi-Fi by itself); then a 20-second check times this phone and
    says what your paper would take to make: up to about an hour, "This
    phone can do it"; up to 2½ hours, "slow, but it can"; beyond, "Too
    slow", offering only Remove and the paper size that would fit. A download
    cancelled or failed keeps what arrived for the next try; **Remove what's
    downloaded**, with the space it takes, frees it. A 32-bit
    phone sees the option greyed, with why. In use, a row under it,
    **Voices and audio** (the voice picked and the space its audio takes),
    opens a page of its own, so Listening stays one screen: Heart,
    Michael, Emma and George, each with a clip shipped in the app,
    what a paper takes to make here, **Delete all audio** with the space it takes, downloaded
    recordings included (Kokoro stays, so it can be made again), **Remove Kokoro** (back to Listening), and **Audio log**: what the making and playing did,
    newest first, with Share to send it to whoever's fixing it (without the natural voice it's on Listening under the downloads, once it holds anything: it records what recordings did too). While it's in use, each scheduled edition's audio
    is made after the book, only while the phone charges: unplugged, or
    stopped by Android, it keeps what's made, the sentence under way
    included, and carries on from there. It runs at low priority, so using
    the phone meanwhile isn't slowed. It's made in the foreground, with a
    quiet "Making the audio" notification (if notifications are on),
    whose **Stop** stops making audio, keeping what's made, until one
    is asked for again:
    Android lets long work run only so. From Android 12 that's allowed
    overnight only if the app's battery use is Unrestricted, and from
    Android 15 for 6 hours a day; otherwise it's made slowly, in runs of
    about 6 minutes that end well before Android's 10, keeping what's made
    about every minute.
    English articles only; the rest are left
    to the phone's voice, as is one Kokoro can't say, or that took the
    app down twice while it was said (the reader closing the app, or
    Android ending it for memory, doesn't count). A very long sentence is
    said in parts, with a comma's pause between them. An article that comes back in a later edition
    (one not sent gives its articles back) isn't made again: if it says
    exactly the same in the same voice, the audio already made is used,
    taking no more space, before any article is made: one Kokoro keeps
    failing on doesn't hold back the rest. It's used as soon as the
    edition's audio is asked for, off the charger too, since nothing is
    made for it; only the articles still to make wait for the charger. An edition's audio is deleted with its book,
    so it's kept for as many editions as Settings keeps (see Housekeeping; an
    article reused in a later one keeps its audio there), and all of it
    with Kokoro. Listen plays an article in the natural voice once
    its audio is made, and in the phone's voice until then: from the next play or
    jump once it's made, never mid-sentence. The player shows the natural voice's name by
    the source, and a quiet line when an article of an edition with
    audio plays in the phone's voice (not made yet, left out, or left to a recording that then wouldn't play).
    Under Listen on the edition page, a bar of its articles fills as each
    is made (an article being made fills as each ~2-minute piece is kept),
    with how many minutes are made, and whether it's being made now or
    waiting for the phone to charge; an edition without audio
    (made by hand, say) offers **Make the audio**, made while charging.
    While it's made or waiting, **Stop making** stops it between sentences,
    keeping what's made (those articles play from it, the rest in the
    phone's voice) and offering **Make the rest**. Once any audio is made,
    **Delete audio · 7 MB** deletes it, after asking: the edition plays
    in the phone's voice and can have its audio made again. The size is
    what deleting gives back: audio another edition shares isn't counted,
    and with all of it shared the dialog says it frees no space (or
    "under 1 MB", with only an announcement or two its own).
  - **E-reader & delivery:** the e-reader in a dropdown at the top, then
    "How it gets there". They share a page because the e-reader decides
    which delivery options show: **Email it to your Kindle** (shown for a Kindle, or once
    chosen) with the Kindle's address and the mail app to send with
    (without a working address it says Send opens the share sheet until
    one is added); **Send it myself** (tap Send and choose an app), with
    a tip on sending to your e-reader under it while it's chosen; or
    **Save to a folder**. A folder the app can no longer reach (its access
    was revoked, or its app uninstalled) says "Can't reach <name>. Tap to
    choose it again." instead of saving automatically, and tapping picks
    it again. Picking another folder lets go of the old one's access
    (Android caps how many an app keeps).
  - **Where your feeds live** (its row says "Sites you pick" or "Your
    tt-rss · host"; in red, "Not signed in" or "Can't sign in to tt-rss"):
    the two setups as radio rows, in onboarding's words: **I pick my own
    sites** and **On my own RSS server**. Onboarding's third answer, "In
    another reader app", is the first plus an import, so under it a line
    says where the import is (Sources' menu). Picking the other setup
    changes nothing until it's confirmed. **On my own RSS server** opens the sign-in, in place
    of the page (Back returns to it). Signed in from the phone setup with
    phone feeds, the page offers the move at once: "Signed in. 58 feeds in
    7 categories. Move your 8 phone feeds to tt-rss?", **Move 8** (the same
    sheet as Sources) or **Not now** (the banner on Sources stays). **I pick my own sites** asks first ("Pick your own sites instead?"), saying
    what happens: the feeds in the paper come along as phone feeds, with
    their settings (article text, cap, skipping posts with nothing free), left-out ones still left out;
    NewspapeRSS signs out and deletes its tt-rss articles and stars; past
    editions stay; nothing changes in tt-rss. Not a feed outside the
    paper's category, one already on the phone (by address, give or take
    "www." and a slash), or one the daily list hasn't given an address yet;
    a message after says how many came and why any didn't.
    Feeds moved to tt-rss and still kept for their stars become phone feeds
    again, and a move under way stops.
    With a server, the page also has the account: its address, who's
    signed in or why the login fails, when it was last checked, **Sign in
    again** (the address and username filled in; the same user keeps their
    category), **Articles from**, **Sync read status with tt-rss** (and under it,
    while it's on, **Read in tt-rss counts as** and **Mark skipped and
    expired articles read in tt-rss**), **Starred in tt-rss goes in the
    paper** and **Start fresh**, and **Bring back** if an older version paused the
    account. The Settings row says so too ("Left out of your paper. Tap to
    bring it back.").

The look: a newspaper feel (serif headlines, a masthead with the date), but
calm, with no badges, counts or endless animations, which smear on e-ink.

## 10. Architecture

How the code is built, with diagrams, is in [ARCHITECTURE.md](ARCHITECTURE.md).
