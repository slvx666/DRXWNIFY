package com.metrolist.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class UpcomingReleasesTest {
    @Test fun upcomingOnly() {
        val data = Json.parseToJsonElement("""{"discography":{"preReleases":{"items":[
            {"album":{"uri":"spotify:album:a","name":"One","date":{"isoString":"2099-12-01T00:00:00Z"}}},
            {"uri":"spotify:album:a","name":"One"},
            {"uri":"spotify:album:b","name":"Past","releaseDate":"2000-01-01"},
            {"data":{"uri":"spotify:prerelease:c","name":"Two"}},null
        ]}}}""").jsonObject
        val releases = Spotify.upcomingReleases(data)
        assertEquals(setOf("a","c"), releases.map { it.id }.toSet())
        assertEquals(2, releases.size)
        assertEquals("2099-12-01", releases.single { it.id == "a" }.releaseDate)
    }
}
