package com.autodp.core

import com.reandroid.apk.ApkModule
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Browse and edit the entries inside an APK, then repack and re-sign.
 * Pure JVM (java.util.zip + ARSCLib for manifest decoding); unit-testable.
 */
object ApkEditor {

    data class ApkEntry(
        val name: String,
        val size: Long,
        val compressedSize: Long,
        val stored: Boolean,
    ) {
        val isLikelyText: Boolean get() = isTextName(name)
    }

    private val TEXT_EXT = setOf(
        "txt", "json", "xml", "properties", "md", "csv", "ini", "js", "html", "htm",
        "css", "yml", "yaml", "version", "cfg", "conf", "pem", "sql", "map", "svg",
    )
    private val SIGNATURE_ENTRY =
        Regex("^META-INF/.*\\.(SF|RSA|DSA|EC)$|^META-INF/MANIFEST\\.MF$", RegexOption.IGNORE_CASE)

    fun listEntries(apk: File): List<ApkEntry> {
        ZipFile(apk).use { zip ->
            return zip.entries().asSequence()
                .filter { !it.isDirectory }
                .map { ApkEntry(it.name, it.size, it.compressedSize, it.method == ZipEntry.STORED) }
                .sortedBy { it.name.lowercase(Locale.US) }
                .toList()
        }
    }

    fun readEntry(apk: File, name: String): ByteArray {
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry(name) ?: throw IllegalArgumentException("No such entry: $name")
            zip.getInputStream(entry).use { return it.readBytes() }
        }
    }

    /** AndroidManifest.xml is binary; everything else is editable as text when its extension looks textual. */
    fun isTextName(name: String): Boolean {
        if (name.equals("AndroidManifest.xml", ignoreCase = true)) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in TEXT_EXT
    }

    /** Best-effort decode of the binary AndroidManifest to readable XML (read-only). */
    fun decodeManifestXml(apk: File): String {
        return try {
            val module = ApkModule.loadApkFile(apk)
            try {
                module.androidManifest?.serializeToXml() ?: "(no manifest)"
            } finally {
                module.close()
            }
        } catch (t: Throwable) {
            "(could not decode manifest: ${t.message})"
        }
    }

    /**
     * Repacks [apk] applying [replacements] (name -> new bytes; adds or overwrites) and
     * [deletions] (entry names to drop), strips any existing JAR signature, then signs to [out].
     */
    fun applyEdits(
        apk: File,
        replacements: Map<String, ByteArray>,
        deletions: Set<String>,
        out: File,
        workDir: File,
        keystore: () -> InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        log: (String) -> Unit = {},
    ) {
        workDir.mkdirs()
        val unsigned = File(workDir, "edited-unsigned.apk")
        val written = HashSet<String>()

        ZipFile(apk).use { zip ->
            ZipOutputStream(unsigned.outputStream().buffered()).use { zos ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (name in deletions) continue
                    if (SIGNATURE_ENTRY.matches(name)) continue // re-created by signer
                    val data = replacements[name] ?: zip.getInputStream(entry).use { it.readBytes() }
                    writeEntry(zos, name, data, keepStored = entry.method == ZipEntry.STORED)
                    written.add(name)
                }
                for ((name, data) in replacements) {
                    if (name in written || name in deletions) continue
                    if (SIGNATURE_ENTRY.matches(name)) continue
                    writeEntry(zos, name, data, keepStored = false)
                    written.add(name)
                }
            }
        }
        log("Repacked ${written.size} entries")

        if (out.exists()) out.delete()
        ApkResigner.sign(keystore(), storePassword, alias, keyPassword, unsigned, out)
        log("Signed: ${out.name}")
    }

    private fun writeEntry(zos: ZipOutputStream, name: String, data: ByteArray, keepStored: Boolean) {
        val entry = ZipEntry(name)
        if (keepStored) {
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            val crc = CRC32().apply { update(data) }
            entry.crc = crc.value
        } else {
            entry.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }
}
