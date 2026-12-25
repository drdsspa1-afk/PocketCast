package com.pocketcast.app

object SubtitleConverter {
    private val SRT_TIMESTAMP_REGEX = Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})""")

    fun srtToVtt(srtContent: String): String {
        val cleaned = srtContent
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val converted = SRT_TIMESTAMP_REGEX.replace(cleaned) { match ->
            "${match.groupValues[1]}.${match.groupValues[2]}"
        }

        return "WEBVTT\n\n$converted"
    }
}
