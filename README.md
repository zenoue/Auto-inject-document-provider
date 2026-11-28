# AutoDP Injector

App Android, chạy hoàn toàn trên điện thoại, không cần PC/root:

Hai nút:
- **Chọn file** → gộp + **chèn `DocumentsProvider`** (lộ `/data/data/<package>` qua SAF) + ký → `<package>-dp.apk`. Nhận một bundle (`.xapk`/`.apks`/`.apkm`/`.apkx`) hoặc nhiều `.apk`.
- **Ký thư mục thành 1 APK** → chọn 1 thư mục, tự nhận biết:
  - Thư mục là **APK đã giải nén** (có `AndroidManifest.xml`, `classes.dex`, `res/`, `lib/`…) → **đóng gói lại** (re-zip, giữ nguyên manifest/res nhị phân) + ký → `<package>.apk`.
  - Thư mục chứa các **`.apk` split** → gộp + ký → `<package>-merged.apk`.

Mọi APK xuất ra đều được ký bằng danh tính **`nphzenoue12092002`**.

> ⚠️ Chỉ dùng cho app của chính bạn hoặc app bạn được phép chỉnh sửa.

## Kiến trúc

| Module | Loại | Vai trò |
|---|---|---|
| **`:core`** | JVM thuần (Kotlin) | Toàn bộ logic: gộp split, chèn provider, ký. Không phụ thuộc Android → **test được trên JVM** |
| **`:app`** | Android | Giao diện, chọn file (SAF), đọc asset, gọi `:core`, chia sẻ kết quả |
| **`:payload`** | Android | Lớp `DataDocumentsProvider` → biên dịch ra `payload.dex` (chỉ dùng API framework) |

```
Chọn file ─► copy về cache ─► SplitApkPipeline.run():
     ApkBundle.mergeModules()  (ARSCLib)
   ► ProviderInjector: thêm <provider> vào manifest + payload.dex
   ► ApkResigner: ký v1/v2/v3  (apksig)
   ► <package>-dp.apk
```

## Đã kiểm thử

`core/src/test/kotlin/.../PipelineTest.kt` tự sinh bộ split APK mẫu rồi chạy **full merge → inject → sign** và kiểm:
- apksig xác minh chữ ký (v1/v2/v3) ✓
- manifest có `<provider>` đúng class, đúng `authorities`, quyền `MANAGE_DOCUMENTS` ✓
- có `<action>` `DOCUMENTS_PROVIDER` ✓
- `payload.dex` đã được thêm (≥ 2 dex) ✓
- giữ nguyên package ✓

Test này chạy trong CI trước mỗi lần build.

## Build / Test

```bash
# Test logic lõi (JVM, không cần Android SDK):
./gradlew :core:test

# Build APK (cần Android SDK):
./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

## CI/CD (GitHub Actions)

`.github/workflows/build.yml`:
- Chạy `:core:test` → build `:app:assembleDebug`.
- Cache Gradle giữa các lần build (`gradle/actions/setup-gradle`).
- Mỗi lần push lên `main` → tự tạo **Release** `v1.0.<run_number>` kèm `AutoDP-Injector.apk`.

## Payload (điểm mấu chốt)

`:payload` biên dịch riêng thành `payload.dex`, Gradle task `extractPayloadDex` copy vào `app/src/main/assets`. Dex này **không tham chiếu class của app đích** nên gộp vào APK nào cũng không xung đột, và đọc `authority` lúc chạy nên **một dex dùng cho mọi app**.

## Ký

Keystore đóng sẵn `app/src/main/assets/debug.p12` — PKCS12 **legacy mode** (SHA-1 MAC + 3DES/RC2) để Android đọc được. Danh tính: alias / mật khẩu / CN đều là `nphzenoue12092002` (xem `core/.../SigningConfig.kt`, quy ước trong `CLAUDE.md`).

Lưu ý: ký bằng key khác key gốc → **không cài đè bản gốc / không lên Play được**; app có kiểm tra tính toàn vẹn có thể từ chối chạy.
