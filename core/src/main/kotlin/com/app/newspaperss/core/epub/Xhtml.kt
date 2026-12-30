package com.app.newspaperss.core.epub

import com.app.newspaperss.core.net.LINK_SCHEMES
import com.app.newspaperss.core.net.absoluteUrl
import com.app.newspaperss.core.extract.HtmlCleaner
import com.app.newspaperss.core.extract.LanguageDetector
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException

/**
 * Escapes [text] for XML text or a double- or single-quoted attribute value, dropping characters
 * XML can't hold at all (feeds do send control characters). For the book, OPML and feed XML alike.
 */
internal fun esc(text: String): String {
    val out = StringBuilder(text.length + 16)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        when {
            cp == '&'.code -> out.append("&amp;")
            cp == '<'.code -> out.append("&lt;")
            cp == '>'.code -> out.append("&gt;")
            cp == '"'.code -> out.append("&quot;")
            cp == '\''.code -> out.append("&#39;")
            isXmlChar(cp) -> out.appendCodePoint(cp)
        }
        i += Character.charCount(cp)
    }
    return out.toString()
}

/** Removes characters XML 1.0 can't contain even escaped: most control characters and lone surrogates. */
internal fun stripInvalidXmlChars(text: String): String {
    if (text.all { isXmlChar(it.code) && !it.isSurrogate() }) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (isXmlChar(cp)) out.appendCodePoint(cp)
        i += Character.charCount(cp)
    }
    return out.toString()
}

private fun isXmlChar(cp: Int): Boolean =
    cp == 0x9 || cp == 0xA || cp == 0xD ||
        cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF

/**
 * [url] as an href an EPUB can carry, or null: absolute, http(s) or mailto, and a valid URI.
 * Send to Kindle and EPUB validators reject hrefs that aren't (spaces, a second `#`), and a
 * relative link would point at a file the book doesn't have. The same rules as links in an
 * article's text ([absoluteUrl]).
 */
internal fun externalHref(url: String): String? = absoluteUrl(url, "", LINK_SCHEMES)

/** The site's name in [href] for the reader: without "www.", an international name in its own letters. */
internal fun siteName(href: String): String? {
    val uri = try {
        URI(href)
    } catch (_: URISyntaxException) {
        return null
    }
    val host = uri.host ?: uri.rawAuthority?.substringAfterLast('@')?.substringBefore(':') ?: return null
    return IDN.toUnicode(host, IDN.ALLOW_UNASSIGNED).removePrefix("www.").ifEmpty { null }
}

/**
 * ` xml:lang="…" lang="…"` for an element whose text is in [language], or "" where the page's
 * [pageLanguage] already covers it. Right-to-left languages also get `dir="rtl"`.
 */
internal fun languageAttributes(language: String?, pageLanguage: String): String {
    val tag = LanguageDetector.normalize(language) ?: return ""
    if (tag.equals(pageLanguage, ignoreCase = true)) return ""
    val dir = if (LanguageDetector.isRightToLeft(tag)) " dir=\"rtl\"" else ""
    return " xml:lang=\"${esc(tag)}\" lang=\"${esc(tag)}\"$dir"
}

/** A complete XHTML content document around [body], which must already be escaped markup. */
internal fun xhtmlPage(title: String, language: String, body: String): String {
    val lang = esc(language)
    return """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$lang" lang="$lang">
<head>
<meta charset="utf-8"/>
<title>${esc(title)}</title>
<link rel="stylesheet" type="text/css" href="style.css"/>
</head>
<body>
$body
</body>
</html>
"""
}
