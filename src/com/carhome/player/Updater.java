package com.carhome.player;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/**
 * Checks GitHub for a newer Car Home release (at most once a day, a few KB) and installs it
 * through Android's own installer. The download must be the same app, signed with the same
 * key, and newer than what is installed, or it is refused.
 */
public final class Updater {

    public interface Listener {
        /** Called on the main thread. version is null when there is nothing to offer. */
        void onUpdateState(String version, String status);
    }

    private static final String API =
            "https://api.github.com/repos/Namangupta-7/budget-headunit-launcher/releases/latest";
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long RETRY = 60L * 60 * 1000;      // no internet yet: try again in an hour
    private static final int MAX_APK = 20 * 1024 * 1024;

    private final Activity activity;
    private final Listener listener;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean busy;

    public Updater(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.prefs = activity.getSharedPreferences("updater", Context.MODE_PRIVATE);
    }

    /** Show a known update at once; ask GitHub again only when the last check is old enough. */
    public void checkIfDue() {
        String known = prefs.getString("version", null);
        if (known != null && isNewer(known, installedVersion())) post(known, null);
        else if (known != null) prefs.edit().remove("version").remove("url").apply();

        long now = System.currentTimeMillis();
        long next = prefs.getLong("nextCheck", 0);
        if (busy || now < next) return;
        busy = true;
        prefs.edit().putLong("nextCheck", now + RETRY).apply();
        new Thread(this::check, "update-check").start();
    }

    private void check() {
        try {
            JSONObject rel = new JSONObject(new String(get(API, 256 * 1024), "UTF-8"));
            String version = rel.getString("tag_name").replaceFirst("^[vV]", "");
            String url = null;
            JSONArray assets = rel.optJSONArray("assets");
            for (int i = 0; assets != null && i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.getString("name").toLowerCase().endsWith(".apk")) {
                    url = a.getString("browser_download_url");
                    break;
                }
            }
            prefs.edit().putLong("nextCheck", System.currentTimeMillis() + DAY).apply();
            if (url != null && url.startsWith("https://") && isNewer(version, installedVersion())) {
                prefs.edit().putString("version", version).putString("url", url).apply();
                post(version, null);
            }
        } catch (Exception ignored) {
            // Offline or GitHub unreachable: stay quiet, retry later.
        } finally {
            busy = false;
        }
    }

    /** The user tapped the update pill. */
    public void install() {
        final String version = prefs.getString("version", null);
        final String url = prefs.getString("url", null);
        if (version == null || url == null || busy) return;

        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            post(version, activity.getString(R.string.update_allow));
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
            return;
        }

        busy = true;
        post(version, activity.getString(R.string.update_downloading));
        new Thread(() -> {
            File apk = new File(activity.getCacheDir(), "update.apk");
            try {
                download(url, apk);
                String problem = verify(apk);
                if (problem != null) {
                    apk.delete();
                    post(version, problem);
                    return;
                }
                commit(apk);
                post(version, activity.getString(R.string.update_installing));
            } catch (Exception e) {
                post(version, activity.getString(R.string.update_failed));
            } finally {
                apk.delete();
                busy = false;
            }
        }, "update-install").start();
    }

    /** Same package, same signing key, higher version code. Returns a message on failure. */
    private String verify(File apk) throws Exception {
        PackageManager pm = activity.getPackageManager();
        PackageInfo mine = pm.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES);
        PackageInfo theirs = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (theirs == null || !activity.getPackageName().equals(theirs.packageName)
                || theirs.versionCode <= mine.versionCode) {
            return activity.getString(R.string.update_bad);
        }
        Signature[] a = mine.signatures, b = theirs.signatures;
        // Some Android versions do not report signatures for a file; the installer still checks.
        if (a != null && b != null && b.length > 0 && !Arrays.equals(a, b)) {
            return activity.getString(R.string.update_bad);
        }
        return null;
    }

    /** Hands the APK to Android's installer, which shows its normal Install screen. */
    private void commit(File apk) throws Exception {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        try {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("update.apk", 0, apk.length())) {
                copy(in, out);
                session.fsync(out);
            }
            Intent done = new Intent(activity, InstallReceiver.class);
            PendingIntent pi = PendingIntent.getBroadcast(activity, id, done,
                    PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(pi.getIntentSender());
        } catch (Exception e) {
            session.abandon();
            throw e;
        } finally {
            session.close();
        }
    }

    private void download(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            if (c.getContentLength() > MAX_APK) throw new Exception("too big");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                if (copy(in, out) > MAX_APK) throw new Exception("too big");
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] get(String url, int limit) throws Exception {
        HttpURLConnection c = open(url);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                if (copy(in, out) > limit) throw new Exception("too big");
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);   // GitHub download links redirect (https to https)
        c.setRequestProperty("User-Agent", "CarHome-Updater");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    private static long copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
            if (total > MAX_APK + 1) break;
        }
        return total;
    }

    private String installedVersion() {
        try {
            return activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** True when version a (like "1.2.0") is higher than b. */
    static boolean isNewer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private void post(String version, String status) {
        main.post(() -> listener.onUpdateState(version, status));
    }
}
