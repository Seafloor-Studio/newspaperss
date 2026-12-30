package com.app.newspaperss.core.net

import java.net.IDN
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale

/**
 * The site part of [url] for showing to the reader: "example.com" for
 * "https://www.example.com:8080/feed?x=1". A URL java.net.URI can't parse or that has no host
 * (no scheme, spaces) falls back to the text between "://" and the first '/', and a URL with
 * nothing there to [url] itself, so a name is never blank.
 */
fun hostOf(url: String): String {
    val trimmed = url.trim()
    val host = try {
        URI(trimmed).host
    } catch (e: URISyntaxException) {
        null
    } ?: trimmed.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    return host.removePrefix("www.").ifBlank { url }
}

/** [uri]'s host for comparing sites: lowercase, without "www.", or null without one. */
internal fun siteHost(uri: URI): String? = uri.host?.lowercase()?.removePrefix("www.")

/**
 * The domain a site is registered under: "theguardian.co.uk" for "https://www.theguardian.co.uk/x",
 * or null for anything but an http(s) URL with a host. A short list of second-level labels
 * ("co.uk", "com.au") stands in for the public suffix list, which is too big to ship for this.
 */
internal fun registrableDomainOf(url: String): String? {
    val labels = hostLabels(url) ?: return null
    return labels.drop(registrableIndex(labels)).joinToString(".")
}

/**
 * The name a site goes by in referral tags: "longreads" for longreads.com. For a host below its
 * registrable domain, its own leftmost label ("foo" for foo.substack.com): a tag naming the
 * platform (`utm_source=substack`) says nothing about which of its sites put it there. A generic
 * label (blog.example.com, en.example.com) names no one, and common tag values (`utm_source=blog`)
 * would match it, so the registrable name stands in.
 */
internal fun siteNameOf(url: String): String? {
    val labels = hostLabels(url) ?: return null
    val index = registrableIndex(labels)
    val own = labels.first().takeIf { index > 0 && it.length > 2 && it !in GENERIC_LABELS }
    return own ?: labels[index]
}

/** Whether [url] has a referral parameter (`src=longreads`, `utm_source=longreads.com`) naming one of [siteNames]. */
internal fun creditsSite(url: String, siteNames: Set<String>): Boolean =
    queryOf(url).any { (key, value) -> key.lowercase() in CREDIT_KEYS && namesSite(value, siteNames) }

/**
 * [url] without tracking parameters: `utm_*`, click ids, and a referral parameter naming one of
 * [siteNames], so a story linked from two sites compares equal. Done on the text, leaving other
 * parameters, their order and encoding as they were: a site may need them exactly so.
 */
fun withoutTracking(url: String, siteNames: Set<String> = emptySet()): String {
    val fragmentStart = url.indexOf('#').let { if (it < 0) url.length else it }
    // A '?' inside the fragment is a single-page app's route, not the query.
    val queryStart = url.indexOf('?').takeIf { it in 0 until fragmentStart } ?: return url
    val kept = url.substring(queryStart + 1, fragmentStart).split('&').filter { pair ->
        val key = decode(pair.substringBefore('=')).lowercase()
        val tracking = key.startsWith("utm_") || key in CLICK_IDS ||
            (key in REFERRAL_KEYS && namesSite(decode(pair.substringAfter('=', "")), siteNames))
        pair.isNotEmpty() && !tracking
    }
    val query = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    return url.substring(0, queryStart) + query + url.substring(fragmentStart)
}

private fun hostLabels(url: String): List<String>? {
    val uri = try {
        URI(url.trim())
    } catch (e: URISyntaxException) {
        return null
    }
    if (uri.scheme?.lowercase() !in WEB_SCHEMES) return null
    val labels = uri.host?.lowercase()?.trimEnd('.')?.split('.')?.filter { it.isNotEmpty() } ?: return null
    if (labels.size < 2) return null
    return if (labels.first() in LEADING_LABELS && labels.size > 2) labels.drop(1) else labels
}

private fun registrableIndex(labels: List<String>): Int {
    val underCountry = labels.size >= 3 && labels.last().length == 2 && labels[labels.size - 2] in SECOND_LEVEL
    return labels.size - if (underCountry) 3 else 2
}

private fun queryOf(url: String): List<Pair<String, String>> =
    url.substringBefore('#').substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        .map { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) }

/**
 * A whole word of [value] is one of the names, or, for a name too long to turn up by chance,
 * [value] contains it ("longreads" in "www.longreads.com", "the-fence" in "thefence").
 */
private fun namesSite(value: String, siteNames: Set<String>): Boolean {
    val lower = value.lowercase()
    val words = lower.split(NOT_ALPHANUMERIC).filter { it.isNotEmpty() }
    val squashed = lower.replace(NOT_ALPHANUMERIC, "")
    return siteNames.any { name ->
        val squashedName = name.lowercase().replace(NOT_ALPHANUMERIC, "")
        squashedName.isNotEmpty() && (squashedName in words || (squashedName.length >= 5 && squashedName in squashed))
    }
}

// The Charset overload is Java 10 and Android 13, later than the app supports.
private fun decode(text: String): String = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

private val WEB_SCHEMES = setOf("http", "https")
private val NOT_ALPHANUMERIC = Regex("[^a-z0-9]+")
private val LEADING_LABELS = setOf("www", "m")
private val GENERIC_LABELS = setOf(
    "www", "www2", "m", "mobile", "amp", "blog", "blogs", "news", "feed", "feeds", "rss", "web", "home", "app",
    "api", "cdn", "static", "media", "beta", "shop", "store", "mail", "newsletter", "newsletters", "edition", "int",
)
private val SECOND_LEVEL = setOf("co", "com", "org", "net", "ac", "gov", "edu", "or", "ne", "go", "gob", "nic", "ltd", "plc", "sch", "nhs")
private val CLICK_IDS = setOf("fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid")
private val REFERRAL_KEYS = setOf("src", "ref", "source", "via", "ref_src")
private val CREDIT_KEYS = REFERRAL_KEYS + "utm_source"

/**
 * Makes [url] absolute against [baseUrl] and percent-encodes characters
 * URLs can't contain (spaces, braces, a second '#'), which EPUB checkers
 * and Send to Kindle reject. Returns null for anything that isn't an
 * absolute URL with one of [schemes], including mangled markup.
 */
fun absoluteUrl(url: String, baseUrl: String, schemes: Set<String> = WEB_SCHEMES): String? {
    val reference = encodeUrl(url) ?: return null
    return try {
        val base = encodeUrl(baseUrl)?.let { URI(it) }?.takeIf { it.isAbsolute }
        val resolved = when {
            base == null -> URI(reference)
            // URI.resolve against "https://host" (no path) would glue the reference onto the host name.
            base.rawPath.isNullOrEmpty() && !base.isOpaque -> base.resolve("/").resolve(reference)
            else -> base.resolve(reference)
        }
        val scheme = resolved.scheme?.lowercase() ?: return null
        if (scheme !in schemes) return null
        // A host with an underscore parses as an authority without a host, and is still a site.
        if (scheme != "mailto" && resolved.host.isNullOrEmpty() && resolved.rawAuthority?.matches(HOST_NAME) != true) return null
        resolved.toString()
    } catch (_: URISyntaxException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun encodeUrl(raw: String): String? {
    val url = asciiHost(raw.trim())
    if (url.isEmpty() || MANGLED_URL.containsMatchIn(url)) return null
    val hash = url.indexOf('#')
    if (hash < 0) return percentEncode(url)
    return percentEncode(url.substring(0, hash)) + "#" + percentEncode(url.substring(hash + 1).replace("#", "%23"))
}

private fun percentEncode(s: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '%' && isHex(s.getOrNull(i + 1)) && isHex(s.getOrNull(i + 2)) -> out.append(c)
            c.code < 128 && c in URL_SAFE -> out.append(c)
            else -> {
                val end = if (Character.isHighSurrogate(c) && i + 1 < s.length) i + 2 else i + 1
                for (b in s.substring(i, end).toByteArray(Charsets.UTF_8)) {
                    out.append('%').append("%02X".format(Locale.ROOT, b.toInt() and 0xFF))
                }
                i = end
                continue
            }
        }
        i++
    }
    return out.toString()
}

/**
 * [url] with an international host name (bücher.de) in its ASCII form (xn--bcher-kva.de):
 * percent-encoded, as the rest of the URL is, the host would no longer be one.
 */
private fun asciiHost(url: String): String {
    val m = HOST.find(url) ?: return url
    val host = m.groupValues[2]
    if (host.all { it.code < 128 }) return url
    val ascii = try {
        IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
    } catch (_: IllegalArgumentException) {
        return url
    }
    return url.replaceRange(m.groups[2]!!.range, ascii)
}

private fun isHex(c: Char?) = c != null && (c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F')

private val MANGLED_URL = Regex("[\"\\\\<>]")
private val URL_SAFE = ("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789" + "-._~:/?@!$&'()*+,;=").toSet()
val LINK_SCHEMES = setOf("http", "https", "mailto")
// A host name java.net.URI won't call one (an underscore in it), but nothing else: not an
// encoded international name it couldn't convert, nor a user with no host.
private val HOST_NAME = Regex("[A-Za-z0-9._-]+(:\\d+)?")
// scheme://[user@]host
private val HOST = Regex("""^([A-Za-z][A-Za-z0-9+.-]*://(?:[^/?#@]*@)?)([^/?#:\[\]]+)""")
