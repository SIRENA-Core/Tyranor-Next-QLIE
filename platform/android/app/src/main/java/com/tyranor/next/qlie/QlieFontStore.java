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
 * Stages an optional custom font from shared storage into app-private {@code filesDir/fonts/},
 * deduplicated by SHA-256 and bounded to the native loader's 32 MiB ceiling.
 */
final class QlieFontStore {
    private static final String TAG = "TYN-QLIE-Font";
    private static final long MAX_FONT_BYTES = 32L * 1024L * 1024L;
    private static final int MAX_CACHED_FONTS = 8;
    private static final long MAX_CACHE_TOTAL_BYTES = 96L * 1024L * 1024L;
    private static final int MAX_BASE_CODE_POINTS = 60;
    private static final Object LOCK = new Object();

    private QlieFontStore() {}

    static String importFont(Context context, String rawPath) {
        synchronized (LOCK) {
            return importFontLocked(context, rawPath);
        }
    }

    private static String importFontLocked(Context context, String rawPath) {
        String normalized = QlieSettings.normalizePath(rawPath);
        if (normalized.isEmpty()) return "";
        File src;
        try {
            src = new File(normalized).getCanonicalFile();
        } catch (IOException error) {
            Log.w(TAG, "font-import: cannot canonicalize path=" + normalized, error);
            return "";
        }
        if (!QlieLaunchRequest.isAllowedSharedStoragePath(src.getPath())) {
            Log.w(TAG, "font-import: rejected outside shared storage path=" + src.getPath());
            return "";
        }
        if (!src.isFile() || !src.canRead()) {
            Log.w(TAG, "font-import: source missing or unreadable path=" + src.getPath());
            return "";
        }
        long length = src.length();
        if (length <= 0 || length > MAX_FONT_BYTES) {
            Log.w(TAG, "font-import: invalid size=" + length + " path=" + src.getPath());
            return "";
        }
        // Validate the 4-byte SFNT/TTC magic before allocating or copying up to 32 MiB.
        byte[] preHead = new byte[4];
        int preRead = 0;
        try (FileInputStream probe = new FileInputStream(src)) {
            while (preRead < 4) {
                int n = probe.read(preHead, preRead, 4 - preRead);
                if (n < 0) break;
                preRead += n;
            }
        } catch (IOException error) {
            Log.w(TAG, "font-import: failed probing header", error);
            return "";
        }
        if (preRead < 4 || fontExtension(preHead) == null) {
            Log.w(TAG, "font-import: unsupported font magic");
            return "";
        }

        File dir = new File(context.getFilesDir(), "fonts");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "font-import: cannot create " + dir.getAbsolutePath());
            return "";
        }
        cleanOrphanTemps(dir);

        File tmp;
        try {
            tmp = File.createTempFile("import-", ".tmp", dir);
        } catch (IOException error) {
            Log.w(TAG, "font-import: cannot create temp file", error);
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] head = new byte[4];
            int headLen = 0;
            long total = 0;
            byte[] buf = new byte[65536];
            try (FileInputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (total + n > MAX_FONT_BYTES) {
                        Log.w(TAG, "font-import: exceeds 32 MiB while reading");
                        return "";
                    }
                    if (headLen < 4) {
                        int take = Math.min(n, 4 - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    total += n;
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
            if (total == 0 || headLen < 4) {
                Log.w(TAG, "font-import: truncated or empty font");
                return "";
            }
            String ext = fontExtension(head);
            if (ext == null) {
                Log.w(TAG, "font-import: unsupported font magic after read");
                return "";
            }
            String sha = toHex(digest.digest());
            String base = sanitizeBase(src.getName());
            File dst = new File(dir, base + ext);
            boolean reused = sameFont(dst, total, sha);
            if (!reused) {
                if (dst.exists()) {
                    dst = new File(dir, base + "-" + sha.substring(0, 8) + ext);
                }
                reused = sameFont(dst, total, sha);
                if (!reused) {
                    if (!tmp.renameTo(dst)) {
                        Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            dst.setLastModified(System.currentTimeMillis());
            pruneOldCachedFonts(dir, dst);
            Log.i(TAG, "font-import: ok dst=" + dst.getAbsolutePath() + " size=" + total + " reused=" + reused);
            return dst.getAbsolutePath();
        } catch (Exception error) {
            Log.w(TAG, "font-import: failed", error);
            return "";
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void cleanOrphanTemps(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile() && file.getName().startsWith("import-") && file.getName().endsWith(".tmp")) {
                file.delete();
            }
        }
    }

    private static void pruneOldCachedFonts(File dir, File keep) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        int kept = 0;
        long bytes = 0;
        for (File file : files) {
            if (!file.isFile()) continue;
            if (file.equals(keep)) {
                kept++;
                bytes += Math.max(0L, file.length());
                continue;
            }
            long len = Math.max(0L, file.length());
            if (kept < MAX_CACHED_FONTS && bytes + len <= MAX_CACHE_TOTAL_BYTES) {
                kept++;
                bytes += len;
            } else {
                file.delete();
            }
        }
    }

    private static boolean sameFont(File file, long size, String sha) {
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

    private static String fontExtension(byte[] head) {
        if (head.length < 4) return null;
        if (head[0] == 0 && head[1] == 1 && head[2] == 0 && head[3] == 0) return ".ttf";
        String tag = new String(head, 0, 4, StandardCharsets.ISO_8859_1);
        if ("true".equals(tag)) return ".ttf";
        if ("OTTO".equals(tag)) return ".otf";
        if ("ttcf".equals(tag)) return ".ttc";
        return null;
    }

    private static String sanitizeBase(String name) {
        int dot = name.lastIndexOf('.');
        String raw = dot > 0 ? name.substring(0, dot) : name;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || "/\\:*?\"<>|".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String cleaned = sb.toString().trim();
        while (cleaned.startsWith(".") || cleaned.startsWith(" ")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith(".") || cleaned.endsWith(" ")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        if (cleaned.isEmpty()) return "font";
        int count = cleaned.codePointCount(0, cleaned.length());
        if (count <= MAX_BASE_CODE_POINTS) return cleaned;
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_BASE_CODE_POINTS));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }
}
