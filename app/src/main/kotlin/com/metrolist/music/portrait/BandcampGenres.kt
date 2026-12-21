package com.metrolist.music.portrait

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.TimeUnit

/** Public tags supplied by the artist. Never accept a fuzzy result or a label as the artist. */
internal object BandcampGenres {
    private val http by lazy {
        Genres.client.newBuilder().callTimeout(5, TimeUnit.SECONDS).followRedirects(false).build()
    }

    private fun search(text: String, kind: String): List<JSONObject> {
        val body = JSONObject().put("search_text", text).put("search_filter", kind)
            .put("full_page", false).put("fan_id", JSONObject.NULL)
        val request = Request.Builder()
            .url("https://bandcamp.com/api/bcsearch_public_api/1/autocomplete_elastic")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            val rows = JSONObject(r.body?.string() ?: return emptyList()).optJSONObject("auto")
                ?.optJSONArray("results") ?: return emptyList()
            (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { it.optString("type") == kind }
        }
    }

    fun artist(name: String): List<String> {
        val exact = search(name, "b").filter {
            !it.optBoolean("is_label") && it.optString("name").trim().equals(name.trim(), true)
        }
        fun tags(row: JSONObject): List<String> {
            val tags = row.optJSONArray("tag_names") ?: return emptyList()
            return styles((0 until tags.length()).map { tags.optString(it) }, name)
        }
        exact.singleOrNull()?.let { return tags(it) }
        // Some labels also maintain a profile. Require agreement on two distinct subgenres.
        val slug = name.lowercase().filter { it.isLetterOrDigit() }
        val direct = exact.singleOrNull { it.optString("item_url_root") == "https://$slug.bandcamp.com" }
            ?: return emptyList()
        val styles = tags(direct)
        val specific = styles.filterNot(::isBroadGenre).toSet()
        return styles.takeIf { exact.all { it === direct || tags(it).intersect(specific).size >= 2 } }.orEmpty()
    }

    fun album(name: String, title: String): List<String> {
        val row = search("$name $title", "a").firstOrNull {
            sameRelease(name, title, it.optString("band_name"), it.optString("name"))
        } ?: return emptyList()
        val url = row.optString("item_url_path").toHttpUrlOrNull() ?: return emptyList()
        if (!url.isHttps || !url.host.endsWith(".bandcamp.com") || url.port != 443 ||
            !url.encodedPath.startsWith("/album/")) return emptyList()
        return http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            val doc = Jsoup.parse(r.body?.byteStream() ?: return emptyList(), "UTF-8", url.toString())
            val artist = doc.selectFirst("#name-section h3 a")?.text() ?: return emptyList()
            val release = doc.selectFirst("#name-section h2.trackTitle")?.text() ?: return emptyList()
            if (!sameRelease(name, title, artist, release)) return emptyList()
            styles(doc.select("a.tag").eachText(), name)
        }
    }

    private fun styles(tags: List<String>, artist: String) = tags.asSequence()
        .filterNot { it.trim().equals(artist.trim(), true) }
        .flatMap { it.split(". ", ", ", " / ").asSequence() }
        .mapNotNull(Genres::displayName).distinct().toList().let(::specificGenres)
}
