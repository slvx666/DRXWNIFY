package com.metrolist.music.portrait

internal fun sameRelease(artist: String, album: String, credit: String, title: String): Boolean {
    fun clean(value: String) = value.trim().lowercase().removeSuffix(" - single").removeSuffix(" - ep")
    return artist.isNotBlank() && clean(album).isNotBlank() && clean(album) == clean(title) &&
        (artist.trim().equals(credit.trim(), true) ||
            credit.split(", ", " & ").any { artist.trim().equals(it.trim(), true) })
}

private val broadGenres = setOf("experimental", "alternative", "heavy metal", "modern metal", "pop", "rock", "metal", "dance", "electronic", "hip-hop", "indie")
internal fun isBroadGenre(name: String) = name.lowercase() in broadGenres

internal fun storeGenre(raw: String?): String? = raw?.trim()?.takeUnless {
    it.isEmpty() || it.lowercase() in setOf("music", "other", "unknown", "various", "worldwide")
}

internal fun albumTags(own: List<String>, artist: List<String>): List<String> {
    val release = own.distinct()
    if (release.size >= 2) return release.take(5)
    return (release + artist).distinct().sortedBy { isBroadGenre(it) }.take(5)
}

/** Last resort for an untagged artist. Count distinct releases by the same catalog artist ID. */
internal fun recurringGenres(main: String?, releases: List<String>): List<String> {
    val repeated = releases.map(::canonicalStoreTag).groupingBy { it }.eachCount().entries
        .filter { it.value >= 2 && !isBroadGenre(it.key) }
        .sortedByDescending { it.value }.map { it.key }
    return (repeated + listOfNotNull(main?.let(::canonicalStoreTag))).distinct().take(4)
}

/** A category like Metal should not crowd out a release's subgenres. */
internal fun specificGenres(tags: List<String>): List<String> {
    val unique = tags.distinct()
    val styles = unique.filterNot(::isBroadGenre)
    return (if (styles.size >= 2) styles else styles + unique.filter(::isBroadGenre)).take(5)
}

private fun canonicalStoreTag(tag: String) = when (tag.lowercase()) {
    "hip-hop/rap", "rap", "hip hop" -> "Hip-Hop"
    "electronica" -> "Electronic"
    else -> tag
}

internal fun matchingReleases(known: List<String>, candidate: List<String>): Int {
    fun titles(names: List<String>) = names.map {
        it.trim().lowercase().removeSuffix(" - single").removeSuffix(" - ep")
    }.filter { it.isNotBlank() }.toSet()
    return titles(known).intersect(titles(candidate)).size
}
