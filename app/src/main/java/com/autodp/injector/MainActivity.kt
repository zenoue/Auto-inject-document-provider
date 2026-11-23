package com.autodp.injector

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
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
            // Accept any type: xapk/apks/apkm/apkx/zip or one-or-more .apk files.
            picker.launch(arrayOf("*/*"))
        }

        shareButton.setOnClickListener { shareOutput() }
    }

    private fun process(uris: List<Uri>) {
        setBusy(true)
        thread {
            try {
                val result = Pipeline.run(applicationContext, uris) { line -> append(line) }
                runOnUiThread {
                    outputFile = result.outputFile
                    shareButton.visibility = View.VISIBLE
                    append("\n✅ ${getString(R.string.success)}")
                    append("→ ${result.outputFile.absolutePath}")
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
