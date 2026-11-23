package com.autodp.injector

import com.reandroid.apk.ApkModule
import com.reandroid.app.AndroidManifest
import com.reandroid.archive.ByteInputSource

/**
 * Injects the pre-compiled DocumentsProvider dex and its <provider> manifest declaration
 * into a merged [ApkModule]. Framework attribute resource IDs are stable public values.
 */
object Injector {

    const val PROVIDER_CLASS = "com.autodp.payload.DataDocumentsProvider"
    private const val AUTHORITY_SUFFIX = ".autodp.documents"

    // Public framework android: attribute resource IDs (stable since API 1).
    private const val ID_PERMISSION = 0x01010006
    private const val ID_GRANT_URI_PERMISSIONS = 0x0101001b

    data class Injected(val packageName: String, val authority: String)

    fun inject(module: ApkModule, payloadDex: ByteArray): Injected {
        val manifest = module.androidManifest
            ?: throw IllegalStateException("Merged APK has no AndroidManifest")

        val packageName = manifest.packageName
            ?: throw IllegalStateException("AndroidManifest has no package name")
        val authority = packageName + AUTHORITY_SUFFIX

        val application = manifest.orCreateApplicationElement

        val provider = application.newElement(AndroidManifest.TAG_provider)
        provider.getOrCreateAndroidAttribute(AndroidManifest.NAME_name, AndroidManifest.ID_name)
            .setValueAsString(PROVIDER_CLASS)
        provider.getOrCreateAndroidAttribute(AndroidManifest.NAME_authorities, AndroidManifest.ID_authorities)
            .setValueAsString(authority)
        provider.getOrCreateAndroidAttribute(AndroidManifest.NAME_exported, AndroidManifest.ID_exported)
            .setValueAsBoolean(true)
        provider.getOrCreateAndroidAttribute("grantUriPermissions", ID_GRANT_URI_PERMISSIONS)
            .setValueAsBoolean(true)
        provider.getOrCreateAndroidAttribute("permission", ID_PERMISSION)
            .setValueAsString("android.permission.MANAGE_DOCUMENTS")

        val intentFilter = provider.newElement(AndroidManifest.TAG_intent_filter)
        val action = intentFilter.newElement(AndroidManifest.TAG_action)
        action.getOrCreateAndroidAttribute(AndroidManifest.NAME_name, AndroidManifest.ID_name)
            .setValueAsString("android.content.action.DOCUMENTS_PROVIDER")

        manifest.refreshFull()

        // Append the payload as the next classesN.dex so ART auto-loads it.
        val dexCount = module.listDexFiles().size
        val nextIndex = dexCount + 1
        val dexName = if (nextIndex == 1) "classes.dex" else "classes$nextIndex.dex"
        module.add(ByteInputSource(payloadDex, dexName))

        return Injected(packageName, authority)
    }
}
