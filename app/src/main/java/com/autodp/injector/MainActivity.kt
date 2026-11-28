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
import com.autodp.core.ApkFolderBuilder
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

    /** Pick a folder: either an extracted-APK dir (repack) or a dir of .apk splits (merge), then sign. */
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) append(getString(R.string.cancelled)) else processFolder(uri)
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

    /**
     * Handles a picked folder. If it is an extracted (unzipped) APK — has a top-level
     * AndroidManifest.xml — repack the whole tree into one apk. Otherwise merge the .apk
     * splits found inside. Either way, sign the result.
     */
    private fun processFolder(treeUri: Uri) {
        setBusy(true)
        append("Đang đọc thư mục…")
        thread {
            try {
                val root = DocumentFile.fromTreeUri(applicationContext, treeUri)
                    ?: throw IllegalStateException("Không mở được thư mục")
                val ts = System.currentTimeMillis()
                val outDir = getExternalFilesDir("output") ?: filesDir

                if (root.findFile("AndroidManifest.xml")?.isFile == true) {
                    append("Phát hiện APK đã giải nén → đóng gói lại + ký")
                    val localDir = File(cacheDir, "packsrc_$ts")
                    copyTree(root, localDir)
                    val work = File(cacheDir, "packwork_$ts")
                    val result = ApkFolderBuilder.buildAndSign(
                        sourceDir = localDir,
                        outputDir = outDir,
                        workDir = work,
                        keystore = { assets.open(SigningConfig.KEYSTORE_ASSET) },
                        storePassword = SigningConfig.password(),
                        alias = SigningConfig.ALIAS,
                        keyPassword = SigningConfig.password(),
                        log = { line -> append(line) },
                    )
                    localDir.deleteRecursively(); work.deleteRecursively()
                    onSuccess(result.output)
                } else {
                    val apks = ArrayList<Uri>()
                    collectApks(root, apks)
                    if (apks.isEmpty()) {
                        runOnUiThread {
                            append("Thư mục không có AndroidManifest.xml và cũng không có file .apk.")
                            setBusy(false)
                        }
                        return@thread
                    }
                    append("Tìm thấy ${apks.size} file .apk → gộp + ký")
                    val work = File(cacheDir, "work_$ts")
                    val inputs = copyInputs(apks, work)
                    val result = SplitApkPipeline.mergeAndSign(
                        inputs = inputs,
                        keystore = { assets.open(SigningConfig.KEYSTORE_ASSET) },
                        storePassword = SigningConfig.password(),
                        alias = SigningConfig.ALIAS,
                        keyPassword = SigningConfig.password(),
                        workDir = work,
                        outputDir = outDir,
                        log = { line -> append(line) },
                    )
                    work.deleteRecursively()
                    onSuccess(result.output)
                }
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    /** Recursively copies a SAF tree into a local directory, preserving structure. */
    private fun copyTree(src: DocumentFile, dest: File) {
        dest.mkdirs()
        for (child in src.listFiles()) {
            val name = child.name ?: continue
            val target = File(dest, name)
            if (child.isDirectory) {
                copyTree(child, target)
            } else if (child.isFile) {
                contentResolver.openInputStream(child.uri)?.use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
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
