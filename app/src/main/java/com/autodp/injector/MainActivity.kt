package com.autodp.injector

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.autodp.core.SigningConfig
import com.autodp.core.SplitApkPipeline
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var progress: ProgressBar
    private lateinit var pickButton: Button
    private lateinit var mergeButton: Button
    private lateinit var shareButton: Button

    private var outputFile: File? = null

    /** Pick file(s): full pipeline = merge + inject DocumentsProvider + sign. */
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) append(getString(R.string.cancelled)) else runPipeline(uris)
    }

    /** Pick a folder: merge all .apk inside into one signed apk (no injection). */
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) append(getString(R.string.cancelled)) else collectFolderAndMerge(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        progress = findViewById(R.id.progress)
        pickButton = findViewById(R.id.pick)
        mergeButton = findViewById(R.id.merge)
        shareButton = findViewById(R.id.share)

        pickButton.setOnClickListener { reset(); filePicker.launch(arrayOf("*/*")) }
        mergeButton.setOnClickListener { reset(); folderPicker.launch(null) }
        shareButton.setOnClickListener { shareOutput() }
    }

    private fun reset() {
        outputFile = null
        shareButton.visibility = View.GONE
        logView.text = ""
    }

    /** Scans a picked tree for .apk files, then merges+signs them into one apk. */
    private fun collectFolderAndMerge(treeUri: Uri) {
        setBusy(true)
        append("Quét thư mục…")
        thread {
            try {
                val root = DocumentFile.fromTreeUri(applicationContext, treeUri)
                    ?: throw IllegalStateException("Không mở được thư mục")
                val apks = ArrayList<Uri>()
                collectApks(root, apks)
                runOnUiThread {
                    if (apks.isEmpty()) {
                        append("Không tìm thấy file .apk trong thư mục.")
                        setBusy(false)
                    } else {
                        append("Tìm thấy ${apks.size} file .apk trong thư mục.")
                        runMergeSign(apks)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { append("❌ ${t.message}"); setBusy(false) }
            }
        }
    }

    private fun collectApks(dir: DocumentFile, out: MutableList<Uri>) {
        for (child in dir.listFiles()) {
            if (child.isDirectory) {
                collectApks(child, out)
            } else if (child.isFile && child.name?.lowercase(Locale.US)?.endsWith(".apk") == true) {
                out.add(child.uri)
            }
        }
    }

    /** Full pipeline: merge + inject DocumentsProvider + sign -> <package>-dp.apk */
    private fun runPipeline(uris: List<Uri>) {
        setBusy(true)
        thread {
            try {
                val work = File(cacheDir, "work_${System.currentTimeMillis()}")
                val inputs = copyInputs(uris, work)
                val payloadDex = assets.open("payload.dex").use { it.readBytes() }
                val result = SplitApkPipeline.run(
                    inputs = inputs,
                    payloadDex = payloadDex,
                    keystore = { assets.open(SigningConfig.KEYSTORE_ASSET) },
                    storePassword = SigningConfig.password(),
                    alias = SigningConfig.ALIAS,
                    keyPassword = SigningConfig.password(),
                    workDir = work,
                    outputDir = getExternalFilesDir("output") ?: filesDir,
                    log = { line -> append(line) },
                )
                work.deleteRecursively()
                onSuccess(result.output)
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    /** Folder-only: merge + sign (no injection) -> <package>-merged.apk */
    private fun runMergeSign(uris: List<Uri>) {
        setBusy(true)
        thread {
            try {
                val work = File(cacheDir, "work_${System.currentTimeMillis()}")
                val inputs = copyInputs(uris, work)
                val result = SplitApkPipeline.mergeAndSign(
                    inputs = inputs,
                    keystore = { assets.open(SigningConfig.KEYSTORE_ASSET) },
                    storePassword = SigningConfig.password(),
                    alias = SigningConfig.ALIAS,
                    keyPassword = SigningConfig.password(),
                    workDir = work,
                    outputDir = getExternalFilesDir("output") ?: filesDir,
                    log = { line -> append(line) },
                )
                work.deleteRecursively()
                onSuccess(result.output)
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    private fun copyInputs(uris: List<Uri>, work: File): List<File> {
        val inputDir = File(work, "input").apply { mkdirs() }
        append("Copying ${uris.size} file(s)…")
        return uris.mapIndexed { index, uri -> copyToFile(uri, inputDir, index) }
    }

    private fun onSuccess(output: File) {
        runOnUiThread {
            outputFile = output
            shareButton.visibility = View.VISIBLE
            append("\n✅ ${getString(R.string.success)}")
            append("→ ${output.absolutePath}")
            setBusy(false)
        }
    }

    private fun onError(t: Throwable) {
        runOnUiThread {
            append("\n❌ ${getString(R.string.failed)}: ${t.message}")
            append(t.stackTraceToString())
            setBusy(false)
        }
    }

    /** Copies a SAF uri into a local file, preserving its display name so the extension is kept. */
    private fun copyToFile(uri: Uri, dir: File, index: Int): File {
        val name = displayName(uri) ?: "input_$index.apk"
        val file = File(dir, "${index}_$name")
        contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } ?: throw IllegalStateException("Cannot open: $uri")
        return file
    }

    private fun displayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun shareOutput() {
        val file = outputFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share)))
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        pickButton.isEnabled = !busy
        mergeButton.isEnabled = !busy
    }

    private fun append(line: String) {
        runOnUiThread {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            logView.append("[$ts] $line\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
