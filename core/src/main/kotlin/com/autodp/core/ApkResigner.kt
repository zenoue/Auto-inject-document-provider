package com.autodp.core

import com.android.apksig.ApkSigner
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * Signs an APK with a PKCS12 keystore, producing a v1 + v2 + v3 signed, installable APK.
 *
 * Note on tooling: `apktool` itself does NOT sign APKs (it only decodes/rebuilds). The real
 * signer is Google's apksig (the library behind `apksigner`), which is what we use here so the
 * whole flow runs on-device with no native binaries.
 */
object ApkResigner {

    fun sign(
        keystore: InputStream,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
        input: File,
        output: File,
    ) {
        val keyStore = KeyStore.getInstance("PKCS12")
        keystore.use { keyStore.load(it, storePassword) }

        val privateKey = keyStore.getKey(alias, keyPassword) as PrivateKey
        val certificate = keyStore.getCertificate(alias) as X509Certificate

        val signerConfig = ApkSigner.SignerConfig.Builder(alias, privateKey, listOf(certificate)).build()

        if (output.exists()) output.delete()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(input)
            .setOutputApk(output)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
    }
}
