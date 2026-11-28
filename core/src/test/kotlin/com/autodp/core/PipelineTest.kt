package com.autodp.core

import com.android.apksig.ApkVerifier
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Runs the full merge -> inject -> sign pipeline on a JVM against synthetic split APKs
 * built with ARSCLib, then verifies the output with apksig and by re-reading the manifest.
 */
class PipelineTest {

    private val pkg = "com.example.demo"

    private fun keystore(): InputStream =
        javaClass.getResourceAsStream("/debug.p12")
            ?: error("test keystore /debug.p12 not on classpath")

    /** Builds a minimal but valid APK (manifest + resources.arsc, dex only for the base). */
    private fun buildApk(file: File, split: String?) {
        val manifest = AndroidManifestBlock.empty()
        manifest.packageName = pkg
        manifest.setVersionCode(1)
        manifest.setVersionName("1.0")
        manifest.setMinSdkVersion(21)
        manifest.orCreateApplicationElement
        if (split != null) {
            manifest.manifestElement.getOrCreateAttribute("split", 0).setValueAsString(split)
        }
        manifest.refreshFull()

        val module = ApkModule()
        module.setManifest(manifest)
        val table = TableBlock()
        table.newPackage(0x7f, pkg)
        module.setTableBlock(table)
        if (split == null) {
            module.add(ByteInputSource("dummy-classes-dex".toByteArray(), "classes.dex"))
        }
        module.writeApk(file)
        module.close()
    }

    private fun zipBundle(bundle: File, apks: List<File>) {
        ZipOutputStream(bundle.outputStream().buffered()).use { zip ->
            for (apk in apks) {
                zip.putNextEntry(ZipEntry(apk.name))
                apk.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun findElement(module: ApkModule, tag: String): ResXmlElement? {
        val it = module.androidManifest.recursiveElements()
        while (it.hasNext()) {
            val e = it.next() as ResXmlElement
            if (e.name == tag) return e
        }
        return null
    }

    private fun hasAttributeValue(element: ResXmlElement, value: String): Boolean {
        val it = element.attributes
        while (it.hasNext()) {
            if (it.next().valueString == value) return true
        }
        return false
    }

    @Test
    fun mergeInjectAndSignProducesValidApk() {
        val root = File.createTempFile("autodp-test", "").let { it.delete(); it.mkdirs(); it }
        val sampleDir = File(root, "sample").apply { mkdirs() }

        val base = File(sampleDir, "base.apk")
        val split = File(sampleDir, "split_config.xxhdpi.apk")
        buildApk(base, null)
        buildApk(split, "config.xxhdpi")

        val bundle = File(sampleDir, "app.apks")
        zipBundle(bundle, listOf(base, split))

        val result = SplitApkPipeline.run(
            inputs = listOf(bundle),
            payloadDex = "dummy-payload-dex".toByteArray(),
            keystore = { keystore() },
            storePassword = SigningConfig.password(),
            alias = SigningConfig.ALIAS,
            keyPassword = SigningConfig.password(),
            workDir = File(root, "work"),
            outputDir = File(root, "out"),
            log = { println("· $it") },
        )

        assertTrue("output exists", result.output.exists() && result.output.length() > 0)
        assertEquals("merged 2 apk parts", 2, result.apkParts)
        assertEquals("package preserved", pkg, result.packageName)

        val verify = ApkVerifier.Builder(result.output).build().verify()
        assertTrue("apksig signature verified", verify.isVerified)
        assertTrue("v2 scheme", verify.isVerifiedUsingV2Scheme)
        assertTrue("v3 scheme", verify.isVerifiedUsingV3Scheme)

        val outModule = ApkModule.loadApkFile(result.output)
        try {
            val provider = findElement(outModule, "provider")
            val action = findElement(outModule, "action")
            assertNotNull("provider element present", provider)
            assertTrue(
                "provider has DocumentsProvider class",
                hasAttributeValue(provider!!, ProviderInjector.PROVIDER_CLASS),
            )
            assertTrue(
                "provider has authority",
                hasAttributeValue(provider, "$pkg.autodp.documents"),
            )
            assertTrue(
                "provider has MANAGE_DOCUMENTS permission",
                hasAttributeValue(provider, "android.permission.MANAGE_DOCUMENTS"),
            )
            assertNotNull("DOCUMENTS_PROVIDER action present", action)
            assertTrue(
                "action is DOCUMENTS_PROVIDER",
                hasAttributeValue(action!!, "android.content.action.DOCUMENTS_PROVIDER"),
            )
            assertTrue("payload dex added", outModule.listDexFiles().size >= 2)
        } finally {
            outModule.close()
        }
        root.deleteRecursively()
    }

    @Test
    fun mergeAndSignProducesSignedApkWithoutProvider() {
        val root = File.createTempFile("autodp-merge", "").let { it.delete(); it.mkdirs(); it }
        val sampleDir = File(root, "sample").apply { mkdirs() }

        val base = File(sampleDir, "base.apk")
        val split = File(sampleDir, "split_config.xxhdpi.apk")
        buildApk(base, null)
        buildApk(split, "config.xxhdpi")

        // Feed the two apks directly (as a "folder" of extracted splits).
        val result = SplitApkPipeline.mergeAndSign(
            inputs = listOf(base, split),
            keystore = { keystore() },
            storePassword = SigningConfig.password(),
            alias = SigningConfig.ALIAS,
            keyPassword = SigningConfig.password(),
            workDir = File(root, "work"),
            outputDir = File(root, "out"),
            log = { println("· $it") },
        )

        assertTrue("output exists", result.output.exists() && result.output.length() > 0)
        assertEquals("package preserved", pkg, result.packageName)
        assertEquals("no authority (no injection)", "", result.authority)

        val verify = ApkVerifier.Builder(result.output).build().verify()
        assertTrue("signed", verify.isVerified)

        val outModule = ApkModule.loadApkFile(result.output)
        try {
            // Merge-only must NOT inject a provider.
            assertNull("no provider injected", findElement(outModule, "provider"))
        } finally {
            outModule.close()
        }
        root.deleteRecursively()
    }
}
