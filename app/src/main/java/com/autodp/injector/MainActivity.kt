package com.autodp.injector

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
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
    private lateinit var pickFileButton: Button
    private lateinit var pickAppButton: Button
    private lateinit var languageButton: Button
    private lateinit var shareButton: Button
    private lateinit var spoofInstallSourceCheck: CheckBox
    private lateinit var spoofSignatureCheck: CheckBox

    private var outputFile: File? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) {
            append(getString(R.string.cancelled))
        } else {
            processUris(uris)
        }
    }

    private val appPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val pkg = res.data?.getStringExtra(AppPickerActivity.EXTRA_PACKAGE)
        if (res.resultCode == RESULT_OK && pkg != null) {
            processInstalledApp(pkg)
        } else {
            append(getString(R.string.cancelled))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        progress = findViewById(R.id.progress)
        pickFileButton = findViewById(R.id.pick_file)
        pickAppButton = findViewById(R.id.pick_app)
        languageButton = findViewById(R.id.language)
        shareButton = findViewById(R.id.share)
        spoofInstallSourceCheck = findViewById(R.id.spoof_install_source)
        spoofSignatureCheck = findViewById(R.id.spoof_signature)

        pickFileButton.setOnClickListener {
            resetOutput()
            picker.launch(arrayOf("*/*"))
        }
        pickAppButton.setOnClickListener {
            resetOutput()
            appPicker.launch(Intent(this, AppPickerActivity::class.java))
        }
        languageButton.setOnClickListener { chooseLanguage() }
        shareButton.setOnClickListener { shareOutput() }
        findViewById<Button>(R.id.copy_log).setOnClickListener { copyLog() }
    }

    private fun copyLog() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AutoDP log", logView.text))
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    private fun resetOutput() {
        outputFile = null
        shareButton.visibility = View.GONE
        logView.text = ""
    }

    // ---- language -----------------------------------------------------------------------

    private fun chooseLanguage() {
        val labels = arrayOf(
            getString(R.string.lang_system),
            getString(R.string.lang_vi),
            getString(R.string.lang_en),
        )
        val tags = arrayOf("", "vi", "en")
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_language)
            .setItems(labels) { _, which ->
                val locales = if (tags[which].isEmpty()) {
                    LocaleListCompat.getEmptyLocaleList()
                } else {
                    LocaleListCompat.forLanguageTags(tags[which])
                }
                AppCompatDelegate.setApplicationLocales(locales)
            }
            .show()
    }

    // ---- pick installed app (handled by AppPickerActivity) ------------------------------

    private fun processInstalledApp(pkg: String) {
        val info = try {
            packageManager.getApplicationInfo(pkg, 0)
        } catch (t: Throwable) {
            append("\n❌ ${getString(R.string.failed)}: $pkg (${t.message})")
            return
        }
        val inputs = buildList {
            info.sourceDir?.let { add(File(it)) }
            info.splitSourceDirs?.forEach { add(File(it)) }
        }
        append("App: $pkg")
        append("Modules: ${inputs.size}")
        runPipeline(inputs)
    }

    // ---- pick files ---------------------------------------------------------------------

    private fun processUris(uris: List<Uri>) {
        setBusy(true)
        thread {
            try {
                val inputDir = File(cacheDir, "input_${System.currentTimeMillis()}").apply { mkdirs() }
                append("Copying ${uris.size} file(s)…")
                val inputs = uris.mapIndexed { index, uri -> copyToFile(uri, inputDir, index) }
                runOnUiThread { runPipeline(inputs) }
            } catch (t: Throwable) {
                reportError(t)
            }
        }
    }

    // ---- shared pipeline ----------------------------------------------------------------

    private fun runPipeline(inputs: List<File>) {
        setBusy(true)
        val spoofInstallSource = spoofInstallSourceCheck.isChecked
        val spoofSignature = spoofSignatureCheck.isChecked
        thread {
            try {
                val work = File(cacheDir, "work_${System.currentTimeMillis()}")
                val payloadDex = assets.open("payload.dex").use { it.readBytes() }

                val result = SplitApkPipeline.run(
                    inputs = inputs,
                    payloadDex = payloadDex,
                    keystore = { assets.open("debug.p12") },
                    storePassword = "android".toCharArray(),
                    alias = "autodp",
                    keyPassword = "android".toCharArray(),
                    workDir = work,
                    outputDir = getExternalFilesDir("output") ?: filesDir,
                    log = { line -> append(line) },
                    spoofInstallSource = spoofInstallSource,
                    spoofSignature = spoofSignature,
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
                reportError(t)
            }
        }
    }

    private fun reportError(t: Throwable) {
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
        pickFileButton.isEnabled = !busy
        pickAppButton.isEnabled = !busy
    }

    private fun append(line: String) {
        runOnUiThread {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            logView.append("[$ts] $line\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
