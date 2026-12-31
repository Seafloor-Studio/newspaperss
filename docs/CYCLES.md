# Cycle log

For the next cycle: what each one should do differently. What was built is in
[DEVLOG.md](DEVLOG.md). Newest first; the last ten or so.

### Cycle U42 (31 Dec) — build: `ArticleViewModel`, `AppContainer.finished`

See [DEVLOG.md](DEVLOG.md). The last item of the 30 Dec architecture audit.

- **Moving a `produceState` into a ViewModel changes when it reruns.** It reran on every return to the screen; a flow in a ViewModel doesn't, so the route tells it (`onShown`), and it isn't stopped in the background (`Lazily`), which would hide the banners on the way back. Write down each trigger the old code had before moving it.
- **A scan that finds a lot of dead code in a tidy codebase is probably wrong:** check a few hits with grep before believing the list, and include `app/src/debug` among the callers.
- **That same navigation builds the screen's composition anew** (`remember` and `produceState` start over; only the ViewModelStore carries across). A review finding that says otherwise is reasoning from the code: U42's "stale book" finding was not real.
- **`launchSingleTop` onto the same route with other arguments reuses the entry and its ViewModelStore**, so `viewModel { }` hands back the ViewModel built for the old arguments. Key it (`viewModel(key = "article/$id")`) wherever a route can be re-entered that way. The review found this; a temporary `check(vm.editionId == id)` in the route confirmed it (failed unkeyed, "1 for 2"). No screen test shows it: while Listen is on the article, what's drawn is the player's.
- Lambdas that read Compose state during composition stay in the composable: a ViewModel function reading `.value` wouldn't recompose its callers.

### Cycle U41 (31 Dec) — build: `EditionReadings`, carried by `ListenBook`

See [DEVLOG.md](DEVLOG.md).

- **Keep the tests' questions when an API's shape changes**: `ReadingsAsked.kt` gives the tests the old by-edition calls as extensions, so 400 test lines stayed as written and still test behaviour. Rewriting them would have been churn with room for slips.
- A stacked branch whose base isn't merged yet can't be rebased onto main without conflicts in the docs: wait for the base to merge, then rebase.

### Cycle U40 (30 Dec) — build: one count and one import in onboarding

See [DEVLOG.md](DEVLOG.md).

- **An optional parameter that production always passes hides a screen from its tests.** `OnboardingScreen(vm)` without the Sources view model drew a step the app never shows. When removing or adding such a parameter, expect shots to change and say why.
- **`performClick` on a node below the fold does nothing, silently.** Two tests clicked "Add" unscrolled and timed out once the step grew; `scrollAndClick` is the default for anything in a scrolling step.
- **State that two steps now share needs its hand-over written down**: the review's findings were all about what one step shows after the other set it. Ask that of any field whose owner widens.
- `:app:testDebugUnitTest --tests '*ScreenshotTest*'` writes no pictures; only `:app:screenshotTest` does.

### Cycle U39 (30 Dec) — build: `listen/StoreFiles.kt`

See [DEVLOG.md](DEVLOG.md). U36 to U38 went up as one pull request (three no-behaviour tidy-ups, one CI run); a change with behaviour or a migration still gets its own.

- **Second time a falsification found an untested rule** (U35, and here). When extracting a shared helper, break each of its promises once; add the test for any that stays green.

### Cycle U38 (30 Dec) — build: URL helpers to `net/Urls.kt`

See [DEVLOG.md](DEVLOG.md).

- **Try the audit's deletion, then believe the tests.** Dropping `normalizeHeadings` looked free; three core tests said the cleaned text has readers of its own. A red test is a claim to check: here it was right.
- **A scripted move needs its regex checked on the real lines.** The first run of the move died on an assert (good) because the pattern for a constant's leading comment was wrong; nothing was written.

### Cycle U37 (30 Dec) — build: one label for the reader's text choice

See [DEVLOG.md](DEVLOG.md). The audit's small list is finished; five structure items remain, each a cycle of its own with a review.

### Cycle U36 (30 Dec) — build: core tidy

See [DEVLOG.md](DEVLOG.md). No fresh-eyes review: nothing behaves differently, and the core's 1,819 tests ran green (with the shared step broken, two went red).

### Cycle U35 (30 Dec) — build: `KokoroInstall.inUse`, and reuse through keep and complete

See [DEVLOG.md](DEVLOG.md).

- **Falsify a refactor's rule even with no new test.** Dropping `complete` from the shared rule left 211 tests green: the rule had never been tested. The break found the gap; the test came after.

### Cycle U34 (30 Dec) — build: a `released` column

See [DEVLOG.md](DEVLOG.md).

- **A migration's test names every case of its CASE, and one that must stay null.** Each break of one mapping then turns it red.
- **Test fixtures that wrote the old shape need the new one.** `releasedBy(error)` in the test sources gives a fixture written with a note its column; a fixture left without it would silently test a failed build instead.
- **The test that runs every migration has its own list** (`MigrationTest`, the builder near the top): add the new one there too.

### Cycle U33 (30 Dec) — build: one markSent, one markDelivered

See [DEVLOG.md](DEVLOG.md). The run goes on past U32 until the architecture audit's section is done.

- **Check an audit item's facts before building it.** One item's first half (the untimed-transcript test) was already one function. And grep the whole repository, `core/` included: a search of `app/` alone said two things were gone that weren't.
- **"Checked and left" is a finish.** An item whose fix costs more than it saves is ticked in Done with the reason, not left open for the next cycle to re-read.

### Cycle U32 (30 Dec) — build: orphaned audio, and the run's close

See [DEVLOG.md](DEVLOG.md). The last cycle of this run; the scheduled task is off.

- **For the next run:** what's left of the architecture audit is structure with no reader-facing symptom. Each larger item wants a fresh-eyes review and probably a cycle of its own; don't batch them.
- **Print only the failures' count when a break is meant to fail everything.** A "sweeps all" falsification printed 83 failures into the session; `| head -3` would have said the same.
- **Machine:** no worktrees or background work left (`git worktree list` shows one tree); the scratchpad holds only this session's logs and screenshots.

### Cycle U31 (30 Dec) — build: the sentence the list missed

See [DEVLOG.md](DEVLOG.md).

- **Break a "when" condition both ways.** Leaving the sentence out failed one test; making it for every edition failed two others in `PodcastMakerTest`, which is what shows the condition itself is covered.
- **An item named "built twice" may only need its drift fixed.** Merging the speaker and the list would have been a rewrite of both; the sentence's name and a test did what the reader needed.

### Cycle U30 (30 Dec) — build: one category picker

See [DEVLOG.md](DEVLOG.md).

- **Before trusting a pixel comparison, check the changed screens are among the shots** (here `09a`, `09b` and `10b`). Equal pixels on screens that never draw the changed code prove nothing.

### Cycle U29 (30 Dec) — build: RadioRow and SwitchRow

See [DEVLOG.md](DEVLOG.md).

- **A refactor of screens is proved by comparing every screenshot's pixels** with a copy kept from before (`ImageChops.difference(...).getbbox()` over `app/build/screenshots`), and by checking the files were re-rendered: an unchanged file compares equal too.
- **A mechanical change over 20 places suits a subagent** given the exact sites, the rule for "no visual change" and that check to run. It took 6 minutes; this session opened the pull requests for U27 and U28 meanwhile, and then ran the comparison again itself.

### Cycle U28 (30 Dec) — build: one banner writer

See [DEVLOG.md](DEVLOG.md).

- **Work out what a race costs before fixing it.** The timed-build item was a real two-step check, but the loser is a build a few milliseconds old and the winner makes the same paper. "Checked and left, with why" is a finished item.
- **Tests that passed a fallback's text were testing the fallback.** Five screen tests got their "Episode notes" line from the old writer; they now pass the real banner, or wait on the article.

### Cycle U27 (30 Dec) — build: one definition of what a build takes

See [DEVLOG.md](DEVLOG.md).

- **An audit item can be half done by the time its turn comes.** This one named a bug U2 had fixed; only the duplication was left. Grep for the idea first, as the skill says, and say in the tick what was already done.
- **Two definitions that must agree across SQL and Kotlin get a test over every state**, not a comment asking people to keep them in step.

### Cycle U26 (30 Dec) — build: clips get the lines' rule

See [DEVLOG.md](DEVLOG.md).

- **"Give it the other one's rule" includes where the other one keeps its verdict.** A line given up becomes a page left to the phone's voice, on disk; the clip copy recomputed the verdict from a shared record each run. When copying a rule, find what it writes down at each outcome, not only how it decides.
- **A test of "tried again" has to start where the old rule would have given up.** The first version marked one death and a memory kill: it passed with the new rule switched off, because one death is retried anyway. Starting from two deaths is what tells them apart.

### Cycle U25 (30 Dec) — build: the recording's note while paused

See [DEVLOG.md](DEVLOG.md).

- **Showing a control in a new state means checking what it does there.** The switch was only ever tapped while playing, and its handler seeks, which plays. And "not playing" is three states (paused, finished, never started): name the one meant.
- **A pull request's pictures go in before the merge script runs.** #557 merged with "coming" where its screenshots should be; they were added after. The script could refuse a description that still says so.
- **A red test may pin an accident.** `aRecordingsNoteGoesWhenPaused` came from a commit that pinned behaviour before a rewiring. `git log -S<test name>` says whether a test records a decision or a snapshot; DESIGN had no line for it either way.

### Cycle U24 (30 Dec) — build: Download recordings with nothing to download

See [DEVLOG.md](DEVLOG.md).

- **Disabling a control removes whatever it was the only way to do.** Never and the mobile data switch were also how a reader stopped a download under way. Before greying something, list what tapping it did besides storing a choice.

### Cycle U23 (30 Dec) — build: a stopped Kokoro download's leftovers

See [DEVLOG.md](DEVLOG.md).

- **"Is anything there?" asked of a folder counts whatever lives in it.** The install's folder also holds its own notes; a size or emptiness check on a folder wants a look at everything that writes there first.
- **An absence that a background read could still overturn isn't asserted by idling.** Show the thing first (proving the read works), change the state, then wait for it to go.

### Cycle U22 (30 Dec) — build: the audio log without the natural voice

See [DEVLOG.md](DEVLOG.md).

- **"Clean" isn't green.** #554 was merged while its build was still running: `mergeable_state` says `clean` as soon as nothing blocks, and no check is required here. The check list is read before every merge, by a script that refuses unless `build` and `claude-review` ended in success (`merge.sh` in the session's scratchpad; worth a place in `tools/`).
- **A stacked branch carries a stale copy of the docs.** U20's branch still showed U12's backlog item unticked, because it was cut before main ticked it; "ticking" it there added a duplicate that only the rebase's diff showed. Before fixing a doc on a stacked branch, look at `origin/main`'s copy, and read `git diff origin/main -- docs/` after every rebase.

### Cycle U21 (30 Dec) — build: Schedule's two numbers

See [DEVLOG.md](DEVLOG.md). Words only, so no fresh-eyes review; the screenshot is the check.

### Cycle U20 (30 Dec) — build: sent, deleted, never told

See [DEVLOG.md](DEVLOG.md). The week limit came straight from U15's review rather than waiting for this one to find it again.

I committed and pushed a review fix whose new test was red: the commit and the falsification were chained in one command after the test run, so the red result scrolled past as if it were the break's. Read the green result before the commit, in its own step.

### Cycle U19 (30 Dec) — build: the unreachable account page

See [DEVLOG.md](DEVLOG.md). I first added a guard and a test for "a tt-rss article with no feed has nowhere to go", and the test failed on its setup: `EditionContent.source` already returns null there. Grep for the rule before adding it; the item's wording ("can't be reached") was right.

After a debug-only test run, the full run can stop in under a second with `:app:kspReleaseKotlin` "Number of loaded files in snapshots differs". It is the release variant's stale KSP cache, not the code: `rm -rf app/build/kspCaches/release` and run again. `res.py` then still prints the previous run's results, so read the exit code first.

### Cycle U18 (30 Dec) — build: the tt-rss note that stayed

See [DEVLOG.md](DEVLOG.md). The test sets the note by hand with the shared constant; the worker that really writes it isn't run there.

### Cycle U17 (30 Dec) — build: left out, then moved

See [DEVLOG.md](DEVLOG.md). The first falsification failed on an assertion about `retiringIds()` itself, placed before the one about the article: the behaviour hadn't been shown to fail. An assertion on the helper ahead of the one on the outcome hides whether the outcome is tested; it was removed and the break run again.

### Cycle U16 (30 Dec) — build: a saved link's title

See [DEVLOG.md](DEVLOG.md). Small: one function in `:core`, one caller, a test at each.

### Cycle U15 (30 Dec) — build: sent, and never reported to tt-rss

See [DEVLOG.md](DEVLOG.md).
- **A tt-rss sync has more than one way to mark an article read:** a delivered article met again among a feed's five newest unread is marked at once. A test of the `unreportedRead` route adds five newer posts first, or it passes whatever the query does.
- **Check an audit item's cases one by one:** one of this item's three was already covered.

### Cycle U14 (30 Dec) — build: what deleting an edition's audio frees

See [DEVLOG.md](DEVLOG.md).
- **`PodcastStore.reuse` needs the source page `complete`d** as well as kept: a test that shares audio between two editions calls `keep`, `complete`, then `reuse`.

### Cycle U13 (30 Dec) — build: one list of podcast-player sites

See [DEVLOG.md](DEVLOG.md). `:core` only, so its tests take a minute, not twelve.
- **To falsify a merged table, check out the old file from `origin/main`** rather than editing the new one back by hand.

### Cycle U12 (30 Dec) — build: DESIGN's four contradictions

See [DEVLOG.md](DEVLOG.md). Docs only, on a `claude/docs-` branch in a worktree, while U11's pull request waited.
- **An audit item that says "the page list omits three switches" names no page:** grep the code for the screen's own strings first, then find where DESIGN lists them.

### Cycle U11 (30 Dec) — build: left out, and held by an unsent edition

See [DEVLOG.md](DEVLOG.md).
- **A red new test was the test's premise:** an article in an unsent edition can't be starred (`starAll`), so the star has to come before the build. Print the row before doubting the code.
- **A break that doesn't compile falsifies nothing:** `res.py` then reads the last run's results and says all green. Check the run's exit code and for `e:` lines before believing a green falsification (a Room query is compiled, so a bad one fails the build).
- **A build takes an unsent edition's articles before it lets the edition go**, so a star in that path never reaches the new query: the star exception is only testable through delete. Falsify each condition of a query, not only the call.

### Cycle U10 (30 Dec) — build: the notification's Send, a stuck voice

See [DEVLOG.md](DEVLOG.md).
- **Check what already does the job:** `SendEditionActivity` already read the settings at the tap for email; the fix was to send every Send through it, not a new trampoline.
- **A flag that stops mattering takes its tests with it:** `byEmail` went from the notifier, and the run's test of it now tested nothing; the behaviour's test is the tap, in `KindleEmailTest`.

### Cycle U9 (30 Dec) — build: a failed folder save on the card

See [DEVLOG.md](DEVLOG.md).
- **A new migration goes in every list of them:** `MigrationTest` builds a Room database with all migrations by hand (one line), and fails with "migration from 3 to N was required" until the new one is added.
- **Give the screens a lambda, not the run:** the view models take `saveToFolder` as a function, so the screen tests use the real repository and a two-line stand-in for the copy.

### Cycle U8 (30 Dec) — build: October's upgrade code removed

See [DEVLOG.md](DEVLOG.md).
- **A cut from the middle of a KDoc leaves its `/**` behind**, and the errors then name everything below it. Cut from the comment's opener.
- **Renaming code after its remaining job puts that job under review:** the reviewer found the kept back-fill couldn't survive the out-of-memory it was kept for.
- **Removals leave unused imports**, which compile: grep each removed call's imports.

### Cycle U7 (30 Dec) — build: Today's blank band

See [DEVLOG.md](DEVLOG.md).
- **An empty `Text` has empty bounds whatever its height:** `boundsInRoot.height` was 0 with and without the fix, and the test passed both ways. Measure `size.height`, or where the thing below it sits.
- **The falsification caught it.** A new test that stays green with the fix removed is the test's fault until shown otherwise: print what it measures in both states.

### Cycle U6 (30 Dec) — build: "Change what goes in your paper"

See [DEVLOG.md](DEVLOG.md).
- **A source page's settings row is found by its content description** ("…settings: 1 article an edition…"), not its text: `hasText` on it never matches, so an `assertFalse(visible(…))` on it passes whatever the screen shows.
- **When a test needs a new parameter, `git checkout HEAD~1 -- app/src/main` won't compile**: falsify with a one-line break per part instead.

### Cycle U5 (30 Dec) — build: "Couldn't be made", and onboarding's promise

See [DEVLOG.md](DEVLOG.md).
- **Before wording a promise, list what the code does** (`Notifier`'s functions here): the backlog's suggested wording covered two notifications and there are four.
- **One `setContent` a test.** A page and Today in one test fails with "has already set content"; make two tests.

### Cycle U4 (30 Dec) — build: four wordings that said what the app doesn't do

See [DEVLOG.md](DEVLOG.md).
- **One branch per cycle, one per docs-only change** (`claude/cycle-u<N>-<what>`): six pushes to one shared branch in half an hour restarted a 20-minute CI each time, and nothing merged. Start the next cycle on its own branch while the last waits on CI; if it builds on an unmerged one, rebase with `git rebase --onto origin/main <old base>` once that merges.
- **To falsify several small fixes at once**, commit, `git checkout HEAD~1 -- app/src/main`, run, then `git checkout HEAD -- app/src/main`: every fix should turn a test red.

### Cycle U3 (30 Dec) — build: left-out phone sources move to the Left out page

See [DEVLOG.md](DEVLOG.md).
- **Never write a file with `open(p,'w').write(open(p).read()...)`:** the file is emptied before it is read, and the script exits 0. Read into a variable first, and read the file back after.
- **A list row asserted on a small screen may not be composed.** Give a Sources test the tall screen (`w411dp-h1400dp`) the others use before believing a missing row.
- **Put a question to madCode with a picture.** Three of seven decisions changed once there was a screenshot, and one of my own claims (Today's gap holds the card still) was wrong when two screenshots were compared.

### Cycle U2 (30 Dec) — audit + build: every screen; Leave out replaces Pause

See [DEVLOG.md](DEVLOG.md).
- **The screenshot test presses buttons by their words too.** The unit tests passed with the new wording and the full run still failed in `ScreenshotTest`: grep all of `app/src/test` for a string before renaming it.
- **A rename of a repository call shows every test that leaned on its side effects.** Two tests used "pause" only to keep a source out of a build; with leaving out now expiring what waits, they set the flag through the DAO instead. Read what each caller wanted before pointing it at the new name.
- **Checks on a Dependabot branch a bot last pushed to wait for a person's "Approve and run workflows";** runs started by `workflow_dispatch` are green but don't count for main's required checks.

### Cycle U1 (30 Dec) — audit: architecture and code cleanliness

See [DEVLOG.md](DEVLOG.md). Five read-only reviewers by area; findings in BACKLOG.md.
- **Ask each reviewer to count names, not only read.** The ones that listed every declaration and counted its uses could say "no dead code" with a basis; the same sweep found the two test-only constants.
- **Merge main before the full run, not after.** Two PRs merged mid-cycle touched a file a cleanup had edited; the run before the merge had to be followed by another.
- **A `state.waiting` on a nullable state doesn't compile, which is the point:** each of the 12 copies had its own answer for null, and the compiler made each one be chosen.

### Cycle T3 (31 Oct) — build: code only tests kept alive goes

See [DEVLOG.md](DEVLOG.md). The last of the Tech debt cycles.
- **Moving tests onto what the app calls finds what the app really does.** Two tests failed when switched, both on real differences: the build's query leaves out feed text, and the app's sign-in reads the feed list. Each was the test assuming the test-only path.
- **A test-side extension with the removed function's name keeps 32 call sites unchanged;** only the import moves.

### Cycle T2 (31 Oct) — build: tt-rss sessions in one place

See [DEVLOG.md](DEVLOG.md).
- **An `inline` helper keeps a `try`'s early returns.** Wrapping ten try/finally blocks in a lambda would otherwise have needed each `return` rewritten; inline, they return from the caller as before.
- **Not every simplification shrinks the code.** This one came out 7 lines shorter; say what it buys (the logout can't be forgotten) rather than count lines.

### Cycle T1 (31 Oct) — build: the book writer's sections go

See [DEVLOG.md](DEVLOG.md).
- **For a change that should leave output alone, compare the output, not only the tests.** A throwaway test wrote four editions with main's code and the branch's; `diff -r` on the unzipped books showed the one file that changed and why.
- **Measure the second half of a planned cut before doing it.** PNG and GIF looked like part of the same job; counted, it was 10 lines for 42 test edits and a lost check, so it stayed.

### Cycle N12 (30 Oct) — audit: sync and the data layer

See [DEVLOG.md](DEVLOG.md). The last of three architecture audits, and the run's stopping cycle.
- **Prove a refactor's guard before trusting it.** No new tests for moving the settings copy into one function; taking two fields out of it turned four existing tests red, which is what showed they guard it.
- **Weigh a gap's fix against what it prevents.** The over-long saved link breaks nothing, and its fix needed a new outcome through every caller; it went to the backlog with that reasoning rather than into the PR.
- **Run the next audit's reading while the last PR's CI runs:** it only reads, so it needs no branch, and three audits fitted in about an hour.

### Cycle N11 (30 Oct) — audit: making an edition

See [DEVLOG.md](DEVLOG.md). The second of three architecture audits; N12 takes sync and the data layer.
- **Grep for the wording, not only the function.** The audit found three formatters for an edition's length; a grep for "about \${" found a fourth (Today's next-edition line) that formatted a raw number.
- **A removed field breaks every constructor, tests included:** compile the tests (`:core:test`) before believing a removal is done; two failed builds found two more.
- **Branch the next cycle after the last one merges, or merge main in before the records:** N11 branched from a main without N10's records, and its records edit had nothing to anchor to.

### Cycle N10 (30 Oct) — audit: the article view and Listen, after the merge

See [DEVLOG.md](DEVLOG.md). The first of three architecture audits; the next two take other areas (the edition pipeline, then sync and the data layer).
- **Audit right after a merge of two things.** The merged screens left dead parameters, a picture reader kept alive only by a test, and checks spelled three times; none showed in review, because each PR was correct on its own.
- **Let the state settle in a test that toggles.** A pause then a play, back to back, reach a `StateFlow` collector as no change at all; wait until the app has seen the pause, as a real one is long.

### Cycle N9 (30 Oct) — build: one view, step 3 — the playing screen goes

See [DEVLOG.md](DEVLOG.md).
- **A test's "is it on screen?" has to find the one thing it means.** The top bar carries the article's title, so a check for the title on the page passed with the fix taken out; the byline, which only the page draws, failed as it should. Falsify any visibility check.
- **Commit before falsifying, again.** A `git checkout` of a file under falsification would have discarded the uncommitted feature in it; auto mode refused it. Commit, break, `git restore`.
- **Don't merge or edit the tree under a running Gradle build.** The results are of neither version; stop it and run again.
- **Reproduce a reviewer's finding before fixing it.** Two of N9's (the bar reusing another edition's page, the notification not turning back) read as certain from the code, and neither happened: Navigation's single-top gives the view fresh state for new arguments. The test written for each stayed green with the "fix" taken out, which is how that showed.

### Cycles N7 and N8 (30 Oct) — build: one view, steps 1 and 2

See [DEVLOG.md](DEVLOG.md).
- **A stacked branch meets its base squashed.** Merging main (with the squash of the branch below) into the branch above conflicts on every file both touched; take the upper branch's side, which already holds the lower one's changes, and run the suite.
- **When the new screen replaces the old, port the old screen's tests rather than keep both.** Each ported test showed what the new screen had to do differently (Next only moves the voice while playing).

### Cycles N2–N6 (30 Oct) — build: the test audit's gaps

See [DEVLOG.md](DEVLOG.md).
- **Delete the test results before every run, above all a falsifying one.** A break that doesn't compile leaves the old XML, which reads as green; count failures from the XML, not from Gradle's quiet output.
- **A test that stays green under its break is too weak, not proof.** Three did (the closing page against the last article's "Next" line, the old screen against the new in the bar test, a Today state that can't be reached); each was tightened or the code it guarded removed.
- **A failure in a service the diff doesn't touch is still checked before re-running:** #413's Robolectric download and #416's save-copy pull were each said on the PR, then re-run once.

### Cycle N1 (30 Oct) — build: a not-sent edition made the real way

See [DEVLOG.md](DEVLOG.md).
- **Run in the orchestrating session, not a fresh one.** A scheduled task that starts a fresh session gives it no repositories and no GitHub tools, so its first cycle could do nothing; this run's cycles fire into the session that has them.
- **A fixture made by the real producer finds what hand-set state can't.** Setting the status and note by hand tested the screens against the constant they already read.

### Cycle H10 (22 Oct) — build: transcripts play their episode

See [DEVLOG.md](DEVLOG.md).
- **A recording that replaces text changes every figure computed from the text.** Ask what else reads the page's length (times left, the edition's total, the resume dialog) before swapping what plays.
- **Independent PRs go on their own branches.** Queueing them on one branch kept a finished change waiting on an unrelated one's CI.

### Cycle H9 (22 Oct) — build: dependency verification

See [DEVLOG.md](DEVLOG.md).
- **Before adding a workflow that pushes, read the branch's required checks** (`gh api repos/<repo>/rules/branches/main`). A push made with the workflow's token starts no checks, and a required check that never reports leaves the PR stuck.
- **A skipped job passes a required check.** Gate a job that can be started by hand with a failing step, not a job-level `if`.
- **Write Gradle's verification metadata as a fresh machine would** (`--refresh-dependencies`). Over a warm cache the first file missed 11 parent POMs and BOMs, and CI refused the first one.

### Cycle H8 (22 Oct) — build: the debug key, rotated

See [DEVLOG.md](DEVLOG.md).
- **Check what a signing tool writes by reading it back.** `apksigner verify --print-certs` per SDK range and `apksigner lineage` showed which key each Android version sees before any code depended on it.
- **Test the parsing of what Android reports on a device, not only a stand-in.** `PackageInfo.signingInfo` is only honest on a real one; `RotatedKeyTest` ships a rotated APK as an asset for that.

### Cycle H5 (22 Oct) — build: debug builds' own key

See [DEVLOG.md](DEVLOG.md).
- **A change to who signs a build is also a change to the app that receives it.** The workflow was right and the transition wasn't: the installed updater couldn't say why it refused. Ask "what does the installed build do with the first new one?" of any signing change, and ship that answer first.

### Cycle H6 (22 Oct) — build: two emulator journeys

See [DEVLOG.md](DEVLOG.md).
- **Script a journey from the app's own strings, not memory.** Every label `mark-sent` and `opml` tap was read from the source first (`EditionActions`, `MarkNotSent`, `SourcesScreen`), and both passed on the first CI run; the picker steps copied the folder journey's, which already knew this image's picker.
- **One green run of a new journey isn't proof.** `opml`'s second run read the export before it was written; wait for the content, as `whole_book_in` does for a book, never for a file to exist.

### Cycle H7 (22 Oct) — audit: architecture and test health

See [DEVLOG.md](DEVLOG.md).
- **Ask audit reviewers to reproduce, and to prove "can't fail" with a break.** Both of this audit's real bugs came with a test that showed them, and all three dead tests with the break that stayed green; nothing needed a second look to believe.
- **A fix that lands where data enters beats one where it's read.** #336 capped titles on sync; the add path wrote them uncapped. When capping input, list every writer of the column.
- **Tell reviewers not to stop the Gradle daemon** (`./gradlew --stop` stops every build of that version, other worktrees' included).

### Cycle H3 (22 Oct) — build: a feed's item cap and entity check

See [DEVLOG.md](DEVLOG.md).
- **A test that checks a library's behaviour should call the app's own setup of it.** `FeedParser.newParser()` exists so `FeedParserEntityTest` tests what ships, not a copy that could drift.
- **A cap changes what other tests can see.** `OkHttpHttpClientTest`'s "reads up to the cut" became "reads 1,000"; grep for tests counting a parser's output before choosing a limit.

### Cycle H2 (22 Oct) — build: deeply nested feeds and pages

See [DEVLOG.md](DEVLOG.md).
- **Profile before fixing what the backlog names.** A sampling loop in a throwaway test (`Thread.getStackTrace` every 20 ms) showed the time was in sibling renumbering, not depth; the backlog's "refuse past a few hundred levels" would have fixed only feeds.
- **Diff a behaviour-preserving change against the corpus.** `PlatformCorpusTest` writes every result to `core/build/platform-corpus`; run it on main and on the branch and `diff -rq`. It caught a pre-pass that changed Readability's choice on two real pages, which every test passed.
- **Commit before a falsification run, every time.** A `git checkout` of a file during one threw away an uncommitted edit to it, and the next measurement ran on the wrong code.

### Cycle H1 (22 Oct) — build: the accessibility walk's hang

The first of tonight's H1–H7 run, one session for all of them. See [DEVLOG.md](DEVLOG.md).
- **Read every failed run's logcat before guessing.** Ten failures' `device-test-report` artifacts, fetched with the API, all ended at one step; that one line named the cause. A run that passes uploads nothing, so there's nothing to compare against.
- **Count a device flake with a temporary matrix.** `strategy.matrix.attempt: [1..10]` on the device job, with the runner's `class=` filter, gives ten emulators at once in about ten minutes. Run the old code under the same matrix for the before, then drop both temporary commits.
- **Run baseline:** no emulator, no Docker, 22 GB free, load 0; worktree `/home/user/nr-h2` for the next cycle.

### Cycle G6 (21 Oct) — audit: security and supply chain

See [DEVLOG.md](DEVLOG.md).
- **Give a reviewer that runs Gradle its own worktree.** The input reviewer put a probe test in the main checkout, and the stop hook flagged it as untracked work twice before the reviewer removed it.
- **`git ls-remote` gives an annotated tag's own SHA, not its commit's.** `gradle/actions` v6.4.0 is `b9bee63` as a tag and `3f5f9ad` as a commit; `uses:` needs the commit. Clone at the tag and read `git log -1`, or look for the `^{}` line.
- **An unpinned scanner can turn a required check red on a PR that changed nothing.** zizmor-action took `latest`, and 1.31 adds a high finding. Pin it and run the new version locally before raising it.
- **Run baseline:** no emulator, no Docker; worktrees `/home/user/nr-ci`, `nr-json` and `nr-docs` made and removed; Gradle stopped at the end.

### Cycle G5 (21 Oct) — audit: documentation pass on BACKLOG.md

See [DEVLOG.md](DEVLOG.md).
- **Done items come back as open duplicates.** Four of the five "done but unticked" items already had a ticked line in Done, written by the cycle that built them, which never removed the open one. When ticking, delete the item from *Next* rather than adding a new line to *Done*; grep *Next* for the idea before finishing.
- **A measurement PR answers part of an item, not all of it.** Copy the numbers into the item and say what's still to measure, rather than ticking it.
- **Run baseline:** no emulator, no Docker, no Gradle run (docs only).

### Cycle G4 (21 Oct) — build: onboarding's search result for TalkBack

Built the approved item; see [DEVLOG.md](DEVLOG.md).
- **An announcement deduplicated by its text needs a key besides the text.** The same answer twice was said once, because an answer that needs no network comes before "Checking…" is drawn. The review found it; ask "what if the same text comes twice in a row?" of any `said == text` guard.
- **Gradle here was ready in about five minutes** (the first run fetched the distribution and build-tools 36); a focused test class then took 1–2 minutes.
- **Run baseline:** no emulator, no Docker; Gradle stopped at the end.

### Cycle G3 (21 Oct) — build: a deleted edition's title

Built the approved item; see [DEVLOG.md](DEVLOG.md).
- **List every "went out" path before reading a flag as "never went out".** `deliveredAt` looked like the whole truth, but `markDelivered` deliberately records nothing for a released edition shared during a build. The review found it; a grep for every early return in `markDelivered` would have.
- **A full `./gradlew build` here took 10 minutes** with a warm daemon after the first test run (the first Gradle run fetched the distribution and build-tools 36).
- **Run baseline:** no emulator, no Docker; Gradle stopped at the end.

### Cycle G2 (21 Oct) — build: the tt-rss sign-in wait

Built the approved lockout item; see [DEVLOG.md](DEVLOG.md).
- **Docker isn't running in a cloud container until you start it:** `nohup dockerd &`, then `docker compose -f tools/ttrss-live/compose.yml up -d --wait` takes about two minutes. The server's PHP is then readable with `docker compose … exec -T app`, which beats guessing its rules from the API.
- **Check a rounding margin's direction before adding one.** I widened the window "because tt-rss counts whole seconds"; flooring both times makes its wait shorter. Write the inequality out.
- **Run baseline:** dockerd and the tt-rss containers started for this cycle and stopped at the end; Gradle stopped.

### Cycle G1 (21 Oct) — build: subscribe from a share

The first of tonight's G1–G7 run, one session per cycle. Built #356; see [DEVLOG.md](DEVLOG.md).
- **A test edit made during a full build can be checked against the old main code.** `build` compiled main before a fix and the tests after it, so one new assertion failed on code that no longer existed. Don't edit sources while `./gradlew build` runs; edit docs only, or wait.
- **Robolectric doesn't deliver a second click to a finished activity,** so a double-tap guard in an activity can't be falsified there. Say so in the PR rather than keep a test that passes either way.
- **A fake HTTP serves only the exact address.** `https://news.example` and `https://news.example/` are different pages to `FakeHttp`; a test of a lookup that 404s silently takes the "no feed" branch.
- **Run baseline:** no emulator, no Docker; one extra worktree (`/home/user/nr-shots`) made and removed; Gradle stopped at the end.

### Cycles F1–F4 (20 Oct) — build: reading times, row caps, episode tidies, Save a copy

One session, a day run alongside other agents on 4 shared cores. Built: #335, #336, #337, #338, and the `PodcastSettingsTest` flake (#340); see [DEVLOG.md](DEVLOG.md).
- **Count a flake's before and after side by side.** The first after-count ran while the machine had gone quiet (load 5, against 12-16 for the before), which proves little for a flake that needs load. Running both versions at once, each loading the other, gave a fair 4 in 20 against 0 in 20.
- **The scratchpad is shared with other agents.** A file named `pr1.md` at its root was overwritten by another project's session, and a `PATCH` from it put that project's PR text on #335 for a minute. Keep every file in a folder named for the project and never reuse a common name; read a PR body back after writing it.
- **A Compose effect runs on the test rule's own dispatcher, not the main looper.** `idleUntil` drains only the looper, so a toast from a `LaunchedEffect` never showed in the test until the wait also called `compose.waitForIdle()`. The rule runs each test inside `runTest`; that's the first lead for the `PodcastSettingsTest` flake.
- **With no subagent tool, a review session works:** `create_session` on the pushed branch, asked to post its findings as one PR comment, then `send_message` to the same session for the second look and the next PR. It found real bugs in two of four PRs.
- **A squash merge deletes the branch on GitHub,** so the next PR's push is a plain `git push -u`, not `--force-with-lease` (which fails with "stale info").
- **Run end check:** no emulator was started (none in this container); the extra worktrees in /home/user (nr-item2, nr-small, nr-save, nr-docs, nr-shots) are removed at the end, and Gradle is stopped.

### Cycles E1–E7 (19 Oct) — build: podcast episodes steps 2 and 3, with two audits

One session, overnight. Built: labels (#320), wrong-label reports (#321), audio lengths (#322), readings in Listen (#323); the two audits' fixes are #324 and their larger findings are in the backlog. See [DEVLOG.md](DEVLOG.md).
- **`runTest` skips a real timeout.** Under `runTest`, `withTimeoutOrNull` runs on virtual time. That time jumps ahead while Room works on its own thread, so the timeout fires at once and the code inside never runs. Hit twice tonight: the builder's measuring test, then `AudioLengths.measureEdition`'s. Test code that has a timeout under `runBlocking`, or read from the database before the timeout starts. Learned twice in one night, so it's a rule now: proposed for CLAUDE.md's Tests section, a shared rule and so madCode's call.
- **Save a failed run's results before running again.** A full build failed, the re-run passed, and its results overwrote the failure's, so which test failed was lost. Copy `app/build/test-results` aside first.
- **A wrapper over another speaker gets one test with the real one beneath it.** `ReadingSpeaker` passed every test with a fake voice. With Kokoro's `PodcastSpeaker` beneath, the podcast played the whole article over the recording. The review found it, and the fix's test uses the real `PodcastSpeaker`.
- **Stacked PRs and squash merges cost a merge each.** #313 on #307, then #321 on #320, then #323 on #322: each squash put the stacked branch in conflict with main, in files it only shared with its base. Stack only when the second PR needs the first's code, and merge the base the moment it's green.
- **A falsification that stays green can be the fixture's fault.** Dropping the "second range starts where asked" guard changed nothing, because the test tag was zero padding. Say so in the PR, as #322 does, rather than counting the guard as tested.
- **Run end check:**
  - extra worktrees in /home/user (cloudk, design, kdebug, mainwt, notes, shots) are removed at the end;
  - no emulator was started;
  - no Docker is running.

### Area D, closing

- **Shared docs in every PR cost a CI round each time another session merged.** #274 went green four times and was refused three of them for a conflict in BACKLOG, DEVLOG or CYCLES. With four sessions, each session's docs in one closing PR, or merging the moment CI is green, would have saved about an hour and a half.
- **Two sessions bumping the database on the same day work if they say so early.** C asked before opening; D kept 13, C took 14 on top of D's branch.

### Cycle D8 — build: starred in tt-rss goes in the paper

- **Ask how a list is ordered before capping it.** tt-rss sorts stars by the article's date, not when they were starred, so "the newest 1,000" isn't "the most recent stars". Both reviews' worst findings came from that one assumption.
- **A decision answered on the morning page mid-day is a new item.** Built as its own cycle, stacked on the previous one's migration, rather than waiting for tomorrow.

### Cycle D4 — build: a quiet tt-rss feed says so

- **A fix stacked on an unmerged PR's migration** (v11 → v12 here) branches from that PR's branch and merges main once it lands; two sessions bumping the version at once would collide.
- **One look per sync beats a daily question per feed.** Reading every new article id since the last sync costs one small request and can't miss a feed; the per-feed version had three failure modes the review found.

### Cycle D7 — build, parked: Webtoons strips

- **Measure the real thing at scale before building on a cap.** Episodes run 84–140 panels, not the 60 assumed; the image budget is shared and greedy, so a strip gets gaps mid-episode. "Built it, measured it, not shipping it" was the right call, and the branch keeps the work.

### Cycles B1–B12 (16 Oct) — build: test health and speed

- **A teardown hook is shared by every test, so a reviewer's "low risk, none found" there needs
  the full suite, not the classes touched.** B1 ran 17 classes green and broke main; three
  full runs (about 5 minutes each here) would have shown it. Before merging a change to
  `TestApp`, `testutil` rules or teardown, run the whole `:app:testDebugUnitTest` at least
  twice.
- **Gradle's build cache can answer a test task without running it**, and a screenshot or
  benchmark run then writes nothing. Use `--rerun` and check that the output exists.
- **The app's full Robolectric suite takes about 5 minutes on 4 cores**, not the 50 the day's
  prompt said, so counting a flake over the whole suite is affordable.

### Cycles A2–A6 (16 Oct) — build: the rest of area A's audit list

- **With parallel sessions, keep shared docs out of code PRs.** Every merge to main put each open
  PR's BACKLOG, DEVLOG and cycle log entries in conflict, and each fix cost a CI run. Put a
  run's entries in one docs PR after its code PRs merge, and turn on auto-merge for the code PRs.
  This is now how area A closes; worth a line in the cycles skill if it holds for the other areas.
- **A "keep both" merge script is wrong for a removed line.** It put back backlog items another PR
  had ticked off. After any scripted merge, diff BACKLOG.md against main and read each line.
- **A test that waits for text can pass before the change it checks.** "Sent" matched "Sent it
  another way?". Wait for the condition itself (the database), as CLAUDE.md says.
- **The test WorkManager keeps network-constrained work ENQUEUED**, which is "waiting for a
  connection" for free. Replaced work is pruned at once: `getWorkInfoById` returns null.
- **Run end check:** no emulator was started; nothing left running. The two extra worktrees in
  `/home/user` (wt-a, wt-b) are removed at the end.

### Cycle C8 — build: saved links that can never be read

- **A schema change in a parallel run: ask the other sessions first.** Session D had version 13
  built; agreeing on 14 by message saved a migration renumber after both were open.
- **A filter on one query isn't a filter on the feature.** Main grew a second candidates query
  (#272) for builds while this was in review; grep every query that plans an edition.

### Cycle C6 — build: typed text kept when Android ends the app

Run of 16 Oct, four sessions in parallel; this one (C) owns the screens. Baseline: a fresh cloud
container, no emulator.
- **Learned again, as in A2–A6: shared logs go in one docs PR at the end of a parallel run.** C1
  conflicted three times before it could merge. Two areas learning it makes it a rule: it belongs
  in the cycles skill's parallel-run notes (claude-playground, madCode's call).
- **Merging main into a PR can merge two new tests into one spot** (two `@Test`s inserted before
  the same anchor). Read the conflict, don't keep-both it blindly.
- **Run end check:** nothing left running in the container; no emulator was started.

### Cycle C5 — build: a Kindle how-to, and what counts as sent

- **Text that states what the code does gets reviewed against the code**, for every context it
  is shown in: one line read right in setup and wrong in Settings, where another delivery applies.

### Cycle C4 — build: onboarding's no-feed dead end

- **A button that starts async work goes away (or disables) in the tap**, and the answer checks
  it still belongs. Sources did this; the copy in onboarding didn't until the review.

### Cycle C3 — build: rotation

- **Never copy whole files across branches cut from different mains.** `git checkout other -- file`
  wrote an older test file over #245's teardown. Carry a change as a patch (`git diff base other
  -- file | git apply -3`), and diff each file against main before committing.
- **Saved UI state outlives the view model it describes.** After process death, a saved flag for a
  dialog the view model no longer has comes back the next time it opens. Keep it with the state
  it belongs to.

### Cycle C2 — build: snackbars in the background

- **`collectAsStateWithLifecycle` already pauses what it reads.** A test of "a message arriving
  in the background" passed with the fix removed; the gap was only a snackbar already showing.
  Ask what the screen collects before writing the background case.
- **A wait you add holds whatever is waiting on it.** The reading list's removal was only
  committed when its snackbar ended; making the snackbar wait made the deletion wait.

### Cycle C1 — build: Send for a look

- **A limit on a URL is a limit on the encoded URL.** Capping raw characters let a non-Latin
  address through at twice the length; measure what is sent.
- **Falsify with a break that changes the outcome for the test's input**: a raw cap of 4,000
  stayed green because the test's address was over both; check the break crosses the input.

### Cycle D6 — build: feeds come home from tt-rss

- **Settings screens are shot by `ScreenshotTest` (07i–07l)**: a change to the tt-rss options or the leave dialog needs before and after pairs.

### Cycle D2 — build: mark read in tt-rss when they expire here

- **A change to one article's fate can change what the next sync fetches.** tt-rss sync takes a feed's newest five unread, so marking articles read there pulls in older ones. Ask "what arrives next?" of any change that marks things read on a server.
- **Check a fake's fixed dates against the test clock**: FakeTtrss dated every article a year before `now`, which only mattered once publication dates did.

### Cycle D5 — build: accessibility metadata for the book

- **Run the real validator, not only the spec**: Ace on a live edition found the heading-order problem the backlog item never named. EPUBCheck is a jar from GitHub releases; Ace installs from npm (`@daisy/ace`) and runs with `ace-puppeteer` and `PUPPETEER_EXECUTABLE_PATH` at the pre-installed Chromium (the default Electron one refuses to run as root).
- **A break that stays green can mean the fixture never takes that path**: a plain-space alt passed with or without decoding; `&nbsp;` is the form that needed it.

### Cycle D3 — build: a wait before tt-rss hears of a delivery

- **Replaced WorkManager work is pruned, not left as CANCELLED**: `getWorkInfoById` of the old id can be null. Assert "null or cancelled".
- **Give a delay test the network first** (`setAllConstraintsMet` before the undo), or it passes without the delay because the work was never runnable.

### Cycle A5 (16 Oct) — build: another tt-rss user on the same server

- **"Keep both sides" is wrong for a removed line.** Merging main's shared docs with a script
  that keeps both halves of each conflict put back backlog items another PR had ticked off.
  After such a merge, diff BACKLOG.md against main and check each `-`/`+` line by hand.
- **A reviewer judges the branch it reads, not main.** It flagged a mid-build delete that an
  earlier PR, already merged, had fixed: merge main before the review on a run of related PRs.

### Cycle A1 (16 Oct, day run, four sessions) — build: a source removed during a build

- **Four sessions at once:** cycles are numbered by area (A1, B1…) so they don't collide. Work
  on the next item in a second `git worktree` while a reviewer reads the first, so the tree it
  reads stays still.
- **The first Gradle run in a fresh container takes about 5 minutes** for one test; later runs
  about 1. Start it early, in the background, and read the code meanwhile.

### Cycle D1 — build: Substack Notes through tt-rss

Run of 16 Oct, four sessions in parallel; this one (D) owns content and tt-rss.
- **Count how often a new fetch fires over the corpus before shipping it.** The first trigger
  matched 10 of 11 Substack posts, only 2 with a Note; a corpus count found it in a minute.
- **A falsification harness that greps XML across lines prints nothing**: parse the results
  (a few lines of Python with ElementTree) and print "NO RESULTS" when there are none.

### Cycle 6 — audit: architecture and test health

- **One cycle can run the pass but not fix it**: three reviewers found 20-odd findings, a dozen
  real. Fix what's small and clear, check the rest against the code, and put them at the top of
  the backlog in order; the next run takes them one per cycle.
- **Run end check:** nothing left running in the container (no emulator was started); the
  screenshots worktree in the scratchpad was removed.

### Cycle 5 — build: feed text too big to read back

- **"Is it still real?" can find something bigger.** Checking the memory item, a throwaway test
  with one 3 MB row showed every edition failing. Probing the worst input first is cheap.
- **Fix stored data where it's written, and heal old rows once in a migration**, not on every
  read path: a heal that runs later than the first reader leaves that reader broken.
- **Warnings are errors in this build** (`arrayOf` inferring an intersection type failed it).

### Cycle 4 — build: a line where a player was

- **Check that a test run produced fresh results before reading them.** A compile error left the
  previous run's XML in place, and a "failure" was read from it. Delete the results folder first,
  and in falsification loops treat "no results" as broken, not red.
- **Adding output inside a pipeline affects everything downstream**: word counts, emptiness and
  title rules. Before adding text to an article, list what reads the cleaned HTML and its counts.

### Cycle 3 — build: furniture in French, German and Spanish

- **Ask the reviewer to run the code, not only read it.** It compiled the regexes into a small
  harness and tested real strings, which is what found the misses and the false positives.
- **A test passing for the wrong reason:** the "starts the same way" sentence stayed only
  because it was over the 12-word cap. When a rule has two conditions, test each one alone.
- **Scripted breaks need a count check that matches the file** (three occurrences, not four);
  a break that doesn't apply leaves the test green and proves nothing.

### Cycle 2 — build: a bot check served instead of a feed

- **Check new detection where the old code gives up, not before it.** The first version tested
  for a bot check up front and refused real sites whose pages carry a marker. A heuristic added
  to a path that used to succeed needs a test with a real page that must still succeed.
- **A test's sample must be big enough to reach the code.** The JSON Feed sample fit inside the
  2048 characters `looksLikeFeed` reads, so it couldn't fail. Falsifying caught it; check the
  red comes from the test meant, not a neighbour.
- **Docs after the previous PR merges:** cycle 2 branched from main while #234 was in CI and
  left BACKLOG, DEVLOG and this file until it merged, so nothing conflicted.

### Cycle 1 — build: screenshots on a fixed clock

Run of 16 Oct: six cycles or three backlog items, whichever comes last. Baseline: a fresh cloud
container, nothing running, no emulator.

- **A cloud container needs three things before Gradle works**, and the setup script may not
  have done them: the Android SDK (`platforms;android-37.0`, build-tools 37, `local.properties`
  pointing at it), and a Gradle init script in `~/.gradle/init.d/` that swaps Maven Central for
  Google's mirror (`maven-central.storage-download.googleapis.com/maven2/`) and sets
  `robolectric.dependency.repo.url` to it for test tasks. Central answers the shared egress with
  429, and a 429 stops resolution instead of falling through to JitPack. Check for both first.
- **Check the backlog item against the code first.** "Test DataStores made without a scope" had
  been done in #190 and never ticked.
- **Before trusting a screenshot fix, render twice and `cmp` the PNGs.** It showed the clock
  problem in minutes and also found three shots that vary for another reason (animations), now
  their own backlog item.
- **The review found what a grep for `.now()` missed:** a helper taking a zone but reading the
  year from the real clock, and `ZoneId.systemDefault()` reads. Grep for those too.
