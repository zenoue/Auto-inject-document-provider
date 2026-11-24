package com.autodp.payload;

import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.pm.VersionedPackage;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime hooks for the "spoof" patches. The bytecode patcher ({@code BytecodeSpoofer})
 * redirects selected {@code PackageManager} / {@code InstallSourceInfo} call sites in the
 * target app to these static methods.
 *
 * <p>All methods are fail-open: on any error they fall back to the real value, so a patched
 * app never crashes because of the hook. Only in-process checks are affected — this does NOT
 * bypass Play Integrity / SafetyNet hardware attestation.</p>
 *
 * <p>References framework classes only; shipped inside payload.dex.</p>
 */
public final class Spoof {

    /** Installer the app will believe it came from. */
    public static final String STORE = "com.android.vending";

    /** Asset path (inside the patched APK) holding the original signer certificate count. */
    private static final String SIG_COUNT = "assets/autodp_sig_count";
    private static final String SIG_PREFIX = "assets/autodp_sig_";

    private Spoof() {}

    // ---- install source ----------------------------------------------------------------

    public static String getInstallerPackageName(PackageManager pm, String packageName) {
        return STORE;
    }

    public static String getInstallingPackageName(InstallSourceInfo info) {
        return STORE;
    }

    public static String getInitiatingPackageName(InstallSourceInfo info) {
        return STORE;
    }

    public static String getOriginatingPackageName(InstallSourceInfo info) {
        return STORE;
    }

    // ---- signature ---------------------------------------------------------------------

    public static PackageInfo getPackageInfo(PackageManager pm, String packageName, int flags)
            throws PackageManager.NameNotFoundException {
        PackageInfo info = pm.getPackageInfo(packageName, flags);
        spoofSignatures(pm, packageName, flags, info);
        return info;
    }

    public static PackageInfo getPackageInfo(PackageManager pm, VersionedPackage versionedPackage, int flags)
            throws PackageManager.NameNotFoundException {
        PackageInfo info = pm.getPackageInfo(versionedPackage, flags);
        spoofSignatures(pm, versionedPackage.getPackageName(), flags, info);
        return info;
    }

    private static void spoofSignatures(PackageManager pm, String packageName, int flags, PackageInfo info) {
        if (info == null) return;
        boolean wantsV1 = (flags & PackageManager.GET_SIGNATURES) != 0;
        boolean wantsV3 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && (flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0;
        if (!wantsV1 && !wantsV3) return;

        try {
            Signature[] original = loadOriginalSignatures(pm, packageName);
            if (original == null || original.length == 0) return; // not our patched app
            if (wantsV1) {
                info.signatures = original;
            }
            if (wantsV3) {
                replaceSigningInfo(info, original);
            }
        } catch (Throwable ignored) {
            // Fail open: keep the real PackageInfo.
        }
    }

    /** Reads the embedded original signer certificates from the patched APK's own assets. */
    private static Signature[] loadOriginalSignatures(PackageManager pm, String packageName) {
        ZipFile zip = null;
        try {
            String sourceDir = pm.getApplicationInfo(packageName, 0).sourceDir;
            if (sourceDir == null) return null;
            zip = new ZipFile(sourceDir);
            ZipEntry countEntry = zip.getEntry(SIG_COUNT);
            if (countEntry == null) return null; // asset absent -> not our patched package
            int count = Integer.parseInt(new String(readAll(zip.getInputStream(countEntry))).trim());
            if (count <= 0) return null;
            Signature[] signatures = new Signature[count];
            for (int i = 0; i < count; i++) {
                ZipEntry entry = zip.getEntry(SIG_PREFIX + i);
                if (entry == null) return null;
                signatures[i] = new Signature(readAll(zip.getInputStream(entry)));
            }
            return signatures;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Best-effort: rewrite the SigningInfo's internal signature array via reflection (API 28+). */
    private static void replaceSigningInfo(PackageInfo info, Signature[] original) {
        try {
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo == null) return;
            // SigningInfo wraps a SigningDetails object; find it and overwrite its signatures.
            for (Field field : signingInfo.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                Object details = field.get(signingInfo);
                if (details == null) continue;
                if (overwriteSignatureArray(details, original)) return;
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean overwriteSignatureArray(Object holder, Signature[] original) {
        try {
            for (Field field : holder.getClass().getDeclaredFields()) {
                if (field.getType() == Signature[].class) {
                    field.setAccessible(true);
                    field.set(holder, original);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        in.close();
        return out.toByteArray();
    }
}
