package com.autodp.core

import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.dex.key.MethodKey
import com.reandroid.dex.model.DexFile
import java.io.ByteArrayOutputStream

/**
 * Bytecode "spoof" patcher (the ReVanced / Morphe technique), implemented with ARSCLib's dex
 * engine so it runs on-device. It rewrites selected call sites in the target app's dex to call
 * our [helper][ProviderInjector.PROVIDER_CLASS]-sibling `com.autodp.payload.Spoof` instead:
 *
 *  - Spoof install source: `PackageManager.getInstallerPackageName` and `InstallSourceInfo.*`
 *    now report `com.android.vending`.
 *  - Spoof signature: `PackageManager.getPackageInfo(..., GET_SIGNATURES/GET_SIGNING_CERTIFICATES)`
 *    returns the app's ORIGINAL signer certificate (embedded as an asset at patch time).
 *
 * Only in-process checks inside the target app are affected. This does NOT defeat Play Integrity /
 * SafetyNet hardware attestation or any out-of-process signature check.
 *
 * Each `invoke-virtual {regs}, Target;->m(args)ret` is rewritten to
 * `invoke-static {regs}, LSpoof;->m(Target, args)ret` — identical registers and return type.
 */
object BytecodeSpoofer {

    private const val HELPER = "Lcom/autodp/payload/Spoof;"

    /** target method key -> replacement static helper key (same registers, same return). */
    private val INSTALL_SOURCE_REDIRECTS = mapOf(
        "Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;"
            to "$HELPER->getInstallerPackageName(Landroid/content/pm/PackageManager;Ljava/lang/String;)Ljava/lang/String;",
        "Landroid/content/pm/InstallSourceInfo;->getInstallingPackageName()Ljava/lang/String;"
            to "$HELPER->getInstallingPackageName(Landroid/content/pm/InstallSourceInfo;)Ljava/lang/String;",
        "Landroid/content/pm/InstallSourceInfo;->getInitiatingPackageName()Ljava/lang/String;"
            to "$HELPER->getInitiatingPackageName(Landroid/content/pm/InstallSourceInfo;)Ljava/lang/String;",
        "Landroid/content/pm/InstallSourceInfo;->getOriginatingPackageName()Ljava/lang/String;"
            to "$HELPER->getOriginatingPackageName(Landroid/content/pm/InstallSourceInfo;)Ljava/lang/String;",
    )

    private val SIGNATURE_REDIRECTS = mapOf(
        "Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
            to "$HELPER->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;",
        "Landroid/content/pm/PackageManager;->getPackageInfo(Landroid/content/pm/VersionedPackage;I)Landroid/content/pm/PackageInfo;"
            to "$HELPER->getPackageInfo(Landroid/content/pm/PackageManager;Landroid/content/pm/VersionedPackage;I)Landroid/content/pm/PackageInfo;",
    )

    /**
     * Applies the requested spoofs to every dex in [module].
     * MUST run before the payload dex is injected, so the helper's own calls are not rewritten.
     * Returns the total number of redirected call sites.
     */
    /** The call-site redirect table for the requested spoofs (used by [apply] and tests). */
    fun redirectsFor(spoofInstallSource: Boolean, spoofSignature: Boolean): Map<String, String> {
        val redirects = HashMap<String, String>()
        if (spoofInstallSource) redirects.putAll(INSTALL_SOURCE_REDIRECTS)
        if (spoofSignature) redirects.putAll(SIGNATURE_REDIRECTS)
        return redirects
    }

    fun apply(
        module: ApkModule,
        spoofInstallSource: Boolean,
        spoofSignature: Boolean,
        originalSignatures: List<ByteArray>,
        log: (String) -> Unit,
    ): Int {
        val doSignature = spoofSignature && originalSignatures.isNotEmpty()
        if (spoofSignature && !doSignature) {
            log("Signature spoof requested but no original signature was found — skipped.")
        }
        if (doSignature) {
            embedSignatures(module, originalSignatures, log)
        }

        val redirects = redirectsFor(spoofInstallSource, doSignature)
        if (redirects.isEmpty()) return 0

        var total = 0
        for (dex in module.listDexFiles()) {
            val name = dex.alias
            val bytes = dex.openStream().use { it.readBytes() }
            val (patched, count) = patchDex(bytes, redirects)
            if (count > 0) {
                module.removeInputSource(name)
                module.add(ByteInputSource(patched, name))
                log("Spoof: patched $name ($count call site(s))")
            }
            total += count
        }
        log("Spoof: $total call site(s) redirected in total.")
        return total
    }

    /** Rewrites matching invoke call sites in a single dex. Returns (bytes, redirectedCount). */
    fun patchDex(bytes: ByteArray, redirects: Map<String, String>): Pair<ByteArray, Int> {
        val dex = DexFile.read(bytes)
        var count = 0
        // Snapshot all instructions before editing to avoid mutating during iteration.
        val instructions = dex.dexInstructions.asSequence().toList()
        for (ins in instructions) {
            val key = try {
                ins.key
            } catch (_: Throwable) {
                null
            }
            if (key !is MethodKey) continue
            val helper = redirects[key.toString()] ?: continue
            val registers = ins.registers.joinToString(", ") { "v$it" }
            ins.replaceWithSmali("invoke-static {$registers}, $helper")
            count++
        }
        if (count == 0) return bytes to 0
        dex.refreshFull()
        val out = ByteArrayOutputStream()
        dex.write(out)
        return out.toByteArray() to count
    }

    /** Embeds the original signer certificates as assets the runtime helper reads back. */
    private fun embedSignatures(module: ApkModule, signatures: List<ByteArray>, log: (String) -> Unit) {
        module.add(ByteInputSource(signatures.size.toString().toByteArray(), "assets/autodp_sig_count"))
        signatures.forEachIndexed { index, der ->
            module.add(ByteInputSource(der, "assets/autodp_sig_$index"))
        }
        log("Spoof: embedded ${signatures.size} original signer certificate(s).")
    }
}
