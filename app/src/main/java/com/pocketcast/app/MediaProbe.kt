package com.pocketcast.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

object MediaProbe {
    data class MediaInfo(
        val videoMime: String?,
        val isH264Video: Boolean,
        val hasAudio: Boolean,
        val audioMime: String?,
        val isBrowserSupportedAudio: Boolean
    )

    private val BROWSER_SUPPORTED_AUDIO = setOf(
        "audio/mp4a-latm", // AAC
        "audio/mpeg",      // MP3
        "audio/opus",      // Opus
        "audio/vorbis",    // Vorbis
        "audio/flac"       // FLAC
    )

    fun inspectMedia(context: Context, uri: Uri): MediaInfo {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var videoMime: String? = null
            var audioMime: String? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoMime == null && mime.startsWith("video/")) {
                    videoMime = mime
                } else if (audioMime == null && mime.startsWith("audio/")) {
                    audioMime = mime
                }
            }

            val isH264 = videoMime?.equals("video/avc", ignoreCase = true) == true
            val audioSupported = audioMime != null && audioMime.lowercase() in BROWSER_SUPPORTED_AUDIO

            MediaInfo(
                videoMime = videoMime,
                isH264Video = isH264,
                hasAudio = audioMime != null,
                audioMime = audioMime,
                isBrowserSupportedAudio = audioSupported
            )
        } catch (_: Exception) {
            MediaInfo(
                videoMime = null,
                isH264Video = false,
                hasAudio = true,
                audioMime = null,
                isBrowserSupportedAudio = true
            )
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }
}
