package com.autodp.core

import com.android.apksig.ApkVerifier
import com.reandroid.apk.ApkModule
import com.reandroid.app.AndroidManifest
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Runs the full antisplit -> inject -> sign pipeline on the JVM against synthetic split
 * bundles built with ARSCLib, then verifies the output with apksig and by re-reading the
 * merged manifest. Covers both .xapk and .apkm packaging (self-generated).
 */
class PipelineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pkg = "com.example.demo"
    private val nativeLib = "lib/arm64-v8a/libnative.so"

    private fun keystore(): InputStream =
        javaClass.getResourceAsStream("/debug.p12")
            ?: error("test keystore /debug.p12 not on classpath")

    // ---- synthetic split APK generation ------------------------------------------------

    /** Base module: carries the split-install markers that antisplit must strip. */
    private fun buildBase(file: File) {
        val manifest = AndroidManifestBlock.empty()
        manifest.packageName = pkg
        manifest.setVersionCode(1)
        manifest.setVersionName("1.0")
        manifest.setMinSdkVersion(21)

        // Base-side split markers.
        manifest.manifestElement
            .getOrCreateAndroidAttribute(AndroidManifest.NAME_requiredSplitTypes, AndroidManifest.ID_requiredSplitTypes)
            .setValueAsString("config")
        val app = manifest.orCreateApplicationElement
        app.getOrCreateAndroidAttribute(AndroidManifest.NAME_isSplitRequired, AndroidManifest.ID_isSplitRequired)
            .setValueAsBoolean(true)
        // <meta-data android:name="com.android.vending.splits.required" android:value="true"/>
        val meta = app.newElement(AndroidManifest.TAG_meta_data)
        meta.getOrCreateAndroidAttribute(AndroidManifest.NAME_name, AndroidManifest.ID_name)
            .setValueAsString("com.android.vending.splits.required")
        meta.getOrCreateAndroidAttribute(AndroidManifest.NAME_value, AndroidManifest.ID_value)
            .setValueAsBoolean(true)
        manifest.refreshFull()

        writeModule(file, manifest, dex = true, withNativeLib = false)
    }

    /** A config split: carries split="config.xxx" and splitTypes, optionally a native lib. */
    private fun buildSplit(file: File, splitName: String, withNativeLib: Boolean) {
        val manifest = AndroidManifestBlock.empty()
        manifest.packageName = pkg
        manifest.setVersionCode(1)
        manifest.setVersionName("1.0")
        manifest.setMinSdkVersion(21)
        manifest.manifestElement.getOrCreateAttribute("split", 0).setValueAsString(splitName)
        manifest.manifestElement
            .getOrCreateAndroidAttribute(AndroidManifest.NAME_splitTypes, AndroidManifest.ID_splitTypes)
            .setValueAsString("config")
        manifest.orCreateApplicationElement
        manifest.refreshFull()

        writeModule(file, manifest, dex = false, withNativeLib = withNativeLib)
    }

    private fun writeModule(file: File, manifest: AndroidManifestBlock, dex: Boolean, withNativeLib: Boolean) {
        val module = ApkModule()
        module.setManifest(manifest)
        val table = TableBlock()
        table.newPackage(0x7f, pkg)
        module.setTableBlock(table)
        if (dex) module.add(ByteInputSource("dummy-classes-dex".toByteArray(), "classes.dex"))
        if (withNativeLib) module.add(ByteInputSource("\u007fELF-native-stub".toByteArray(), nativeLib))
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

    /** Produces a split bundle with the given extension (xapk / apkm / apks …). */
    private fun makeBundle(ext: String): File {
        val src = tmp.newFolder("modules_$ext")
        val base = File(src, "base.apk").also { buildBase(it) }
        val abi = File(src, "split_config.arm64_v8a.apk").also { buildSplit(it, "config.arm64_v8a", true) }
        val dpi = File(src, "split_config.xxhdpi.apk").also { buildSplit(it, "config.xxhdpi", false) }
        return File(tmp.root, "bundle.$ext").also { zipBundle(it, listOf(base, abi, dpi)) }
    }

    // ---- the actual assertions ---------------------------------------------------------

    private fun runPipeline(bundle: File): SplitApkPipeline.Result {
        val work = tmp.newFolder("work_${bundle.name}")
        val out = tmp.newFolder("out_${bundle.name}")
        return SplitApkPipeline.run(
            inputs = listOf(bundle),
            payloadDex = "dummy-payload-dex".toByteArray(),
            keystore = ::keystore,
            storePassword = "android".toCharArray(),
            alias = "autodp",
            keyPassword = "android".toCharArray(),
            workDir = work,
            outputDir = out,
            log = { println("[pipeline] $it") },
        )
    }

    private fun assertPipeline(ext: String) {
        val result = runPipeline(makeBundle(ext))
        val apk = result.output
        assertTrue("[$ext] output APK should exist", apk.isFile)
        assertEquals("[$ext] package preserved", pkg, result.packageName)
        assertEquals("[$ext] all 3 modules found", 3, result.apkParts)

        // 1) Signature verifies with apksig (v1 + v2 + v3).
        val verify = ApkVerifier.Builder(apk).build().verify()
        assertTrue("[$ext] apksig must verify", verify.isVerified)
        assertTrue("[$ext] v1 scheme", verify.isVerifiedUsingV1Scheme)
        assertTrue("[$ext] v2 scheme", verify.isVerifiedUsingV2Scheme)
        assertTrue("[$ext] v3 scheme", verify.isVerifiedUsingV3Scheme)

        // 2) Re-read the merged manifest from the signed APK.
        val module = ApkModule.loadApkFile(apk)
        val manifest = module.androidManifest
        assertEquals("[$ext] package preserved in manifest", pkg, manifest.packageName)

        val manifestEl = manifest.manifestElement
        val app = manifest.applicationElement!!

        // 2a) Antisplit: every split marker removed.
        assertNull("[$ext] <manifest> split removed", manifestEl.searchAttributeByName("split"))
        assertNull("[$ext] splitTypes removed", manifestEl.searchAttributeByResourceId(AndroidManifest.ID_splitTypes))
        assertNull("[$ext] requiredSplitTypes removed",
            manifestEl.searchAttributeByResourceId(AndroidManifest.ID_requiredSplitTypes))
        assertNull("[$ext] isSplitRequired removed",
            app.searchAttributeByResourceId(AndroidManifest.ID_isSplitRequired))
        val splitMeta = app.elements.asSequence().any {
            it.name == AndroidManifest.TAG_meta_data &&
                AndroidManifestBlock.getAndroidNameValue(it) == "com.android.vending.splits.required"
        }
        assertTrue("[$ext] vending split meta-data removed", !splitMeta)

        // 2b) Provider injected correctly.
        val provider = app.elements.asSequence().firstOrNull {
            it.name == AndroidManifest.TAG_provider &&
                AndroidManifestBlock.getAndroidNameValue(it) == ProviderInjector.PROVIDER_CLASS
        }
        assertNotNull("[$ext] DataDocumentsProvider present", provider)
        assertEquals(
            "[$ext] authority",
            "$pkg.autodp.documents",
            provider!!.searchAttributeByResourceId(AndroidManifest.ID_authorities).valueAsString,
        )
        // MANAGE_DOCUMENTS permission (android:permission = 0x01010006).
        assertEquals(
            "[$ext] MANAGE_DOCUMENTS permission",
            "android.permission.MANAGE_DOCUMENTS",
            provider.searchAttributeByResourceId(0x01010006).valueAsString,
        )
        // DOCUMENTS_PROVIDER intent action.
        val action = provider.getElement(AndroidManifest.TAG_intent_filter)?.getElement(AndroidManifest.TAG_action)
        assertNotNull("[$ext] intent-filter action present", action)
        assertEquals(
            "[$ext] DOCUMENTS_PROVIDER action",
            "android.content.action.DOCUMENTS_PROVIDER",
            AndroidManifestBlock.getAndroidNameValue(action),
        )

        // 2c) Payload dex added (base classes.dex + payload = 2).
        assertTrue("[$ext] payload dex added (>=2)", module.listDexFiles().size >= 2)

        // 2d) Native lib from the config split carried into the merged APK.
        assertTrue("[$ext] native lib merged", module.containsFile(nativeLib))

        module.close()
    }

    @Test
    fun antisplit_inject_sign_from_xapk() = assertPipeline("xapk")

    @Test
    fun antisplit_inject_sign_from_apkm() = assertPipeline("apkm")
}
