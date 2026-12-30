// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Helper for installing/updating {@code tiann/iauth} ({@code dev.idroid.ext.appleauth}) into an
 * existing Irisin bootstrap without bundling third-party packages or Apple binaries in the APK.
 */
final class IauthHelper {
    static final String PACKAGE_ID = "dev.idroid.ext.appleauth";
    static final String VERSION = "0.8.0";
    static final String REPO_URL = "https://iauth.cc/";
    private static final int MAX_STATUS_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DEB_BYTES = 16 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    static final class Spec {
        final String fileName;
        final String url;
        final String sha256;

        Spec(String fileName, String url, String sha256) {
            this.fileName = fileName;
            this.url = url;
            this.sha256 = sha256;
        }
    }

    static final Spec ROOTHIDE = new Spec(
            "dev.idroid.ext.appleauth_0.8.0_iphoneos-arm64e.deb",
            "https://github.com/tiann/iauth/releases/download/v0.8.0/dev.idroid.ext.appleauth_0.8.0_iphoneos-arm64e.deb",
            "e3f7e6cde0d5d0e361514e56738e4de6fe65cc85de2aff791f81184c86f44dd1");
    static final Spec ROOTLESS = new Spec(
            "dev.idroid.ext.appleauth_0.8.0_iphoneos-arm64.deb",
            "https://github.com/tiann/iauth/releases/download/v0.8.0/dev.idroid.ext.appleauth_0.8.0_iphoneos-arm64.deb",
            "480f0202aff2a945d7ad2dd8d05414c32d82fb255e3e92d85ab40db2469fec24");

    private IauthHelper() { }

    static Spec specForLayout(String layout) {
        if ("roothide".equals(layout)) return ROOTHIDE;
        if ("rootless".equals(layout)) return ROOTLESS;
        throw new IllegalArgumentException("unsupported bootstrap layout: " + layout);
    }

    /**
     * Maps a guest {@code jbroot} path (e.g. {@code /var/jb} or
     * {@code /var/containers/Bundle/Application/.jbroot-XXX}) inside the Android {@code root}
     * directory while normalizing {@code /var/} to {@code private/var/} and rejecting escapes.
     */
    static Path resolveJbRoot(File root, String jbroot) {
        if (root == null || jbroot == null) return null;
        String rel = jbroot.trim();
        if (rel.isEmpty() || !rel.startsWith("/") || rel.indexOf('\0') >= 0
                || rel.contains("\\") || rel.contains("/../") || rel.endsWith("/..")) return null;
        if (rel.startsWith("/var/")) rel = "private" + rel;
        else rel = rel.substring(1);
        Path base = root.toPath().toAbsolutePath().normalize();
        Path resolved = base.resolve(rel).normalize();
        if (!resolved.startsWith(base) || resolved.equals(base)) return null;
        return resolved;
    }

    static String installedVersion(File root, String jbroot) {
        Path jb = resolveJbRoot(root, jbroot);
        if (jb == null) return null;
        Path status = jb.resolve("Library/dpkg/status");
        if (!Files.isRegularFile(status, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            long size = Files.size(status);
            if (size <= 0 || size > MAX_STATUS_BYTES) return null;
            byte[] bytes = readAll(status, MAX_STATUS_BYTES);
            return parseInstalledVersion(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    static String parseInstalledVersion(String dpkgStatus) {
        if (dpkgStatus == null || dpkgStatus.isEmpty()) return null;
        String[] stanzas = dpkgStatus.split("\\r?\\n\\r?\\n");
        for (String stanza : stanzas) {
            String pkg = null;
            String status = null;
            String version = null;
            for (String line : stanza.split("\\r?\\n")) {
                if (line.startsWith("Package:")) {
                    pkg = line.substring("Package:".length()).trim();
                } else if (line.startsWith("Status:")) {
                    status = line.substring("Status:".length()).trim();
                } else if (line.startsWith("Version:")) {
                    version = line.substring("Version:".length()).trim();
                }
            }
            if (PACKAGE_ID.equals(pkg) && status != null && status.endsWith(" installed")
                    && version != null && !version.isEmpty()) {
                return version;
            }
        }
        return null;
    }

    /** Returns true when {@code installed} is strictly older than {@link #VERSION}. */
    static boolean isOutdated(String installed) {
        return installed != null && compareVersions(installed, VERSION) < 0;
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9]+");
        String[] pb = b.split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? parseNonNegInt(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? parseNonNegInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseNonNegInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    static File sharedFolder(File root) {
        return new File(root, "private/var/mobile/Media/iDroidShare");
    }

    static File stagedDeb(File root, String layout) {
        Spec spec = specForLayout(layout);
        return new File(sharedFolder(root), spec.fileName);
    }

    /**
     * Downloads the layout-matching {@code tiann/iauth} {@code .deb} over HTTPS, verifies its
     * SHA-256 digest, and atomically publishes it inside {@code iDroidShare/}.
     */
    static File downloadAndStage(File root, String layout) throws IOException {
        Spec spec = specForLayout(layout);
        File shares = sharedFolder(root);
        Path sharesPath = shares.toPath();
        if (Files.exists(sharesPath, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(sharesPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("iDroidShare is not a directory");
        }
        if (!shares.isDirectory() && !shares.mkdirs()) {
            throw new IOException("cannot create " + shares);
        }
        File target = new File(shares, spec.fileName);
        File part = new File(shares, spec.fileName + ".part");
        HttpURLConnection conn = openHttps(spec.url);
        try {
            MessageDigest md = sha256Digest();
            long total = 0;
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(part), 16384)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_DEB_BYTES) {
                        throw new IOException("iAuth package exceeds size limit");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            String actual = toHex(md.digest());
            if (!spec.sha256.equals(actual)) {
                throw new IOException("SHA-256 mismatch for " + spec.fileName);
            }
            part.setReadable(true, false);
            Files.move(part.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            target.setReadable(true, false);
            return target;
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openHttps(String startUrl) throws IOException {
        String current = startUrl;
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            URL url = new URL(current);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("refusing non-HTTPS URL: " + url.getProtocol());
            }
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "iDroid-iauth-helper");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) return conn;
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("redirect missing Location header");
                }
                current = new URL(url, loc).toString();
                continue;
            }
            conn.disconnect();
            throw new IOException("HTTP " + code + " fetching iAuth package");
        }
        throw new IOException("too many redirects fetching iAuth package");
    }

    private static byte[] readAll(Path path, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) throw new IOException("status file exceeds limit");
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0f];
        }
        return new String(hex).toLowerCase(Locale.ROOT);
    }
}
