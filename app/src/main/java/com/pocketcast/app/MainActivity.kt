package com.pocketcast.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.pocketcast.app.databinding.ActivityMainBinding
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "pocketcast_prefs"
        private const val KEY_SUBS_TREE_URI = "auto_subs_tree_uri"
    }

    private lateinit var binding: ActivityMainBinding
    private var castService: PocketCastService? = null
    private var isBound = false

    private var isPaused = true
    private var isMuted = false
    private var subsEnabled = true
    private var hasMediaLoaded = false
    private var currentDuration = 0.0
    private var isUserSeeking = false
    private var subtitleUri: Uri? = null
    private var embeddedSubsFile: File? = null
    private var subtitleName: String? = null
    private var subsOffsetSeconds = 0.0
    private var lastErrorShown: String? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as PocketCastService.LocalBinder
            castService = binder.getService().apply {
                onStatusUpdate = { json -> runOnUiThread { handleStatusUpdate(json) } }
                onClientCountChanged = { count ->
                    runOnUiThread { updateConnectionBadge(count, serverError) }
                }
            }
            isBound = true
            val err = castService?.serverError
            if (err != null) {
                Toast.makeText(this@MainActivity, "Server error: $err", Toast.LENGTH_LONG).show()
            }
            updateConnectionBadge(castService?.connectedClientCount ?: 0, err)
            updateServerUrlUi(castService?.refreshServerUrl() ?: "http://127.0.0.1:8080/tv")
            castService?.setFixAudio(binding.switchFixAudio.isChecked, hasAnySubtitles() && subsEnabled)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            castService = null
        }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}

            val name = SubtitleHelper.getDisplayName(this, uri) ?: "Selected Video"
            hasMediaLoaded = true
            isPaused = false
            lastErrorShown = null
            subtitleUri = null
            embeddedSubsFile = null
            subtitleName = null
            subsOffsetSeconds = 0.0
            updateSubOffsetUi()
            binding.btnPickSubs.text = "Subtitles"
            binding.tvSubtitleStatus.text = "Subtitles: Checking same-name / embedded..."
            binding.btnPlayPause.text = "Pause"
            binding.tvSelectedMedia.text = "Playing: $name"

            castService?.setSubtitles(null, null)
            castService?.loadLocalVideo(uri, false)

            Thread {
                val info = MediaProbe.inspectMedia(applicationContext, uri)
                val fixOn = binding.switchFixAudio.isChecked
                runOnUiThread {
                    if (!info.hasAudio) {
                        Toast.makeText(this, "This video file has no audio track.", Toast.LENGTH_LONG).show()
                    } else if (!fixOn && (!info.isH264Video || !info.isBrowserSupportedAudio)) {
                        val reason = when {
                            !info.isH264Video && !info.isBrowserSupportedAudio ->
                                "${info.videoMime ?: "video"} + ${info.audioMime ?: "audio"}"
                            !info.isH264Video -> "${info.videoMime ?: "non-H.264"} video"
                            else -> "${info.audioMime ?: "unsupported"} audio"
                        }
                        Toast.makeText(
                            this,
                            "Detected $reason — turn ON \"Fix Audio & Format\" to transcode for browser.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                // 1. Try same-name external .vtt/.srt in saved Auto-Subs folder
                val treeUri = getSavedSubsTreeUri()
                val matched = if (treeUri != null) {
                    SubtitleHelper.findMatchingSubtitleInTree(applicationContext, treeUri, name)
                } else {
                    null
                }

                if (matched != null) {
                    runOnUiThread {
                        subtitleUri = matched.first
                        subtitleName = matched.second
                        subsEnabled = true
                        binding.btnToggleSubs.alpha = 1.0f
                        binding.btnPickSubs.text = "Subs: Auto"
                        binding.tvSubtitleStatus.text = "Subtitles (Auto): ${matched.second}"
                        castService?.setSubtitles(matched.first, matched.second)
                    }
                } else {
                    // 2. Try extracting innate/embedded subtitles automatically
                    val extracted = SubtitleHelper.extractEmbeddedSubtitlesToVtt(applicationContext, uri)
                    runOnUiThread {
                        if (extracted != null) {
                            embeddedSubsFile = extracted
                            subsEnabled = true
                            binding.btnToggleSubs.alpha = 1.0f
                            binding.btnPickSubs.text = "Subs: Innate"
                            binding.tvSubtitleStatus.text = "Subtitles: Embedded track (auto)"
                            castService?.setEmbeddedSubtitles(extracted)
                        } else {
                            binding.tvSubtitleStatus.text = "Subtitles: None found (tap Subtitles to pick)"
                        }
                    }
                }
            }.start()
        }
    }

    private val pickSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            subtitleUri = uri
            embeddedSubsFile = null
            subtitleName = SubtitleHelper.getDisplayName(this, uri) ?: "subtitles.srt"
            subsEnabled = true
            binding.btnToggleSubs.alpha = 1.0f
            binding.btnPickSubs.text = "Subs: Loaded"
            binding.tvSubtitleStatus.text = "Subtitles: $subtitleName"
            castService?.setSubtitles(uri, subtitleName)
            Toast.makeText(this, "Loaded subtitles: $subtitleName", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickSubsFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SUBS_TREE_URI, treeUri.toString())
                .apply()
            binding.btnSubsFolder.text = "Folder Set"
            Toast.makeText(
                this,
                "Auto-Subs folder saved! Same-name .srt/.vtt files will load automatically.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (getSavedSubsTreeUri() != null) {
            binding.btnSubsFolder.text = "Folder Set"
        }

        requestNotificationPermissionIfNeeded()
        startAndBindService()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        castService?.let {
            updateServerUrlUi(it.refreshServerUrl())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    private fun hasAnySubtitles(): Boolean = subtitleUri != null || embeddedSubsFile != null

    private fun getSavedSubsTreeUri(): Uri? {
        val raw = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SUBS_TREE_URI, null) ?: return null
        return try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun updateConnectionBadge(count: Int, serverError: String?) {
        if (serverError != null) {
            binding.tvConnectionStatus.text = "Server error: $serverError"
            binding.tvConnectionStatus.setTextColor(Color.parseColor("#FCA5A5"))
        } else if (count > 0) {
            binding.tvConnectionStatus.text = "$count TV${if (count == 1) "" else "s"} connected"
            binding.tvConnectionStatus.setTextColor(Color.parseColor("#34D399"))
        } else {
            binding.tvConnectionStatus.text = "0 TVs connected"
            binding.tvConnectionStatus.setTextColor(Color.parseColor("#9CA3AF"))
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, PocketCastService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun setupListeners() {
        binding.tvServerUrl.setOnClickListener {
            val url = binding.tvServerUrl.text.toString()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {}
        }

        binding.btnCopyUrl.setOnClickListener {
            val url = binding.tvServerUrl.text.toString()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("PocketCast URL", url))
            Toast.makeText(this, "Copied $url", Toast.LENGTH_SHORT).show()
        }

        binding.btnPickVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*", "application/octet-stream"))
        }

        binding.btnPickSubs.setOnClickListener {
            pickSubtitleLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSubsFolder.setOnClickListener {
            pickSubsFolderLauncher.launch(null)
        }

        binding.switchFixAudio.setOnCheckedChangeListener { _, isChecked ->
            castService?.setFixAudio(isChecked, hasAnySubtitles() && subsEnabled)
            val mode = if (isChecked) "ON (Force AAC / H.264)" else "OFF (Direct Range stream)"
            Toast.makeText(this, "Fix Audio & Format: $mode", Toast.LENGTH_SHORT).show()
        }

        binding.btnCastUrl.setOnClickListener {
            var url = binding.etWebUrl.text?.toString()?.trim().orEmpty()
            if (url.isEmpty()) {
                Toast.makeText(this, "Enter a direct video URL first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://$url"
            }
            hasMediaLoaded = true
            isPaused = false
            binding.btnPlayPause.text = "Pause"
            binding.tvSelectedMedia.text = "Casting: $url"
            castService?.loadWebUrl(url, hasAnySubtitles() && subsEnabled)
        }

        binding.btnPlayPause.setOnClickListener {
            if (!hasMediaLoaded) {
                Toast.makeText(this, "Pick a video or cast a URL first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (isPaused) {
                isPaused = false
                binding.btnPlayPause.text = "Pause"
                castService?.sendCommand("play")
            } else {
                isPaused = true
                binding.btnPlayPause.text = "Play"
                castService?.sendCommand("pause")
            }
        }

        binding.btnRewind.setOnClickListener {
            if (!hasMediaLoaded) return@setOnClickListener
            castService?.sendCommand("seek", mapOf("delta" to -10.0))
        }

        binding.btnForward.setOnClickListener {
            if (!hasMediaLoaded) return@setOnClickListener
            castService?.sendCommand("seek", mapOf("delta" to 10.0))
        }

        binding.btnMute.setOnClickListener {
            isMuted = !isMuted
            castService?.sendCommand("mute", mapOf("muted" to isMuted))
            binding.btnMute.text = if (isMuted) "Unmute" else "Mute"
        }

        binding.btnToggleSubs.setOnClickListener {
            subsEnabled = !subsEnabled
            if (subsEnabled) {
                if (subtitleUri != null) {
                    castService?.setSubtitles(subtitleUri, subtitleName)
                } else if (embeddedSubsFile != null) {
                    castService?.setEmbeddedSubtitles(embeddedSubsFile)
                }
            } else {
                castService?.sendCommand("subs", mapOf("url" to null))
            }
            binding.btnToggleSubs.alpha = if (subsEnabled) 1.0f else 0.45f
        }

        // Subtitle timing sync controls
        binding.btnSubMinus1.setOnClickListener { adjustSubOffset(-1.0) }
        binding.btnSubMinusHalf.setOnClickListener { adjustSubOffset(-0.5) }
        binding.btnSubPlusHalf.setOnClickListener { adjustSubOffset(0.5) }
        binding.btnSubPlus1.setOnClickListener { adjustSubOffset(1.0) }
        binding.tvSubOffset.setOnClickListener {
            subsOffsetSeconds = 0.0
            updateSubOffsetUi()
            castService?.setSubsOffset(0.0)
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && currentDuration > 0) {
                    val target = (progress / 1000.0) * currentDuration
                    binding.tvCurrentTime.text = formatTime(target)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (currentDuration > 0 && seekBar != null) {
                    val target = (seekBar.progress / 1000.0) * currentDuration
                    castService?.sendCommand("seek", mapOf("time" to target))
                }
            }
        })

        binding.volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    castService?.sendCommand("volume", mapOf("value" to progress / 100.0))
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun adjustSubOffset(delta: Double) {
        subsOffsetSeconds = Math.round((subsOffsetSeconds + delta) * 10.0) / 10.0
        updateSubOffsetUi()
        castService?.setSubsOffset(subsOffsetSeconds)
    }

    private fun updateSubOffsetUi() {
        val sign = if (subsOffsetSeconds > 0) "+" else ""
        binding.tvSubOffset.text = String.format(Locale.US, "%s%.1fs", sign, subsOffsetSeconds)
    }

    private fun handleStatusUpdate(json: JSONObject) {
        val error = json.optString("error", "")
        if (error.isNotEmpty() && error != lastErrorShown) {
            lastErrorShown = error
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        }

        if (!json.has("currentTime")) return

        val currentTime = json.optDouble("currentTime", 0.0)
        val duration = json.optDouble("duration", 0.0)
        isPaused = json.optBoolean("paused", true)
        isMuted = json.optBoolean("muted", false)
        val volume = json.optDouble("volume", 1.0)

        currentDuration = duration
        binding.btnPlayPause.text = if (isPaused) "Play" else "Pause"
        binding.btnMute.text = if (isMuted) "Unmute" else "Mute"
        binding.tvDuration.text = formatTime(duration)

        if (!isUserSeeking) {
            binding.tvCurrentTime.text = formatTime(currentTime)
            if (duration > 0) {
                binding.seekBar.progress = ((currentTime / duration) * 1000).toInt().coerceIn(0, 1000)
            }
        }
        binding.volumeBar.progress = (volume * 100).toInt().coerceIn(0, 100)
    }

    private fun updateServerUrlUi(url: String) {
        binding.tvServerUrl.text = url
        binding.ivQrCode.setImageBitmap(generateQrBitmap(url))
    }

    private fun generateQrBitmap(content: String, size: Int = 512): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    private fun formatTime(seconds: Double): String {
        val total = seconds.toLong().coerceAtLeast(0L)
        val hrs = total / 3600
        val mins = (total % 3600) / 60
        val secs = total % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
