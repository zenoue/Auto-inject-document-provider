package com.autodp.core

/**
 * Default signing identity for every APK this project produces.
 *
 * Standing convention: all APK output is signed as "nphzenoue12092002".
 * The bundled keystore (assets/debug.p12) is a legacy-mode PKCS12 so Android's
 * BouncyCastle can load it on-device.
 */
object SigningConfig {
    const val KEYSTORE_ASSET = "debug.p12"
    const val ALIAS = "nphzenoue12092002"
    const val PASSWORD = "nphzenoue12092002"

    fun password(): CharArray = PASSWORD.toCharArray()
}
