package com.wavebridge.app

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

class MainActivity : AppCompatActivity() {

    companion object {
        private const val GITHUB_REPO = "chandukr593-rgb/WaveBridge"
    }

    private lateinit var statusText: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var btnOpenGoldWave: MaterialButton
    private lateinit var switchAutoRedirect: MaterialSwitch
    private lateinit var versionText: TextView
    private lateinit var btnCheckUpdate: MaterialButton

    private var lastExtractedAudio: File? = null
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
            lastExtractedAudio?.let { file ->
                shareDirectToGoldWave(file)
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
        statusText.text = "Video se audio nikala ja raha hai..."

        lifecycleScope.launch(Dispatchers.IO) {
            val tempVideo = File(cacheDir, "temp_input_video.mp4")
            val outputAudio = File(cacheDir, "WaveBridge_${System.currentTimeMillis()}.m4a")

            val result = try {
                cacheDir.listFiles()?.forEach {
                    if (it.name.startsWith("WaveBridge_")) it.delete()
                }

                contentResolver.openInputStream(videoUri)?.use { input ->
                    tempVideo.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                val extracted = extractAudioTrack(tempVideo, outputAudio)
                tempVideo.delete()
                extracted
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                if (result && outputAudio.exists()) {
                    lastExtractedAudio = outputAudio
                    statusText.text = "Audio taiyar hai!"
                    btnOpenGoldWave.visibility = View.VISIBLE

                    if (switchAutoRedirect.isChecked) {
                        shareDirectToGoldWave(outputAudio)
                    }
                } else {
                    statusText.text = "Is video mein audio track nahi mila ya format supported nahi hai."
                }
            }
        }
    }

    private fun extractAudioTrack(inputVideo: File, outputAudio: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null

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
            muxer = MediaMuxer(outputAudio.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxerTrackIndex = muxer.addTrack(audioFormat)
            muxer.start()

            val bufferSize = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                256 * 1024
            }

            val buffer = ByteBuffer.allocate(bufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            try {
                muxer?.stop()
                muxer?.release()
            } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun shareDirectToGoldWave(audioFile: File) {
        val audioUri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            audioFile
        )

        val goldWavePackage = "com.goldwave.GoldWave"

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/*"
            putExtra(Intent.EXTRA_STREAM, audioUri)
            setPackage(goldWavePackage)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(audioUri, "audio/*")
            setPackage(goldWavePackage)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        when {
            sendIntent.resolveActivity(packageManager) != null -> startActivity(sendIntent)
            viewIntent.resolveActivity(packageManager) != null -> startActivity(viewIntent)
            else -> {
                Toast.makeText(this, "GoldWave direct open nahi hua, Share menu khol rahe hain", Toast.LENGTH_SHORT).show()
                val chooser = Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "audio/*"
                        putExtra(Intent.EXTRA_STREAM, audioUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "Audio Editor chunein"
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
