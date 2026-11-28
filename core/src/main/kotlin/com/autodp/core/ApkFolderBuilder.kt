package com.autodp.core

import com.reandroid.apk.ApkModule
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Repacks a directory that is an *extracted (unzipped) APK* — i.e. a folder whose top level
 * holds AndroidManifest.xml, classes*.dex, res/, lib/, resources.arsc, etc. — back into a
 * single signed APK. The manifest and resources are kept in their original binary form
 * (this is a re-zip, not a recompile).
 */
object ApkFolderBuilder {

    data class Result(val output: File, val packageName: String, val fileCount: Int)

    private val SIGNATURE_ENTRY =
        Regex("^META-INF/.*\\.(SF|RSA|DSA|EC)$|^META-INF/MANIFEST\\.MF$", RegexOption.IGNORE_CASE)

    /** True if [dir] looks like an extracted APK (has a top-level AndroidManifest.xml). */
    fun looksLikeExtractedApk(dir: File): Boolean =
        File(dir, "AndroidManifest.xml").isFile

    fun buildAndSign(
        sourceDir: File,
        outputDir: File,
        workDir: File,
        keystore: () -> InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        log: (String) -> Unit = {},
    ): Result {
        require(sourceDir.isDirectory) { "Not a directory: $sourceDir" }
        workDir.mkdirs()
        val unsigned = File(workDir, "packed-unsigned.apk")

        val base = sourceDir.toPath()
        var count = 0
        log("Đóng gói cây thư mục…")
        ZipOutputStream(unsigned.outputStream().buffered()).use { zos ->
            sourceDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = base.relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                if (SIGNATURE_ENTRY.matches(rel)) return@forEach // re-created by the signer
                writeEntry(zos, rel, file, stored = shouldStore(rel))
                count++
            }
        }
        require(count > 0) { "Thư mục rỗng, không có file để đóng gói" }
        log("Đã thêm $count file")

        val packageName = readPackageName(unsigned) ?: sourceDir.name
        log("package = $packageName")

        outputDir.mkdirs()
        val output = File(outputDir, "$packageName.apk")
        log("Ký…")
        ApkResigner.sign(keystore(), storePassword, alias, keyPassword, unsigned, output)
        log("Xong: ${output.absolutePath}")
        return Result(output, packageName, count)
    }

    /** resources.arsc and native libs must stay uncompressed (STORED) for modern Android. */
    private fun shouldStore(rel: String): Boolean {
        val lower = rel.lowercase(Locale.US)
        return lower == "resources.arsc" || lower.endsWith(".so")
    }

    private fun readPackageName(apk: File): String? = try {
        val module = ApkModule.loadApkFile(apk)
        try {
            module.androidManifest?.packageName
        } finally {
            module.close()
        }
    } catch (t: Throwable) {
        null
    }

    private fun writeEntry(zos: ZipOutputStream, name: String, file: File, stored: Boolean) {
        val entry = ZipEntry(name)
        if (stored) {
            val data = file.readBytes()
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            entry.crc = CRC32().apply { update(data) }.value
            zos.putNextEntry(entry)
            zos.write(data)
        } else {
            entry.method = ZipEntry.DEFLATED
            zos.putNextEntry(entry)
            file.inputStream().buffered().use { it.copyTo(zos) }
        }
        zos.closeEntry()
    }
}
