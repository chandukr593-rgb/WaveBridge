package com.wavebridge.app

import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MainActivity : AppCompatActivity() {

    companion object {
        private const val GITHUB_REPO = "chandukr593-rgb/WaveBridge"
        private const val GOLDWAVE_PKG = "com.goldwave.GoldWave"
    }

    private lateinit var statusText: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var btnOpenGoldWave: MaterialButton
    private lateinit var switchAutoRedirect: MaterialSwitch
    private lateinit var versionText: TextView
    private lateinit var btnCheckUpdate: MaterialButton

    private var lastAudioUri: Uri? = null
    private var pendingApkFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        btnOpenGoldWave = findViewById(R.id.btnOpenGoldWave)
        switchAutoRedirect = findViewById(R.id.switchAutoRedirect)
        versionText = findViewById(R.id.versionText)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)

        versionText.text = "Version v${BuildConfig.VERSION_NAME}"

        btnOpenGoldWave.setOnClickListener {
            lastAudioUri?.let { uri ->
                openInGoldWave(uri)
            }
        }

        btnCheckUpdate.setOnClickListener {
            checkForUpdates(manual = true)
        }

        handleIncomingIntent(intent)

        if (intent?.action != Intent.ACTION_SEND) {
            checkForUpdates(manual = false)
        }
    }

    override fun onResume() {
        super.onResume()
        pendingApkFile?.let { apk ->
            if (packageManager.canRequestPackageInstalls() && apk.exists()) {
                pendingApkFile = null
                installApk(apk)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("video/") == true) {
            val videoUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }

            if (videoUri != null) {
                processVideo(videoUri)
            } else {
                statusText.text = "Video file read nahi ho payi!"
            }
        }
    }

    private fun processVideo(videoUri: Uri) {
        progressBar.visibility = View.VISIBLE
        btnOpenGoldWave.visibility = View.GONE
        statusText.text = "Video ko WAV audio mein convert kiya ja raha hai..."

        lifecycleScope.launch(Dispatchers.IO) {
            val tempVideo = File(cacheDir, "temp_input_video.mp4")
            val fileName = "WaveBridge_${System.currentTimeMillis()}.wav"
            val outputWav = File(cacheDir, fileName)

            val finalUri: Uri? = try {
                cacheDir.listFiles()?.forEach {
                    if (it.name.startsWith("WaveBridge_")) it.delete()
                }

                contentResolver.openInputStream(videoUri)?.use { input ->
                    tempVideo.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                val converted = convertVideoToWav(tempVideo, outputWav)
                tempVideo.delete()

                if (converted && outputWav.exists() && outputWav.length() > 44) {
                    saveToMusicAndGetUri(outputWav, fileName)
                        ?: FileProvider.getUriForFile(
                            this@MainActivity,
                            "${packageName}.fileprovider",
                            outputWav
                        )
                } else {
                    null
                }
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                if (finalUri != null) {
                    lastAudioUri = finalUri
                    statusText.text = "Audio taiyar hai!\n(Saved: Music/WaveBridge)"
                    btnOpenGoldWave.visibility = View.VISIBLE

                    if (switchAutoRedirect.isChecked) {
                        openInGoldWave(finalUri)
                    }
                } else {
                    statusText.text = "Audio convert nahi ho paya. Dubara try karein."
                }
            }
        }
    }

    private fun saveToMusicAndGetUri(wavFile: File, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/WaveBridge")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null

            contentResolver.openOutputStream(uri)?.use { out ->
                wavFile.inputStream().use { inp ->
                    inp.copyTo(out)
                }
            }

            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun convertVideoToWav(inputVideo: File, outputWav: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var fos: FileOutputStream? = null

        return try {
            extractor.setDataSource(inputVideo.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex == -1 || audioFormat == null) return false

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return false

            var sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100

            var channels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            fos = FileOutputStream(outputWav)
            fos.write(ByteArray(44))

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var sawOutputEOS = false
            var totalPcmBytes = 0L

            while (!sawOutputEOS) {
                if (!sawInputEOS) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(
                                    inputIndex, 0, sampleSize,
                                    extractor.sampleTime, 0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFormat = codec.outputFormat
                        if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outputIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (bufferInfo.size > 0 && outputBuffer != null) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            outputBuffer.get(chunk)
                            fos.write(chunk)
                            totalPcmBytes += chunk.size
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEOS = true
                        }
                    }
                }
            }

            fos.flush()
            fos.close()
            fos = null

            writeWavHeader(outputWav, totalPcmBytes, sampleRate, channels)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            try { fos?.close() } catch (_: Exception) {}
            try { codec?.stop(); codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun writeWavHeader(wavFile: File, totalAudioLen: Long, sampleRate: Int, channels: Int) {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val totalDataLen = totalAudioLen + 36

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen.toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalAudioLen.toInt())
        }.array()

        RandomAccessFile(wavFile, "rw").use { raf ->
            raf.seek(0)
            raf.write(header)
        }
    }

    private fun openInGoldWave(audioUri: Uri) {
        try {
            grantUriPermission(GOLDWAVE_PKG, audioUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}

        val clip = ClipData.newRawUri("Audio", audioUri)

        // 1. Pehle ACTION_VIEW try karein (File sidha GoldWave editor mein kholne ke liye)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(audioUri, "audio/wav")
            setPackage(GOLDWAVE_PKG)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // 2. Backup ACTION_EDIT
        val editIntent = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(audioUri, "audio/wav")
            setPackage(GOLDWAVE_PKG)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // 3. Backup ACTION_SEND
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, audioUri)
            setPackage(GOLDWAVE_PKG)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        when {
            viewIntent.resolveActivity(packageManager) != null -> startActivity(viewIntent)
            editIntent.resolveActivity(packageManager) != null -> startActivity(editIntent)
            sendIntent.resolveActivity(packageManager) != null -> startActivity(sendIntent)
            else -> {
                val chooser = Intent.createChooser(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(audioUri, "audio/wav")
                        clipData = clip
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "GoldWave chunein"
                )
                startActivity(chooser)
            }
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (manual) {
            Toast.makeText(this, "Update check ho raha hai...", Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val url = URL("https://api.github.com/repos/$GITHUB_REPO/releases/latest")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    connectTimeout = 8000
                    readTimeout = 8000
                }

                if (conn.responseCode == 200) {
                    val response = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(response)
                    val tagName = json.getString("tag_name").removePrefix("v")
                    val releaseNotes = json.optString("body", "Naya update taiyar hai!")
                    val assets = json.getJSONArray("assets")

                    var apkUrl: String? = null
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.getString("name").endsWith(".apk")) {
                            apkUrl = asset.getString("browser_download_url")
                            break
                        }
                    }

                    withContext(Dispatchers.Main) {
                        if (apkUrl != null && isNewerVersion(tagName, BuildConfig.VERSION_NAME)) {
                            showUpdateDialog(tagName, releaseNotes, apkUrl)
                        } else if (manual) {
                            Toast.makeText(this@MainActivity, "Aap latest version par hain!", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else if (manual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Abhi koi release nahi mila.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                if (manual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Internet check karein.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun showUpdateDialog(version: String, notes: String, apkUrl: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Naya Update: v$version")
            .setMessage("$notes\n\nApp ko bina delete kiye direct update karein?")
            .setPositiveButton("Update Karein") { _, _ ->
                downloadAndInstallApk(apkUrl)
            }
            .setNegativeButton("Baad mein", null)
            .show()
    }

    private fun downloadAndInstallApk(apkUrl: String) {
        progressBar.visibility = View.VISIBLE
        statusText.text = "Update download ho raha hai..."

        lifecycleScope.launch(Dispatchers.IO) {
            val apkFile = File(cacheDir, "update.apk")
            val success = try {
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                conn.inputStream.use { input ->
                    apkFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                true
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                statusText.text = "CapCut se video share karein..."
                if (success && apkFile.exists()) {
                    installApk(apkFile)
                } else {
                    Toast.makeText(this@MainActivity, "Download fail ho gaya!", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingApkFile = apkFile
            Toast.makeText(this, "Kripya 'Allow from this source' ON karein", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(installIntent)
    }
}