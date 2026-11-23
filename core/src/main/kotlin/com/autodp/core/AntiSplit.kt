package com.autodp.core

import com.reandroid.apk.ApkBundle
import com.reandroid.apk.ApkModule
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.File

/**
 * Antisplit engine: merges a set of split APKs (base + config splits) into a single,
 * self-contained, installable APK — the same job AntiSplit-M / REAndroid APKEditor do.
 *
 * It uses ARSCLib's [ApkBundle.mergeModules] for the heavy lifting (resource table merge,
 * native lib relocation, dex collection) and then sanitizes the merged AndroidManifest so
 * the result no longer looks like a split-install app. Leaving the split markers behind is
 * the classic cause of the "App not installed" error that AntiSplit-M explicitly fixes.
 *
 * Reference behaviour (APKEditor `m` command log):
 *   - Removed-attribute : splitTypes
 *   - Removed-attribute : requiredSplitTypes
 *   - Attributes on <application> removed: isSplitRequired
 *   - Removed-element : <meta-data name="com.android.vending.splits.required">
 *
 * Pure JVM / ARSCLib: no aapt, no native tools, so it runs unchanged on Android.
 */
object AntiSplit {

    /** `<manifest>` attributes that mark an APK as part of a split-install set (by resource id). */
    private val SPLIT_MANIFEST_ATTR_IDS = listOf(
        AndroidManifest.ID_splitTypes,
        AndroidManifest.ID_requiredSplitTypes,
        AndroidManifest.ID_isFeatureSplit,
    )
    private val SPLIT_MANIFEST_ATTR_NAMES = listOf(
        AndroidManifest.NAME_splitTypes,
        AndroidManifest.NAME_requiredSplitTypes,
        AndroidManifest.NAME_isFeatureSplit,
        "configForSplit",
    )

    /** `<meta-data>` entries injected by Play that break sideloading once split info is gone. */
    private val SPLIT_META_DATA_NAMES = setOf(
        "com.android.vending.splits",
        "com.android.vending.splits.required",
        "com.android.vending.derived.apk.id",
        "com.android.stamp.source",
        "com.android.stamp.type",
    )

    /**
     * Merges every APK found under [splitDir] into one [ApkModule] and strips split metadata.
     * The returned module is still open (not written); the caller writes/injects/signs it.
     */
    fun merge(splitDir: File, log: (String) -> Unit): ApkModule {
        val apkCount = splitDir.listFiles()?.count { it.extension.equals("apk", true) } ?: 0
        require(apkCount > 0) { "No .apk modules found to merge in $splitDir" }

        val bundle = ApkBundle()
        bundle.loadApkDirectory(splitDir)
        log("Loaded $apkCount module(s)")

        val merged = bundle.mergeModules()
        // Prefer uncompressed native libs extracted at install time over runtime extraction.
        merged.setExtractNativeLibs(false)

        sanitizeSplitMetadata(merged, log)

        bundle.close()
        return merged
    }

    /** Removes every manifest trace of split installation from an already-merged module. */
    fun sanitizeSplitMetadata(module: ApkModule, log: (String) -> Unit) {
        val manifest = module.androidManifest
            ?: throw IllegalStateException("Merged APK has no AndroidManifest")

        // 1) Drop the `split` name on <manifest> (e.g. split="config.arm64_v8a").
        val manifestEl = manifest.manifestElement
        if (manifestEl.removeAttributesWithName(AndroidManifest.NAME_split)) {
            log("Removed <manifest> split name")
        }

        // 2) Drop split-type attributes from <manifest> (by id and name, to catch all encodings).
        for (id in SPLIT_MANIFEST_ATTR_IDS) manifestEl.removeAttributesWithId(id)
        for (name in SPLIT_MANIFEST_ATTR_NAMES) {
            if (manifestEl.removeAttributesWithName(name)) log("Removed-attribute : $name")
        }

        // 3) Drop isSplitRequired from <application> (by name and by resource id).
        manifest.applicationElement?.let { app ->
            app.removeAttributesWithName(AndroidManifest.NAME_isSplitRequired)
            app.removeAttributesWithId(AndroidManifest.ID_isSplitRequired)
        }

        // 4) Remove Play-injected <meta-data> that references split state.
        var removed = 0
        manifest.applicationElement?.let { app ->
            val toRemove = app.elements.asSequence().filter { el ->
                el.name == AndroidManifest.TAG_meta_data &&
                    AndroidManifestBlock.getAndroidNameValue(el) in SPLIT_META_DATA_NAMES
            }.toList()
            for (metaData in toRemove) {
                val nameValue = AndroidManifestBlock.getAndroidNameValue(metaData)
                app.removeElementsIf { it === metaData }
                log("Removed-element : <meta-data name=\"$nameValue\">")
                removed++
            }
        }
        if (removed == 0) log("No split <meta-data> to remove")

        manifest.refreshFull()
    }
}
