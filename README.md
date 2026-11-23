# AutoDP Injector

App Android tự động: chọn **mọi loại APK split** (`.xapk`, `.apks`, `.apkm`, `.apkx`, hoặc nhiều `.apk`) → **gộp** thành một APK → **chèn `DocumentsProvider`** (lộ thư mục `/data/data/<package>` qua SAF) → **ký lại** → xuất ra `**<package>-dp.apk**`. Toàn bộ chạy trên điện thoại, không cần PC, không cần root.

> ⚠️ Chỉ dùng cho app của chính bạn hoặc app bạn được phép chỉnh sửa.

## Luồng hoạt động

```
Chọn file ──► Giải nén/sao chép các .apk ──► ApkBundle.mergeModules()
          ──► chèn <provider> vào AndroidManifest + thêm payload.dex
          ──► apksig ký (v1/v2/v3) ──► <package>-dp.apk
```

| Thành phần | Vai trò | Thư viện |
|---|---|---|
| `Pipeline.kt` | Điều phối toàn bộ | — |
| `Merger` (trong Pipeline) | Gộp split APK | `io.github.reandroid:ARSCLib` |
| `Injector.kt` | Sửa manifest nhị phân + thêm dex | ARSCLib |
| `Signer.kt` | Ký APK | `com.android.tools.build:apksig` |
| `payload/` | Lớp `DataDocumentsProvider` (biên dịch thành `payload.dex`) | Chỉ API framework |

## Thiết kế payload (điểm mấu chốt)

Module `:payload` là một app Android tối giản, **không phụ thuộc androidx/kotlin**, chỉ chứa `DataDocumentsProvider`. Khi build, Gradle task `extractPayloadDex` lấy `classes.dex` của nó copy vào `app/src/main/assets/payload.dex`. Dex này:

- Không tham chiếu class riêng của app đích → **không xung đột** khi gộp vào bất kỳ APK nào.
- Đọc `authority` từ `ProviderInfo` lúc chạy → **một dex dùng cho mọi package**, không cần biên dịch lại theo từng app.
- Khi gộp, nó được thêm làm `classesN.dex` kế tiếp; ART tự nạp.

Manifest được chèn:
```xml
<provider android:name="com.autodp.payload.DataDocumentsProvider"
    android:authorities="<pkg>.autodp.documents"
    android:exported="true" android:grantUriPermissions="true"
    android:permission="android.permission.MANAGE_DOCUMENTS">
    <intent-filter>
        <action android:name="android.content.action.DOCUMENTS_PROVIDER"/>
    </intent-filter>
</provider>
```

## Ký

Dùng keystore debug đóng gói sẵn tại `app/src/main/assets/debug.p12` (PKCS12, pass/alias: `android`/`autodp`) để quá trình **tự động hoàn toàn**. Muốn dùng khóa riêng: thay file `.p12` và sửa `Signer.kt`.

## Build

Cần **Android Studio / Android SDK** (container tạo repo này không có SDK nên chưa build thử được — xem mục Lưu ý).

```bash
./gradlew :app:assembleDebug
# APK cài: app/build/outputs/apk/debug/app-debug.apk
```

## Lưu ý về version thư viện (cần xác minh khi build)

Các API của ARSCLib dưới đây được tham chiếu từ nhánh `master`; nếu `1.4.0` khác chữ ký, hãy nâng version hoặc chỉnh lại:
- `ApkBundle.loadApkDirectory` / `mergeModules`
- `ApkModule.getAndroidManifest` / `listDexFiles` / `add(InputSource)` / `writeApk`
- `ResXmlElement.newElement` / `getOrCreateAndroidAttribute`
- `AttributeValue.setValueAsString` / `setValueAsBoolean`
- `com.reandroid.archive.ByteInputSource(byte[], String)`

Nếu có lỗi biên dịch ở các điểm trên, kiểm tra Javadoc của ARSCLib đúng version trong `app/build.gradle`.
