// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.system.ErrnoException;
import android.system.Os;

import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

/**
 * Pure-Java streaming archive extractor supporting .tar.gz and .tar.xz rootfs images,
 * with POSIX permissions, symlinks, PAX/GNU long paths, and hardlink-to-symlink conversion
 * for rootless Android SELinux filesystems.
 */
final class TarExtractor {
    interface Progress {
        void onEntry(int count, String path);
    }

    private TarExtractor() {}

    static void extract(File archive, File destDir, Progress progress) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Cannot create destination directory: " + destDir);
        }
        String destCanon = destDir.getCanonicalPath();
        byte[] hdr = new byte[512];
        byte[] copyBuf = new byte[65536];

        boolean isXz = archive.getName().endsWith(".xz");
        try (InputStream raw = new BufferedInputStream(new FileInputStream(archive), 131072);
             InputStream decomp = isXz ? new XZInputStream(raw) : new GZIPInputStream(raw, 65536)) {

            String gnuLongName = null;
            String gnuLongLink = null;
            String paxPath = null;
            String paxLink = null;
            long paxSize = -1;
            int count = 0;

            while (true) {
                int r = readFull(decomp, hdr, 0, 512);
                if (r < 512 || isZeroBlock(hdr)) break;

                byte type = hdr[156];
                long size = parseOctal(hdr, 124, 12);
                if (paxSize >= 0) size = paxSize;

                if (type == 'L') {
                    gnuLongName = readStringBlock(decomp, size);
                    skipPadding(decomp, size);
                    continue;
                }
                if (type == 'K') {
                    gnuLongLink = readStringBlock(decomp, size);
                    skipPadding(decomp, size);
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    String paxData = readStringBlock(decomp, size);
                    skipPadding(decomp, size);
                    if (type == 'x') {
                        String[] parsed = parsePax(paxData);
                        if (parsed[0] != null) paxPath = parsed[0];
                        if (parsed[1] != null) paxLink = parsed[1];
                        if (parsed[2] != null) {
                            try { paxSize = Long.parseLong(parsed[2]); } catch (NumberFormatException ignored) {}
                        }
                    }
                    continue;
                }

                String name = parseName(hdr);
                String linkName = parseNullString(hdr, 157, 100);
                if (gnuLongName != null) name = gnuLongName;
                if (gnuLongLink != null) linkName = gnuLongLink;
                if (paxPath != null) name = paxPath;
                if (paxLink != null) linkName = paxLink;
                gnuLongName = null;
                gnuLongLink = null;
                paxPath = null;
                paxLink = null;
                paxSize = -1;

                int mode = (int) parseOctal(hdr, 100, 8) & 07777;
                name = sanitizePath(name);
                if (name.isEmpty()) {
                    skipDataAndPad(decomp, size);
                    continue;
                }

                File out = new File(destDir, name);
                if (!isInside(out, destCanon)) {
                    skipDataAndPad(decomp, size);
                    continue;
                }

                count++;
                if (progress != null && (count <= 5 || count % 300 == 0)) {
                    progress.onEntry(count, name);
                }

                if (type == '5') {
                    ensureDir(out);
                    chmodQuiet(out, Math.max(mode & 0777, 0700));
                    skipDataAndPad(decomp, size);
                } else if (type == '2') {
                    ensureParent(out);
                    deleteQuiet(out);
                    try {
                        Os.symlink(linkName, out.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("symlink failed: " + name + " -> " + linkName, e);
                    }
                    skipDataAndPad(decomp, size);
                } else if (type == '1') {
                    ensureParent(out);
                    deleteQuiet(out);
                    String targetClean = sanitizePath(linkName);
                    File targetFile = new File(destDir, targetClean);
                    String rel = computeRelativePath(out.getParentFile(), targetFile);
                    try {
                        Os.symlink(rel, out.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("hardlink-as-symlink failed: " + name + " -> " + rel, e);
                    }
                    skipDataAndPad(decomp, size);
                } else if (type == '0' || type == 0) {
                    ensureParent(out);
                    deleteQuiet(out);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        long rem = size;
                        while (rem > 0) {
                            int want = (int) Math.min(copyBuf.length, rem);
                            int n = decomp.read(copyBuf, 0, want);
                            if (n < 0) throw new IOException("Unexpected EOF in tar entry: " + name);
                            fos.write(copyBuf, 0, n);
                            rem -= n;
                        }
                    }
                    skipPadding(decomp, size);
                    chmodQuiet(out, (mode & 0777) | 0600);
                } else {
                    skipDataAndPad(decomp, size);
                }
            }
        }
    }

    private static String computeRelativePath(File fromDir, File toFile) {
        String[] fromParts = fromDir.getAbsolutePath().split("/");
        String[] toParts = toFile.getAbsolutePath().split("/");
        int common = 0;
        int minLen = Math.min(fromParts.length, toParts.length);
        while (common < minLen && fromParts[common].equals(toParts[common])) common++;
        StringBuilder sb = new StringBuilder();
        for (int i = common; i < fromParts.length; i++) {
            if (fromParts[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append("..");
        }
        for (int i = common; i < toParts.length; i++) {
            if (toParts[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(toParts[i]);
        }
        return sb.length() == 0 ? "." : sb.toString();
    }

    private static void ensureParent(File f) throws IOException {
        File p = f.getParentFile();
        if (p != null) ensureDir(p);
    }

    private static void ensureDir(File d) throws IOException {
        if (d.exists()) {
            if (d.isDirectory()) return;
            deleteQuiet(d);
        }
        if (!d.mkdirs() && !d.isDirectory()) {
            throw new IOException("Failed to mkdir: " + d);
        }
    }

    private static void deleteQuiet(File f) {
        try { Os.remove(f.getPath()); } catch (ErrnoException ignored) {}
    }

    private static void chmodQuiet(File f, int mode) {
        try { Os.chmod(f.getPath(), mode); } catch (ErrnoException ignored) {}
    }

    private static boolean isInside(File f, String destCanon) {
        try {
            File p = f.getParentFile();
            if (p == null) return false;
            String pc = p.getCanonicalPath();
            return pc.equals(destCanon) || pc.startsWith(destCanon + "/");
        } catch (IOException e) {
            return true;
        }
    }

    private static String sanitizePath(String raw) {
        if (raw == null) return "";
        String s = raw;
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.equals(".") || s.equals("..") || s.contains("/../") || s.startsWith("../") || s.endsWith("/..")) {
            return "";
        }
        return s;
    }

    private static String parseName(byte[] hdr) {
        String name = parseNullString(hdr, 0, 100);
        String prefix = parseNullString(hdr, 345, 155);
        return prefix.isEmpty() ? name : (prefix + "/" + name);
    }

    private static String parseNullString(byte[] buf, int off, int len) {
        int end = off;
        int max = off + len;
        while (end < max && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8);
    }

    private static long parseOctal(byte[] buf, int off, int len) {
        if ((buf[off] & 0x80) != 0) {
            long val = 0;
            for (int i = 1; i < len; i++) val = (val << 8) | (buf[off + i] & 0xFFL);
            return val;
        }
        long val = 0;
        int i = off, end = off + len;
        while (i < end && (buf[i] == ' ' || buf[i] == 0)) i++;
        while (i < end && buf[i] >= '0' && buf[i] <= '7') {
            val = (val << 3) | (buf[i] - '0');
            i++;
        }
        return val;
    }

    private static String readStringBlock(InputStream in, long size) throws IOException {
        if (size <= 0 || size > 65536) {
            skipFully(in, size);
            return "";
        }
        byte[] b = new byte[(int) size];
        readFull(in, b, 0, b.length);
        int end = b.length;
        while (end > 0 && (b[end - 1] == 0 || b[end - 1] == '\n')) end--;
        return new String(b, 0, end, StandardCharsets.UTF_8);
    }

    private static String[] parsePax(String data) {
        String[] res = new String[3];
        int idx = 0, len = data.length();
        while (idx < len) {
            int sp = data.indexOf(' ', idx);
            if (sp < 0) break;
            int recLen;
            try { recLen = Integer.parseInt(data.substring(idx, sp).trim()); }
            catch (NumberFormatException e) { break; }
            if (recLen <= 0 || idx + recLen > len + 1) break;
            int end = Math.min(len, idx + recLen);
            String rec = data.substring(sp + 1, end);
            if (rec.endsWith("\n")) rec = rec.substring(0, rec.length() - 1);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                String k = rec.substring(0, eq), v = rec.substring(eq + 1);
                if ("path".equals(k)) res[0] = v;
                else if ("linkpath".equals(k)) res[1] = v;
                else if ("size".equals(k)) res[2] = v;
            }
            idx += recLen;
        }
        return res;
    }

    private static void skipDataAndPad(InputStream in, long size) throws IOException {
        if (size > 0) {
            skipFully(in, size);
            skipPadding(in, size);
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long rem = size & 511L;
        if (rem != 0) skipFully(in, 512L - rem);
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        byte[] trash = new byte[8192];
        long rem = n;
        while (rem > 0) {
            int r = in.read(trash, 0, (int) Math.min(trash.length, rem));
            if (r < 0) break;
            rem -= r;
        }
    }

    private static int readFull(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, off + got, len - got);
            if (r < 0) break;
            got += r;
        }
        return got;
    }

    private static boolean isZeroBlock(byte[] hdr) {
        for (byte b : hdr) if (b != 0) return false;
        return true;
    }
}
