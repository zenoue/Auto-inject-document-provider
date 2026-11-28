package com.autodp.core

import com.reandroid.apk.ApkBundle
import com.reandroid.apk.ApkModule
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Android-free pipeline over a set of inputs (apk files and/or zip bundles xapk/apks/apkm/apkx).
 *
 * - [run]: merge -> inject DocumentsProvider -> sign  (produces <package>-dp.apk)
 * - [mergeAndSign]: merge -> sign only, no injection  (produces <package>-merged.apk)
 */
object SplitApkPipeline {

    data class Result(
        val output: File,
        val packageName: String,
        val authority: String,
        val apkParts: Int,
    )

    private val BUNDLE_EXTENSIONS = setOf("xapk", "apks", "apkm", "apkx", "zip")

    /** Merge -> inject DocumentsProvider -> sign. */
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
        val merged = merge(inputs, workDir, log)
        log("Injecting DocumentsProvider…")
        val injected = ProviderInjector.inject(merged.module, payloadDex)
        log("package = ${injected.packageName}")
        log("authority = ${injected.authority}")
        return sign(merged, injected.packageName, injected.authority, "-dp.apk",
            keystore, storePassword, alias, keyPassword, outputDir, workDir, log)
    }

    /** Merge a folder/list of split apks into one signed apk, WITHOUT injecting anything. */
    fun mergeAndSign(
        inputs: List<File>,
        keystore: () -> InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        workDir: File,
        outputDir: File,
        log: (String) -> Unit,
    ): Result {
        val merged = merge(inputs, workDir, log)
        val packageName = merged.module.androidManifest?.packageName ?: "app"
        log("package = $packageName")
        return sign(merged, packageName, "", "-merged.apk",
            keystore, storePassword, alias, keyPassword, outputDir, workDir, log)
    }

    private class Merged(val bundle: ApkBundle, val module: ApkModule, val parts: Int)

    private fun merge(inputs: List<File>, workDir: File, log: (String) -> Unit): Merged {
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
        return Merged(bundle, module, parts)
    }

    private fun sign(
        merged: Merged,
        packageName: String,
        authority: String,
        suffix: String,
        keystore: () -> InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        outputDir: File,
        workDir: File,
        log: (String) -> Unit,
    ): Result {
        val unsigned = File(workDir, "merged-unsigned.apk")
        log("Writing merged APK…")
        merged.module.writeApk(unsigned)
        merged.bundle.close()

        outputDir.mkdirs()
        val output = File(outputDir, "$packageName$suffix")
        log("Signing…")
        ApkResigner.sign(keystore(), storePassword, alias, keyPassword, unsigned, output)

        log("Done: ${output.absolutePath}")
        return Result(output, packageName, authority, merged.parts)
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
