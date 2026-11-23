package com.autodp.core

import com.reandroid.apk.ApkModule
import com.reandroid.app.AndroidManifest
import com.reandroid.archive.ByteInputSource

/**
 * Injects the pre-compiled [DataDocumentsProvider] dex and its `<provider>` manifest entry
 * into a merged [ApkModule]. This is the "InjectDocumentsProvider" technique (as used by
 * MT Manager): add one standalone dex + register a DocumentsProvider so the patched app's
 * private directories surface in the system Files app and any SAF client.
 *
 * Pure ARSCLib, no aapt — works identically on desktop and Android.
 */
object ProviderInjector {

    /** Fully-qualified name of the provider class shipped in payload.dex. */
    const val PROVIDER_CLASS = "com.autodp.payload.DataDocumentsProvider"

    /** Authority suffix appended to the host package name (unique per app). */
    private const val AUTHORITY_SUFFIX = ".autodp.documents"

    /** Public framework `android:` attribute resource ids (stable since API 1). */
    private const val ID_PERMISSION = 0x01010006
    private const val ID_GRANT_URI_PERMISSIONS = 0x0101001b

    private const val PERMISSION_MANAGE_DOCUMENTS = "android.permission.MANAGE_DOCUMENTS"
    private const val ACTION_DOCUMENTS_PROVIDER = "android.content.action.DOCUMENTS_PROVIDER"

    data class Injected(val packageName: String, val authority: String)

    fun inject(module: ApkModule, payloadDex: ByteArray): Injected {
        val manifest = module.androidManifest
            ?: throw IllegalStateException("Merged APK has no AndroidManifest")

        val packageName = manifest.packageName
            ?: throw IllegalStateException("AndroidManifest has no package name")
        val authority = packageName + AUTHORITY_SUFFIX

        val application = manifest.orCreateApplicationElement

        // <provider android:name=... android:authorities=... android:exported="true"
        //           android:grantUriPermissions="true"
        //           android:permission="android.permission.MANAGE_DOCUMENTS">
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
            .setValueAsString(PERMISSION_MANAGE_DOCUMENTS)

        // <intent-filter><action android:name="android.content.action.DOCUMENTS_PROVIDER"/></intent-filter>
        val intentFilter = provider.newElement(AndroidManifest.TAG_intent_filter)
        val action = intentFilter.newElement(AndroidManifest.TAG_action)
        action.getOrCreateAndroidAttribute(AndroidManifest.NAME_name, AndroidManifest.ID_name)
            .setValueAsString(ACTION_DOCUMENTS_PROVIDER)

        manifest.refreshFull()

        // Append the payload as the next classesN.dex so ART auto-loads it alongside the app's own dex.
        val nextIndex = module.listDexFiles().size + 1
        val dexName = if (nextIndex == 1) "classes.dex" else "classes$nextIndex.dex"
        module.add(ByteInputSource(payloadDex, dexName))

        return Injected(packageName, authority)
    }
}
