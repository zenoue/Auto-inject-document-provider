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
    private lateinit var shareButton: Button

    private var outputFile: File? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) {
            append(getString(R.string.cancelled))
        } else {
            process(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        progress = findViewById(R.id.progress)
        pickButton = findViewById(R.id.pick)
        shareButton = findViewById(R.id.share)

        pickButton.setOnClickListener {
            outputFile = null
            shareButton.visibility = View.GONE
            logView.text = ""
            picker.launch(arrayOf("*/*"))
        }

        shareButton.setOnClickListener { shareOutput() }

        findViewById<Button>(R.id.openEditor).setOnClickListener {
            startActivity(Intent(this, ApkEditorActivity::class.java))
        }
    }

    private fun process(uris: List<Uri>) {
        setBusy(true)
        thread {
            try {
                val work = File(cacheDir, "work_${System.currentTimeMillis()}")
                val inputDir = File(work, "input").apply { mkdirs() }

                append("Copying ${uris.size} file(s)…")
                val inputs = uris.mapIndexed { index, uri -> copyToFile(uri, inputDir, index) }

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

                runOnUiThread {
                    outputFile = result.output
                    shareButton.visibility = View.VISIBLE
                    append("\n✅ ${getString(R.string.success)}")
                    append("→ ${result.output.absolutePath}")
                    setBusy(false)
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    append("\n❌ ${getString(R.string.failed)}: ${t.message}")
                    append(t.stackTraceToString())
                    setBusy(false)
                }
            }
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
        return uri.lastPathSegment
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
    }

    private fun append(line: String) {
        runOnUiThread {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            logView.append("[$ts] $line\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
