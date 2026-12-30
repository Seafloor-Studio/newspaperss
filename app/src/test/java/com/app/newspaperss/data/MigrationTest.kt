package com.app.newspaperss.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import com.app.newspaperss.testutil.TestApp

/** Debug builds are installed and in use, so every schema change has to carry their data forward. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class)
class MigrationTest {
    @get:Rule val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    @Test
    fun version1ArticlesSurviveAndGainPageWords() {
        helper.createDatabase(DB, 1).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, broughtBack) VALUES (7, 1, 'g', 'https://a.example/1', 'Kept', 0, 'NEW', 0)")
        }

        helper.runMigrationsAndValidate(DB, 2, true, AppDatabase.MIGRATION_1_2).use { db ->
            db.query("SELECT title, pageWords FROM articles WHERE id = 7").use { c ->
                c.moveToFirst()
                assertEquals("Kept", c.getString(0))
                assertEquals(true, c.isNull(1))
            }
        }
    }

    private fun seedVersion2(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
        )
        db.execSQL(
            "INSERT INTO articles (id, sourceId, guid, url, title, feedHtml, discoveredAt, state, broughtBack, pageWords) VALUES " +
                "(1, 1, 'g1', 'https://a.example/1', 'Brought back', '<p>kept</p>', 5000, 'NEW', 1, 900), " +
                "(2, 1, 'g2', 'https://a.example/2', 'Waiting', NULL, 6000, 'NEW', 0, NULL), " +
                "(3, 1, 'g3', 'https://a.example/3', 'Delivered', NULL, 4000, 'DELIVERED', 0, NULL)",
        )
        db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes) VALUES (1, 'Monday', 0, 'DELIVERED', 1, 3.0)")
        db.execSQL("INSERT INTO edition_articles (id, editionId, articleId, position, title, sourceTitle, minutes) VALUES (1, 1, 3, 0, 'Delivered', 'A', 3.0)")
    }

    @Test
    fun version2BroughtBackArticlesBecomeStarredAndEditionsKeepTheirArticles() {
        helper.createDatabase(DB, 2).use(::seedVersion2)

        helper.runMigrationsAndValidate(DB, 3, true, AppDatabase.MIGRATION_2_3).use { db ->
            db.query("SELECT id, starredAt, state, feedHtml, pageWords FROM articles ORDER BY id").use { c ->
                c.moveToNext()
                assertEquals("starred when it was found", 5000L, c.getLong(1))
                assertEquals("NEW", c.getString(2))
                assertEquals("<p>kept</p>", c.getString(3))
                assertEquals(900, c.getInt(4))
                c.moveToNext()
                assertTrue(c.isNull(1))
                c.moveToNext()
                assertTrue(c.isNull(1))
                assertEquals("DELIVERED", c.getString(2))
            }
            db.query("SELECT articleId, starred FROM edition_articles WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals(3L, c.getLong(0))
                assertEquals(0, c.getInt(1))
            }
        }
    }

    /**
     * Version 2 cleared an article's bring-back once it went into an edition. One brought back
     * and waiting in an unsent edition has to keep it, or it'd come back as merely waiting.
     */
    @Test
    fun anArticleBroughtBackIntoAnUnsentEditionStaysStarredAndReturnsToDelivered() {
        helper.createDatabase(DB, 2).use { db ->
            seedVersion2(db)
            db.execSQL("INSERT INTO delivered_urls (url, deliveredAt) VALUES ('https://a.example/4', 100)")
            db.execSQL(
                "INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, broughtBack) VALUES " +
                    "(4, 1, 'g4', 'https://a.example/4', 'Brought back, in the paper', 7000, 'IN_EDITION', 0), " +
                    "(5, 1, 'g5', 'https://a.example/5', 'New, in the paper', 8000, 'IN_EDITION', 0)",
            )
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes) VALUES (2, 'Tuesday', 0, 'READY', 2, 6.0)")
            db.execSQL(
                "INSERT INTO edition_articles (id, editionId, articleId, position, title, sourceTitle, minutes) VALUES " +
                    "(2, 2, 4, 0, 'Brought back, in the paper', 'A', 3.0), (3, 2, 5, 1, 'New, in the paper', 'A', 3.0)",
            )
        }

        helper.runMigrationsAndValidate(DB, 3, true, AppDatabase.MIGRATION_2_3).close()
        val room = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java, DB)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_19_20, AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_22_23).allowMainThreadQueries().build()
        try {
            runBlocking {
                assertEquals(7000L, room.articles().byId(4)!!.starredAt?.toEpochMilli())
                assertNull(room.articles().byId(5)!!.starredAt)
                assertTrue(EditionRepository(room, File("unused")).delete(2))
                assertEquals(ArticleState.DELIVERED, room.articles().byId(4)!!.state)
                assertEquals(ArticleState.NEW, room.articles().byId(5)!!.state)
                assertTrue("still first in line", room.articles().buildCandidates().any { it.id == 4L && it.starredAt != null })
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun rebuildingArticlesKeepsPastEditionsLinkedEvenWithForeignKeysOn() {
        // Dropping articles with foreign keys on would null every edition_articles.articleId
        // (ON DELETE SET NULL), cutting past editions off from their articles.
        helper.createDatabase(DB, 2).use { db ->
            seedVersion2(db)
            db.execSQL("PRAGMA foreign_keys = ON")
            AppDatabase.MIGRATION_2_3.migrate(db)
            db.query("SELECT articleId FROM edition_articles WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals(3L, c.getLong(0))
            }
        }
    }

    @Test
    fun version3ArticlesSurviveAsOrdinaryArticles() {
        helper.createDatabase(DB, 3).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, starredAt) VALUES (7, 1, 'g', 'https://a.example/1', 'Kept', 0, 'NEW', 50)")
        }

        helper.runMigrationsAndValidate(DB, 4, true, AppDatabase.MIGRATION_3_4).use { db ->
            db.query("SELECT url, starredAt, viaUrl FROM articles WHERE id = 7").use { c ->
                c.moveToFirst()
                assertEquals("https://a.example/1", c.getString(0))
                assertEquals(50L, c.getLong(1))
                assertTrue(c.isNull(2))
            }
        }
    }

    @Test
    fun version4GainsLeftOutFeedsThatGoWithTheirSource() {
        helper.createDatabase(DB, 4).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'Tiny Tiny RSS', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
        }

        helper.runMigrationsAndValidate(DB, 5, true, AppDatabase.MIGRATION_4_5).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("INSERT INTO left_out_feeds (sourceId, originId, title) VALUES (1, '42', 'Press releases')")
            db.execSQL("DELETE FROM sources WHERE id = 1")
            db.query("SELECT COUNT(*) FROM left_out_feeds").use { c ->
                c.moveToFirst()
                assertEquals("removing the account forgets its choices", 0, c.getInt(0))
            }
        }
    }

    private fun rows(c: android.database.Cursor) = generateSequence {
        if (c.moveToNext()) (0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) } else null
    }.toList()

    /** What each feed learned and what the reader chose move to its own publication; sections aren't kept. */
    @Test
    fun version6MovesWhatEachSourceLearnedAndChoseToItsOwnPublication() {
        helper.createDatabase(DB, 6).use { db ->
            fun source(id: Int, kind: String, mode: String, chosen: Int, evidence: String?, max: Int?, section: String?) = db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextEvidence, fullTextStreak, fullTextDay, " +
                    "paused, markReadOnServer, addedAt, maxArticles, section) VALUES ($id, '$kind', 'https://s$id.example/feed', 'S$id', $id, '$mode', $chosen, " +
                    "${evidence?.let { "'$it'" } ?: "NULL"}, 3, 20000, 0, 1, 0, ${max ?: "NULL"}, ${section?.let { "'$it'" } ?: "NULL"})",
            )
            source(1, "FEED", "FEED", 0, "BLOCKED", null, null)
            source(2, "FEED", "PAGE", 1, null, 2, "World")
            source(3, "FEED", "AUTO", 0, null, null, "World")
            source(4, "READING_LIST", "PAGE", 0, null, null, "Saved for later")
            source(5, "LIST", "PAGE", 0, null, 1, null)
            source(6, "TTRSS", "AUTO", 0, null, 3, null)
        }

        helper.runMigrationsAndValidate(DB, 7, true, AppDatabase.MIGRATION_6_7).use { db ->
            db.query("SELECT sourceId, `key`, contentMode, fullTextEvidence, fullTextStreak, checkedDay, chosenMode, maxArticles FROM publications ORDER BY sourceId").use { c ->
                assertEquals(
                    listOf(
                        listOf("1", "", "FEED", "BLOCKED", "3", null, null, null),
                        listOf("2", "", "AUTO", null, "0", null, "PAGE", "2"),
                        listOf("5", "", "AUTO", null, "0", null, null, "1"),
                    ),
                    // No row for tt-rss: its feeds are capped one by one, so a cap on the account never applied.
                    rows(c),
                )
            }
            db.query("SELECT contentMode, contentModeChosen, fullTextEvidence, maxArticles, section, feedsListedAt FROM sources ORDER BY id").use { c ->
                assertEquals(
                    "the reading list and curated lists still fetch pages; nothing else is left on the source",
                    listOf("AUTO", "AUTO", "AUTO", "PAGE", "PAGE", "AUTO").map { listOf(it, "0", null, null, null, null) },
                    rows(c),
                )
            }
        }
    }

    /** A tt-rss account's switch covered all its feeds, so each one seen so far keeps it; the account's own row doesn't need it. */
    @Test
    fun version6SkippingPaidPostsGoesToEachPublication() {
        helper.createDatabase(DB, 6).use { db ->
            fun source(id: Int, kind: String) = db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt, skipPaidPosts) " +
                    "VALUES ($id, '$kind', 'https://s$id.example/feed', 'S$id', $id, 'AUTO', 0, 0, 0, 1, 0, 1)",
            )
            source(1, "FEED")
            source(2, "TTRSS")
            db.execSQL(
                "INSERT INTO articles (sourceId, guid, url, title, discoveredAt, state, originId) VALUES " +
                    "(2, 'a', 'https://n.example/a', 'A', 0, 'NEW', '7'), (2, 'b', 'https://n.example/b', 'B', 0, 'NEW', '7'), (2, 'c', 'https://n.example/c', 'C', 0, 'NEW', '8')",
            )
            db.execSQL("INSERT INTO left_out_feeds (sourceId, originId, title) VALUES (2, '9', 'Press releases')")
        }

        helper.runMigrationsAndValidate(DB, 7, true, AppDatabase.MIGRATION_6_7).use { db ->
            db.query("SELECT sourceId, `key`, skipPaidPosts FROM publications ORDER BY sourceId, `key`").use { c ->
                assertEquals(listOf(listOf("1", "", "1"), listOf("2", "7", "1"), listOf("2", "8", "1"), listOf("2", "9", "1")), rows(c))
            }
            db.query("SELECT skipPaidPosts FROM sources").use { c -> assertEquals(listOf(listOf("0"), listOf("0")), rows(c)) }
        }
    }

    @Test
    fun version6LeftOutFeedsBecomeLeftOutPublications() {
        helper.createDatabase(DB, 6).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'Tiny Tiny RSS', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO left_out_feeds (sourceId, originId, title) VALUES (1, '42', 'Press releases')")
        }

        helper.runMigrationsAndValidate(DB, 7, true, AppDatabase.MIGRATION_6_7).use { db ->
            db.query("SELECT `key`, contentMode, title, leftOut, listed FROM publications").use { c ->
                assertEquals(listOf(listOf("42", "AUTO", "Press releases", "1", "0")), rows(c))
            }
            db.query("SELECT name FROM sqlite_master WHERE name = 'left_out_feeds'").use { c -> assertEquals(0, c.count) }
        }
    }

    @Test
    fun version5SourcesDontSkipPaidPostsAndNoArticleIsOne() {
        helper.createDatabase(DB, 5).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, reportedRead) VALUES (7, 1, 'g', 'https://a.example/1', 'Kept', 0, 'NEW', 0)")
        }

        helper.runMigrationsAndValidate(DB, 6, true, AppDatabase.MIGRATION_5_6).use { db ->
            db.query("SELECT skipPaidPosts FROM sources WHERE id = 1").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
            db.query("SELECT paidOnly, paidSkipped, state FROM articles WHERE id = 7").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
                assertEquals(0, c.getInt(1))
                assertEquals("NEW", c.getString(2))
            }
        }
    }

    @Test
    fun version8IndexesArticlesForTheWatchedCounts() {
        helper.createDatabase(DB, 7).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state) VALUES (7, 1, 'g', 'https://a.example/1', 'Kept', 5, 'NEW')")
        }
        helper.runMigrationsAndValidate(DB, 8, true, AppDatabase.MIGRATION_7_8).use { db ->
            db.query("SELECT title FROM articles WHERE id = 7").use { c ->
                c.moveToFirst()
                assertEquals("Kept", c.getString(0))
            }
            // Room's own index names, so the validation above holds them to the entity.
            db.query("EXPLAIN QUERY PLAN SELECT sourceId, MAX(discoveredAt) FROM articles GROUP BY sourceId").use { c ->
                val plan = generateSequence { if (c.moveToNext()) c.getString(3) else null }.joinToString()
                assertTrue(plan, plan.contains("index_articles_sourceId_discoveredAt"))
            }
        }
    }

    private companion object {
        const val DB = "migration-test.db"
    }

    /** Feed text too big for the 2 MB window Android reads a row through failed every query loading it. */
    @Test
    fun version10ShrinksFeedTextTooBigToReadBack() {
        val words = "<p>${"Words of the post, and some in Ελληνικά. ".repeat(2_000)}</p>"
        helper.createDatabase(DB, 9).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            fun article(id: Int, starred: Boolean, html: String) = db.execSQL(
                "INSERT INTO articles (id, sourceId, guid, url, title, feedHtml, discoveredAt, state, starredAt, reportedRead, paidOnly, paidSkipped) VALUES (?, 1, ?, ?, 'T', ?, 0, 'NEW', ?, 0, 0, 0)",
                arrayOf<Any?>(id, "g$id", "https://a.example/$id", html, if (starred) 1 else null),
            )
            article(1, starred = true, words + "<img src=\"data:image/png;base64,${"A".repeat(3_000_000)}\">")
            article(2, starred = false, "<p>${"word ".repeat(700_000)}</p>")
            article(3, starred = false, "<p>small</p>")
        }
        helper.runMigrationsAndValidate(DB, 10, true, AppDatabase.MIGRATION_9_10).use { db ->
            db.query("SELECT id, feedHtml FROM articles ORDER BY id").use { c ->
                val stored = buildMap { while (c.moveToNext()) put(c.getInt(0), c.getString(1)) }
                assertEquals("a starred post keeps its words, without the inlined picture", words + "<img src=\"\">", stored[1])
                assertNull("too long even then: its page is fetched instead", stored[2])
                assertEquals("<p>small</p>", stored[3])
            }
        }
    }

    @Test
    fun version9KeepsPublicationsWithNoErrorFromTtrss() {
        helper.createDatabase(DB, 8).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO publications (sourceId, `key`, contentMode, fullTextStreak, title, listed) VALUES (1, '7', 'AUTO', 0, 'Quarterly', 1)")
        }
        helper.runMigrationsAndValidate(DB, 9, true, AppDatabase.MIGRATION_8_9).use { db ->
            db.query("SELECT title, listed, serverError FROM publications WHERE sourceId = 1 AND `key` = '7'").use { c ->
                c.moveToFirst()
                assertEquals("Quarterly", c.getString(0))
                assertEquals(1, c.getInt(1))
                assertTrue(c.isNull(2))
            }
        }
    }

    /** An account from before the switch keeps expiring articles as before: they stay unread in tt-rss. */
    @Test
    fun version11LeavesExpiredArticlesUnreadInTtrss() {
        helper.createDatabase(DB, 10).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 11, true, AppDatabase.MIGRATION_10_11).use { db ->
            db.query("SELECT markReadOnServer, markExpiredRead FROM sources WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
                assertEquals(0, c.getInt(1))
            }
        }
    }

    /** Feeds from before version 12 haven't been seen posting: no note until a sync or the daily check says. */
    @Test
    fun version12KnowsNoFeedsLastPostYet() {
        helper.createDatabase(DB, 11).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO publications (sourceId, `key`, contentMode, fullTextStreak, title, listed) VALUES (1, '7', 'AUTO', 0, 'Quarterly', 1)")
        }
        helper.runMigrationsAndValidate(DB, 12, true, AppDatabase.MIGRATION_11_12).use { db ->
            db.query("SELECT title, newestPostAt, watchedSince FROM publications WHERE sourceId = 1 AND `key` = '7'").use { c ->
                c.moveToFirst()
                assertEquals("Quarterly", c.getString(0))
                assertTrue(c.isNull(1))
                assertTrue("watched from the first sync after", c.isNull(2))
            }
            db.query("SELECT ttrssSeenId FROM sources WHERE id = 1").use { c ->
                c.moveToFirst()
                assertTrue("the first sync looks back", c.isNull(0))
            }
        }
    }

    /** An account from before version 13 doesn't take its tt-rss stars until asked; removing it removes the stars it saw. */
    @Test
    fun version13TakesNoStarsUntilAsked() {
        helper.createDatabase(DB, 12).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/api/', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 13, true, AppDatabase.MIGRATION_12_13).use { db ->
            db.query("SELECT takeTtrssStars, ttrssStarsNoted FROM sources WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
                assertEquals(0, c.getInt(1))
            }
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("INSERT INTO ttrss_stars (sourceId, articleId) VALUES (1, 42)")
            db.execSQL("DELETE FROM sources WHERE id = 1")
            db.query("SELECT COUNT(*) FROM ttrss_stars").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        }
    }

    /** Saved links from before version 14 are all taken as readable: an edition finds out again. */
    @Test
    fun version14KnowsNoLinkIsUnreadableYet() {
        helper.createDatabase(DB, 13).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'READING_LIST', 'newspaperss:reading-list', 'Your reading list', -1, 'PAGE', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state) VALUES (1, 1, 'g', 'https://a.example/report.pdf', 'A report', 0, 'NEW')")
        }
        helper.runMigrationsAndValidate(DB, 14, true, AppDatabase.MIGRATION_13_14).use { db ->
            db.query("SELECT title, unreadable FROM articles WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals("A report", c.getString(0))
                assertTrue(c.isNull(1))
            }
        }
    }

    /** Articles from before version 15 keep everything, and are left unjudged rather than taken for articles. */
    @Test
    fun version15LeavesOlderArticlesUnjudged() {
        helper.createDatabase(DB, 14).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO articles (id, sourceId, guid, url, title, feedHtml, discoveredAt, state) VALUES (1, 1, 'g', 'https://a.example/1', 'An episode', '<p>Notes</p>', 0, 'NEW')")
        }
        helper.runMigrationsAndValidate(DB, 15, true, AppDatabase.MIGRATION_14_15).use { db ->
            db.query("SELECT title, feedHtml, audioUrl, episodeKind, episodePair FROM articles WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals("An episode", c.getString(0))
                assertEquals("<p>Notes</p>", c.getString(1))
                assertTrue(c.isNull(2) && c.isNull(3) && c.isNull(4))
            }
        }
    }

    /** A publication's settings carry over, and its recordings keep playing until the reader says otherwise. */
    @Test
    fun version18KeepsEachPublicationsSettingsAndLetsItsRecordingsPlay() {
        helper.createDatabase(DB, 17).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO publications (sourceId, `key`, contentMode, fullTextStreak, maxArticles, skipPaidPosts) VALUES (1, '', 'AUTO', 0, 2, 1)")
        }
        helper.runMigrationsAndValidate(DB, 18, true, AppDatabase.MIGRATION_17_18).use { db ->
            db.query("SELECT maxArticles, skipPaidPosts, recordingsOff FROM publications WHERE sourceId = 1").use { c ->
                c.moveToFirst()
                assertEquals(listOf(2, 1, 0), listOf(c.getInt(0), c.getInt(1), c.getInt(2)))
            }
        }
    }

    /** A tt-rss feed's settings carry over, and its site is learned at the next sync. */
    @Test
    fun version19KeepsEachPublicationAndLeavesItsSiteToBeLearned() {
        helper.createDatabase(DB, 18).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/tt-rss', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO publications (sourceId, `key`, contentMode, fullTextStreak, feedUrl, leftOut) VALUES (1, '7', 'AUTO', 0, 'https://a.example/feed', 1)")
        }
        helper.runMigrationsAndValidate(DB, 19, true, AppDatabase.MIGRATION_18_19).use { db ->
            db.query("SELECT feedUrl, leftOut, siteUrl FROM publications WHERE sourceId = 1").use { c ->
                c.moveToFirst()
                assertEquals("https://a.example/feed", c.getString(0))
                assertEquals(1, c.getInt(1))
                assertTrue(c.isNull(2))
            }
        }
    }

    /**
     * Version 20 records how each done article ended. What the older rows can still tell apart is
     * filled in: sent in an edition, or finished on the phone in one never sent. A skipped one may
     * have been read in tt-rss, so it's left for the rows to say they can't tell.
     */
    @Test
    fun version20SaysHowEachDeliveredArticleEndedAsFarAsItCanBeTold() {
        helper.createDatabase(DB, 19).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            fun article(id: Int, state: String) = db.execSQL(
                "INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, reportedRead, paidOnly, paidSkipped) VALUES (?, 1, ?, ?, ?, 0, ?, 0, 0, 0)",
                arrayOf<Any?>(id, "g$id", "https://a.example/$id", "Article $id", state),
            )
            article(1, "DELIVERED") // in the sent edition
            article(2, "DELIVERED") // finished on the phone in the ready edition
            article(3, "DELIVERED") // a copy of a sent link: in no edition
            article(4, "SKIPPED")
            article(5, "EXPIRED")
            article(6, "NEW")
            article(7, "IN_EDITION")
            article(8, "DELIVERED") // sent, then given back by an edition that took it starred and was let go
            article(9, "DELIVERED") // finished on the phone in an edition later let go unsent: only in that one
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes) VALUES (1, 'Monday', 0, 'DELIVERED', 2, 6.0), (2, 'Tuesday', 0, 'READY', 2, 6.0), (3, 'Sunday', 0, 'FAILED', 1, 3.0)")
            db.execSQL(
                "INSERT INTO edition_articles (id, editionId, articleId, position, title, sourceTitle, minutes, starred) VALUES " +
                    "(1, 1, 1, 0, 'Article 1', 'A', 3.0, 0), (2, 2, 2, 0, 'Article 2', 'A', 3.0, 0), (3, 2, 7, 1, 'Article 7', 'A', 3.0, 0), " +
                    "(4, 1, 8, 1, 'Article 8', 'A', 3.0, 0), (5, 3, 8, 0, 'Article 8', 'A', 3.0, 1), (6, 3, 9, 1, 'Article 9', 'A', 3.0, 0), " +
                    // Its source was removed since: a null among the ids mustn't decide for every other article.
                    "(7, 1, NULL, 2, 'Removed', 'Gone', 3.0, 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 20, true, AppDatabase.MIGRATION_19_20).use { db ->
            db.query("SELECT id, state, ending FROM articles ORDER BY id").use { c ->
                val rows = generateSequence { if (c.moveToNext()) Triple(c.getInt(0), c.getString(1), if (c.isNull(2)) null else c.getString(2)) else null }.toList()
                assertEquals(
                    listOf(
                        Triple(1, "DELIVERED", "SENT"), Triple(2, "DELIVERED", "READ_HERE"), Triple(3, "DELIVERED", "SENT"),
                        Triple(4, "SKIPPED", null), Triple(5, "EXPIRED", null), Triple(6, "NEW", null), Triple(7, "IN_EDITION", null),
                        Triple(8, "DELIVERED", "SENT"), Triple(9, "DELIVERED", "READ_HERE"),
                    ),
                    rows,
                )
            }
        }
    }

    /**
     * Version 21 lets a tt-rss account count a read there as skipped. An account from before keeps
     * counting it as read, and keeps what it had chosen for skipped and expired articles.
     */
    @Test
    fun version21KeepsAnAccountsChoicesAndCountsAReadInTtrssAsRead() {
        helper.createDatabase(DB, 20).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, markExpiredRead, addedAt) " +
                    "VALUES (1, 'TTRSS', 'https://rss.example/tt-rss', 'tt-rss', 0, 'AUTO', 0, 0, 0, 1, 1, 0), " +
                    "(2, 'TTRSS', 'https://other.example/tt-rss', 'tt-rss', 1, 'AUTO', 0, 0, 0, 1, 0, 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 21, true, AppDatabase.MIGRATION_20_21).use { db ->
            db.query("SELECT markReadOnServer, markExpiredRead, readThereIsSkipped FROM sources ORDER BY id").use { c ->
                val rows = generateSequence { if (c.moveToNext()) listOf(c.getInt(0), c.getInt(1), c.getInt(2)) else null }.toList()
                assertEquals(listOf(listOf(1, 1, 0), listOf(1, 0, 0)), rows)
            }
        }
    }

    /** Version 22 lets an edition remember why its copy to the folder failed. Editions from before have no such failure. */
    @Test
    fun version22KeepsEditionsWithNoFolderFailure() {
        helper.createDatabase(DB, 21).use { db ->
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes, error) VALUES (1, 'Monday', 0, 'READY', 2, 6.0, NULL), (2, 'Sunday', 0, 'FAILED', 0, 0.0, 'no network')")
        }
        helper.runMigrationsAndValidate(DB, 22, true, AppDatabase.MIGRATION_21_22).use { db ->
            db.query("SELECT status, error, folderError FROM editions ORDER BY id").use { c ->
                val rows = generateSequence { if (c.moveToNext()) listOf(c.getString(0), c.getString(1), c.getString(2)) else null }.toList()
                assertEquals(listOf(listOf("READY", null, null), listOf("FAILED", "no network", null)), rows)
            }
        }
    }

    /**
     * Version 23 says in a column what four sentences in `error` said: that an edition was let go
     * unsent, and how it stood. Those from before get it from their sentence, in either wording
     * of "not sent"; a build that failed, and anything else, has none.
     */
    @Test
    fun version23ReadsHowAnEditionWasLetGoFromItsNote() {
        val notes = listOf(
            "This one wasn't marked as sent, so its articles went back for your next edition." to "GAVE_BACK",
            "Not sent; its articles went back for the next edition." to "GAVE_BACK",
            "Everything in this one was read or skipped, so nothing went back for your next edition." to "READ",
            "Everything in this one was skipped, so nothing went back for your next edition." to "SKIPPED",
            "Something went wrong making this edition. Your articles are safe and will be in the next one." to null,
        )
        helper.createDatabase(DB, 22).use { db ->
            notes.forEachIndexed { i, (note, _) ->
                db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes, error) VALUES (?, 'E', 0, 'FAILED', 1, 3.0, ?)", arrayOf<Any>(i + 1, note))
            }
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes, error) VALUES (10, 'Ready', 0, 'READY', 1, 3.0, NULL)")
            // Deleted, it keeps its note: its title stays taken.
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes, error) VALUES (11, 'Gone', 0, 'DELETED', 0, 0.0, ?)", arrayOf<Any>(notes[0].first))
        }
        helper.runMigrationsAndValidate(DB, 23, true, AppDatabase.MIGRATION_22_23).use { db ->
            db.query("SELECT id, released, error FROM editions ORDER BY id").use { c ->
                val rows = generateSequence { if (c.moveToNext()) Triple(c.getInt(0), c.getString(1), c.getString(2)) else null }.toList()
                assertEquals(notes.mapIndexed { i, (note, released) -> Triple(i + 1, released, note) } + Triple(10, null, null) + Triple(11, "GAVE_BACK", notes[0].first), rows)
            }
        }
    }

    /** A feed's text over the 2 MB window Android reads a row through failed every query loading it. */
    @Test
    fun version17CutsWhatAFeedMadeTooBigToReadBack() {
        val huge = "語".repeat(1_000_000)
        val hugeLink = "data:image/png;base64," + "A".repeat(3_000_000)
        helper.createDatabase(DB, 16).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, siteUrl, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', ?, ?, 0, 'AUTO', 0, 0, 0, 1, 0)",
                arrayOf<Any>(huge, hugeLink),
            )
            fun article(id: Int, url: String, title: String, author: String?, state: String) = db.execSQL(
                "INSERT INTO articles (id, sourceId, guid, url, title, author, discoveredAt, state, reportedRead, paidOnly, paidSkipped) VALUES (?, 1, ?, ?, ?, ?, 0, ?, 0, 0, 0)",
                arrayOf<Any?>(id, "g$id", url, title, author, state),
            )
            article(1, "https://a.example/1", huge, huge, "NEW")
            article(2, hugeLink, "A picture", null, "NEW")
            // Over the cap but small enough to have been read into an edition, which a 3 MB one can't be.
            article(3, "https://a.example/" + "x".repeat(10_000), "In an unsent edition", null, "IN_EDITION")
            article(4, "https://a.example/4", "Fine", "Ann", "NEW")
            // The picture's post went out in an edition: that row's link to it has to go with it.
            db.execSQL("INSERT INTO editions (id, title, createdAt, status, articleCount, minutes) VALUES (1, 'Monday', 0, 'DELIVERED', 1, 3.0)")
            db.execSQL("INSERT INTO edition_articles (id, editionId, articleId, position, title, sourceTitle, minutes) VALUES (1, 1, 2, 0, 'A picture', 'A', 3.0)")
        }
        helper.runMigrationsAndValidate(DB, 17, true, AppDatabase.MIGRATION_16_17).use { db ->
            db.query("SELECT id, length(title), substr(title, -1), length(author) FROM articles ORDER BY id").use { c ->
                val rows = buildList { while (c.moveToNext()) add(listOf(c.getInt(0), c.getInt(1), c.getString(2), if (c.isNull(3)) null else c.getInt(3))) }
                assertEquals(
                    listOf(
                        listOf(1, RowLimits.MAX_TITLE, "…", RowLimits.MAX_AUTHOR),
                        listOf(3, "In an unsent edition".length, "n", null),
                        listOf(4, 4, "e", 3),
                    ),
                    rows,
                )
            }
            db.query("SELECT articleId FROM edition_articles").use { c ->
                c.moveToFirst()
                assertTrue("no link left to a deleted article", c.isNull(0))
            }
            db.query("SELECT length(title), siteUrl FROM sources").use { c ->
                c.moveToFirst()
                assertEquals(RowLimits.MAX_TITLE, c.getInt(0))
                assertTrue(c.isNull(1))
            }
        }
    }

    @Test
    fun version16KeepsAnEpisodesAudioAndLeavesItsLengthToBeFound() {
        helper.createDatabase(DB, 15).use { db ->
            db.execSQL(
                "INSERT INTO sources (id, kind, url, title, position, contentMode, contentModeChosen, fullTextStreak, paused, markReadOnServer, addedAt) " +
                    "VALUES (1, 'FEED', 'https://a.example/feed', 'A', 0, 'AUTO', 0, 0, 0, 1, 0)",
            )
            db.execSQL(
                "INSERT INTO articles (id, sourceId, guid, url, title, discoveredAt, state, audioUrl, audioBytes, episodeKind) " +
                    "VALUES (1, 1, 'g', 'https://a.example/1', 'A reading', 0, 'NEW', 'https://a.example/1.mp3', 1234, 'audio-version')",
            )
        }
        helper.runMigrationsAndValidate(DB, 16, true, AppDatabase.MIGRATION_15_16).use { db ->
            db.query("SELECT audioUrl, audioBytes, episodeKind, audioSeconds FROM articles WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals("https://a.example/1.mp3", c.getString(0))
                assertEquals(1234L, c.getLong(1))
                assertEquals("audio-version", c.getString(2))
                assertTrue(c.isNull(3))
            }
        }
    }
}
