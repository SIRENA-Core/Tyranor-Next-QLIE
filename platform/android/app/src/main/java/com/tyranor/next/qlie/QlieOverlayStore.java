// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/**
 * Stages an optional PC {@code SystemData.dat} ({@code IMOSYSDATA12}) from shared storage into
 * app-private {@code filesDir/overlay/} so the native runtime reads an immutable, validated copy
 * without ever modifying the user's file.
 */
final class QlieOverlayStore {
    private static final String TAG = "TYN-QLIE-Overlay";
    private static final long MAX_BYTES = 32L * 1024L * 1024L;
    private static final int HEADER_LEN = 28;
    private static final int MAX_CACHED_FILES = 8;
    private static final long MAX_CACHE_TOTAL_BYTES = 64L * 1024L * 1024L;
    private static final byte[] ENVELOPE_TAG = new byte[] {0x4e, 0x4d, 0x32, (byte) 0xfd};
    private static final byte[] SIGNATURE = "IMOSYSDATA12".getBytes(StandardCharsets.US_ASCII);
    private static final Object LOCK = new Object();

    private QlieOverlayStore() {}

    static String importSystemData(Context context, String rawPath) {
        synchronized (LOCK) {
            return importLocked(context, rawPath);
        }
    }

    static boolean isNativeSystemDataHeader(byte[] head, int length) {
        if (head == null || length < HEADER_LEN || head.length < HEADER_LEN) return false;
        for (int i = 0; i < ENVELOPE_TAG.length; i++) {
            if (head[i] != ENVELOPE_TAG[i]) return false;
        }
        int sigEnd = 12;
        while (sigEnd < HEADER_LEN && head[sigEnd] != 0) sigEnd++;
        if (sigEnd - 12 != SIGNATURE.length) return false;
        for (int i = 0; i < SIGNATURE.length; i++) {
            if (head[12 + i] != SIGNATURE[i]) return false;
        }
        return true;
    }

    private static String importLocked(Context context, String rawPath) {
        String normalized = QlieSettings.normalizePath(rawPath);
        if (normalized.isEmpty()) return "";
        File src;
        try {
            src = new File(normalized).getCanonicalFile();
        } catch (IOException error) {
            Log.w(TAG, "overlay-import: cannot canonicalize path=" + normalized, error);
            return "";
        }
        if (!QlieLaunchRequest.isAllowedSharedStoragePath(src.getPath())) {
            Log.w(TAG, "overlay-import: rejected outside shared storage path=" + src.getPath());
            return "";
        }
        if (!src.isFile() || !src.canRead()) {
            Log.w(TAG, "overlay-import: source missing or unreadable path=" + src.getPath());
            return "";
        }
        long length = src.length();
        if (length < HEADER_LEN || length > MAX_BYTES) {
            Log.w(TAG, "overlay-import: invalid size=" + length + " path=" + src.getPath());
            return "";
        }
        byte[] preHead = new byte[HEADER_LEN];
        int preRead = 0;
        try (FileInputStream probe = new FileInputStream(src)) {
            while (preRead < HEADER_LEN) {
                int n = probe.read(preHead, preRead, HEADER_LEN - preRead);
                if (n < 0) break;
                preRead += n;
            }
        } catch (IOException error) {
            Log.w(TAG, "overlay-import: failed probing header", error);
            return "";
        }
        if (!isNativeSystemDataHeader(preHead, preRead)) {
            Log.w(TAG, "overlay-import: unsupported SystemData header (expected IMOSYSDATA12)");
            return "";
        }

        File dir = new File(context.getFilesDir(), "overlay");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "overlay-import: cannot create " + dir.getAbsolutePath());
            return "";
        }
        cleanOrphanTemps(dir);

        File tmp;
        try {
            tmp = File.createTempFile("sysdata-", ".tmp", dir);
        } catch (IOException error) {
            Log.w(TAG, "overlay-import: cannot create temp file", error);
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] head = new byte[HEADER_LEN];
            int headLen = 0;
            long total = 0;
            byte[] buf = new byte[65536];
            try (FileInputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (total + n > MAX_BYTES) {
                        Log.w(TAG, "overlay-import: exceeds 32 MiB while reading");
                        return "";
                    }
                    if (headLen < HEADER_LEN) {
                        int take = Math.min(n, HEADER_LEN - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    total += n;
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
            if (!isNativeSystemDataHeader(head, headLen)) {
                Log.w(TAG, "overlay-import: header changed during read");
                return "";
            }
            String sha = toHex(digest.digest());
            File dst = new File(dir, "sysdata-" + sha.substring(0, 16) + ".dat");
            boolean reused = sameFile(dst, total, sha);
            if (!reused) {
                if (!tmp.renameTo(dst)) {
                    Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            dst.setLastModified(System.currentTimeMillis());
            pruneOldFiles(dir, dst);
            Log.i(TAG, "overlay-import: ok dst=" + dst.getAbsolutePath() + " size=" + total + " reused=" + reused);
            return dst.getAbsolutePath();
        } catch (Exception error) {
            Log.w(TAG, "overlay-import: failed", error);
            return "";
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void cleanOrphanTemps(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile() && file.getName().startsWith("sysdata-") && file.getName().endsWith(".tmp")) {
                file.delete();
            }
        }
    }

    private static void pruneOldFiles(File dir, File keep) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        int kept = keep != null && keep.isFile() ? 1 : 0;
        long bytes = keep != null && keep.isFile() ? Math.max(0L, keep.length()) : 0L;
        for (File file : files) {
            if (!file.isFile() || file.equals(keep)) continue;
            long len = Math.max(0L, file.length());
            if (kept < MAX_CACHED_FILES && bytes + len <= MAX_CACHE_TOTAL_BYTES) {
                kept++;
                bytes += len;
            } else {
                file.delete();
            }
        }
    }

    private static boolean sameFile(File file, long size, String sha) {
        if (!file.isFile() || file.length() != size) return false;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            try (FileInputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) >= 0) digest.update(buf, 0, n);
            }
            return sha.equals(toHex(digest.digest()));
        } catch (Exception error) {
            return false;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }
}
