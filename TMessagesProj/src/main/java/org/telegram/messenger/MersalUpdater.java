package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.AlertDialog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MersalUpdater {

    private static final String MERSAL_LATEST_RELEASE_URL =
            "https://api.github.com/repos/hjstab2-oss/TelegramAndroid/releases/latest";
    private static final String FORKGRAM_LATEST_RELEASE_URL =
            "https://api.github.com/repos/forkgram/TelegramAndroid/releases/latest";

    private static final long CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L; // 12 hours
    private static final int TIMEOUT_MS = 15000;

    private static final String KEY_LAST_CHECK_TIME = "mersal_updater_last_check";
    private static final String KEY_REMOTE_TAG = "mersal_updater_remote_tag";
    private static final String KEY_REMOTE_BUILD = "mersal_updater_remote_build";
    private static final String KEY_REMOTE_URL = "mersal_updater_remote_url";
    private static final String KEY_REMOTE_SIZE = "mersal_updater_remote_size";
    private static final String KEY_REMOTE_NOTES = "mersal_updater_remote_notes";
    private static final String KEY_UPSTREAM_TAG = "mersal_updater_upstream_tag";

    private static final AtomicBoolean isChecking = new AtomicBoolean(false);
    private static final AtomicBoolean isDownloading = new AtomicBoolean(false);
    private static final Pattern BUILD_NUM_PATTERN = Pattern.compile("-b(\\d+)$");

    public static class ReleaseInfo {
        public final String tagName;
        public final int buildNumber;
        public final String releaseNotes;
        public final String apkUrl;
        public final long apkSize;

        public ReleaseInfo(String tagName, int buildNumber, String releaseNotes, String apkUrl, long apkSize) {
            this.tagName = tagName;
            this.buildNumber = buildNumber;
            this.releaseNotes = releaseNotes;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
        }
    }

    public static boolean hasAvailableUpdate() {
        SharedPreferences prefs = MersalConfig.getPrefs();
        int remoteBuild = prefs.getInt(KEY_REMOTE_BUILD, 0);
        String remoteUrl = prefs.getString(KEY_REMOTE_URL, "");
        return remoteBuild > MersalConfig.MERSAL_BUILD_NUMBER && !TextUtils.isEmpty(remoteUrl);
    }

    public static String getCachedRemoteTag() {
        return MersalConfig.getPrefs().getString(KEY_REMOTE_TAG, "");
    }

    public static String getCachedUpstreamForkgramTag() {
        return MersalConfig.getPrefs().getString(KEY_UPSTREAM_TAG, "");
    }

    public static boolean hasNewerUpstreamForkgram() {
        String upstreamTag = getCachedUpstreamForkgramTag();
        if (TextUtils.isEmpty(upstreamTag)) {
            return false;
        }
        return compareVersions(upstreamTag, MersalConfig.MERSAL_BASE_FORKGRAM_VERSION) > 0;
    }

    public static void checkInBackground(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        long now = System.currentTimeMillis();
        long lastCheck = MersalConfig.getPrefs().getLong(KEY_LAST_CHECK_TIME, 0L);
        if (now - lastCheck < CHECK_INTERVAL_MS) {
            return;
        }
        performCheck(activity, false, null);
    }

    public static void checkNow(Activity activity, Runnable onCompleted) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        performCheck(activity, true, onCompleted);
    }

    public static void refreshUpstreamStatusSilently(Runnable onCompleted) {
        Utilities.globalQueue.postRunnable(() -> {
            fetchAndCacheUpstreamForkgramTag();
            if (onCompleted != null) {
                AndroidUtilities.runOnUIThread(onCompleted);
            }
        });
    }

    private static void performCheck(Activity activity, boolean userInitiated, Runnable onCompleted) {
        if (!isChecking.compareAndSet(false, true)) {
            if (userInitiated) {
                showToast("جاري التحقق من التحديثات...");
            }
            return;
        }

        final AlertDialog[] progressHolder = new AlertDialog[1];
        if (userInitiated) {
            AndroidUtilities.runOnUIThread(() -> {
                if (activity.isFinishing()) {
                    return;
                }
                try {
                    AlertDialog progress = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
                    progress.setCanCancel(true);
                    progress.show();
                    progressHolder[0] = progress;
                } catch (Exception e) {
                    FileLog.e(e);
                }
            });
        }

        Utilities.globalQueue.postRunnable(() -> {
            ReleaseInfo releaseInfo = null;
            boolean networkError = false;
            try {
                releaseInfo = fetchLatestMersalRelease();
                MersalConfig.getPrefs().edit()
                        .putLong(KEY_LAST_CHECK_TIME, System.currentTimeMillis())
                        .apply();
                if (releaseInfo != null) {
                    MersalConfig.getPrefs().edit()
                            .putString(KEY_REMOTE_TAG, releaseInfo.tagName)
                            .putInt(KEY_REMOTE_BUILD, releaseInfo.buildNumber)
                            .putString(KEY_REMOTE_URL, releaseInfo.apkUrl)
                            .putLong(KEY_REMOTE_SIZE, releaseInfo.apkSize)
                            .putString(KEY_REMOTE_NOTES, releaseInfo.releaseNotes)
                            .apply();
                }
            } catch (Exception e) {
                FileLog.e(e);
                networkError = true;
            }

            try {
                fetchAndCacheUpstreamForkgramTag();
            } catch (Exception e) {
                FileLog.e(e);
            }

            final ReleaseInfo finalRelease = releaseInfo;
            final boolean finalError = networkError;
            isChecking.set(false);

            AndroidUtilities.runOnUIThread(() -> {
                if (progressHolder[0] != null) {
                    try {
                        progressHolder[0].dismiss();
                    } catch (Exception ignore) {}
                }
                if (onCompleted != null) {
                    onCompleted.run();
                }
                if (activity.isFinishing()) {
                    return;
                }
                if (finalRelease != null && finalRelease.buildNumber > MersalConfig.MERSAL_BUILD_NUMBER && !TextUtils.isEmpty(finalRelease.apkUrl)) {
                    showUpdateDialog(activity, finalRelease);
                } else if (userInitiated) {
                    if (finalError) {
                        showToast("تعذر الاتصال بـ GitHub للتحقق من التحديثات");
                    } else {
                        showToast("تطبيق مرسال محدث لأحدث إصدار (بناء " + MersalConfig.MERSAL_BUILD_NUMBER + ")");
                    }
                }
            });
        });
    }

    private static ReleaseInfo fetchLatestMersalRelease() throws Exception {
        String body = httpGetJson(MERSAL_LATEST_RELEASE_URL);
        if (TextUtils.isEmpty(body)) {
            return null;
        }
        JSONObject json = new JSONObject(body);
        String tagName = json.optString("tag_name", "");
        String notes = json.optString("body", "");
        int buildNum = parseBuildNumber(tagName);

        String apkUrl = "";
        long apkSize = 0L;
        JSONArray assets = json.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "");
                if (name.toLowerCase().endsWith(".apk")) {
                    apkUrl = asset.optString("browser_download_url", "");
                    apkSize = asset.optLong("size", 0L);
                    break;
                }
            }
        }
        return new ReleaseInfo(tagName, buildNum, notes, apkUrl, apkSize);
    }

    private static void fetchAndCacheUpstreamForkgramTag() {
        try {
            String body = httpGetJson(FORKGRAM_LATEST_RELEASE_URL);
            if (!TextUtils.isEmpty(body)) {
                JSONObject json = new JSONObject(body);
                String tagName = json.optString("tag_name", "").trim();
                if (!TextUtils.isEmpty(tagName)) {
                    MersalConfig.getPrefs().edit()
                            .putString(KEY_UPSTREAM_TAG, tagName)
                            .apply();
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static String httpGetJson(String urlString) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "Mersal-Android");
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public static void showUpdateDialog(Activity activity, ReleaseInfo info) {
        if (activity == null || activity.isFinishing() || info == null) {
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("الإصدار الجديد: ").append(info.tagName);
        if (info.apkSize > 0) {
            msg.append("\nالحجم: ").append(AndroidUtilities.formatFileSize(info.apkSize));
        }
        if (!TextUtils.isEmpty(info.releaseNotes)) {
            msg.append("\n\n").append(info.releaseNotes.trim());
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("يتوفر تحديث جديد لتطبيق مرسال");
        builder.setMessage(msg.toString());
        builder.setPositiveButton("تحميل وتثبيت التحديث الآن", (dialog, which) -> downloadAndInstall(activity, info));
        builder.setNegativeButton("لاحقاً", null);
        try {
            builder.show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void downloadAndInstall(Activity activity, ReleaseInfo info) {
        if (activity == null || activity.isFinishing() || info == null || TextUtils.isEmpty(info.apkUrl)) {
            return;
        }
        if (!isDownloading.compareAndSet(false, true)) {
            showToast("جاري تحميل التحديث بالفعل...");
            return;
        }

        final boolean[] cancelled = new boolean[]{false};
        final AlertDialog progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_MESSAGE);
        progressDialog.setTitle("جاري تحميل تحديث مرسال");
        progressDialog.setMessage("جاري الاتصال بالخادم...");
        progressDialog.setCanCancel(false);
        progressDialog.setButton(AlertDialog.BUTTON_NEGATIVE, "إلغاء", (d, w) -> cancelled[0] = true);
        try {
            progressDialog.show();
        } catch (Exception e) {
            FileLog.e(e);
        }

        Utilities.globalQueue.postRunnable(() -> {
            File outFile = null;
            Exception error = null;
            HttpURLConnection conn = null;
            try {
                File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null) {
                    dir = activity.getFilesDir();
                }
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                String safeName = ("Mersal_" + info.tagName + ".apk").replaceAll("[^a-zA-Z0-9._-]", "_");
                outFile = new File(dir, safeName);
                if (outFile.exists()) {
                    outFile.delete();
                }

                URL url = new URL(info.apkUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "Mersal-Android");
                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new Exception("HTTP " + code);
                }

                long total = conn.getContentLengthLong();
                if (total <= 0) {
                    total = info.apkSize;
                }
                final long totalBytes = total;

                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[16384];
                    long downloaded = 0;
                    long lastUiUpdate = 0;
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        if (cancelled[0]) {
                            break;
                        }
                        out.write(buf, 0, read);
                        downloaded += read;
                        long now = System.currentTimeMillis();
                        if (now - lastUiUpdate > 250) {
                            lastUiUpdate = now;
                            final long dl = downloaded;
                            AndroidUtilities.runOnUIThread(() -> {
                                try {
                                    if (totalBytes > 0) {
                                        int pct = (int) Math.min(100, (dl * 100L) / totalBytes);
                                        progressDialog.setMessage(pct + "% (" + AndroidUtilities.formatFileSize(dl) + " / " + AndroidUtilities.formatFileSize(totalBytes) + ")");
                                    } else {
                                        progressDialog.setMessage("تم تحميل " + AndroidUtilities.formatFileSize(dl));
                                    }
                                } catch (Exception ignore) {}
                            });
                        }
                    }
                    out.flush();
                }
                if (cancelled[0] && outFile.exists()) {
                    outFile.delete();
                    outFile = null;
                }
            } catch (Exception e) {
                FileLog.e(e);
                error = e;
                if (outFile != null && outFile.exists()) {
                    outFile.delete();
                }
                outFile = null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
                isDownloading.set(false);
            }

            final File finalApk = outFile;
            final Exception finalErr = error;
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progressDialog.dismiss();
                } catch (Exception ignore) {}
                if (cancelled[0]) {
                    showToast("تم إلغاء تحميل التحديث");
                    return;
                }
                if (finalApk == null || !finalApk.exists()) {
                    showToast("فشل تحميل التحديث" + (finalErr != null ? ": " + finalErr.getMessage() : ""));
                    return;
                }
                launchApkInstaller(activity, finalApk);
            });
        });
    }

    private static void launchApkInstaller(Activity activity, File apkFile) {
        if (activity == null || activity.isFinishing() || apkFile == null || !apkFile.exists()) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
                AlertDialog.Builder b = new AlertDialog.Builder(activity);
                b.setTitle("صلاحية تثبيت التحديث");
                b.setMessage("يرجى السماح لتطبيق مرسال بتثبيت التطبيقات من هذا المصدر لإكمال التحديث، ثم اضغط على «التحقق من تحديثات مرسال الآن» مجدداً.");
                b.setPositiveButton("فتح الإعدادات", (d, w) -> {
                    try {
                        Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        activity.startActivity(permIntent);
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                });
                b.setNegativeButton("إلغاء", null);
                b.show();
                return;
            }

            Uri apkUri = FileProvider.getUriForFile(
                    activity,
                    ApplicationLoader.getApplicationId() + ".provider",
                    apkFile
            );
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            FileLog.e(e);
            showToast("تعذر تشغيل مثبت الحزم: " + e.getMessage());
        }
    }

    private static int parseBuildNumber(String tagName) {
        if (TextUtils.isEmpty(tagName)) {
            return 0;
        }
        Matcher m = BUILD_NUM_PATTERN.matcher(tagName.trim());
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignore) {}
        }
        return 0;
    }

    public static int compareVersions(String v1, String v2) {
        if (v1 == null) v1 = "";
        if (v2 == null) v2 = "";
        String[] p1 = v1.replaceAll("[^0-9.]", "").split("\\.");
        String[] p2 = v2.replaceAll("[^0-9.]", "").split("\\.");
        int len = Math.max(p1.length, p2.length);
        for (int i = 0; i < len; i++) {
            int n1 = (i < p1.length && !p1[i].isEmpty()) ? parseIntSafe(p1[i]) : 0;
            int n2 = (i < p2.length && !p2[i].isEmpty()) ? parseIntSafe(p2[i]) : 0;
            if (n1 != n2) {
                return Integer.compare(n1, n2);
            }
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static void showToast(String message) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, message, Toast.LENGTH_LONG).show();
            } catch (Exception ignore) {}
        });
    }
}
