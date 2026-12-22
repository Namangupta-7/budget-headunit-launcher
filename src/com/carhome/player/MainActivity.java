package com.carhome.player;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Home screen: two cards — Music (main) | Speed, weather, clock, trip (tap = Google Maps). */
public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1;
    private static final int REQ_USB_TREE = 2;
    private boolean askedUsbThisRun;
    private static final long WEATHER_EVERY_MS = 30 * 60 * 1000L;
    private static final long TRIP_RESET_GAP_MS = 10 * 60 * 1000L;

    private MusicService svc;
    private boolean bound;
    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((MusicService.LocalBinder) b).get();
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName n) {
            svc = null;
        }
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            refreshDrive();
            handler.postDelayed(this, 500);
        }
    };

    // Music
    private LinearLayout homeRow;
    private View musicCard, driveCard, songsPage, appsPage;
    private TextView sourceBtn, appsTitle;
    private TextView title, subtitle, elapsed, duration, songsEmpty;
    private ImageView art;
    private SeekBar seek;
    private boolean userSeeking;
    private ImageButton playBtn, shuffleBtn;
    private ListView songList;
    private EditText search;
    private final SongAdapter songAdapter = new SongAdapter();
    private int shownLibVersion = -1, shownArtVersion = -1;
    private Boolean shownActive;

    // Drive
    private TextView speed, gpsState, weather, weatherText, trip;
    private TextView updatePill;
    private Updater updater;
    private LocationManager lm;
    private boolean locationOn;
    private Location lastFix;
    private long lastFixAt; // uptime of the last GPS fix
    private boolean weatherLoading;

    // Apps
    private GridView appGrid;
    private final List<AppEntry> allApps = new ArrayList<>();
    private AppsAdapter appsAdapter;

    private SharedPreferences prefs;

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            loadAppsAsync();
        }
    };

    private final LocationListener gpsListener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { onFix(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    static final class AppEntry {
        final ComponentName cn;
        final String label;
        final Drawable icon;

        AppEntry(ComponentName cn, String label, Drawable icon) {
            this.cn = cn;
            this.label = label;
            this.icon = icon;
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);

        homeRow = findViewById(R.id.homeRow);
        musicCard = findViewById(R.id.musicCard);
        driveCard = findViewById(R.id.driveCard);
        songsPage = findViewById(R.id.songsPage);
        appsPage = findViewById(R.id.appsPage);
        sourceBtn = findViewById(R.id.sourceBtn);
        appsTitle = findViewById(R.id.appsTitle);
        title = findViewById(R.id.title);
        subtitle = findViewById(R.id.subtitle);
        elapsed = findViewById(R.id.elapsed);
        duration = findViewById(R.id.duration);
        songsEmpty = findViewById(R.id.songsEmpty);
        art = findViewById(R.id.art);
        seek = findViewById(R.id.seek);
        playBtn = findViewById(R.id.playBtn);
        shuffleBtn = findViewById(R.id.shuffleBtn);
        songList = findViewById(R.id.songList);
        search = findViewById(R.id.search);
        speed = findViewById(R.id.speed);
        gpsState = findViewById(R.id.gpsState);
        updatePill = findViewById(R.id.updatePill);
        updater = new Updater(this, (version, status) -> {
            if (version == null) {
                updatePill.setVisibility(View.GONE);
                return;
            }
            updatePill.setText(status != null ? status : getString(R.string.update_pill, version));
            updatePill.setVisibility(View.VISIBLE);
        });
        updatePill.setOnClickListener(v -> updater.install());
        weather = findViewById(R.id.weather);
        weatherText = findViewById(R.id.weatherText);
        trip = findViewById(R.id.trip);
        appGrid = findViewById(R.id.appGrid);

        // Rounded corners: the album art fills the card, clipped to its shape.
        musicCard.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        musicCard.setClipToOutline(true);
        applyMusicGradient(null);

        appsAdapter = new AppsAdapter();
        appGrid.setAdapter(appsAdapter);
        songList.setAdapter(songAdapter);

        playBtn.setOnClickListener(v -> { if (svc != null) { svc.toggle(); refresh(); } });
        findViewById(R.id.nextBtn).setOnClickListener(v -> { if (svc != null) svc.next(); });
        findViewById(R.id.prevBtn).setOnClickListener(v -> { if (svc != null) svc.prev(); });
        findViewById(R.id.songsBtn).setOnClickListener(v -> showSongs());
        title.setOnClickListener(v -> showSongs());
        shuffleBtn.setOnClickListener(v -> {
            if (svc == null) return;
            svc.toggleShuffle();
            toast(svc.isShuffle() ? "Shuffle on" : "Shuffle off");
            refresh();
        });
        findViewById(R.id.backSongs).setOnClickListener(v -> showHome());
        findViewById(R.id.backApps).setOnClickListener(v -> showHome());
        findViewById(R.id.appsBtn).setOnClickListener(v -> { showHome(); showApps(); });
        sourceBtn.setOnClickListener(v -> showSourceMenu());
        findViewById(R.id.rescanBtn).setOnClickListener(v -> {
            if (svc != null) svc.rescan();
            toast("Looking for songs…");
        });
        driveCard.setOnClickListener(v -> openGoogleMaps());

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) elapsed.setText(fmt(p));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                userSeeking = false;
                if (svc != null) svc.seekTo(s.getProgress());
            }
        });

        songList.setOnItemClickListener((parent, view, pos, id) -> {
            if (svc == null) return;
            svc.playPath((String) songAdapter.getItem(pos));
            showHome();
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { songAdapter.setQuery(s.toString()); }
        });
        appGrid.setOnItemClickListener((parent, view, pos, id) -> {
            AppEntry e = allApps.get(pos);
            if (pickingFor != null) { // remember this app for that source
                prefs.edit().putString("srcApp_" + pickingFor, e.cn.flattenToString()).apply();
                showHome();
            }
            launch(e);
        });

        applyOrientation(getResources().getConfiguration());
        showCachedWeather();
        showTrip();

        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pf.addDataScheme("package");
        registerReceiver(packageReceiver, pf);
        loadAppsAsync();

        requestMissingPermissions();

        // Opening the app = music on, from where it stopped.
        MusicService.start(this, MusicService.ACTION_FORCE_RESUME);
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, MusicService.class), conn, BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        MusicService.start(this, MusicService.ACTION_AUTO_RESUME);
        startLocation();
        handler.post(tick);
        updater.checkIfDue();
        maybeAskForUsb();
    }

    // ---------------------------------------------------------------- Telegram songs

    /** Once per start: if Telegram is set up and a USB drive is in but not writable, ask for it. */
    private void maybeAskForUsb() {
        if (askedUsbThisRun || !TelegramSync.get(this).hasToken()) return;
        new Thread(() -> {
            if (!UsbWriter.needsPermission(this)) return;
            runOnUiThread(() -> {
                if (askedUsbThisRun || isFinishing()) return;
                askedUsbThisRun = true;
                new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Save Telegram songs to USB")
                        .setMessage("Android needs your OK once. On the next screen, open the USB drive "
                                + "(from the ☰ menu if needed) and tap \"Use this folder\" → Allow.")
                        .setPositiveButton("Choose USB drive", (d, w) -> pickUsbDrive())
                        .setNegativeButton("Not now", null)
                        .show();
            });
        }, "usb-check").start();
    }

    private void pickUsbDrive() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra("android.content.extra.SHOW_ADVANCED", true)
                .putExtra("android.provider.extra.SHOW_ADVANCED", true);
        try {
            startActivityForResult(i, REQ_USB_TREE);
        } catch (android.content.ActivityNotFoundException e) {
            toast("This unit has no folder picker, so songs can't be saved to the USB drive.");
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_USB_TREE || result != RESULT_OK || data == null || data.getData() == null) return;
        android.net.Uri tree = data.getData();
        String problem = UsbWriter.checkPicked(tree);
        if (problem != null) {
            toast(problem);
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException e) {
            toast("Android didn't allow it. Please try again.");
            return;
        }
        UsbWriter.savePicked(this, tree);
        TelegramSync.get(this).wake();
        toast("✓ Telegram songs will be saved to this USB drive");
    }

    private void showTelegramDialog() {
        final TelegramSync t = TelegramSync.get(this);
        new Thread(() -> {
            final String usb = UsbWriter.isReady(this) ? "ready"
                    : UsbWriter.anyUsbPresent() ? "needs your OK (tap Choose USB drive)" : "not plugged in";
            runOnUiThread(() -> {
                if (isFinishing()) return;
                String bot = t.botName() != null ? t.botName()
                        : t.hasToken() ? "checking…" : "not set up";
                String msg = "Bot: " + bot
                        + "\nLinked to you: " + (t.hasOwner() ? "yes" : "not yet, send /start to your bot")
                        + "\nUSB drive: " + usb
                        + (t.status().isEmpty() ? "" : "\nNow: " + t.status())
                        + "\n\nTo set up, put the bot token in a file named carhome-telegram.txt on the "
                        + "USB drive, or type it below.";
                final EditText input = new EditText(this);
                input.setHint("Bot token from @BotFather");
                input.setSingleLine(true);
                LinearLayout box = new LinearLayout(this);
                int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20,
                        getResources().getDisplayMetrics());
                box.setPadding(pad, 0, pad, 0);
                box.addView(input, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Telegram songs")
                        .setMessage(msg)
                        .setView(box)
                        .setPositiveButton("Save", (d, w) -> {
                            String text = input.getText().toString();
                            if (text.trim().isEmpty()) return;
                            toast(t.setToken(text) ? "Token saved. Now send /start to your bot."
                                    : "That doesn't look like a bot token.");
                        })
                        .setNeutralButton("Choose USB drive", (d, w) -> pickUsbDrive())
                        .setNegativeButton("Close", null)
                        .show();
            });
        }, "usb-check").start();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        stopLocation();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (bound) {
            unbindService(conn);
            bound = false;
        }
        svc = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(packageReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        showHome(); // Home button pressed while already here
    }

    @Override
    public void onBackPressed() {
        if (songsPage.getVisibility() == View.VISIBLE || appsPage.getVisibility() == View.VISIBLE) {
            showHome();
        } else if (!isDefaultHome()) {
            super.onBackPressed();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        applyOrientation(c);
    }

    /** Steering-wheel and media buttons, for units that send them to the app on screen. */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (svc != null) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    svc.next();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    svc.prev();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_HEADSETHOOK:
                    svc.toggle();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    svc.play();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                case KeyEvent.KEYCODE_MEDIA_STOP:
                    svc.pause();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    svc.seekTo(svc.getPosition() + 10000);
                    return true;
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    svc.seekTo(Math.max(0, svc.getPosition() - 10000));
                    return true;
                default:
                    break;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void requestMissingPermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.ACCESS_FINE_LOCATION}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != REQ_PERMS) return;
        for (int i = 0; i < perms.length; i++) {
            boolean ok = results[i] == PackageManager.PERMISSION_GRANTED;
            if (Manifest.permission.READ_EXTERNAL_STORAGE.equals(perms[i])) {
                if (ok) MusicService.start(this, MusicService.ACTION_MOUNTED);
                else toast("Without file access the app can't find songs on your USB drive.");
            } else if (Manifest.permission.ACCESS_FINE_LOCATION.equals(perms[i])) {
                if (ok) startLocation();
                else toast("Without location, speed and weather won't work.");
            }
        }
    }

    // ---------------------------------------------------------------- music card

    private void refresh() {
        updateSourceBtn();
        if (svc == null) return;
        String t = svc.getTitle();
        setIfChanged(title, t.isEmpty() ? getString(R.string.no_song) : t);
        setIfChanged(subtitle, svc.getSubtitle());

        int dur = svc.getDuration();
        int pos = svc.getPosition();
        int max = Math.max(dur, 1);
        if (seek.getMax() != max) seek.setMax(max);
        if (!userSeeking) {
            seek.setProgress(Math.min(pos, max));
            setIfChanged(elapsed, fmt(pos));
        }
        setIfChanged(duration, dur > 0 ? fmt(dur) : "--:--");

        boolean active = svc.isActive();
        if (shownActive == null || shownActive != active) {
            shownActive = active;
            playBtn.setImageResource(active ? R.drawable.ic_pause_dark : R.drawable.ic_play_dark);
        }
        shuffleBtn.setAlpha(svc.isShuffle() ? 1f : 0.35f);

        if (svc.getArtVersion() != shownArtVersion) {
            shownArtVersion = svc.getArtVersion();
            art.setImageBitmap(svc.getArt());
            art.setVisibility(svc.getArt() == null ? View.INVISIBLE : View.VISIBLE);
            applyMusicGradient(svc.getArt());
        }

        if (svc.getLibraryVersion() != shownLibVersion) {
            shownLibVersion = svc.getLibraryVersion();
            songAdapter.setSongs(svc.getLibrary());
        }
        String cur = svc.getCurrentPath();
        if (!Objects.equals(cur, songAdapter.current)) {
            songAdapter.current = cur;
            songAdapter.notifyDataSetChanged();
        }
        boolean empty = songAdapter.getCount() == 0;
        songsEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            setIfChanged(songsEmpty, svc.isScanning() ? getString(R.string.scanning)
                    : getString(R.string.no_songs));
        }
    }

    // ---------------------------------------------------------------- drive card

    private void startLocation() {
        if (locationOn || lm == null) return;
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            setIfChanged(gpsState, getString(R.string.gps_off));
            return;
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, gpsListener, Looper.getMainLooper());
            locationOn = true;
            lastFixAt = SystemClock.uptimeMillis(); // don't flash "--" right after coming back
            // Weather right away from the last known place while GPS locks on.
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null) maybeFetchWeather(last);
        } catch (SecurityException | IllegalArgumentException e) {
            setIfChanged(gpsState, getString(R.string.gps_off));
        }
    }

    private void stopLocation() {
        if (!locationOn) return;
        lm.removeUpdates(gpsListener);
        locationOn = false;
    }

    private void onFix(Location l) {
        long now = SystemClock.uptimeMillis();
        float kmh;
        if (l.hasSpeed()) {
            kmh = l.getSpeed() * 3.6f;
        } else if (lastFix != null && now > lastFixAt) {
            kmh = lastFix.distanceTo(l) / ((now - lastFixAt) / 1000f) * 3.6f;
        } else {
            kmh = 0;
        }
        if (kmh < 3) kmh = 0; // GPS jitter while standing still

        // Trip distance: count only good fixes while moving. A long gap (car was off) starts a new trip.
        long wallNow = System.currentTimeMillis();
        long lastWall = prefs.getLong("tripLastAt", 0);
        float tripKm = prefs.getFloat("tripKm", 0);
        if (wallNow - lastWall > TRIP_RESET_GAP_MS) tripKm = 0;
        if (lastFix != null && kmh > 0 && l.getAccuracy() <= 30) {
            tripKm += lastFix.distanceTo(l) / 1000f;
        }
        prefs.edit().putFloat("tripKm", tripKm).putLong("tripLastAt", wallNow).apply();

        lastFix = l;
        lastFixAt = now;
        setIfChanged(speed, String.valueOf(Math.round(kmh)));
        setIfChanged(gpsState, getString(R.string.gps_ok));
        showTrip();
        maybeFetchWeather(l);
    }

    private void refreshDrive() {
        if (locationOn && lastFix != null && SystemClock.uptimeMillis() - lastFixAt > 8000) {
            setIfChanged(speed, "--");
            setIfChanged(gpsState, getString(R.string.gps_lost));
        }
    }

    private void showTrip() {
        long lastWall = prefs.getLong("tripLastAt", 0);
        float km = System.currentTimeMillis() - lastWall > TRIP_RESET_GAP_MS ? 0 : prefs.getFloat("tripKm", 0);
        setIfChanged(trip, String.format(Locale.US, "Trip %.1f km", km));
    }

    private void maybeFetchWeather(Location l) {
        if (weatherLoading) return;
        long last = prefs.getLong("wAt", 0);
        float lastLat = prefs.getFloat("wLat", 0), lastLon = prefs.getFloat("wLon", 0);
        float[] moved = new float[1];
        Location.distanceBetween(lastLat, lastLon, l.getLatitude(), l.getLongitude(), moved);
        if (System.currentTimeMillis() - last < WEATHER_EVERY_MS && moved[0] < 20000) return;
        weatherLoading = true;
        final double lat = l.getLatitude(), lon = l.getLongitude();
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                URL url = new URL(String.format(Locale.US,
                        "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
                                + "&current=temperature_2m,weather_code,is_day", lat, lon));
                c = (HttpURLConnection) url.openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject cur = new JSONObject(sb.toString()).getJSONObject("current");
                final float temp = (float) cur.getDouble("temperature_2m");
                final int code = cur.getInt("weather_code");
                final boolean day = cur.optInt("is_day", 1) == 1;
                runOnUiThread(() -> {
                    prefs.edit().putLong("wAt", System.currentTimeMillis())
                            .putFloat("wLat", (float) lat).putFloat("wLon", (float) lon)
                            .putFloat("wTemp", temp).putInt("wCode", code).putBoolean("wDay", day)
                            .apply();
                    showCachedWeather();
                });
            } catch (Exception ignored) {
                // No internet right now: try again on a later GPS fix.
            } finally {
                if (c != null) c.disconnect();
                runOnUiThread(() -> weatherLoading = false);
            }
        }, "weather").start();
    }

    private void showCachedWeather() {
        if (!prefs.contains("wTemp")) return;
        int code = prefs.getInt("wCode", 0);
        boolean day = prefs.getBoolean("wDay", true);
        setIfChanged(weather, weatherIcon(code, day) + "  " + Math.round(prefs.getFloat("wTemp", 0)) + "°");
        setIfChanged(weatherText, weatherName(code));
    }

    private static String weatherIcon(int code, boolean day) {
        if (code == 0) return day ? "☀" : "☾";
        if (code <= 2) return "⛅";
        if (code == 3) return "☁";
        if (code == 45 || code == 48) return "🌫";
        if (code >= 95) return "⛈";
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return "❄";
        if (code >= 51) return "🌧";
        return "☁";
    }

    private static String weatherName(int code) {
        if (code == 0) return "Clear";
        if (code <= 2) return "Partly cloudy";
        if (code == 3) return "Cloudy";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) return "Rain";
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return "Snow";
        if (code >= 95) return "Thunderstorm";
        return "";
    }

    // ---------------------------------------------------------------- Google Maps

    private void openGoogleMaps() {
        Intent i = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
        if (i == null) {
            toast("Google Maps isn't installed");
            return;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    // ---------------------------------------------------------------- music source

    private static final String[] SOURCES = {"usb", "bt", "radio", "aa"};
    private String pickingFor; // source whose app the driver is choosing, or null

    private static String sourceName(String src) {
        switch (src) {
            case "bt": return "Bluetooth";
            case "radio": return "Radio FM";
            case "aa": return "Android Auto";
            default: return "USB";
        }
    }

    private String currentSource() {
        return getSharedPreferences("player", MODE_PRIVATE).getString("source", "usb");
    }

    private void setSource(String src) {
        getSharedPreferences("player", MODE_PRIVATE).edit().putString("source", src).apply();
        updateSourceBtn();
    }

    private void updateSourceBtn() {
        setIfChanged(sourceBtn, sourceName(currentSource()) + "  ▾");
    }

    private void showSourceMenu() {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(
                new android.view.ContextThemeWrapper(this, android.R.style.Theme_Material), sourceBtn);
        for (int i = 0; i < SOURCES.length; i++) menu.getMenu().add(0, i, i, sourceName(SOURCES[i]));
        menu.getMenu().add(0, 98, 98, "Telegram songs…");
        menu.getMenu().add(0, 99, 99, "Change which apps open…");
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 98) {
                showTelegramDialog();
            } else if (item.getItemId() == 99) {
                SharedPreferences.Editor ed = prefs.edit();
                for (String s : SOURCES) ed.remove("srcApp_" + s);
                ed.apply();
                toast("Next time you pick Bluetooth, Radio or Android Auto, you'll choose its app");
            } else {
                selectSource(SOURCES[item.getItemId()]);
            }
            return true;
        });
        menu.show();
    }

    private void selectSource(String src) {
        if ("usb".equals(src)) {
            setSource(src);
            if (svc != null) svc.play();
            return;
        }
        if (svc != null && svc.isActive()) svc.pause(); // don't play over the other source
        setSource(src);
        AppEntry e = findSourceApp(src);
        if (e != null) {
            launch(e);
        } else {
            pickingFor = src;
            setIfChanged(appsTitle, "Choose the app for " + sourceName(src));
            showApps();
        }
    }

    /**
     * The unit's app for a source: the one you chose before. Bluetooth and Radio are also
     * recognised by name; Android Auto is always chosen by you the first time.
     */
    private AppEntry findSourceApp(String src) {
        String saved = prefs.getString("srcApp_" + src, null);
        if (saved != null) {
            for (AppEntry e : allApps) if (e.cn.flattenToString().equals(saved)) return e;
        }
        if ("aa".equals(src)) return null; // first time: you pick the app (e.g. Xcar)
        for (AppEntry e : allApps) {
            String label = e.label.toLowerCase(Locale.ROOT);
            String flat = label.replace(" ", "");
            String pkg = e.cn.getPackageName().toLowerCase(Locale.ROOT);
            switch (src) {
                case "bt":
                    if (flat.contains("btmusic") || flat.contains("bluetoothmusic")
                            || flat.contains("musicbt") || flat.contains("a2dp")
                            || pkg.contains("btmusic") || pkg.contains("a2dp")) return e;
                    break;
                case "radio":
                    if (label.contains("radio") || flat.equals("fm") || label.startsWith("fm ")
                            || pkg.contains("radio")) return e;
                    break;
                default:
                    break;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- pages & layout

    private void showHome() {
        pickingFor = null;
        setIfChanged(appsTitle, getString(R.string.all_apps));
        songsPage.setVisibility(View.GONE);
        appsPage.setVisibility(View.GONE);
        hideKeyboard();
        if (search.length() > 0) search.setText("");
    }

    private void showSongs() {
        appsPage.setVisibility(View.GONE);
        songsPage.setVisibility(View.VISIBLE);
        if (svc != null) {
            int i = songAdapter.indexOf(svc.getCurrentPath());
            if (i >= 0) songList.setSelection(Math.max(0, i - 2));
        }
    }

    private void showApps() {
        songsPage.setVisibility(View.GONE);
        appsPage.setVisibility(View.VISIBLE);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
        search.clearFocus();
    }

    /** Landscape: music (big) and speed side by side. Portrait (e.g. testing on a phone): stacked. */
    private void applyOrientation(Configuration c) {
        boolean portrait = c.orientation == Configuration.ORIENTATION_PORTRAIT;
        homeRow.setOrientation(portrait ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        setCard(musicCard, portrait, portrait ? 1.8f : 1.4f, false);
        setCard(driveCard, portrait, 1f, true);
    }

    /** Soft gradient for the music card, tinted with the album art's main colour. */
    private void applyMusicGradient(android.graphics.Bitmap bmp) {
        int tint = 0xFF2A4A7A; // default blue when a song has no art
        if (bmp != null) {
            try {
                android.graphics.Bitmap one = android.graphics.Bitmap.createScaledBitmap(bmp, 1, 1, true);
                tint = one.getPixel(0, 0);
            } catch (Exception ignored) {
            }
        }
        int top = blend(tint, 0xFF0B0E13, 0.55f);
        int bottom = blend(tint, 0xFF0B0E13, 0.88f);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        g.setCornerRadius(dp(20));
        musicCard.setBackground(g);
    }

    /** Mixes colour a towards colour b; amount 0 = all a, 1 = all b. */
    private static int blend(int a, int b, float amount) {
        float k = 1 - amount;
        int r = (int) (((a >> 16) & 0xFF) * k + ((b >> 16) & 0xFF) * amount);
        int g = (int) (((a >> 8) & 0xFF) * k + ((b >> 8) & 0xFF) * amount);
        int bl = (int) ((a & 0xFF) * k + (b & 0xFF) * amount);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private void setCard(View v, boolean portrait, float weight, boolean gap) {
        LinearLayout.LayoutParams lp = portrait
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
        if (gap) {
            if (portrait) lp.topMargin = dp(12);
            else lp.setMarginStart(dp(12));
        }
        v.setLayoutParams(lp);
    }

    // ---------------------------------------------------------------- apps

    private void loadAppsAsync() {
        final PackageManager pm = getPackageManager();
        final String self = getPackageName();
        new Thread(() -> {
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            final List<AppEntry> list = new ArrayList<>();
            for (ResolveInfo ri : ris) {
                if (self.equals(ri.activityInfo.packageName)) continue;
                list.add(new AppEntry(
                        new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name),
                        String.valueOf(ri.loadLabel(pm)), ri.loadIcon(pm)));
            }
            Collections.sort(list, (a, b) -> a.label.compareToIgnoreCase(b.label));
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                allApps.clear();
                allApps.addAll(list);
                appsAdapter.notifyDataSetChanged();
            });
        }, "app-list").start();
    }

    private void launch(AppEntry e) {
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(e.cn)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(i);
        } catch (Exception ex) {
            toast("Couldn't open " + e.label);
        }
    }

    private boolean isDefaultHome() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo ri = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return ri != null && ri.activityInfo != null
                && getPackageName().equals(ri.activityInfo.packageName);
    }

    // ---------------------------------------------------------------- helpers

    private static void setIfChanged(TextView tv, CharSequence s) {
        if (!TextUtils.equals(tv.getText(), s)) tv.setText(s);
    }

    private static String fmt(int ms) {
        int s = Math.max(0, ms / 1000);
        int h = s / 3600;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, (s / 60) % 60, s % 60);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private final class AppsAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return allApps.size();
        }

        @Override
        public Object getItem(int i) {
            return allApps.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout tile;
            if (cv == null) {
                tile = new LinearLayout(MainActivity.this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setBackgroundResource(R.drawable.bg_tile);
                tile.setPadding(dp(8), dp(14), dp(8), dp(12));
                ImageView icon = new ImageView(MainActivity.this);
                tile.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));
                TextView label = new TextView(MainActivity.this);
                label.setTextColor(getColor(R.color.text));
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                label.setGravity(Gravity.CENTER);
                label.setMaxLines(2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(8);
                tile.addView(label, lp);
            } else {
                tile = (LinearLayout) cv;
            }
            AppEntry e = allApps.get(pos);
            ((ImageView) tile.getChildAt(0)).setImageDrawable(e.icon);
            ((TextView) tile.getChildAt(1)).setText(e.label);
            return tile;
        }
    }

    private final class SongAdapter extends BaseAdapter {
        private List<String> all = new ArrayList<>();
        private List<String> shown = all;
        private String query = "";
        String current;

        void setSongs(List<String> songs) {
            all = new ArrayList<>(songs);
            applyFilter();
        }

        void setQuery(String q) {
            query = q.trim().toLowerCase(Locale.ROOT);
            applyFilter();
        }

        private void applyFilter() {
            if (query.isEmpty()) {
                shown = all;
            } else {
                shown = new ArrayList<>();
                for (String p : all) {
                    if (p.toLowerCase(Locale.ROOT).contains(query)) shown.add(p);
                }
            }
            notifyDataSetChanged();
        }

        int indexOf(String path) {
            return path == null ? -1 : shown.indexOf(path);
        }

        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int i) {
            return shown.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout row;
            if (cv == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(20), dp(14), dp(20), dp(14));
                TextView name = new TextView(MainActivity.this);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                TextView folder = new TextView(MainActivity.this);
                folder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                folder.setTextColor(getColor(R.color.text_dim));
                folder.setSingleLine(true);
                folder.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(name);
                row.addView(folder);
            } else {
                row = (LinearLayout) cv;
            }
            String p = shown.get(pos);
            TextView name = (TextView) row.getChildAt(0);
            TextView folder = (TextView) row.getChildAt(1);
            name.setText(Library.displayName(p));
            name.setTextColor(getColor(p.equals(current) ? R.color.accent : R.color.text));
            folder.setText(Library.folderName(p));
            return row;
        }
    }
}
