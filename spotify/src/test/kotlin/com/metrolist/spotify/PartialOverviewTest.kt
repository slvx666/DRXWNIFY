package com.metrolist.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PartialOverviewTest {
    @Test fun optionalBlockOnly() {
        val artist = """{"data":{"artistUnion":{"profile":{"name":"Artist"}}},"errors":[{"message":"Exception while fetching data (/artistUnion/discography/popularReleasesAlbums) : Server error"}]}"""
        val album = """{"data":{"albumUnion":{"name":"Album","tracksV2":{"items":[{"track":{}}]}}},"errors":[{"message":"Exception while fetching data (/albumUnion/moreAlbumsByArtist/items[0]/discography/popularReleasesAlbums) : Server error"}]}"""
        fun ok(op: String, s: String) = Spotify.usablePartialOverview(op, Json.parseToJsonElement(s).jsonObject)
        assertTrue(ok("queryArtistOverview", artist))
        assertTrue(ok("getAlbum", album))
        assertFalse(ok("getAlbum", album.replace("tracksV2", "missing")))
        assertFalse(ok("queryArtistOverview", artist.replace("profile", "missing")))
        assertFalse(ok("queryArtistOverview", artist.replace("popularReleasesAlbums", "albums")))
        assertFalse(ok("fetchLibraryTracks", album))
    }
}
