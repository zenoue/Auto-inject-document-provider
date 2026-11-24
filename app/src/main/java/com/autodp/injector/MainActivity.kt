package com.autodp.injector

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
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

    private var outputFile: File? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) {
            append(getString(R.string.cancelled))
        } else {
            processUris(uris)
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

        pickFileButton.setOnClickListener {
            resetOutput()
            picker.launch(arrayOf("*/*"))
        }
        pickAppButton.setOnClickListener {
            resetOutput()
            pickInstalledApp()
        }
        languageButton.setOnClickListener { chooseLanguage() }
        shareButton.setOnClickListener { shareOutput() }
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

    // ---- pick installed app -------------------------------------------------------------

    private data class AppItem(val label: String, val pkg: String, val info: ApplicationInfo, val isSplit: Boolean)

    private fun pickInstalledApp() {
        setBusy(true)
        append(getString(R.string.loading_apps))
        thread {
            val pm = packageManager
            val apps = pm.getInstalledApplications(0)
                .asSequence()
                .filter { it.sourceDir != null }
                .map {
                    AppItem(
                        label = pm.getApplicationLabel(it).toString(),
                        pkg = it.packageName,
                        info = it,
                        isSplit = (it.splitSourceDirs?.isNotEmpty() == true),
                    )
                }
                // Split apps first (the typical antisplit target), then alphabetical.
                .sortedWith(compareByDescending<AppItem> { it.isSplit }.thenBy { it.label.lowercase(Locale.ROOT) })
                .toList()

            runOnUiThread {
                setBusy(false)
                if (apps.isEmpty()) {
                    append(getString(R.string.no_apps))
                    return@runOnUiThread
                }
                val adapter = AppAdapter(apps)
                AlertDialog.Builder(this)
                    .setTitle(R.string.pick_app_title)
                    .setAdapter(adapter) { _, which -> processInstalledApp(apps[which]) }
                    .show()
            }
        }
    }

    /** List adapter that shows each installed app's real icon + label + package. */
    private inner class AppAdapter(private val items: List<AppItem>) :
        ArrayAdapter<AppItem>(this, R.layout.row_app, items) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.row_app, parent, false)
            val item = items[position]
            val icon = view.findViewById<ImageView>(R.id.app_icon)
            try {
                icon.setImageDrawable(packageManager.getApplicationIcon(item.info))
            } catch (_: Throwable) {
                icon.setImageResource(android.R.drawable.sym_def_app_icon)
            }
            val tag = if (item.isSplit) getString(R.string.split_tag) + " " else ""
            view.findViewById<TextView>(R.id.app_label).text = tag + item.label
            view.findViewById<TextView>(R.id.app_pkg).text = item.pkg
            return view
        }
    }

    private fun processInstalledApp(app: AppItem) {
        val inputs = buildList {
            app.info.sourceDir?.let { add(File(it)) }
            app.info.splitSourceDirs?.forEach { add(File(it)) }
        }
        append("App: ${app.label} (${app.pkg})")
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
