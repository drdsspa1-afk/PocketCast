package com.pocketcast.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

object MediaProbe {
    data class AudioInfo(
        val hasAudio: Boolean,
        val mime: String?,
        val isBrowserSupported: Boolean
    )

    private val BROWSER_SUPPORTED_AUDIO = setOf(
        "audio/mp4a-latm", // AAC
        "audio/mpeg",      // MP3
        "audio/opus",      // Opus
        "audio/vorbis",    // Vorbis
        "audio/flac"       // FLAC
    )

    fun inspectAudio(context: Context, uri: Uri): AudioInfo {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var audioMime: String? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioMime = mime
                    break
                }
            }
            if (audioMime == null) {
                AudioInfo(hasAudio = false, mime = null, isBrowserSupported = false)
            } else {
                AudioInfo(
                    hasAudio = true,
                    mime = audioMime,
                    isBrowserSupported = audioMime.lowercase() in BROWSER_SUPPORTED_AUDIO
                )
            }
        } catch (_: Exception) {
            AudioInfo(hasAudio = true, mime = null, isBrowserSupported = true)
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }
}
