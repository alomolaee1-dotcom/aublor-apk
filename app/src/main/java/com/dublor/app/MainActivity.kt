package com.dublor.app

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var dubJob: Job? = null

    private var selectedEntries: List<SrtEntry> = emptyList()
    private var selectedBaseName: String = "dubbed"
    private var selectedVideoUri: Uri? = null
    private var selectedVideoName: String? = null

    private lateinit var btnPickSrt: Button
    private lateinit var tvSelectedFile: TextView
    private lateinit var btnPickVideo: Button
    private lateinit var tvSelectedVideo: TextView
    private lateinit var rbFarid: RadioButton
    private lateinit var tvSpeedLabel: TextView
    private lateinit var seekSpeed: SeekBar
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView

    private val pickSrtLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            loadSrtFile(uri)
        }
    }

    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            selectedVideoUri = uri
            val name = getFileName(uri)
            selectedVideoName = name
            tvSelectedVideo.text = "✅ ویدئو: $name"
            appendLog("🎬 ویدئو انتخاب شد: $name")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPickSrt = findViewById(R.id.btnPickSrt)
        tvSelectedFile = findViewById(R.id.tvSelectedFile)
        btnPickVideo = findViewById(R.id.btnPickVideo)
        tvSelectedVideo = findViewById(R.id.tvSelectedVideo)
        rbFarid = findViewById(R.id.rbFarid)
        tvSpeedLabel = findViewById(R.id.tvSpeedLabel)
        seekSpeed = findViewById(R.id.seekSpeed)
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        tvLog.movementMethod = ScrollingMovementMethod()

        seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = progress - 20
                val sign = if (pct >= 0) "+" else ""
                tvSpeedLabel.text = "سرعت خواندن: $sign$pct%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnPickSrt.setOnClickListener {
            pickSrtLauncher.launch(arrayOf("*/*"))
        }

        btnPickVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        btnStart.setOnClickListener {
            startDubbing()
        }

        btnCancel.setOnClickListener {
            dubJob?.cancel()
            appendLog("⏹️ عملیات توسط کاربر متوقف شد.")
            setRunningState(false)
            tvStatus.text = "متوقف شد"
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "file"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx)
            }
        }
        return name
    }

    private fun loadSrtFile(uri: Uri) {
        try {
            val fileName = getFileName(uri)
            val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val entries = SrtParser.parse(content)
            if (entries.isEmpty()) {
                tvSelectedFile.text = "❌ هیچ خط زیرنویسی در فایل پیدا نشد!"
                btnStart.isEnabled = false
                return
            }
            selectedEntries = entries
            selectedBaseName = fileName.substringBeforeLast(".")
            tvSelectedFile.text = "✅ $fileName (${entries.size} خط زیرنویس)"
            btnStart.isEnabled = true
            appendLog("📄 زیرنویس بارگذاری شد: $fileName (${entries.size} خط)")
        } catch (e: Exception) {
            tvSelectedFile.text = "❌ خطا در خواندن فایل: ${e.message}"
            btnStart.isEnabled = false
        }
    }

    private fun startDubbing() {
        val entries = selectedEntries
        if (entries.isEmpty()) return

        val voice = if (rbFarid.isChecked) "fa-IR-FaridNeural" else "fa-IR-DilaraNeural"
        val pct = seekSpeed.progress - 20
        val rate = if (pct >= 0) "+$pct%" else "$pct%"
        val videoUri = selectedVideoUri

        setRunningState(true)
        progressBar.max = entries.size
        progressBar.progress = 0
        tvLog.text = ""
        appendLog("🚀 شروع دوبله ${entries.size} خط | گوینده: $voice | سرعت: $rate")

        dubJob = scope.launch {
            try {
                val semaphore = Semaphore(3)
                var doneCount = 0
                var okCount = 0
                val audioMap = arrayOfNulls<ByteArray>(entries.size)

                withContext(Dispatchers.IO) {
                    val jobs = entries.mapIndexed { idx, entry ->
                        async {
                            semaphore.withPermit {
                                var result: ByteArray? = null
                                for (attempt in 1..3) {
                                    try {
                                        val bytes = EdgeTtsClient.synthesize(entry.text, voice, rate)
                                        if (bytes.size > 100) {
                                            result = bytes
                                            break
                                        }
                                    } catch (e: Exception) {
                                        if (attempt < 3) {
                                            delay(1500L * attempt)
                                        } else {
                                            withContext(Dispatchers.Main) {
                                                appendLog("⚠️ خطا در خط ${entry.index}: ${e.message}")
                                            }
                                        }
                                    }
                                }
                                audioMap[idx] = result
                                withContext(Dispatchers.Main) {
                                    doneCount++
                                    if (result != null) okCount++
                                    progressBar.progress = doneCount
                                    tvStatus.text = "در حال تولید صدا: $doneCount از ${entries.size}"
                                    if (doneCount % 5 == 0 || doneCount == entries.size) {
                                        appendLog("  [$doneCount/${entries.size}] پردازش شد (موفق: $okCount).")
                                    }
                                }
                            }
                        }
                    }
                    jobs.awaitAll()
                }

                if (okCount == 0) {
                    throw RuntimeException("هیچ خطی با موفقیت تولید نشد. اتصال اینترنت یا فیلترشکن را بررسی کنید.")
                }

                tvStatus.text = "در حال چسباندن صداها روی تایم‌لاین..."
                appendLog("🔗 در حال ساخت فایل صوتی MP3...")

                val finalMp3 = withContext(Dispatchers.Default) {
                    val out = ByteArrayOutputStream()
                    var currentMs = 0.0
                    for (i in entries.indices) {
                        val raw = audioMap[i] ?: continue
                        val (frames, clipMs) = Mp3Assembler.extractMp3Frames(raw)
                        if (frames.isEmpty()) continue

                        val gap = entries[i].startMs.toDouble() - currentMs
                        if (gap > 24.0) {
                            val silence = Mp3Assembler.makeSilence(gap)
                            out.write(silence)
                            currentMs += Mp3Assembler.silenceDurationMs(silence.size)
                        }
                        out.write(frames)
                        currentMs += clipMs
                    }
                    out.toByteArray()
                }

                val mp3Name = "${selectedBaseName}_dub.mp3"
                val savedMp3Path = withContext(Dispatchers.IO) {
                    saveBytesToDownloads(mp3Name, "audio/mpeg", finalMp3)
                }
                appendLog("✅ فایل صوتی ذخیره شد: $savedMp3Path")

                if (videoUri != null) {
                    tvStatus.text = "در حال ترکیب صدا با ویدئو (ساخت ویدئوی دوزبانه)..."
                    appendLog("🎬 در حال ساخت ویدئوی دوزبانه (فارسی + اصلی)...")

                    val tempMp3 = File(cacheDir, "temp_dub.mp3")
                    val tempMp4 = File(cacheDir, "temp_dual.mp4")
                    val videoBaseName = (selectedVideoName ?: selectedBaseName).substringBeforeLast(".")
                    val dualMp4Name = "${videoBaseName}_dual.mp4"

                    val savedMp4Path = withContext(Dispatchers.IO) {
                        try {
                            FileOutputStream(tempMp3).use { it.write(finalMp3) }
                            VideoMuxer.muxDualAudio(
                                context = this@MainActivity,
                                videoUri = videoUri,
                                dubMp3File = tempMp3,
                                outputMp4File = tempMp4,
                                isCancelled = { dubJob?.isActive != true },
                                onProgress = { msg ->
                                    runOnUiThread {
                                        tvStatus.text = msg
                                    }
                                }
                            )
                            runOnUiThread { tvStatus.text = "در حال ذخیره ویدئو در Downloads/Dublor..." }
                            saveFileToDownloads(dualMp4Name, "video/mp4", tempMp4)
                        } finally {
                            tempMp3.delete()
                            tempMp4.delete()
                        }
                    }

                    tvStatus.text = "✅ انجام شد! ویدئوی دوزبانه در Downloads/Dublor ذخیره شد"
                    appendLog("🎉 ویدئوی دوزبانه با موفقیت ساخته شد!")
                    appendLog("📁 مسیر ویدئو: $savedMp4Path")
                } else {
                    tvStatus.text = "✅ انجام شد! ذخیره شد در Downloads/Dublor/$mp3Name"
                    appendLog("🎉 فایل صوتی نهایی با موفقیت ساخته شد!")
                }
            } catch (e: Exception) {
                tvStatus.text = "❌ خطا: ${e.message}"
                appendLog("❌ خطا: ${e.message}")
            } finally {
                setRunningState(false)
            }
        }
    }

    private fun saveBytesToDownloads(fileName: String, mimeType: String, data: ByteArray): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Dublor")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("امکان ذخیره فایل در Downloads وجود ندارد")
            contentResolver.openOutputStream(uri)?.use { it.write(data) }
            "Downloads/Dublor/$fileName"
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Dublor")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            FileOutputStream(file).use { it.write(data) }
            file.absolutePath
        }
    }

    private fun saveFileToDownloads(fileName: String, mimeType: String, sourceFile: File): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Dublor")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("امکان ذخیره ویدئو در Downloads وجود ندارد")
            contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            }
            "Downloads/Dublor/$fileName"
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Dublor")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(file).use { out ->
                    input.copyTo(out)
                }
            }
            file.absolutePath
        }
    }

    private fun setRunningState(running: Boolean) {
        btnPickSrt.isEnabled = !running
        btnPickVideo.isEnabled = !running
        btnStart.isEnabled = !running && selectedEntries.isNotEmpty()
        btnCancel.isEnabled = running
    }

    private fun appendLog(msg: String) {
        tvLog.append("$msg\n")
        val layout = tvLog.layout
        if (layout != null) {
            val scrollAmount = layout.getLineTop(tvLog.lineCount) - tvLog.height
            if (scrollAmount > 0) {
                tvLog.scrollTo(0, scrollAmount)
            }
        }
    }
}
