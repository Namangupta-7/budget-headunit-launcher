package com.carhome.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Plays music and remembers exactly where it stopped. When the car is switched on again
 * (boot, wake from sleep, or USB drive re-mounted) it waits for the drive and resumes.
 * It never holds a wake lock, so it can't stop the unit from sleeping and drain the battery.
 */
public class MusicService extends Service implements MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener,
        AudioManager.OnAudioFocusChangeListener {

    public static final String ACTION_AUTO_RESUME = "com.carhome.player.AUTO_RESUME";
    /** Car switched on or app opened: play from where it stopped, even if it was paused. */
    public static final String ACTION_FORCE_RESUME = "com.carhome.player.FORCE_RESUME";
    public static final String ACTION_MOUNTED = "com.carhome.player.MOUNTED";
    public static final String ACTION_TOGGLE = "com.carhome.player.TOGGLE";
    public static final String ACTION_NEXT = "com.carhome.player.NEXT";
    public static final String ACTION_PREV = "com.carhome.player.PREV";

    private static final String CHANNEL = "playback";
    private static final int NOTIF_ID = 1;
    private static final int SAVE_EVERY_MS = 5000;
    private static final int WAIT_STEP_MS = 2000;
    private static final int WAIT_MAX_TRIES = 60; // about 2 minutes for a slow USB drive

    public static void start(Context c, String action) {
        Intent i = new Intent(c, MusicService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    public class LocalBinder extends Binder {
        public MusicService get() {
            return MusicService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random random = new Random();

    private SharedPreferences prefs;
    private AudioManager audio;
    private Object focusRequest; // AudioFocusRequest on Android 8+
    private MediaSession session;

    private MediaPlayer player;
    private boolean prepared;
    private int pendingSeek = -1;
    private boolean startWhenPrepared;
    private int lastPos;

    private List<String> library = new ArrayList<>();
    private int libraryVersion;
    private boolean scanning;

    private String currentPath;
    private int index = -1;
    private boolean shuffle;
    private boolean wantPlaying;        // what the driver wants: survives restarts
    private boolean pausedByFocusLoss;  // e.g. a phone call or navigation voice
    private boolean retriedCurrent;
    private int errorStreak;
    private long focusLostAt;
    private boolean wantBeforeLoss;
    private String title = "";
    private String subtitle = "";

    private boolean waitingForFile;
    private int waitTries;
    private long screenOffAt;

    private Bitmap art;
    private int artVersion;
    private String artPath;

    private final Runnable waitTick = new Runnable() {
        @Override
        public void run() {
            if (currentPath == null) {
                waitingForFile = false;
                return;
            }
            if (new File(currentPath).canRead()) {
                waitingForFile = false;
                loadAndPlay(currentPath, lastPos, wantPlaying);
            } else if (++waitTries < WAIT_MAX_TRIES) {
                handler.postDelayed(this, WAIT_STEP_MS);
            } else {
                waitingForFile = false;
                update();
            }
        }
    };

    private final Runnable saver = new Runnable() {
        @Override
        public void run() {
            if (isPlaying()) saveState();
            handler.postDelayed(this, SAVE_EVERY_MS);
        }
    };

    private final BroadcastReceiver powerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(a)) {
                // Screen off for over a minute = the car was switched off: always resume.
                // A short off/on is just the display button, so respect a pause.
                boolean carRestart = screenOffAt > 0
                        && SystemClock.elapsedRealtime() - screenOffAt > 60000;
                screenOffAt = 0;
                handler.postDelayed(carRestart ? MusicService.this::forceResume
                        : MusicService.this::autoResume, 1500);
                return;
            }
            screenOffAt = SystemClock.elapsedRealtime();
            // Screen off or shutdown: the car is probably being switched off.
            // Many units stop all audio right before sleeping; that must not count as "the driver paused".
            if (wantBeforeLoss && SystemClock.elapsedRealtime() - focusLostAt < 10000) {
                wantPlaying = true;
            }
            wantBeforeLoss = false;
            pausedByFocusLoss = false;
            saveState();
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("player", MODE_PRIVATE);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        shuffle = prefs.getBoolean("shuffle", false);
        wantPlaying = prefs.getBoolean("want", false);
        currentPath = prefs.getString("path", null);
        lastPos = prefs.getInt("pos", 0);
        library = Library.loadCache(this);
        index = currentPath == null ? -1 : library.indexOf(currentPath);
        if (currentPath != null) readMetadata(currentPath);

        createChannel();
        setupSession();
        startForeground(NOTIF_ID, buildNotification());

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SHUTDOWN);
        registerReceiver(powerReceiver, f);

        handler.postDelayed(saver, SAVE_EVERY_MS);
        if (library.isEmpty()) rescan();
        TelegramSync.get(this).start(this::rescan);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification());
        String a = intent == null ? ACTION_AUTO_RESUME : intent.getAction();
        if (a == null) return START_STICKY;
        switch (a) {
            case ACTION_AUTO_RESUME:
                autoResume();
                break;
            case ACTION_FORCE_RESUME:
                forceResume();
                break;
            case ACTION_MOUNTED:
                rescan();
                autoResume();
                break;
            case ACTION_TOGGLE:
                toggle();
                break;
            case ACTION_NEXT:
                next();
                break;
            case ACTION_PREV:
                prev();
                break;
            default:
                break;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        TelegramSync.get(this).stop();
        saveState();
        handler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(powerReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        releasePlayer();
        abandonFocus();
        session.release();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- public controls

    public void play() {
        errorStreak = 0;
        pausedByFocusLoss = false;
        if (player != null && prepared) {
            startPlayback();
        } else if (player != null) {
            startWhenPrepared = true;
            wantPlaying = true;
            saveState();
            update();
        } else if (currentPath != null) {
            wantPlaying = true;
            saveState();
            if (new File(currentPath).canRead()) loadAndPlay(currentPath, lastPos, true);
            else waitForFile();
            update();
        } else if (!library.isEmpty()) {
            loadAndPlay(library.get(0), 0, true);
        }
    }

    public void pause() {
        getPosition();
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (IllegalStateException ignored) {
            }
        }
        cancelWait();
        startWhenPrepared = false;
        wantPlaying = false;
        pausedByFocusLoss = false;
        saveState();
        update();
    }

    public void toggle() {
        if (isActive()) pause();
        else play();
    }

    public void next() {
        errorStreak = 0;
        skip(1);
    }

    public void prev() {
        errorStreak = 0;
        if (library.isEmpty()) return;
        if (prepared && getPosition() > 3000) {
            seekTo(0);
            return;
        }
        int i = index <= 0 ? library.size() - 1 : index - 1;
        loadAndPlay(library.get(i), 0, true);
    }

    public void playPath(String path) {
        errorStreak = 0;
        pausedByFocusLoss = false;
        loadAndPlay(path, 0, true);
    }

    public void seekTo(int ms) {
        lastPos = Math.max(0, ms);
        if (player != null && prepared) {
            try {
                player.seekTo(lastPos);
            } catch (IllegalStateException ignored) {
            }
        } else {
            pendingSeek = lastPos;
        }
        saveState();
        update();
    }

    public void toggleShuffle() {
        shuffle = !shuffle;
        saveState();
    }

    public void rescan() {
        if (scanning) return;
        scanning = true;
        final Context app = getApplicationContext();
        new Thread(() -> {
            final List<String> found = Library.scan();
            handler.post(() -> {
                scanning = false;
                // An empty result usually means the USB drive isn't ready yet: keep the old list.
                if (found.isEmpty() && !library.isEmpty()) return;
                library = found;
                index = currentPath == null ? -1 : library.indexOf(currentPath);
                libraryVersion++;
                Library.saveCache(app, found);
            });
        }, "song-scan").start();
    }

    // ---------------------------------------------------------------- state for the screen

    public boolean isPlaying() {
        if (player == null || !prepared) return false;
        try {
            return player.isPlaying();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    /** True while playing or about to play (loading, waiting for the USB drive). */
    public boolean isActive() {
        return isPlaying() || (wantPlaying && !pausedByFocusLoss
                && (waitingForFile || (player != null && !prepared && startWhenPrepared)));
    }

    public int getPosition() {
        if (player != null && prepared) {
            try {
                lastPos = player.getCurrentPosition();
            } catch (IllegalStateException ignored) {
            }
        } else if (pendingSeek >= 0) {
            return pendingSeek;
        }
        return lastPos;
    }

    public int getDuration() {
        if (player == null || !prepared) return 0;
        try {
            return Math.max(0, player.getDuration());
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    public String getTitle() {
        return title;
    }

    public String getSubtitle() {
        return subtitle;
    }

    public boolean isShuffle() {
        return shuffle;
    }

    public boolean isScanning() {
        return scanning;
    }

    public List<String> getLibrary() {
        return Collections.unmodifiableList(library);
    }

    public int getLibraryVersion() {
        return libraryVersion;
    }

    public String getCurrentPath() {
        return currentPath;
    }

    // ---------------------------------------------------------------- playback internals

    private void forceResume() {
        // Only take over when USB was the last source; don't talk over the radio or Bluetooth.
        if (!"usb".equals(prefs.getString("source", "usb"))) return;
        if (currentPath == null) {
            if (!library.isEmpty() && !isActive()) loadAndPlay(library.get(0), 0, true);
            return;
        }
        pausedByFocusLoss = false;
        if (!wantPlaying) {
            wantPlaying = true;
            saveState();
        }
        autoResume();
    }

    private void autoResume() {
        if (!wantPlaying || pausedByFocusLoss || waitingForFile || currentPath == null) return;
        if (isPlaying()) return;
        if (player != null && !prepared) return; // already loading
        getPosition();
        releasePlayer();
        waitForFile();
        update();
    }

    private void waitForFile() {
        handler.removeCallbacks(waitTick);
        waitingForFile = true;
        waitTries = 0;
        handler.post(waitTick);
    }

    private void cancelWait() {
        handler.removeCallbacks(waitTick);
        waitingForFile = false;
    }

    private void skip(int dir) {
        if (library.isEmpty()) return;
        int size = library.size();
        int i;
        if (shuffle && size > 1) {
            do {
                i = random.nextInt(size);
            } while (i == index);
        } else if (index < 0) {
            i = 0;
        } else {
            i = ((index + dir) % size + size) % size;
        }
        loadAndPlay(library.get(i), 0, true);
    }

    private void loadAndPlay(String path, int seekMs, boolean autoStart) {
        cancelWait();
        if (!path.equals(currentPath)) retriedCurrent = false;
        releasePlayer();
        currentPath = path;
        index = library.indexOf(path);
        readMetadata(path);
        pendingSeek = Math.max(0, seekMs);
        lastPos = pendingSeek;
        startWhenPrepared = autoStart;
        if (autoStart) wantPlaying = true;

        MediaPlayer mp = new MediaPlayer();
        player = mp;
        prepared = false;
        mp.setAudioAttributes(attrs());
        mp.setOnPreparedListener(this);
        mp.setOnCompletionListener(this);
        mp.setOnErrorListener(this);
        saveState();
        try {
            mp.setDataSource(path);
            mp.prepareAsync();
        } catch (Exception e) {
            onError(mp, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0);
            return;
        }
        update();
    }

    private void startPlayback() {
        if (player == null || !prepared) return;
        if (!requestFocus()) {
            update();
            return;
        }
        pausedByFocusLoss = false;
        try {
            player.setVolume(1f, 1f);
            player.start();
        } catch (IllegalStateException e) {
            return;
        }
        wantPlaying = true;
        prefs.edit().putString("source", "usb").apply();
        saveState();
        update();
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (mp != player) return;
        prepared = true;
        int dur = getDuration();
        if (pendingSeek > 0 && (dur == 0 || pendingSeek < dur - 1000)) {
            mp.seekTo(pendingSeek);
        }
        pendingSeek = -1;
        if (startWhenPrepared) startPlayback();
        else update();
    }

    @Override
    public void onCompletion(MediaPlayer mp) {
        if (mp != player) return;
        errorStreak = 0;
        skip(1);
    }

    @Override
    public boolean onError(MediaPlayer mp, int what, int extra) {
        if (mp != player) return true;
        releasePlayer();
        if (currentPath == null) return true;
        if (!new File(currentPath).canRead()) {
            // USB drive gone or not ready (e.g. right after the car starts): wait for it.
            waitForFile();
            update();
            return true;
        }
        if (!retriedCurrent) {
            retriedCurrent = true;
            final String path = currentPath;
            final int pos = lastPos;
            handler.postDelayed(() -> loadAndPlay(path, pos, wantPlaying), 1000);
            return true;
        }
        errorStreak++;
        if (errorStreak > Math.min(10, library.size())) {
            wantPlaying = false;
            saveState();
            update();
            return true;
        }
        handler.postDelayed(() -> skip(1), 500);
        return true;
    }

    private void releasePlayer() {
        if (player != null) {
            MediaPlayer mp = player;
            player = null;
            try {
                mp.reset();
            } catch (Exception ignored) {
            }
            mp.release();
        }
        prepared = false;
    }

    /** Album art from the song file, else a cover.jpg / folder.jpg next to it. Loaded off the main thread. */
    private void loadArt(final String path) {
        if (path.equals(artPath)) return;
        artPath = path;
        new Thread(() -> {
            Bitmap bmp = null;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(path);
                byte[] pic = r.getEmbeddedPicture();
                if (pic != null) bmp = decodeSampled(pic, null);
            } catch (Exception ignored) {
            } finally {
                try {
                    r.release();
                } catch (Exception ignored) {
                }
            }
            if (bmp == null) {
                File dir = new File(path).getParentFile();
                if (dir != null) {
                    for (String n : new String[]{"cover.jpg", "folder.jpg", "Folder.jpg",
                            "Cover.jpg", "AlbumArt.jpg", "cover.png", "folder.png"}) {
                        File f = new File(dir, n);
                        if (f.canRead()) {
                            bmp = decodeSampled(null, f.getAbsolutePath());
                            if (bmp != null) break;
                        }
                    }
                }
            }
            final Bitmap result = bmp;
            handler.post(() -> {
                if (!path.equals(artPath)) return; // song changed meanwhile
                art = result;
                artVersion++;
                update();
            });
        }, "art").start();
    }

    /** Decodes at most ~500 px wide so a large cover can't eat the unit's 2 GB of RAM. */
    private static Bitmap decodeSampled(byte[] data, String file) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        if (data != null) BitmapFactory.decodeByteArray(data, 0, data.length, o);
        else BitmapFactory.decodeFile(file, o);
        if (o.outWidth <= 0) return null;
        int sample = 1;
        while (o.outWidth / (sample * 2) >= 500) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        try {
            return data != null ? BitmapFactory.decodeByteArray(data, 0, data.length, o)
                    : BitmapFactory.decodeFile(file, o);
        } catch (OutOfMemoryError e) {
            return null;
        }
    }

    public Bitmap getArt() {
        return art;
    }

    public int getArtVersion() {
        return artVersion;
    }

    private void readMetadata(String path) {
        loadArt(path);
        title = Library.displayName(path);
        subtitle = Library.folderName(path);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            String t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            String a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            if (t != null && !t.trim().isEmpty()) title = t.trim();
            if (a != null && !a.trim().isEmpty()) subtitle = a.trim();
        } catch (Exception ignored) {
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void saveState() {
        prefs.edit()
                .putString("path", currentPath)
                .putInt("pos", getPosition())
                .putBoolean("want", wantPlaying)
                .putBoolean("shuffle", shuffle)
                .apply();
    }

    // ---------------------------------------------------------------- audio focus

    private AudioAttributes attrs() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private boolean requestFocus() {
        int r;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs())
                        .setOnAudioFocusChangeListener(this, handler)
                        .build();
            }
            r = audio.requestAudioFocus((AudioFocusRequest) focusRequest);
        } else {
            r = audio.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest != null) audio.abandonAudioFocusRequest((AudioFocusRequest) focusRequest);
        } else {
            audio.abandonAudioFocus(this);
        }
    }

    @Override
    public void onAudioFocusChange(int change) {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                // Another player took over (radio, Bluetooth music) — or the unit is shutting down.
                focusLostAt = SystemClock.elapsedRealtime();
                wantBeforeLoss = wantPlaying;
                if (isPlaying()) player.pause();
                wantPlaying = false;
                pausedByFocusLoss = false;
                saveState();
                update();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (isPlaying()) {
                    player.pause();
                    pausedByFocusLoss = true;
                    update();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (isPlaying()) player.setVolume(0.3f, 0.3f);
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (player != null && prepared) {
                    player.setVolume(1f, 1f);
                    if (pausedByFocusLoss && wantPlaying) {
                        try {
                            player.start();
                        } catch (IllegalStateException ignored) {
                        }
                    }
                }
                pausedByFocusLoss = false;
                update();
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- session + notification

    private void setupSession() {
        session = new MediaSession(this, "CarHome");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onFastForward() { seekTo(getPosition() + 10000); }
            @Override public void onRewind() { seekTo(Math.max(0, getPosition() - 10000)); }
        });
        //noinspection deprecation
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setSessionActivity(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), piFlags()));
        session.setActive(true);
    }

    private void update() {
        boolean playing = isPlaying();
        int state = playing ? PlaybackState.STATE_PLAYING
                : isActive() ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_FAST_FORWARD
                        | PlaybackState.ACTION_REWIND)
                .setState(state, getPosition(), playing ? 1f : 0f)
                .build());
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDuration());
        if (art != null) md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(md.build());
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
    }

    private static int piFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Music playback",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification.Action action(int icon, String label, String act, int req) {
        PendingIntent pi = PendingIntent.getService(this, req,
                new Intent(this, MusicService.class).setAction(act), piFlags());
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build();
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
        boolean active = isActive();
        b.setSmallIcon(R.drawable.ic_music)
                .setContentTitle(title.isEmpty() ? getString(R.string.app_name) : title)
                .setContentText(subtitle)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), piFlags()))
                .setOngoing(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(action(R.drawable.ic_prev, "Previous", ACTION_PREV, 1))
                .addAction(action(active ? R.drawable.ic_pause : R.drawable.ic_play,
                        active ? "Pause" : "Play", ACTION_TOGGLE, 2))
                .addAction(action(R.drawable.ic_next, "Next", ACTION_NEXT, 3))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }
}
