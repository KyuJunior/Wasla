package com.wasla.media

import org.junit.Assert.assertEquals
import org.junit.Test

class MetadataTest {
    @Test fun prefersArtistThenFallsBackToChannel() {
        assertEquals("Fairuz", Metadata.parse("""{"title":"Song","artist":"Fairuz, Ziad","uploader":"Label"}""").artist)
        assertEquals("Kadim", Metadata.parse("""{"title":"Song","uploader":"Kadim - Topic"}""").artist)
        assertEquals("", Metadata.parse("""{"title":"Song"}""").artist)
    }

    @Test fun readsGenreAndTitle() {
        val m = Metadata.parse("""{"title":"Song","artist":"A","genre":"Pop"}""")
        assertEquals("Song", m.title)
        assertEquals("Pop", m.genre)
        assertEquals("مقطع جديد", Metadata.parse("""{"title":null}""").title)
    }
}
