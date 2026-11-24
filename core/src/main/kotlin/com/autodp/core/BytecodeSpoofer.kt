package com.autodp.core

import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.dex.key.MethodKey
import com.reandroid.dex.model.DexFile
import com.reandroid.dex.model.DexInstruction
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
            try {
                val bytes = dex.openStream().use { it.readBytes() }
                val (patched, count) = patchDex(bytes, redirects)
                if (count > 0) {
                    module.removeInputSource(name)
                    module.add(ByteInputSource(patched, name))
                    log("Spoof: patched $name ($count call site(s))")
                }
                total += count
            } catch (oom: OutOfMemoryError) {
                log("Spoof: skipped $name — too large to patch (out of memory). APK still built.")
            } catch (t: Throwable) {
                log("Spoof: skipped $name — ${t.message}. APK still built.")
            }
        }
        log("Spoof: $total call site(s) redirected in total.")
        return total
    }

    /** Rewrites matching invoke call sites in a single dex. Returns (bytes, redirectedCount). */
    fun patchDex(bytes: ByteArray, redirects: Map<String, String>): Pair<ByteArray, Int> {
        // Cheap pre-scan: if none of the target method names appear in this dex's raw bytes,
        // skip the expensive full-model load entirely. Most dex files in a big app don't
        // reference these methods, so this avoids loading them (and the OOM that caused).
        val targetNames = redirects.keys.map { methodNameOf(it) }.distinct()
        if (targetNames.none { bytesContains(bytes, it) }) return bytes to 0

        val dex = DexFile.read(bytes)
        // Collect only the matching instructions (tiny), not a snapshot of every instruction.
        val matches = ArrayList<DexInstruction>()
        val helpers = ArrayList<String>()
        val iterator = dex.dexInstructions
        while (iterator.hasNext()) {
            val ins = iterator.next()
            val key = try {
                ins.key
            } catch (_: Throwable) {
                null
            }
            if (key !is MethodKey) continue
            val helper = redirects[key.toString()] ?: continue
            matches.add(ins)
            helpers.add(helper)
        }
        if (matches.isEmpty()) return bytes to 0

        for (i in matches.indices) {
            val ins = matches[i]
            val registers = ins.registers.joinToString(", ") { "v$it" }
            ins.replaceWithSmali("invoke-static {$registers}, ${helpers[i]}")
        }
        dex.refreshFull()
        val out = ByteArrayOutputStream(bytes.size)
        dex.write(out)
        return out.toByteArray() to matches.size
    }

    /** Extracts the bare method name from a full method key `Lx/Y;->name(args)ret`. */
    private fun methodNameOf(methodKey: String): String {
        val start = methodKey.indexOf("->")
        val open = methodKey.indexOf('(', startIndex = if (start >= 0) start else 0)
        return if (start >= 0 && open > start) methodKey.substring(start + 2, open) else methodKey
    }

    /** Allocation-free ASCII substring search over a byte array. */
    private fun bytesContains(haystack: ByteArray, needle: String): Boolean {
        val n = needle.length
        if (n == 0) return true
        val limit = haystack.size - n
        var i = 0
        while (i <= limit) {
            var j = 0
            while (j < n && haystack[i + j] == needle[j].code.toByte()) j++
            if (j == n) return true
            i++
        }
        return false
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
