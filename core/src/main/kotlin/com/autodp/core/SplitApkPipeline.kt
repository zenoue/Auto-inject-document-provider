package com.autodp.core

import com.android.apksig.ApkVerifier
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * End-to-end, Android-free pipeline:
 *
 *   inputs (.apk and/or bundles: xapk / apks / apkm / apkx / zip)
 *     -> extract modules
 *     -> AntiSplit.merge  (merge + strip split metadata)
 *     -> ProviderInjector (add DocumentsProvider + payload.dex)
 *     -> ApkResigner      (v1/v2/v3)
 *     -> <package>-dp.apk
 *
 * Everything is pure JVM / ARSCLib / apksig, so it is unit-tested on the JVM and runs
 * unchanged inside the Android app.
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
        spoofInstallSource: Boolean = false,
        spoofSignature: Boolean = false,
    ): Result {
        require(inputs.isNotEmpty()) { "No input selected" }

        val splitDir = File(workDir, "splits").apply { mkdirs() }

        log("Extracting input…")
        val parts = extractModules(inputs, splitDir, log)
        require(parts > 0) { "No .apk found in the selected file(s)" }
        log("Found $parts APK part(s).")

        // Capture the original signer certificate(s) BEFORE merging/re-signing (for signature spoof).
        val originalSignatures =
            if (spoofSignature) extractOriginalSignatures(splitDir, log) else emptyList()

        log("Antisplit: merging modules…")
        val module = AntiSplit.merge(splitDir, log)

        if (spoofInstallSource || spoofSignature) {
            log("Applying spoof patches…")
            BytecodeSpoofer.apply(module, spoofInstallSource, spoofSignature, originalSignatures, log)
        }

        log("Injecting DocumentsProvider…")
        val injected = ProviderInjector.inject(module, payloadDex)
        log("package   = ${injected.packageName}")
        log("authority = ${injected.authority}")

        val unsigned = File(workDir, "merged-unsigned.apk")
        log("Writing merged APK…")
        module.writeApk(unsigned)
        module.close()

        outputDir.mkdirs()
        val output = File(outputDir, "${injected.packageName}-dp.apk")
        log("Signing (apksig v1/v2/v3)…")
        ApkResigner.sign(keystore(), storePassword, alias, keyPassword, unsigned, output)

        log("Done: ${output.absolutePath}")
        return Result(output, injected.packageName, injected.authority, parts)
    }

    /** Reads the original signer certificate(s) (DER) from any signed module under [splitDir]. */
    private fun extractOriginalSignatures(splitDir: File, log: (String) -> Unit): List<ByteArray> {
        val apks = splitDir.listFiles { f -> f.extension.equals("apk", true) }?.sorted() ?: emptyList()
        for (apk in apks) {
            try {
                val result = ApkVerifier.Builder(apk).build().verify()
                if (result.isVerified) {
                    val der = result.signerCertificates.map { it.encoded }
                    if (der.isNotEmpty()) {
                        log("Captured ${der.size} original signer certificate(s) from ${apk.name}")
                        return der
                    }
                }
            } catch (_: Throwable) {
                // try next module
            }
        }
        log("No verifiable original signature found in inputs.")
        return emptyList()
    }

    /** Copies/extracts every .apk from [inputs] into [splitDir]. Returns the module count. */
    private fun extractModules(inputs: List<File>, splitDir: File, log: (String) -> Unit): Int {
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
        return parts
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
