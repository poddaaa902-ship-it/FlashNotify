package com.flashnotify.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Checks GitHub Releases for newer versions of FlashNotify, downloads the APK
 * into cacheDir/updates/, and launches Android's one-tap installer.
 */
public final class AppUpdater {
    private static final String TAG = "AppUpdater";
    public static final String GITHUB_REPO = "poddaaa902-ship-it/FlashNotify";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/" + GITHUB_REPO + "/releases/latest";
    private static final long AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L; // 12 hours
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashUpdateWorker");
        t.setDaemon(true);
        return t;
    });

    private static volatile File pendingInstallApk = null;
    private static volatile boolean checkInProgress = false;

    public interface StatusCallback {
        void onStatus(String message);
    }

    public static final class ReleaseInfo {
        public final String tagName;
        public final String versionName;
        public final String releaseNotes;
        public final String apkUrl;
        public final long apkSizeBytes;

        ReleaseInfo(String tagName, String versionName, String releaseNotes, String apkUrl, long apkSizeBytes) {
            this.tagName = tagName;
            this.versionName = versionName;
            this.releaseNotes = releaseNotes;
            this.apkUrl = apkUrl;
            this.apkSizeBytes = apkSizeBytes;
        }
    }

    private AppUpdater() {}

    public static String getCurrentVersionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "1.0.0";
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    public static void maybeResumePendingInstall(Activity activity) {
        File pending = pendingInstallApk;
        if (pending == null || !pending.exists()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            return;
        }
        pendingInstallApk = null;
        launchInstaller(activity, pending);
    }

    public static void checkForUpdates(Activity activity, boolean manual, StatusCallback statusCallback) {
        if (checkInProgress) {
            if (manual) {
                Toast.makeText(activity, "جاري التحقق من التحديثات بالفعل...", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        if (!manual) {
            long lastCheck = FlashPrefs.getLastUpdateCheckMs(activity);
            if (System.currentTimeMillis() - lastCheck < AUTO_CHECK_INTERVAL_MS) {
                return;
            }
        }

        checkInProgress = true;
        if (manual && statusCallback != null) {
            activity.runOnUiThread(() -> statusCallback.onStatus("جاري التحقق من وجود تحديثات..."));
        }

        final Context appContext = activity.getApplicationContext();
        final String currentVersion = getCurrentVersionName(appContext);

        executor.execute(() -> {
            try {
                ReleaseInfo release = fetchLatestRelease();
                FlashPrefs.setLastUpdateCheckMs(appContext, System.currentTimeMillis());

                if (release == null || release.apkUrl == null || release.apkUrl.isEmpty()) {
                    activity.runOnUiThread(() -> {
                        String msg = "لا توجد إصدارات منشورة بعد";
                        if (statusCallback != null) statusCallback.onStatus(msg);
                        if (manual && !activity.isFinishing()) {
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }

                int cmp = compareVersions(release.versionName, currentVersion);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (cmp > 0) {
                        if (statusCallback != null) {
                            statusCallback.onStatus("يتوفر إصدار جديد: v" + release.versionName);
                        }
                        showUpdateDialog(activity, release, currentVersion);
                    } else {
                        String msg = "أنت على أحدث إصدار (v" + currentVersion + ")";
                        if (statusCallback != null) statusCallback.onStatus(msg);
                        if (manual) {
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Update check failed", e);
                activity.runOnUiThread(() -> {
                    if (manual && !activity.isFinishing()) {
                        String msg = "تعذر الاتصال بـ GitHub، تأكد من الإنترنت وجرب تاني";
                        if (statusCallback != null) statusCallback.onStatus(msg);
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                    }
                });
            } finally {
                checkInProgress = false;
            }
        });
    }

    private static ReleaseInfo fetchLatestRelease() throws Exception {
        HttpURLConnection conn = openConnection(LATEST_RELEASE_API, true);
        try {
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return null;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new Exception("HTTP " + code);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject json = new JSONObject(sb.toString());
            String tag = json.optString("tag_name", "").trim();
            if (tag.isEmpty()) return null;
            String version = normalizeVersion(tag);
            String notes = json.optString("body", "").trim();

            JSONArray assets = json.optJSONArray("assets");
            String apkUrl = null;
            long apkSize = -1L;
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.getJSONObject(i);
                    String name = asset.optString("name", "");
                    if (name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url", "");
                        apkSize = asset.optLong("size", -1L);
                        break;
                    }
                }
            }
            return new ReleaseInfo(tag, version, notes, apkUrl, apkSize);
        } finally {
            conn.disconnect();
        }
    }

    private static void showUpdateDialog(Activity activity, ReleaseInfo release, String currentVersion) {
        StringBuilder message = new StringBuilder();
        message.append("الإصدار الحالي: v").append(currentVersion).append("\n");
        message.append("الإصدار الجديد: v").append(release.versionName);
        if (release.apkSizeBytes > 0) {
            long kb = Math.max(1, release.apkSizeBytes / 1024);
            message.append(" (").append(kb).append(" KB)");
        }
        if (!release.releaseNotes.isEmpty()) {
            message.append("\n\n").append(release.releaseNotes);
        }

        new AlertDialog.Builder(activity)
                .setTitle("يتوفر تحديث جديد!")
                .setMessage(message.toString())
                .setPositiveButton("تحديث الآن", (dialog, which) -> downloadAndInstall(activity, release))
                .setNegativeButton("لاحقاً", null)
                .show();
    }

    private static void downloadAndInstall(Activity activity, ReleaseInfo release) {
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        container.setPadding(pad, pad, pad, pad);

        TextView tvProgress = new TextView(activity);
        tvProgress.setText("جاري تحميل التحديث...");
        tvProgress.setTextSize(14f);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(release.apkSizeBytes <= 0);
        progressBar.setMax(100);
        LinearLayout.LayoutParams pbParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        pbParams.topMargin = (int) (12 * activity.getResources().getDisplayMetrics().density);
        progressBar.setLayoutParams(pbParams);

        container.addView(tvProgress);
        container.addView(progressBar);

        AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setTitle("تحميل التحديث v" + release.versionName)
                .setView(container)
                .setCancelable(false)
                .create();
        progressDialog.show();

        final Context appContext = activity.getApplicationContext();
        executor.execute(() -> {
            File target = new File(ApkFileProvider.getUpdatesDir(appContext), "FlashNotify-update.apk");
            try {
                // Clean old cached APKs
                File[] existing = ApkFileProvider.getUpdatesDir(appContext).listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }

                HttpURLConnection conn = openConnectionFollowingRedirects(release.apkUrl);
                try {
                    long total = conn.getContentLengthLong();
                    if (total <= 0) total = release.apkSizeBytes;
                    long downloaded = 0L;

                    try (InputStream in = new BufferedInputStream(conn.getInputStream());
                         FileOutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[8192];
                        int n;
                        int lastPct = -1;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            downloaded += n;
                            if (total > 0) {
                                int pct = (int) Math.min(100, (downloaded * 100L) / total);
                                if (pct != lastPct) {
                                    lastPct = pct;
                                    final int finalPct = pct;
                                    final long dlKb = downloaded / 1024;
                                    final long totKb = total / 1024;
                                    activity.runOnUiThread(() -> {
                                        progressBar.setIndeterminate(false);
                                        progressBar.setProgress(finalPct);
                                        tvProgress.setText("جاري التحميل: " + finalPct + "% (" + dlKb + " / " + totKb + " KB)");
                                    });
                                }
                            }
                        }
                        out.flush();
                    }
                } finally {
                    conn.disconnect();
                }

                if (!isValidApkFile(target)) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    throw new Exception("Downloaded file is not a valid APK");
                }

                activity.runOnUiThread(() -> {
                    if (progressDialog.isShowing()) progressDialog.dismiss();
                    if (activity.isFinishing() || activity.isDestroyed()) return;

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            && !activity.getPackageManager().canRequestPackageInstalls()) {
                        pendingInstallApk = target;
                        new AlertDialog.Builder(activity)
                                .setTitle("إذن تثبيت التحديث")
                                .setMessage("اسمح للتطبيق بتثبيت التحديثات مرة واحدة، وأول ما ترجع هيفتح التثبيت فوراً.")
                                .setPositiveButton("فتح الإعدادات", (d, w) -> {
                                    Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                                    intent.setData(Uri.parse("package:" + activity.getPackageName()));
                                    activity.startActivity(intent);
                                })
                                .setNegativeButton("إلغاء", (d, w) -> pendingInstallApk = null)
                                .show();
                    } else {
                        launchInstaller(activity, target);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Failed downloading update", e);
                activity.runOnUiThread(() -> {
                    if (progressDialog.isShowing()) progressDialog.dismiss();
                    if (!activity.isFinishing()) {
                        Toast.makeText(activity, "فشل تحميل التحديث، حاول مرة أخرى", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private static void launchInstaller(Activity activity, File apkFile) {
        try {
            Uri uri = ApkFileProvider.getUriForApk(apkFile);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Could not launch package installer", e);
            Toast.makeText(activity, "تعذر فتح شاشة التثبيت", Toast.LENGTH_LONG).show();
        }
    }

    private static HttpURLConnection openConnection(String urlStr, boolean isApi) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "FlashNotify-Android");
        if (isApi) {
            conn.setRequestProperty("Accept", "application/vnd.github+json");
        }
        return conn;
    }

    private static HttpURLConnection openConnectionFollowingRedirects(String urlStr) throws Exception {
        String current = urlStr;
        for (int i = 0; i < 6; i++) {
            HttpURLConnection conn = openConnection(current, false);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String next = conn.getHeaderField("Location");
                conn.disconnect();
                if (next == null || next.isEmpty()) throw new Exception("Redirect without Location");
                current = next;
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new Exception("Download HTTP " + code);
            }
            return conn;
        }
        throw new Exception("Too many redirects");
    }

    private static boolean isValidApkFile(File file) {
        if (!file.exists() || file.length() < 1024) return false;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] header = new byte[2];
            return fis.read(header) == 2 && header[0] == 'P' && header[1] == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private static String normalizeVersion(String tag) {
        String v = tag.trim();
        if (v.startsWith("v") || v.startsWith("V")) {
            v = v.substring(1);
        }
        return v;
    }

    private static int compareVersions(String remote, String local) {
        String[] rParts = normalizeVersion(remote).split("\\.");
        String[] lParts = normalizeVersion(local).split("\\.");
        int len = Math.max(rParts.length, lParts.length);
        for (int i = 0; i < len; i++) {
            int r = parsePart(i < rParts.length ? rParts[i] : "0");
            int l = parsePart(i < lParts.length ? lParts[i] : "0");
            if (r != l) return Integer.compare(r, l);
        }
        return 0;
    }

    private static int parsePart(String raw) {
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') digits.append(c);
            else break;
        }
        if (digits.length() == 0) return 0;
        try {
            return Integer.parseInt(digits.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
