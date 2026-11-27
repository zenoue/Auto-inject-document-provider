package com.autodp.core

import com.android.apksig.ApkVerifier
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream

/** Verifies browsing and editing APK entries, then repacking + re-signing. */
class EditorTest {

    private val pkg = "com.example.editor"

    private fun keystore(): InputStream =
        javaClass.getResourceAsStream("/debug.p12") ?: error("test keystore missing")

    private fun buildApk(file: File, assets: Map<String, ByteArray>) {
        val manifest = AndroidManifestBlock.empty()
        manifest.packageName = pkg
        manifest.setVersionCode(1)
        manifest.setMinSdkVersion(21)
        manifest.orCreateApplicationElement
        manifest.refreshFull()

        val module = ApkModule()
        module.setManifest(manifest)
        val table = TableBlock()
        table.newPackage(0x7f, pkg)
        module.setTableBlock(table)
        module.add(ByteInputSource("dummy-dex".toByteArray(), "classes.dex"))
        for ((name, data) in assets) {
            module.add(ByteInputSource(data, name))
        }
        module.writeApk(file)
        module.close()
    }

    @Test
    fun browseEditRepackAndSign() {
        val root = File.createTempFile("autodp-editor", "").let { it.delete(); it.mkdirs(); it }
        val apk = File(root, "sample.apk")
        buildApk(
            apk,
            mapOf(
                "assets/config.json" to "{\"v\":1}".toByteArray(),
                "assets/old.txt" to "remove me".toByteArray(),
            ),
        )

        // Browse
        val entries = ApkEditor.listEntries(apk)
        val names = entries.map { it.name }
        assertTrue("manifest listed", names.contains("AndroidManifest.xml"))
        assertTrue("asset listed", names.contains("assets/config.json"))
        assertTrue("config.json is text", ApkEditor.isTextName("assets/config.json"))
        assertFalse("manifest not text", ApkEditor.isTextName("AndroidManifest.xml"))

        // Read
        assertArrayEquals("{\"v\":1}".toByteArray(), ApkEditor.readEntry(apk, "assets/config.json"))

        // Edit: replace config, add new asset, delete old
        val out = File(root, "edited.apk")
        ApkEditor.applyEdits(
            apk = apk,
            replacements = mapOf(
                "assets/config.json" to "{\"v\":2}".toByteArray(),
                "assets/new.txt" to "hello".toByteArray(),
            ),
            deletions = setOf("assets/old.txt"),
            out = out,
            workDir = File(root, "work"),
            keystore = { keystore() },
            storePassword = SigningConfig.password(),
            alias = SigningConfig.ALIAS,
            keyPassword = SigningConfig.password(),
        )

        // Verify signature
        val verify = ApkVerifier.Builder(out).build().verify()
        assertTrue("signed", verify.isVerified)

        // Verify edits persisted
        assertArrayEquals("{\"v\":2}".toByteArray(), ApkEditor.readEntry(out, "assets/config.json"))
        assertArrayEquals("hello".toByteArray(), ApkEditor.readEntry(out, "assets/new.txt"))
        val outNames = ApkEditor.listEntries(out).map { it.name }
        assertFalse("old asset deleted", outNames.contains("assets/old.txt"))
        assertTrue("manifest preserved", outNames.contains("AndroidManifest.xml"))
        assertTrue("dex preserved", outNames.contains("classes.dex"))

        root.deleteRecursively()
    }
}
