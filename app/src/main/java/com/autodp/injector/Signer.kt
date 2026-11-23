package com.autodp.injector

import android.content.Context
import com.android.apksig.ApkSigner
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * Signs an APK with the bundled debug keystore (PKCS12 in assets/debug.p12).
 * Produces a v1 + v2 + v3 signed, installable APK.
 */
object Signer {

    private const val KEYSTORE_ASSET = "debug.p12"
    private const val ALIAS = "autodp"
    private val PASSWORD = "android".toCharArray()

    fun sign(context: Context, input: File, output: File) {
        val keyStore = KeyStore.getInstance("PKCS12")
        context.assets.open(KEYSTORE_ASSET).use { keyStore.load(it, PASSWORD) }

        val privateKey = keyStore.getKey(ALIAS, PASSWORD) as PrivateKey
        val certificate = keyStore.getCertificate(ALIAS) as X509Certificate

        val signerConfig = ApkSigner.SignerConfig.Builder(ALIAS, privateKey, listOf(certificate)).build()

        if (output.exists()) output.delete()

        val signer = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(input)
            .setOutputApk(output)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
        signer.sign()
    }
}
