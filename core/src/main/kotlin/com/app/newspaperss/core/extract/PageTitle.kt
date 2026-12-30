package com.app.newspaperss.core.extract

import org.jsoup.Jsoup

/** A page's headline without extracting its article, for showing a saved link before it's in an edition. */
object PageTitle {
    /** The title an edition would give the page (see [PageExtractor.title]); null if the page has none. */
    fun of(html: String, url: String): String? {
        val doc = Jsoup.parse(html, url)
        val siteName = doc.selectFirst("meta[property=og:site_name], meta[name=og:site_name]")?.attr("content").orEmpty()
        return PageExtractor.title(doc, siteName = siteName, url = url)?.ifBlank { null }
    }
}

/**
 * A page's title and how long its article is, from one reading of it as an edition reads it: for
 * a saved link's row and its reading-time estimate, before an edition fetches the article. The
 * title is the edition's own, so an author's name the page gives only in its byline or JSON-LD is
 * cut from its end here too ([PageTitle.of] alone doesn't know it).
 */
data class PageFacts(val title: String?, val words: Int) {
    companion object {
        fun of(html: String, url: String): PageFacts =
            PageExtractor.extract(html, url).let { PageFacts(it.title?.ifBlank { null }, it.wordCount) }
    }
}
