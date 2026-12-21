package com.metrolist.music.portrait

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

/** Only public genre metadata. Check discography before using an artist with a common name. */
internal object ReleaseGenres {
    private const val HOST = "coreradio.online"
    private val http by lazy {
        Genres.client.newBuilder().callTimeout(5, TimeUnit.SECONDS).followRedirects(false).build()
    }

    private fun read(url: String): Document? {
        val target = url.toHttpUrlOrNull() ?: return null
        if (!target.isHttps || target.host != HOST || target.port != 443) return null
        return http.newCall(Request.Builder().url(target).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            Jsoup.parse(r.body?.byteStream() ?: return null, "UTF-8", url)
        }
    }

    private fun profile(name: String): Document? {
        val slug = name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (slug.isEmpty()) return null
        return read("https://$HOST/artist/$slug")?.takeIf {
            it.selectFirst(".artist-meta h1")?.text()?.equals(name.trim(), true) == true
        }
    }

    private fun tags(doc: Document, selector: String) = specificGenres(
        doc.select(selector).mapNotNull { Genres.displayName(it.text().removePrefix("#")) }
    )

    fun artist(name: String, releases: List<String>): List<String> {
        if (releases.isEmpty()) return emptyList()
        val doc = profile(name) ?: return emptyList()
        val known = releases.map { it.trim().lowercase() }.toSet()
        if (doc.select(".artist-card a").none { it.text().lowercase() in known && it.text().isNotBlank() })
            return emptyList()
        return tags(doc, ".artist-meta .artist-genres a.artist-tag")
    }

    fun album(name: String, title: String, year: String?): List<String> {
        val profile = profile(name) ?: return emptyList()
        val link = profile.select(".artist-card[data-year]").asSequence()
            .filter { year.isNullOrBlank() || it.attr("data-year") == year }
            .flatMap { it.select("a[href]").asSequence() }
            .firstOrNull { it.text().equals(title.trim(), true) } ?: return emptyList()
        val doc = read(link.absUrl("href")) ?: return emptyList()
        val heading = doc.selectFirst("h1")?.text() ?: return emptyList()
        val expected = "$name - $title"
        if (!heading.startsWith(expected, true)) return emptyList()
        val suffix = heading.drop(expected.length).trim()
        val date = suffix.substringAfterLast('(').removeSuffix(")")
        if (date.length != 4 || date.toIntOrNull() == null || (!year.isNullOrBlank() && year != date))
            return emptyList()
        if (suffix.substringBeforeLast('(').trim().lowercase() !in setOf("", "[ep]", "[single]", "[album]"))
            return emptyList()
        return tags(doc, ".smbm .block-genre a[href*=/xfsearch/genre/]")
    }
}
