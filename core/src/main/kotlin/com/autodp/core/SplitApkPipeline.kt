package com.autodp.core

import com.reandroid.apk.ApkBundle
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * End-to-end, Android-free pipeline:
 * inputs (apk files and/or zip bundles xapk/apks/apkm/apkx) -> merge -> inject DocumentsProvider
 * -> sign -> single installable <package>-dp.apk.
 */
object SplitApkPipeline {

    data class Result(
        val output: File,
        val packageName: String,
        val authority: String,
        val apkParts: Int,
    )

    private val BUNDLE_EXTENSIONS = setOf("xapk", "apks", "apkm", "apkx", "zip")

    fun run(
        inputs: List<File>,
        payloadDex: ByteArray,
        keystore: () -> InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        workDir: File,
        outputDir: File,
        log: (String) -> Unit,
    ): Result {
        require(inputs.isNotEmpty()) { "No input selected" }

        val splitDir = File(workDir, "splits").apply { mkdirs() }

        log("Extracting input…")
        var parts = 0
        for (file in inputs) {
            val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
            parts += if (ext == "apk") {
                file.copyTo(File(splitDir, "split_$parts.apk"), overwrite = true)
                1
            } else {
                if (ext.isNotEmpty() && ext !in BUNDLE_EXTENSIONS) {
                    log("Note: unknown extension .$ext, treated as archive.")
                }
                unzipApks(file, splitDir, parts)
            }
        }
        require(parts > 0) { "No .apk found in the selected file(s)" }
        log("Found $parts APK part(s).")

        log("Merging with ARSCLib…")
        val bundle = ApkBundle()
        bundle.loadApkDirectory(splitDir)
        val module = bundle.mergeModules()
        module.setExtractNativeLibs(false)

        log("Injecting DocumentsProvider…")
        val injected = ProviderInjector.inject(module, payloadDex)
        log("package = ${injected.packageName}")
        log("authority = ${injected.authority}")

        val unsigned = File(workDir, "merged-unsigned.apk")
        log("Writing merged APK…")
        module.writeApk(unsigned)
        bundle.close()

        outputDir.mkdirs()
        val output = File(outputDir, "${injected.packageName}-dp.apk")
        log("Signing…")
        ApkResigner.sign(keystore(), storePassword, alias, keyPassword, unsigned, output)

        log("Done: ${output.absolutePath}")
        return Result(output, injected.packageName, injected.authority, parts)
    }

    private fun unzipApks(file: File, splitDir: File, startIndex: Int): Int {
        var count = 0
        ZipInputStream(file.inputStream().buffered()).use { zip ->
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
        return count
    }
}
