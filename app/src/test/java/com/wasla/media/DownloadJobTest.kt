package com.wasla.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadJobTest {
    @Test fun survivesSaveAndLoad() {
        val job = DownloadJob("id1", "https://youtu.be/x", "Song", "audio", "192", "Fairuz", "Pop").apply {
            state = DownloadJob.State.PAUSED; percent = 42; message = "m"
        }
        val back = DownloadJob.fromJson(job.toJson())
        assertEquals(listOf("id1", "https://youtu.be/x", "Song", "audio", "192", "Fairuz", "Pop"),
            listOf(back.id, back.url, back.title, back.kind, back.quality, back.artist, back.genre))
        assertEquals(DownloadJob.State.PAUSED, back.state)
        assertEquals(42, back.percent)
        assertTrue(back.resumable)
    }

    @Test fun unknownStateLoadsAsPaused() {
        val json = DownloadJob("id", "u", "t", "video", "best").toJson().put("state", "BOGUS")
        assertEquals(DownloadJob.State.PAUSED, DownloadJob.fromJson(json).state)
    }
}
