package com.earntime.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** Downloads the signed APK advertised by this project's handoff manifest and verifies its SHA-256. */
final class AppUpdater {
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final long MAX_APK_BYTES = 80L * 1024L * 1024L;

    static final class UpdateInfo {
        final int versionCode;
        final String versionName;
        final String apkUrl;
        final String sha256;
        UpdateInfo(int versionCode, String versionName, String apkUrl, String sha256) {
            this.versionCode = versionCode; this.versionName = versionName;
            this.apkUrl = apkUrl; this.sha256 = sha256;
        }
    }

    private AppUpdater() { }

    static UpdateInfo check(Context context) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BuildConfig.UPDATE_MANIFEST_URL).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS); connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true); connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Cache-Control", "no-cache");
        int status = connection.getResponseCode();
        if (status != HttpURLConnection.HTTP_OK) throw new IllegalStateException("Update check returned HTTP " + status);
        byte[] data;
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048]; int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 64 * 1024) throw new IllegalStateException("Update manifest is too large.");
                output.write(buffer, 0, count);
            }
            data = output.toByteArray();
        } finally { connection.disconnect(); }
        JSONObject manifest = new JSONObject(new String(data, java.nio.charset.StandardCharsets.UTF_8));
        int versionCode = manifest.getInt("versionCode");
        String versionName = manifest.getString("versionName");
        String apkUrl = manifest.getString("apkUrl");
        String sha256 = manifest.getString("sha256").toLowerCase(java.util.Locale.ROOT);
        if (!apkUrl.startsWith("https://github.com/Yash-4941692/EarnTime-App/raw/refs/heads/arena/d7e325e1-earntime-app/handoff/")) {
            throw new IllegalStateException("Update source was not recognized.");
        }
        if (!sha256.matches("[0-9a-f]{64}")) throw new IllegalStateException("Update checksum is invalid.");
        PackageInfo current = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        return versionCode > current.versionCode ? new UpdateInfo(versionCode, versionName, apkUrl, sha256) : null;
    }

    static File download(Context context, UpdateInfo update) throws Exception {
        File directory = new File(context.getCacheDir(), "updates");
        if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("Could not prepare the update folder.");
        File apk = new File(directory, "EarnTime-" + update.versionCode + ".apk");
        HttpURLConnection connection = (HttpURLConnection) new URL(update.apkUrl).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS); connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true); connection.setRequestProperty("Accept", "application/vnd.android.package-archive");
        int status = connection.getResponseCode();
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect(); throw new IllegalStateException("APK download returned HTTP " + status);
        }
        long declaredSize = connection.getContentLengthLong();
        if (declaredSize > MAX_APK_BYTES) {
            connection.disconnect(); throw new IllegalStateException("The update file is unexpectedly large.");
        }
        try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(apk)) {
            byte[] buffer = new byte[8192]; int count; long total = 0;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > MAX_APK_BYTES) throw new IllegalStateException("The update file is unexpectedly large.");
                output.write(buffer, 0, count);
            }
            output.getFD().sync();
        } catch (Exception error) {
            //noinspection ResultOfMethodCallIgnored
            apk.delete(); throw error;
        } finally { connection.disconnect(); }
        if (!update.sha256.equalsIgnoreCase(sha256(apk))) {
            //noinspection ResultOfMethodCallIgnored
            apk.delete(); throw new IllegalStateException("The update checksum did not match; the file was discarded.");
        }
        return apk;
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        StringBuilder value = new StringBuilder();
        for (byte b : digest.digest()) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return value.toString();
    }
}
