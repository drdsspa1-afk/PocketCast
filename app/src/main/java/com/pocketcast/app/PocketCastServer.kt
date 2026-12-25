package com.pocketcast.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class PocketCastServer(
    private val context: Context,
    port: Int = 8080
) : NanoWSD(port) {

    @Volatile
    var currentVideoUri: Uri? = null

    @Volatile
    var currentSubtitleUri: Uri? = null

    @Volatile
    var currentEmbeddedSubsFile: java.io.File? = null

    @Volatile
    var currentSubtitleName: String? = null

    @Volatile
    var currentMediaUrl: String? = null

    @Volatile
    var currentSubsUrl: String? = null

    @Volatile
    var currentSubsOffset: Double = 0.0

    @Volatile
    var fixAudioEnabled: Boolean = false

    @Volatile
    private var lastCommandJson: String = "{}"

    @Volatile
    private var activeFfmpegSessionId: Long? = null

    private val commandSeq = AtomicLong(0L)

    var onStatusUpdate: ((JSONObject) -> Unit)? = null
    var onClientCountChanged: ((Int) -> Unit)? = null

    private val sockets = CopyOnWriteArraySet<CastWebSocket>()
    private val sendExecutor = Executors.newSingleThreadExecutor()

    override fun stop() {
        cancelActiveTranscode()
        super.stop()
        sendExecutor.shutdownNow()
    }

    fun cancelActiveTranscode() {
        activeFfmpegSessionId?.let { id ->
            try {
                FFmpegKit.cancel(id)
            } catch (_: Exception) {}
        }
        activeFfmpegSessionId = null
    }

    override fun serveHttp(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        return when {
            uri == "/tv" || uri == "/" -> serveTvHtml()
            uri == "/video" -> serveVideo(session)
            uri == "/subs.vtt" -> serveSubtitles()
            uri == "/poll" -> servePoll(session)
            uri == "/report" -> serveReport(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        return CastWebSocket(handshake)
    }

    fun setCurrentMedia(mediaUrl: String?, subsUrl: String?) {
        currentMediaUrl = mediaUrl
        currentSubsUrl = subsUrl
        if (mediaUrl != null) {
            sendCommand(
                "load",
                mapOf(
                    "url" to mediaUrl,
                    "subs" to subsUrl,
                    "subsOffset" to currentSubsOffset
                )
            )
        }
    }

    fun sendCommand(type: String, payload: Map<String, Any?> = emptyMap()) {
        val seq = commandSeq.incrementAndGet()
        val json = JSONObject().apply {
            put("seq", seq)
            put("type", type)
            for ((k, v) in payload) {
                put(k, v)
            }
        }
        val text = json.toString()
        lastCommandJson = text

        sendExecutor.execute {
            for (ws in sockets) {
                try {
                    if (ws.isOpen) {
                        ws.send(text)
                    } else {
                        sockets.remove(ws)
                    }
                } catch (_: Exception) {
                    sockets.remove(ws)
                }
            }
        }
    }

    private fun servePoll(session: IHTTPSession): Response {
        val clientSeq = session.parms["seq"]?.toLongOrNull() ?: 0L
        val currentSeq = commandSeq.get()
        val resp = JSONObject().apply {
            put("seq", currentSeq)
            put("mediaUrl", currentMediaUrl)
            put("subsUrl", currentSubsUrl)
            put("subsOffset", currentSubsOffset)
            if (currentSeq > clientSeq && lastCommandJson != "{}") {
                put("command", JSONObject(lastCommandJson))
            }
        }
        val res = newFixedLengthResponse(Response.Status.OK, "application/json", resp.toString())
        res.addHeader("Cache-Control", "no-store")
        return res
    }

    private fun serveReport(session: IHTTPSession): Response {
        try {
            val json = JSONObject().apply {
                put("type", "status")
                put("currentTime", session.parms["t"]?.toDoubleOrNull() ?: 0.0)
                put("duration", session.parms["d"]?.toDoubleOrNull() ?: 0.0)
                put("paused", session.parms["p"]?.toBoolean() ?: true)
                put("muted", session.parms["m"]?.toBoolean() ?: false)
                put("volume", session.parms["v"]?.toDoubleOrNull() ?: 1.0)
                session.parms["err"]?.let { put("error", it) }
            }
            onStatusUpdate?.invoke(json)
        } catch (_: Exception) {
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
    }

    private fun serveTvHtml(): Response {
        return try {
            val html = context.assets.open("tv.html").bufferedReader().use { it.readText() }
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        } catch (e: Exception) {
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "Failed to load /tv: ${e.message}"
            )
        }
    }

    private fun serveVideo(session: IHTTPSession): Response {
        val videoUri = currentVideoUri
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No video selected")

        if (fixAudioEnabled) {
            return serveTranscodedVideo(session, videoUri)
        }

        val mimeType = context.contentResolver.getType(videoUri) ?: guessVideoMime(videoUri)
        val afd = try {
            context.contentResolver.openAssetFileDescriptor(videoUri, "r")
        } catch (e: Exception) {
            null
        } ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Cannot open video")

        val totalLength = resolveFileLength(videoUri, afd)
        if (totalLength <= 0L) {
            afd.close()
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Unknown file size")
        }

        if (session.method == Method.HEAD) {
            afd.close()
            val res = newFixedLengthResponse(
                Response.Status.OK,
                mimeType,
                ByteArrayInputStream(ByteArray(0)),
                totalLength
            )
            res.addHeader("Accept-Ranges", "bytes")
            res.addHeader("Access-Control-Allow-Origin", "*")
            return res
        }

        val rangeHeader = session.headers["range"]
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val rangeSpec = rangeHeader.removePrefix("bytes=").split(",")[0].trim()
            val parts = rangeSpec.split("-")
            val start: Long
            val end: Long

            try {
                if (parts[0].isEmpty()) {
                    val suffix = parts[1].toLong()
                    start = maxOf(0L, totalLength - suffix)
                    end = totalLength - 1
                } else {
                    start = parts[0].toLong()
                    end = if (parts.size > 1 && parts[1].isNotEmpty()) {
                        minOf(parts[1].toLong(), totalLength - 1)
                    } else {
                        totalLength - 1
                    }
                }
            } catch (e: NumberFormatException) {
                afd.close()
                return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "Invalid Range")
            }

            if (start < 0 || start >= totalLength || start > end) {
                afd.close()
                val res = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    MIME_PLAINTEXT,
                    "Requested Range Not Satisfiable"
                )
                res.addHeader("Content-Range", "bytes */$totalLength")
                return res
            }

            val contentLength = end - start + 1
            val fis = afd.createInputStream()
            val baseOffset = if (afd.startOffset > 0) afd.startOffset else 0L
            try {
                fis.channel.position(baseOffset + start)
            } catch (_: Exception) {
                skipFully(fis, start)
            }

            val boundedStream = BoundedInputStream(fis, contentLength) {
                try { afd.close() } catch (_: Exception) {}
            }

            val res = newFixedLengthResponse(
                Response.Status.PARTIAL_CONTENT,
                mimeType,
                boundedStream,
                contentLength
            )
            res.addHeader("Accept-Ranges", "bytes")
            res.addHeader("Content-Range", "bytes $start-$end/$totalLength")
            res.addHeader("Access-Control-Allow-Origin", "*")
            return res
        } else {
            val fis = afd.createInputStream()
            val boundedStream = BoundedInputStream(fis, totalLength) {
                try { afd.close() } catch (_: Exception) {}
            }
            val res = newFixedLengthResponse(
                Response.Status.OK,
                mimeType,
                boundedStream,
                totalLength
            )
            res.addHeader("Accept-Ranges", "bytes")
            res.addHeader("Access-Control-Allow-Origin", "*")
            return res
        }
    }

    private fun serveTranscodedVideo(session: IHTTPSession, videoUri: Uri): Response {
        if (session.method == Method.HEAD) {
            val res = newFixedLengthResponse(
                Response.Status.OK,
                "video/mp4",
                ByteArrayInputStream(ByteArray(0)),
                0L
            )
            res.addHeader("Access-Control-Allow-Origin", "*")
            res.addHeader("Cache-Control", "no-store")
            return res
        }

        cancelActiveTranscode()

        return try {
            val mediaInfo = MediaProbe.inspectMedia(context, videoUri)
            val safInput = FFmpegKitConfig.getSafParameterForRead(context, videoUri)
            val pipePath = FFmpegKitConfig.registerNewFFmpegPipe(context)

            val argsList = mutableListOf(
                "-y",
                "-i", safInput,
                "-map", "0:v:0",
                "-map", "0:a:0?"
            )

            if (mediaInfo.isH264Video) {
                argsList.addAll(listOf("-c:v", "copy"))
            } else {
                argsList.addAll(
                    listOf(
                        "-c:v", "libx264",
                        "-preset", "ultrafast",
                        "-tune", "zerolatency",
                        "-pix_fmt", "yuv420p",
                        "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2"
                    )
                )
            }

            argsList.addAll(
                listOf(
                    "-c:a", "aac",
                    "-ac", "2",
                    "-b:a", "192k",
                    "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                    "-f", "mp4",
                    pipePath
                )
            )

            val ffmpegSession = FFmpegKit.executeWithArgumentsAsync(argsList.toTypedArray()) { completed ->
                try {
                    FFmpegKitConfig.closeFFmpegPipe(pipePath)
                } catch (_: Exception) {}
                val rc = completed.returnCode
                if (!ReturnCode.isSuccess(rc) && !ReturnCode.isCancel(rc)) {
                    val err = JSONObject().apply {
                        put("error", "Transcode failed (code ${rc?.value}): check file format")
                    }
                    onStatusUpdate?.invoke(err)
                }
            }
            activeFfmpegSessionId = ffmpegSession.sessionId

            val pipeStream = FfmpegPipeInputStream(
                FileInputStream(pipePath),
                ffmpegSession.sessionId,
                pipePath
            )

            val res = newChunkedResponse(Response.Status.OK, "video/mp4", pipeStream)
            res.addHeader("Access-Control-Allow-Origin", "*")
            res.addHeader("Cache-Control", "no-store")
            res
        } catch (e: Exception) {
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "FFmpeg stream error: ${e.message}"
            )
        }
    }

    private inner class FfmpegPipeInputStream(
        private val delegate: FileInputStream,
        private val sessionId: Long,
        private val pipePath: String
    ) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            try {
                delegate.close()
            } catch (_: Exception) {}
            try {
                FFmpegKit.cancel(sessionId)
            } catch (_: Exception) {}
            try {
                FFmpegKitConfig.closeFFmpegPipe(pipePath)
            } catch (_: Exception) {}
            if (activeFfmpegSessionId == sessionId) {
                activeFfmpegSessionId = null
            }
        }
    }

    private fun resolveFileLength(uri: Uri, afd: android.content.res.AssetFileDescriptor): Long {
        if (afd.length > 0L) return afd.length
        val statSize = afd.parcelFileDescriptor.statSize
        if (statSize > 0L) return statSize
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) {
                    cursor.getLong(idx)
                } else {
                    -1L
                }
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun serveSubtitles(): Response {
        val subUri = currentSubtitleUri
        val embeddedFile = currentEmbeddedSubsFile
        if (subUri == null && (embeddedFile == null || !embeddedFile.exists())) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No subtitles")
        }

        return try {
            val raw = if (subUri != null) {
                context.contentResolver.openInputStream(subUri)?.bufferedReader()?.use { it.readText() }
            } else {
                embeddedFile?.readText()
            } ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Cannot read subtitles")

            val name = if (subUri != null) (currentSubtitleName ?: getFileName(subUri) ?: "") else "embedded.vtt"
            val vtt = if (name.endsWith(".vtt", ignoreCase = true) || raw.trimStart().startsWith("WEBVTT")) {
                raw
            } else {
                SubtitleConverter.srtToVtt(raw)
            }

            val res = newFixedLengthResponse(Response.Status.OK, "text/vtt; charset=utf-8", vtt)
            res.addHeader("Access-Control-Allow-Origin", "*")
            res.addHeader("Cache-Control", "no-store")
            res
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Subtitle error: ${e.message}")
        }
    }

    private fun getFileName(uri: Uri): String? {
        return context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }

    private fun guessVideoMime(uri: Uri): String {
        val s = uri.toString().lowercase()
        return when {
            s.endsWith(".mkv") -> "video/x-matroska"
            s.endsWith(".webm") -> "video/webm"
            s.endsWith(".mov") -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) break
                remaining -= read
            }
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
        private val onCloseCallback: () -> Unit
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = delegate.read(b, off, toRead)
            if (count > 0) remaining -= count
            return count
        }

        override fun close() {
            try {
                delegate.close()
            } finally {
                onCloseCallback()
            }
        }
    }

    inner class CastWebSocket(handshakeRequest: IHTTPSession) : WebSocket(handshakeRequest) {
        override fun onOpen() {
            sockets.add(this)
            onClientCountChanged?.invoke(sockets.size)

            val media = currentMediaUrl
            if (media != null) {
                val json = JSONObject().apply {
                    put("seq", commandSeq.get())
                    put("type", "load")
                    put("url", media)
                    put("subs", currentSubsUrl)
                }
                sendExecutor.execute {
                    try {
                        if (isOpen) send(json.toString())
                    } catch (_: Exception) {}
                }
            }
        }

        override fun onClose(
            code: WebSocketFrame.CloseCode?,
            reason: String?,
            initiatedByRemote: Boolean
        ) {
            sockets.remove(this)
            onClientCountChanged?.invoke(sockets.size)
        }

        override fun onMessage(message: WebSocketFrame) {
            try {
                val json = JSONObject(message.textPayload)
                onStatusUpdate?.invoke(json)
            } catch (_: Exception) {
            }
        }

        override fun onPong(pong: WebSocketFrame?) {}

        override fun onException(exception: IOException?) {
            sockets.remove(this)
            onClientCountChanged?.invoke(sockets.size)
        }
    }
}
