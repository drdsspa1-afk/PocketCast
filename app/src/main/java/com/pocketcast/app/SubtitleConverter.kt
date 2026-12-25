package com.pocketcast.app

object SubtitleConverter {
    private val SRT_TIMESTAMP_REGEX = Regex("""(\d{1,2}):(\d{2}:\d{2}),(\d{3})""")

    fun srtToVtt(srtContent: String): String {
        val cleaned = srtContent
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trimStart()

        val converted = SRT_TIMESTAMP_REGEX.replace(cleaned) { match ->
            val hour = match.groupValues[1].padStart(2, '0')
            "$hour:${match.groupValues[2]}.${match.groupValues[3]}"
        }

        return "WEBVTT\n\n$converted\n"
    }
}
