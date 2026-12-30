package com.app.newspaperss.core.episodes

import java.net.URI

/**
 * Podcast hosts whose player, embedded in a post, plays an episode: site to the name its
 * "Listen on" line gives. One table for the detector, which takes such a player as the post's
 * episode, and the cleaner, which puts a link where the player was: a host only one of them
 * knew was counted as an episode and then dropped from the article with nothing in its place.
 * Spotify's own player (open.spotify.com) isn't here: it plays music too, and each side has its
 * own rule for it.
 */
object PodcastPlayers {
    val NAMES: Map<String, String> = mapOf(
        "anchor.fm" to "Spotify", "podcasters.spotify.com" to "Spotify", "creators.spotify.com" to "Spotify",
        "podcasts.apple.com" to "Apple Podcasts", "art19.com" to "ART19", "megaphone.fm" to "Megaphone",
        "simplecast.com" to "Simplecast", "buzzsprout.com" to "Buzzsprout", "transistor.fm" to "Transistor",
        "libsyn.com" to "Libsyn", "omny.fm" to "Omny", "captivate.fm" to "Captivate", "podbean.com" to "Podbean",
        "acast.com" to "Acast", "pinecast.com" to "Pinecast", "player.fm" to "Player FM", "audioboom.com" to "Audioboom",
        "spreaker.com" to "Spreaker",
    )

    /**
     * The name of the podcast host [address] is on, or null. By its host, not anywhere in the
     * address: a share button's frame carries links to these sites in its query.
     */
    fun nameOf(address: String): String? {
        val host = runCatching { URI(address.trim()).host?.lowercase() }.getOrNull() ?: return null
        return NAMES.entries.firstOrNull { (site, _) -> host == site || host.endsWith(".$site") }?.value
    }
}
