package com.pocketcast.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File

object SubtitleHelper {

    fun findMatchingSubtitleInTree(
        context: Context,
        treeUri: Uri,
        videoFileName: String
    ): Pair<Uri, String>? {
        val baseName = videoFileName.substringBeforeLast('.').lowercase()
        if (baseName.isEmpty()) return null

        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )

            var fallbackVtt: Pair<Uri, String>? = null
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

                while (cursor.moveToNext()) {
                    val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val subTreeUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        // Shallow check only in root of selected folder; skip deep recursion for speed
                        continue
                    }

                    val lower = name.lowercase()
                    val childBase = lower.substringBeforeLast('.')
                    if (childBase == baseName && (lower.endsWith(".srt") || lower.endsWith(".vtt"))) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        if (lower.endsWith(".vtt")) {
                            return docUri to name
                        }
                        fallbackVtt = docUri to name
                    }
                }
            }
            fallbackVtt
        } catch (_: Exception) {
            null
        }
    }

    fun extractEmbeddedSubtitlesToVtt(context: Context, videoUri: Uri): File? {
        return try {
            val safInput = FFmpegKitConfig.getSafParameterForRead(context, videoUri)
            val outFile = File(context.cacheDir, "embedded_subs.vtt")
            if (outFile.exists()) outFile.delete()

            val args = arrayOf(
                "-y",
                "-i", safInput,
                "-map", "0:s:0",
                "-f", "webvtt",
                outFile.absolutePath
            )

            val session = FFmpegKit.executeWithArguments(args)
            if (ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 10L) {
                outFile
            } else {
                if (outFile.exists()) outFile.delete()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getDisplayName(context: Context, uri: Uri): String? {
        return context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }
}
