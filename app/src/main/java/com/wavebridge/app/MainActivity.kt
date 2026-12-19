package com.wavebridge.app

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    companion object {
        private const val GITHUB_REPO = "chandukr593-rgb/WaveBridge"
        private const val FOUR_DAYS_MILLIS = 4L * 24L * 60L * 60L * 1000L
        private const val PREFS_NAME = "wavebridge_prefs"
        private const val KEY_HIDDEN = "hidden_keys"
    }

    data class SavedAudioItem(
        val key: String,
        val id: Long,
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
        val dateAdded: Long,
        val path: String,
        val sourceTag: String
    )

    private lateinit var statusText: TextView
    private lateinit var btnPickGallery: MaterialButton
    private lateinit var saveNameSection: LinearLayout
    private lateinit var etFileName: EditText
    private lateinit var tvLockedSuffix: TextView
    private lateinit var btnSaveAudio: MaterialButton
    private lateinit var btnCancelSave: MaterialButton
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var btnPlayAudio: MaterialButton
    private lateinit var versionText: TextView
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var btnGrantAccess: MaterialButton
    private lateinit var filesHeaderText: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnDeleteAll: MaterialButton
    private lateinit var filesContainer: LinearLayout
    private lateinit var emptyListText: TextView

    private var lastSavedUri: Uri? = null
    private var pendingApkFile: File? = null
    private var pendingTempAudio: File? = null
    private var pendingLockedDateTime: String = ""
    private var currentItems: List<SavedAudioItem> = emptyList()

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private val pickGalleryVideoLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            extractAndShowSaveLine(uri)
        }
    }

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Toast.makeText(this, "Permanent delete ho gaya!", Toast.LENGTH_SHORT).show()
            loadSavedFiles()
        } else {
            Toast.makeText(this, "Delete cancel kiya gaya.", Toast.LENGTH_SHORT).show()
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionButton()
        if (granted) {
            loadSavedFiles()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        btnPickGallery = findViewById(R.id.btnPickGallery)
        saveNameSection = findViewById(R.id.saveNameSection)
        etFileName = findViewById(R.id.etFileName)
        tvLockedSuffix = findViewById(R.id.tvLockedSuffix)
        btnSaveAudio = findViewById(R.id.btnSaveAudio)
        btnCancelSave = findViewById(R.id.btnCancelSave)
        progressBar = findViewById(R.id.progressBar)
        btnPlayAudio = findViewById(R.id.btnPlayAudio)
        versionText = findViewById(R.id.versionText)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnGrantAccess = findViewById(R.id.btnGrantAccess)
        filesHeaderText = findViewById(R.id.filesHeaderText)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnDeleteAll = findViewById(R.id.btnDeleteAll)
        filesContainer = findViewById(R.id.filesContainer)
        emptyListText = findViewById(R.id.emptyListText)

        versionText.text = "Version v${BuildConfig.VERSION_NAME}"
        etFileName.setSelectAllOnFocus(true)

        btnPickGallery.setOnClickListener {
            pickGalleryVideoLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }

        btnSaveAudio.setOnClickListener {
            val temp = pendingTempAudio
            if (temp != null && temp.exists()) {
                val raw = etFileName.text.toString().trim()
                val cleanBase = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Audio" }
                val finalFileName = "${cleanBase}_$pendingLockedDateTime.m4a"
                finalizeSaveAudio(temp, finalFileName)
            }
        }

        btnCancelSave.setOnClickListener {
            pendingTempAudio?.delete()
            pendingTempAudio = null
            saveNameSection.visibility = View.GONE
            btnPickGallery.visibility = View.VISIBLE
            statusText.text = "Save cancel kiya gaya."
        }

        btnPlayAudio.setOnClickListener {
            lastSavedUri?.let { playAudioUri(it) }
        }

        btnCheckUpdate.setOnClickListener {
            checkForUpdates(manual = true)
        }

        btnGrantAccess.setOnClickListener {
            requestFileAccess()
        }

        btnRefresh.setOnClickListener {
            loadSavedFiles()
        }

        btnRefresh.setOnLongClickListener {
            showUnhideDialog()
            true
        }

        btnDeleteAll.setOnClickListener {
            if (currentItems.isNotEmpty()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Sabhi Files Permanent Delete Karein?")
                    .setMessage("Yeh ${currentItems.size} files phone se hamesha ke liye delete ho jayengi.")
                    .setPositiveButton("Delete Karein") { _, _ ->
                        deleteItemsPermanently(currentItems)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        val isShareLaunch = intent?.action == Intent.ACTION_SEND
        handleIncomingIntent(intent)
        updatePermissionButton()
        loadSavedFiles()

        if (!isShareLaunch) {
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
        updatePermissionButton()
        loadSavedFiles()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun getHiddenKeys(): Set<String> {
        return prefs.getStringSet(KEY_HIDDEN, emptySet()) ?: emptySet()
    }

    private fun hideItem(item: SavedAudioItem) {
        val updated = HashSet(getHiddenKeys())
        updated.add(item.key)
        prefs.edit().putStringSet(KEY_HIDDEN, updated).apply()
        Toast.makeText(this, "Hide ho gaya (phone se delete nahi hua)", Toast.LENGTH_SHORT).show()
        loadSavedFiles()
    }

    private fun showUnhideDialog() {
        val hiddenList = getHiddenKeys().toList()
        if (hiddenList.isEmpty()) {
            Toast.makeText(this, "Koi hidden file nahi hai", Toast.LENGTH_SHORT).show()
            return
        }

        val names = hiddenList.map { key ->
            if (key.startsWith("/")) File(key).name else key
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Hidden Files (Tap karke Unhide karein)")
            .setItems(names) { _, index ->
                val updated = HashSet(getHiddenKeys())
                updated.remove(hiddenList[index])
                prefs.edit().putStringSet(KEY_HIDDEN, updated).apply()
                Toast.makeText(this, "${names[index]} unhide ho gaya!", Toast.LENGTH_SHORT).show()
                loadSavedFiles()
            }
            .setPositiveButton("Unhide All") { _, _ ->
                prefs.edit().remove(KEY_HIDDEN).apply()
                Toast.makeText(this, "Saari files unhide ho gayi!", Toast.LENGTH_SHORT).show()
                loadSavedFiles()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun hasFullFileAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updatePermissionButton() {
        btnGrantAccess.visibility = if (hasFullFileAccess()) View.GONE else View.VISIBLE
    }

    private fun requestFileAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            storagePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun playAudioUri(uri: Uri) {
        val playIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "audio/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(playIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "Koi audio player nahi mila", Toast.LENGTH_SHORT).show()
        }
    }

    // ================= SAVED FILES QUERY (WAVEBRIDGE + GOLDWAVE .WAV & .M4A, LAST 4 DAYS) =================

    private fun isWithinLastFourDays(path: String, dateAddedSec: Long, cutoffMs: Long): Boolean {
        val fileTimeMs = if (path.isNotEmpty()) {
            val lm = File(path).lastModified()
            if (lm > 0L) lm else (dateAddedSec * 1000L)
        } else {
            dateAddedSec * 1000L
        }
        return fileTimeMs >= cutoffMs
    }

    private fun isGoldWaveDownloadAudio(name: String): Boolean {
        return name.endsWith(".wav", ignoreCase = true) ||
            name.endsWith(".m4a", ignoreCase = true)
    }

    private fun migrateOldMusicFolder() {
        if (!hasFullFileAccess()) return
        try {
            @Suppress("DEPRECATION")
            val oldDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "WaveBridge"
            )
            if (oldDir.exists() && oldDir.isDirectory) {
                @Suppress("DEPRECATION")
                val newDir = File(Environment.getExternalStorageDirectory(), "WaveBridge")
                if (!newDir.exists()) newDir.mkdirs()

                oldDir.listFiles()?.forEach { oldFile ->
                    if (oldFile.isFile && !oldFile.name.startsWith(".trashed-")) {
                        val target = File(newDir, oldFile.name)
                        if (!target.exists()) {
                            oldFile.copyTo(target, overwrite = false)
                        }
                        oldFile.delete()
                        MediaScannerConnection.scanFile(
                            this,
                            arrayOf(oldFile.absolutePath, target.absolutePath),
                            null,
                            null
                        )
                    }
                }
                if (oldDir.listFiles()?.isEmpty() == true) {
                    oldDir.delete()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun loadSavedFiles() {
        lifecycleScope.launch(Dispatchers.IO) {
            migrateOldMusicFolder()

            val itemsMap = LinkedHashMap<String, SavedAudioItem>()
            val cutoffMs = System.currentTimeMillis() - FOUR_DAYS_MILLIS
            val hiddenKeys = getHiddenKeys()

            // 1. Audio MediaStore
            try {
                val cols = mutableListOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_ADDED,
                    MediaStore.MediaColumns.DATA
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cols.add(MediaStore.MediaColumns.RELATIVE_PATH)
                    cols.add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cols.add(MediaStore.MediaColumns.IS_TRASHED)
                }

                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cols.toTypedArray(),
                    null,
                    null,
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                )?.use { c ->
                    val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val dateIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                    val dataIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                    val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    } else -1
                    val ownerIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        c.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                    } else -1
                    val trashIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                    } else -1

                    while (c.moveToNext()) {
                        val isTrashed = if (trashIdx >= 0) c.getInt(trashIdx) else 0
                        if (isTrashed == 1) continue

                        val name = c.getString(nameIdx) ?: continue
                        if (name.startsWith(".trashed-")) continue

                        val path = c.getString(dataIdx) ?: ""
                        if (path.isNotEmpty() && !File(path).exists()) continue

                        val dateAdded = c.getLong(dateIdx)
                        if (!isWithinLastFourDays(path, dateAdded, cutoffMs)) continue

                        val relPath = if (relIdx >= 0) (c.getString(relIdx) ?: "") else ""
                        val owner = if (ownerIdx >= 0) (c.getString(ownerIdx) ?: "") else ""

                        val isWaveBridge = relPath.contains("WaveBridge", ignoreCase = true) ||
                            path.contains("/WaveBridge/", ignoreCase = true) ||
                            owner == packageName

                        val isDownloadAudio = isGoldWaveDownloadAudio(name) &&
                            (relPath.contains("Download", ignoreCase = true) ||
                                path.contains("/Download/", ignoreCase = true))

                        val isGoldWaveApp = owner.equals("com.goldwave.GoldWave", ignoreCase = true)

                        if (isWaveBridge || isDownloadAudio || isGoldWaveApp) {
                            val id = c.getLong(idIdx)
                            val uri = ContentUris.withAppendedId(
                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                                id
                            )
                            val key = path.ifEmpty { uri.toString() }
                            if (hiddenKeys.contains(key)) continue

                            itemsMap[key] = SavedAudioItem(
                                key = key,
                                id = id,
                                uri = uri,
                                name = name,
                                sizeBytes = c.getLong(sizeIdx),
                                dateAdded = dateAdded,
                                path = path,
                                sourceTag = if (isWaveBridge) "WaveBridge" else "GoldWave"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 2. Downloads MediaStore
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val cols = mutableListOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.DATA,
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        MediaStore.DownloadColumns.DOWNLOAD_URI,
                        MediaStore.DownloadColumns.REFERER_URI,
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        cols.add(MediaStore.MediaColumns.IS_TRASHED)
                    }

                    contentResolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cols.toTypedArray(),
                        null,
                        null,
                        "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                    )?.use { c ->
                        val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                        val nameIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                        val dateIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                        val dataIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                        val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        val dlIdx = c.getColumnIndexOrThrow(MediaStore.DownloadColumns.DOWNLOAD_URI)
                        val refIdx = c.getColumnIndexOrThrow(MediaStore.DownloadColumns.REFERER_URI)
                        val ownerIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                        val trashIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                        } else -1

                        while (c.moveToNext()) {
                            val isTrashed = if (trashIdx >= 0) c.getInt(trashIdx) else 0
                            if (isTrashed == 1) continue

                            val name = c.getString(nameIdx) ?: continue
                            if (name.startsWith(".trashed-")) continue

                            val path = c.getString(dataIdx) ?: ""
                            if (path.isNotEmpty() && !File(path).exists()) continue

                            val dateAdded = c.getLong(dateIdx)
                            if (!isWithinLastFourDays(path, dateAdded, cutoffMs)) continue

                            val relPath = if (relIdx >= 0) (c.getString(relIdx) ?: "") else ""
                            val dlUri = c.getString(dlIdx) ?: ""
                            val refUri = c.getString(refIdx) ?: ""
                            val owner = c.getString(ownerIdx) ?: ""

                            val isGoldWave = isGoldWaveDownloadAudio(name) ||
                                dlUri.contains("goldwave", ignoreCase = true) ||
                                refUri.contains("goldwave", ignoreCase = true) ||
                                owner.equals("com.goldwave.GoldWave", ignoreCase = true)

                            val isWaveBridge = relPath.contains("WaveBridge", ignoreCase = true) ||
                                path.contains("/WaveBridge/", ignoreCase = true) ||
                                owner == packageName

                            if (isGoldWave || isWaveBridge) {
                                val id = c.getLong(idIdx)
                                val uri = ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                    id
                                )
                                val key = path.ifEmpty { uri.toString() }
                                if (hiddenKeys.contains(key)) continue

                                if (!itemsMap.containsKey(key)) {
                                    itemsMap[key] = SavedAudioItem(
                                        key = key,
                                        id = id,
                                        uri = uri,
                                        name = name,
                                        sizeBytes = c.getLong(sizeIdx),
                                        dateAdded = dateAdded,
                                        path = path,
                                        sourceTag = if (isWaveBridge) "WaveBridge" else "GoldWave"
                                    )
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            // 3. Direct Folder Scan
            if (hasFullFileAccess()) {
                try {
                    @Suppress("DEPRECATION")
                    val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    @Suppress("DEPRECATION")
                    val wbDir = File(Environment.getExternalStorageDirectory(), "WaveBridge")

                    val scanDirs = listOf(Pair(wbDir, "WaveBridge"), Pair(dlDir, "GoldWave"))
                    for ((dir, tag) in scanDirs) {
                        if (!dir.exists() || !dir.isDirectory) continue
                        dir.listFiles()?.forEach { f ->
                            if (!f.isFile || f.name.startsWith(".trashed-")) return@forEach
                            if (f.lastModified() < cutoffMs) return@forEach

                            val validFile = if (tag == "WaveBridge") {
                                f.name.endsWith(".m4a", true) || f.name.endsWith(".wav", true) || f.name.endsWith(".mp3", true)
                            } else {
                                isGoldWaveDownloadAudio(f.name)
                            }
                            if (!validFile) return@forEach

                            val key = f.absolutePath
                            if (hiddenKeys.contains(key) || itemsMap.containsKey(key)) return@forEach

                            val scannedUri = withTimeoutOrNull(1500) {
                                scanFileAndGetUri(f.absolutePath)
                            }
                            val finalUri = scannedUri ?: FileProvider.getUriForFile(
                                this@MainActivity,
                                "${packageName}.fileprovider",
                                f
                            )
                            itemsMap[key] = SavedAudioItem(
                                key = key,
                                id = 0L,
                                uri = finalUri,
                                name = f.name,
                                sizeBytes = f.length(),
                                dateAdded = f.lastModified() / 1000L,
                                path = f.absolutePath,
                                sourceTag = tag
                            )
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            val sortedList = itemsMap.values.sortedByDescending { it.dateAdded }

            withContext(Dispatchers.Main) {
                renderFilesList(sortedList, hiddenKeys.size)
            }
        }
    }

    private fun renderFilesList(items: List<SavedAudioItem>, hiddenCount: Int) {
        currentItems = items
        filesHeaderText.text = "Last 4 Days (${items.size})"
        btnDeleteAll.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
        emptyListText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        filesContainer.removeAllViews()

        for (item in items) {
            val card = MaterialCardView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpToPx(8)
                }
                setCardBackgroundColor(Color.parseColor("#1E293B"))
                radius = dpToPx(12).toFloat()
                strokeColor = Color.parseColor("#334155")
                strokeWidth = dpToPx(1)
                setOnClickListener { playAudioUri(item.uri) }
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpToPx(12), dpToPx(10), dpToPx(8), dpToPx(10))
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dpToPx(6)
                }
            }

            val titleTv = TextView(this).apply {
                text = item.name
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val sizeMb = String.format(Locale.US, "%.2f MB", item.sizeBytes / (1024.0 * 1024.0))
            val tagColor = if (item.sourceTag == "GoldWave") "#FACC15" else "#38BDF8"
            val subTv = TextView(this).apply {
                text = "$sizeMb • ${item.sourceTag}"
                setTextColor(Color.parseColor(tagColor))
                textSize = 12f
            }

            infoCol.addView(titleTv)
            infoCol.addView(subTv)

            val hideBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "Hide"
                setTextColor(Color.parseColor("#94A3B8"))
                strokeColor = ColorStateList.valueOf(Color.parseColor("#475569"))
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding(dpToPx(10), dpToPx(2), dpToPx(10), dpToPx(2))
                setOnClickListener {
                    hideItem(item)
                }
            }

            val deleteBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "Delete"
                setTextColor(Color.parseColor("#F87171"))
                strokeColor = ColorStateList.valueOf(Color.parseColor("#7F1D1D"))
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dpToPx(6)
                }
                setPadding(dpToPx(10), dpToPx(2), dpToPx(10), dpToPx(2))
                setOnClickListener {
                    deleteItemsPermanently(listOf(item))
                }
            }

            row.addView(infoCol)
            row.addView(hideBtn)
            row.addView(deleteBtn)
            card.addView(row)
            filesContainer.addView(card)
        }

        if (hiddenCount > 0) {
            val unhideBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "Unhide ($hiddenCount Hidden Files)"
                setTextColor(Color.parseColor("#38BDF8"))
                strokeColor = ColorStateList.valueOf(Color.parseColor("#1E3A8A"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpToPx(6)
                    bottomMargin = dpToPx(8)
                }
                setOnClickListener {
                    showUnhideDialog()
                }
            }
            filesContainer.addView(unhideBtn)
        }
    }

    private fun deleteItemsPermanently(items: List<SavedAudioItem>) {
        if (items.isEmpty()) return

        if (hasFullFileAccess()) {
            lifecycleScope.launch(Dispatchers.IO) {
                var deletedCount = 0
                val pathsToScan = mutableListOf<String>()
                for (item in items) {
                    try {
                        var deleted = false
                        if (item.path.isNotEmpty()) {
                            val f = File(item.path)
                            deleted = if (f.exists()) f.delete() else true
                            pathsToScan.add(item.path)
                        }
                        try {
                            val rows = contentResolver.delete(item.uri, null, null)
                            if (rows > 0) deleted = true
                        } catch (_: Exception) {}
                        if (deleted) deletedCount++
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                if (pathsToScan.isNotEmpty()) {
                    MediaScannerConnection.scanFile(
                        this@MainActivity,
                        pathsToScan.toTypedArray(),
                        null,
                        null
                    )
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "$deletedCount file permanent delete ho gayi!",
                        Toast.LENGTH_SHORT
                    ).show()
                    loadSavedFiles()
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val uris = items.map { it.uri }
                val pendingIntent = MediaStore.createDeleteRequest(contentResolver, uris)
                deleteLauncher.launch(
                    IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                )
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Delete karne mein dikkat aayi: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } else {
            lifecycleScope.launch(Dispatchers.IO) {
                for (item in items) {
                    try {
                        contentResolver.delete(item.uri, null, null)
                        if (item.path.isNotEmpty()) File(item.path).delete()
                    } catch (_: Exception) {}
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Permanent delete ho gaya!", Toast.LENGTH_SHORT).show()
                    loadSavedFiles()
                }
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    // ================= EXTRACT -> INLINE 1-LINE NAME BOX (AUTO-SELECTED) -> SAVE =================

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("video/") == true) {
            val videoUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            setIntent(Intent())

            if (videoUri != null) {
                extractAndShowSaveLine(videoUri)
            } else {
                statusText.text = "Video file read nahi ho payi!"
            }
        }
    }

    private fun extractAndShowSaveLine(videoUri: Uri) {
        progressBar.visibility = View.VISIBLE
        btnPlayAudio.visibility = View.GONE
        saveNameSection.visibility = View.GONE
        statusText.text = "Audio nikala ja raha hai..."

        lifecycleScope.launch(Dispatchers.IO) {
            val tempAudio = File(cacheDir, "pending_temp_audio.m4a")
            var tempVideo: File? = null

            val success = try {
                if (tempAudio.exists()) tempAudio.delete()

                val directOk = extractAudioDirect(videoUri, null, tempAudio)
                if (directOk) {
                    true
                } else {
                    val temp = File(cacheDir, "temp_input_video.mp4")
                    tempVideo = temp
                    contentResolver.openInputStream(videoUri)?.use { input ->
                        temp.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    extractAudioDirect(null, temp, tempAudio)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                false
            } finally {
                tempVideo?.delete()
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                if (success && tempAudio.exists() && tempAudio.length() > 0) {
                    pendingTempAudio = tempAudio
                    pendingLockedDateTime = SimpleDateFormat("dd-MMM_hh-mm_a", Locale.US).format(Date())

                    statusText.text = "Naam badalna ho toh badlein, warna Save dabayein:"
                    etFileName.setText("Audio")
                    tvLockedSuffix.text = "Last mein apne aap judega: _${pendingLockedDateTime}.m4a"
                    btnPickGallery.visibility = View.GONE
                    saveNameSection.visibility = View.VISIBLE

                    etFileName.post {
                        etFileName.requestFocus()
                        etFileName.selectAll()
                    }
                } else {
                    statusText.text = "Is video mein audio nahi mila ya convert fail ho gaya."
                }
            }
        }
    }

    private fun finalizeSaveAudio(tempAudio: File, finalFileName: String) {
        saveNameSection.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        statusText.text = "Save kiya ja raha hai..."

        lifecycleScope.launch(Dispatchers.IO) {
            var savedFolderLabel = "Internal Storage / WaveBridge"
            var savedName = finalFileName
            val savedUri: Uri? = try {
                val rootResult = saveToWaveBridgeFolder(tempAudio, finalFileName)
                if (rootResult != null) {
                    savedName = rootResult.second
                    rootResult.first
                } else {
                    savedFolderLabel = "Download / WaveBridge"
                    saveToDownloadsWaveBridge(tempAudio, finalFileName)
                }
            } finally {
                tempAudio.delete()
                pendingTempAudio = null
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                btnPickGallery.visibility = View.VISIBLE
                if (savedUri != null) {
                    lastSavedUri = savedUri
                    statusText.text = "Audio Save Ho Gaya! ✅\nFile: $savedName\nFolder: $savedFolderLabel"
                    btnPlayAudio.visibility = View.VISIBLE
                    Toast.makeText(this@MainActivity, "$savedFolderLabel mein save ho gaya!", Toast.LENGTH_SHORT).show()
                    loadSavedFiles()
                } else {
                    statusText.text = "Save karne mein dikkat aayi!"
                }
            }
        }
    }

    private fun extractAudioDirect(videoUri: Uri?, videoFile: File?, outputAudio: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        return try {
            if (videoUri != null) {
                extractor.setDataSource(this, videoUri, null)
            } else if (videoFile != null) {
                extractor.setDataSource(videoFile.absolutePath)
            } else {
                return false
            }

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

    private suspend fun saveToWaveBridgeFolder(audioFile: File, fileName: String): Pair<Uri?, String>? {
        if (!hasFullFileAccess()) return null
        return try {
            @Suppress("DEPRECATION")
            val wbDir = File(Environment.getExternalStorageDirectory(), "WaveBridge")
            if (!wbDir.exists()) wbDir.mkdirs()

            var destFile = File(wbDir, fileName)
            if (destFile.exists()) {
                val base = fileName.removeSuffix(".m4a")
                var count = 1
                while (destFile.exists()) {
                    destFile = File(wbDir, "$base ($count).m4a")
                    count++
                }
            }

            audioFile.inputStream().use { inp ->
                destFile.outputStream().use { out -> inp.copyTo(out) }
            }
            val uri = scanFileAndGetUri(destFile.absolutePath)
            Pair(uri, destFile.name)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private suspend fun scanFileAndGetUri(filePath: String): Uri? =
        suspendCancellableCoroutine { cont ->
            MediaScannerConnection.scanFile(
                this,
                arrayOf(filePath),
                arrayOf("audio/mp4")
            ) { _, uri ->
                if (cont.isActive) cont.resume(uri)
            }
        }

    private fun saveToDownloadsWaveBridge(audioFile: File, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/WaveBridge")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                audioFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    // ================= AUTO-UPDATE SYSTEM =================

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
                statusText.text = "CapCut/Gallery se share karein ya niche se chunein"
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