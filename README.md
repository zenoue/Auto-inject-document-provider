# AutoDP Injector

App Android chạy **hoàn toàn trên điện thoại** (không cần PC, không cần root): chọn **mọi loại
split APK** (`.xapk`, `.apks`, `.apkm`, `.apkx`, hoặc nhiều `.apk`) → **antisplit (gộp)** thành một
APK duy nhất → **chèn `DocumentsProvider`** (lộ thư mục dữ liệu riêng của app qua SAF / Files app)
→ **ký lại** → xuất ra **`<package>-dp.apk`**.

> ⚠️ Chỉ dùng cho app của chính bạn hoặc app bạn được phép chỉnh sửa. Ký bằng key khác key gốc nên
> **không cài đè được bản gốc** và một số app kiểm tra chữ ký sẽ từ chối chạy.

## Nguồn tham chiếu (lấy từ chỗ tốt nhất)

| Thành phần | Nguồn | Ghi chú |
|---|---|---|
| **Antisplit (gộp split)** | [REAndroid/APKEditor](https://github.com/REAndroid/APKEditor) + [ARSCLib](https://github.com/REAndroid/ARSCLib) | Engine mà [AntiSplit-M](https://github.com/AbdurazaaqMohammed/AntiSplit-M) dùng. "aapt/aapt2 independent" → chạy được trên điện thoại. |
| **Inject DocumentsProvider** | Kỹ thuật [InjectDocumentsProvider](https://github.com/AbdurazaaqMohammed/InjectDocumentsProvider) (MT Manager) | Thêm 1 dex + đăng ký `<provider>` trong manifest. Viết lại sạch, chỉ dùng framework API. |
| **Ký APK** | [apksig](https://android.googlesource.com/platform/tools/apksig/) (bộ ký chính thức của Google) | `apktool` **không ký** APK — nó chỉ decode/rebuild; apksig mới là bộ ký thật, chạy on-device. |

## Kiến trúc

| Module | Loại | Vai trò |
|---|---|---|
| **`:core`** | JVM thuần (Kotlin) | Toàn bộ logic: antisplit, inject, ký. Không phụ thuộc Android → **test được trên JVM**. |
| **`:app`** | Android | Giao diện, chọn file (SAF), đọc asset, gọi `:core`, chia sẻ kết quả. |
| **`:payload`** | Android | Lớp `DataDocumentsProvider` → biên dịch ra `payload.dex` (chỉ dùng framework API). |

```
Chọn file ─► copy về cache ─► SplitApkPipeline.run():
     AntiSplit.merge()      ← ARSCLib merge + dọn split-metadata (splitTypes,
                              requiredSplitTypes, isSplitRequired, vending splits meta-data)
   ► ProviderInjector        ← thêm <provider> + payload.dex (classesN.dex)
   ► ApkResigner             ← ký v1/v2/v3 (apksig)
   ► <package>-dp.apk
```

### Antisplit làm gì hơn một lần "gộp" thường?

Gộp split mà **không xoá split-metadata** là nguyên nhân kinh điển gây lỗi *"App not installed"*.
`AntiSplit.sanitizeSplitMetadata()` gỡ đúng các dấu vết này (giống log của APKEditor):

- thuộc tính `split` trên `<manifest>`
- `android:splitTypes`, `android:requiredSplitTypes`, `android:isFeatureSplit`
- `android:isSplitRequired` trên `<application>`
- `<meta-data>` của Play: `com.android.vending.splits[.required]`, `com.android.stamp.*`

### DocumentsProvider lộ gì?

`DataDocumentsProvider` tạo 1 root, bên trong là các thư mục dữ liệu của chính app đích:

- `data` → `/data/data/<pkg>` (dữ liệu riêng)
- `android_data` → `Android/data/<pkg>`
- `android_obb` → `Android/obb/<pkg>`
- `user_de_data` → thư mục device-protected (API 24+)

Sau khi cài APK đã xử lý, app sẽ xuất hiện trong **thanh bên của Files app** và mọi SAF client.

## Đã kiểm thử (chạy trong CI trước mỗi build)

`core/src/test/.../PipelineTest.kt` **tự sinh** bộ split (base + config.arm64_v8a + config.xxhdpi,
có kèm split-metadata và native lib), đóng gói thành **`.xapk`** *và* **`.apkm`**, rồi chạy full
**antisplit → inject → sign** và kiểm:

- apksig xác minh chữ ký (v1 + v2 + v3) ✓
- manifest **đã sạch** split-metadata (split/splitTypes/requiredSplitTypes/isSplitRequired/vending) ✓
- manifest có `<provider>` đúng class, đúng `authorities`, quyền `MANAGE_DOCUMENTS`, action `DOCUMENTS_PROVIDER` ✓
- `payload.dex` đã được thêm (≥ 2 dex) ✓
- native lib từ split được gộp vào APK đích ✓
- giữ nguyên package name ✓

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
- Mỗi push / PR: chạy `:core:test` (xapk + apkm) → build `:app:assembleDebug` → upload artifact.
- Push tag `v*` → tự tạo **GitHub Release** kèm `AutoDP-Injector.apk`.

## Ký

Dùng keystore debug đóng sẵn `app/src/main/assets/debug.p12` (PKCS12, pass/alias: `android`/`autodp`)
để tự động hoàn toàn.

## Giấy phép / Credit

- Antisplit: REAndroid APKEditor / ARSCLib, và AntiSplit-M (AbdurazaaqMohammed).
- Kỹ thuật inject DocumentsProvider: InjectDocumentsProvider (AbdurazaaqMohammed), gốc từ MT Manager.
  `DataDocumentsProvider` ở đây được **viết lại sạch** chỉ bằng framework API.
