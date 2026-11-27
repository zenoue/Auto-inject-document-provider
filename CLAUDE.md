# Project conventions

## APK signing (standing rule)

Every APK this project (and any APK-related app built here) produces is signed with the
identity **`nphzenoue12092002`**:

- keystore alias: `nphzenoue12092002`
- store/key password: `nphzenoue12092002`
- certificate CN: `nphzenoue12092002`
- keystore file: `app/src/main/assets/debug.p12` — PKCS12 generated in **legacy mode**
  (`keytool -J-Dkeystore.pkcs12.legacy`, SHA-1 MAC + 3DES/RC2) so Android's BouncyCastle
  can load it on-device. Do NOT regenerate it with default JDK algorithms (SHA-256 MAC /
  AES-256), which fail on Android with "No installed provider supports this key: PKCS12Key".

Centralized in `core/src/main/kotlin/com/autodp/core/SigningConfig.kt`. Use `SigningConfig`
rather than hard-coding alias/passwords.

## Workflow

- Core logic lives in the pure-JVM `:core` module and must stay Android-free so it is
  unit-testable. Run `./gradlew :core:test` before pushing.
- Work on `main`. CI builds on push and publishes a release with the APK.
