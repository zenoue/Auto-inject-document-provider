package com.autodp.injector

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.reandroid.apk.ApkBundle
import java.io.File
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * End-to-end pipeline: pick split bundle -> merge -> inject DocumentsProvider -> sign
 * -> produce a single installable <package>-dp.apk.
 */
object Pipeline {

    data class Result(val outputFile: File, val packageName: String, val authority: String)

    private val BUNDLE_EXTENSIONS = setOf("xapk", "apks", "apkm", "apkx", "zip")

    fun run(context: Context, inputs: List<Uri>, log: (String) -> Unit): Result {
        require(inputs.isNotEmpty()) { "No input selected" }

        val work = File(context.cacheDir, "work_${System.currentTimeMillis()}")
        val splitDir = File(work, "splits").apply { mkdirs() }

        try {
            log("Extracting input…")
            val apkCount = materialize(context, inputs, splitDir, log)
            require(apkCount > 0) { "No .apk found in the selected file(s)" }
            log("Found $apkCount APK file(s).")

            log("Merging splits with ARSCLib…")
            val bundle = ApkBundle()
            bundle.loadApkDirectory(splitDir)
            val module = bundle.mergeModules()
            // Split-specific flags are stripped by the merge; keep native libs embedded.
            module.setExtractNativeLibs(false)

            log("Injecting DocumentsProvider…")
            val payload = context.assets.open("payload.dex").use { it.readBytes() }
            val injected = Injector.inject(module, payload)
            log("package = ${injected.packageName}")
            log("authority = ${injected.authority}")

            val unsigned = File(work, "merged-unsigned.apk")
            log("Writing merged APK…")
            module.writeApk(unsigned)
            bundle.close()

            val outputDir = context.getExternalFilesDir("output") ?: context.filesDir
            val output = File(outputDir, "${injected.packageName}-dp.apk")
            log("Signing APK…")
            Signer.sign(context, unsigned, output)

            log("Done: ${output.absolutePath}")
            return Result(output, injected.packageName, injected.authority)
        } finally {
            work.deleteRecursively()
        }
    }

    /** Copies / unzips every input into [splitDir] as flat .apk files. Returns the count. */
    private fun materialize(context: Context, inputs: List<Uri>, splitDir: File, log: (String) -> Unit): Int {
        var index = 0
        var written = 0
        for (uri in inputs) {
            val name = displayName(context, uri) ?: "input_$index"
            val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
            index++
            if (ext == "apk") {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    File(splitDir, "split_${written}.apk").outputStream().use { input.copyTo(it) }
                    written++
                }
            } else {
                // Treat as a zip-based bundle (xapk/apks/apkm/apkx/zip, or unknown).
                written += unzipApks(context, uri, splitDir, written)
            }
            if (ext.isNotEmpty() && ext !in BUNDLE_EXTENSIONS && ext != "apk") {
                log("Note: unknown extension .$ext, treated as archive.")
            }
        }
        return written
    }

    private fun unzipApks(context: Context, uri: Uri, splitDir: File, startIndex: Int): Int {
        var count = 0
        context.contentResolver.openInputStream(uri)?.use { raw ->
            ZipInputStream(raw.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.lowercase(Locale.US).endsWith(".apk")) {
                        File(splitDir, "split_${startIndex + count}.apk").outputStream().use { out ->
                            zip.copyTo(out)
                        }
                        count++
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        return count
    }

    private fun displayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return uri.lastPathSegment
    }
}
