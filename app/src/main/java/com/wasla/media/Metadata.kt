package com.wasla.media

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject

/** Title, singer and genre of a link, read in one yt-dlp call without downloading. */
data class Metadata(val title: String, val artist: String, val genre: String) {
    companion object {
        const val UNKNOWN_ARTIST = "مغنٍ غير معروف"
        const val UNKNOWN_GENRE = "بدون تصنيف"

        fun fetch(url: String): Metadata {
            val request = YoutubeDLRequest(url)
            request.addOption("--no-playlist")
            request.addOption("--skip-download")
            // One JSON object per video; yt-dlp leaves missing fields out.
            request.addOption("-O", "%(.{title,artist,creator,uploader,channel,genre})j")
            val out = YoutubeDL.getInstance().execute(request).out
            return parse(out.lineSequence().last { it.trim().startsWith("{") })
        }

        /** artist falls back to creator, then the channel/uploader name; genre is often missing on YouTube. */
        fun parse(json: String): Metadata {
            val o = JSONObject(json)
            fun field(vararg keys: String) = keys.firstNotNullOfOrNull { k -> o.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
            val artist = field("artist", "creator", "uploader", "channel")
                ?.removeSuffix(" - Topic")?.substringBefore(", ")?.trim().orEmpty() // "Topic" channels and multi-artist lists
            return Metadata(field("title") ?: "مقطع جديد", artist, field("genre").orEmpty())
        }
    }
}
