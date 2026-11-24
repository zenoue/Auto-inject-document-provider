package com.autodp.core

import com.reandroid.dex.key.MethodKey
import com.reandroid.dex.model.DexFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Verifies the bytecode spoofer rewrites the right call sites. A tiny class is assembled from
 * smali, patched, re-read, and its instruction method-keys are asserted.
 */
class SpooferTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val smali = """
        .class public LCheckSig;
        .super Ljava/lang/Object;

        .method public static run(Landroid/content/pm/PackageManager;Ljava/lang/String;)V
            .locals 2
            invoke-virtual {p0, p1}, Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            const/16 v1, 0x40
            invoke-virtual {p0, p1, v1}, Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
            move-result-object v0
            return-void
        .end method
    """.trimIndent()

    private fun buildDex(): ByteArray {
        val dir = tmp.newFolder("smali")
        File(dir, "CheckSig.smali").writeText(smali)
        val dex = DexFile.createDefault()
        dex.parseSmaliDirectory(dir)
        dex.refreshFull()
        val out = ByteArrayOutputStream()
        dex.write(out)
        return out.toByteArray()
    }

    private fun methodKeys(bytes: ByteArray): List<String> {
        val dex = DexFile.read(bytes)
        return dex.dexInstructions.asSequence()
            .mapNotNull { ins -> (runCatching { ins.key }.getOrNull() as? MethodKey)?.toString() }
            .toList()
    }

    @Test
    fun redirects_install_source_and_signature_calls() {
        val redirects = BytecodeSpoofer.redirectsFor(spoofInstallSource = true, spoofSignature = true)
        val (patched, count) = BytecodeSpoofer.patchDex(buildDex(), redirects)

        assertEquals("two call sites redirected", 2, count)

        val keys = methodKeys(patched)
        assertTrue(
            "installer call now points to Spoof",
            keys.any { it == "Lcom/autodp/payload/Spoof;->getInstallerPackageName(Landroid/content/pm/PackageManager;Ljava/lang/String;)Ljava/lang/String;" },
        )
        assertTrue(
            "getPackageInfo call now points to Spoof",
            keys.any { it == "Lcom/autodp/payload/Spoof;->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;" },
        )
        assertFalse(
            "no original PackageManager.getInstallerPackageName call remains",
            keys.any { it == "Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;" },
        )
        assertFalse(
            "no original PackageManager.getPackageInfo call remains",
            keys.any { it == "Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;" },
        )
    }

    @Test
    fun install_source_only_leaves_getPackageInfo_untouched() {
        val redirects = BytecodeSpoofer.redirectsFor(spoofInstallSource = true, spoofSignature = false)
        val (patched, count) = BytecodeSpoofer.patchDex(buildDex(), redirects)

        assertEquals("only the installer call redirected", 1, count)
        val keys = methodKeys(patched)
        assertTrue(
            "getPackageInfo stays original",
            keys.any { it == "Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;" },
        )
    }
}
