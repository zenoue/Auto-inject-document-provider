package com.autodp.injector

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.autodp.core.ApkEditor
import com.autodp.core.SigningConfig
import java.io.File
import kotlin.concurrent.thread

/**
 * Browse the entries inside an APK, view/edit text files, replace or delete any entry,
 * then repack + re-sign into <name>-edited.apk.
 */
class ApkEditorActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var status: TextView
    private lateinit var buildButton: Button
    private lateinit var pickButton: Button
    private lateinit var progress: ProgressBar

    private var apkFile: File? = null
    private var entries: List<ApkEditor.ApkEntry> = emptyList()
    private val replacements = HashMap<String, ByteArray>()
    private val deletions = HashSet<String>()
    private var replaceTarget: String? = null
    private var outputFile: File? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadApk(uri)
    }

    private val replacePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = replaceTarget
        replaceTarget = null
        if (uri != null && target != null) {
            contentResolver.openInputStream(uri)?.use { replacements[target] = it.readBytes() }
            deletions.remove(target)
            toast("Replaced $target")
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)
        title = getString(R.string.editor_title)

        listView = findViewById(R.id.entries)
        status = findViewById(R.id.status)
        buildButton = findViewById(R.id.build)
        pickButton = findViewById(R.id.pickApk)
        progress = findViewById(R.id.editorProgress)

        pickButton.setOnClickListener { picker.launch(arrayOf("*/*")) }
        buildButton.setOnClickListener { buildAndSign() }
        listView.setOnItemClickListener { _, _, pos, _ -> onEntry(entries[pos]) }
        updateState()
    }

    private fun loadApk(uri: Uri) {
        setBusy(true)
        thread {
            try {
                val name = displayName(uri) ?: "input.apk"
                val dir = File(cacheDir, "editor").apply { mkdirs() }
                val file = File(dir, name)
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { input.copyTo(it) }
                } ?: throw IllegalStateException("Cannot open file")
                val loaded = ApkEditor.listEntries(file)
                runOnUiThread {
                    apkFile = file
                    entries = loaded
                    replacements.clear(); deletions.clear(); outputFile = null
                    refresh()
                    setBusy(false)
                    toast("${loaded.size} entries")
                }
            } catch (t: Throwable) {
                runOnUiThread { toast("Error: ${t.message}"); setBusy(false) }
            }
        }
    }

    private fun onEntry(entry: ApkEditor.ApkEntry) {
        val apk = apkFile ?: return
        when {
            entry.name.equals("AndroidManifest.xml", ignoreCase = true) -> thread {
                val xml = ApkEditor.decodeManifestXml(apk)
                runOnUiThread { showReadOnly(entry.name, xml) }
            }
            entry.isLikelyText -> editText(entry)
            else -> binaryOptions(entry)
        }
    }

    private fun currentBytes(name: String): ByteArray =
        replacements[name] ?: ApkEditor.readEntry(apkFile!!, name)

    private fun editText(entry: ApkEditor.ApkEntry) {
        val name = entry.name
        val editView = EditText(this).apply {
            setText(String(currentBytes(name)))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setView(editView)
            .setPositiveButton("Save") { _, _ ->
                replacements[name] = editView.text.toString().toByteArray()
                deletions.remove(name)
                toast("Saved $name"); refresh()
            }
            .setNeutralButton("Delete") { _, _ ->
                deletions.add(name); replacements.remove(name); toast("Will delete $name"); refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun binaryOptions(entry: ApkEditor.ApkEntry) {
        val name = entry.name
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage("Binary file (${entry.size} bytes). Not text-editable.")
            .setPositiveButton("Replace with file…") { _, _ ->
                replaceTarget = name
                replacePicker.launch(arrayOf("*/*"))
            }
            .setNeutralButton("Delete") { _, _ ->
                deletions.add(name); replacements.remove(name); toast("Will delete $name"); refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showReadOnly(title: String, content: String) {
        val view = EditText(this).apply {
            setText(content)
            setTextIsSelectable(true)
            isFocusableInTouchMode = false
        }
        AlertDialog.Builder(this).setTitle(title).setView(view).setPositiveButton("OK", null).show()
    }

    private fun buildAndSign() {
        val apk = apkFile ?: run { toast("Pick an APK first"); return }
        if (replacements.isEmpty() && deletions.isEmpty()) { toast("No changes"); return }
        setBusy(true)
        thread {
            try {
                val outDir = getExternalFilesDir("output") ?: filesDir
                val out = File(outDir, "${apk.nameWithoutExtension}-edited.apk")
                ApkEditor.applyEdits(
                    apk = apk,
                    replacements = replacements,
                    deletions = deletions,
                    out = out,
                    workDir = File(cacheDir, "editor-work"),
                    keystore = { assets.open(SigningConfig.KEYSTORE_ASSET) },
                    storePassword = SigningConfig.password(),
                    alias = SigningConfig.ALIAS,
                    keyPassword = SigningConfig.password(),
                )
                runOnUiThread {
                    outputFile = out
                    toast("Built: ${out.name}")
                    shareOutput()
                    setBusy(false)
                }
            } catch (t: Throwable) {
                runOnUiThread { toast("Build error: ${t.message}"); setBusy(false) }
            }
        }
    }

    private fun shareOutput() {
        val file = outputFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.android.package-archive"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                getString(R.string.share),
            ),
        )
    }

    private fun refresh() {
        val labels = entries.map { e ->
            val mark = when {
                e.name in deletions -> "[del] "
                e.name in replacements -> "[edit] "
                else -> ""
            }
            "$mark${e.name}  (${e.size}B)"
        }
        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        updateState()
    }

    private fun updateState() {
        val changes = replacements.size + deletions.size
        status.text = if (apkFile == null) {
            getString(R.string.editor_hint)
        } else {
            "${entries.size} entries · $changes change(s)"
        }
        buildButton.isEnabled = apkFile != null && changes > 0
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        pickButton.isEnabled = !busy
    }

    private fun displayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) return c.getString(i)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
