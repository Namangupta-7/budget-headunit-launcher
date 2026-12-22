package com.carhome.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Songs sent to the owner's private Telegram bot are saved straight onto the USB drive.
 *
 * Runs as one background thread for the life of the music service. It long-polls the Bot API
 * (one small request about every 50 s while online), downloads audio from the owner only, writes
 * it to the top of the USB drive, then replies in the chat. Nothing is stored on the unit.
 */
public final class TelegramSync {

    public static final String PREFS = "telegram";
    private static final String API = "https://api.telegram.org/bot";
    private static final String FILE_API = "https://api.telegram.org/file/bot";
    private static final Pattern TOKEN = Pattern.compile("\\d{6,12}:[A-Za-z0-9_-]{30,50}");
    private static final long MAX_FILE = 20L * 1024 * 1024;   // Bot API download limit
    private static final int MAX_TRIES = 3;

    private static TelegramSync instance;

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Long, Integer> tries = new HashMap<>();
    private Runnable onNewSongs;
    private Thread thread;
    private volatile boolean running;
    private volatile HttpURLConnection current;
    private volatile String status = "";

    public static synchronized TelegramSync get(Context c) {
        if (instance == null) instance = new TelegramSync(c.getApplicationContext());
        return instance;
    }

    private TelegramSync(Context app) {
        this.app = app;
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized void start(Runnable onNewSongs) {
        this.onNewSongs = onNewSongs;
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "telegram-sync");
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    /** Stop waiting and check again now (after setup changes). */
    public void wake() {
        Thread t = thread;
        if (t != null) t.interrupt();
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    public String status() {
        return status;
    }

    public String botName() {
        return prefs.getString("bot", null);
    }

    public boolean hasOwner() {
        return prefs.getLong("owner", 0) != 0;
    }

    public boolean hasToken() {
        return prefs.getString("token", null) != null;
    }

    /** Saves a token typed by the user. Returns false if it doesn't look like a bot token. */
    public boolean setToken(String text) {
        Matcher m = TOKEN.matcher(text == null ? "" : text.trim());
        if (!m.find()) return false;
        saveToken(m.group());
        wake();
        return true;
    }

    private void saveToken(String token) {
        if (token.equals(prefs.getString("token", null))) return;
        prefs.edit().clear().putString("tree", prefs.getString("tree", null))
                .putString("token", token).apply();
        tries.clear();
    }

    // ------------------------------------------------------------------ main loop

    private void loop() {
        long backoff = 15000;
        while (running) {
            try {
                String token = prefs.getString("token", null);
                if (token == null) token = tokenFromUsb();
                if (token == null) {
                    status = "Waiting for a bot token";
                    sleep(60000);
                    continue;
                }
                if (prefs.getString("bot", null) == null) connect(token);
                poll(token);
                backoff = 15000;
            } catch (BadTokenException e) {
                String bad = prefs.getString("token", "");
                prefs.edit().remove("token").remove("bot").putString("badToken", bad).apply();
                status = "Telegram rejected the bot token";
            } catch (InterruptedException e) {
                // woken up on purpose: loop again straight away
            } catch (Exception e) {
                status = "Offline, retrying";
                sleep(backoff);
                backoff = Math.min(backoff * 2, 120000);
            }
        }
    }

    /** Checks the token and makes sure long polling is allowed (no webhook set). */
    private void connect(String token) throws Exception {
        JSONObject me = call(token, "getMe", null, 15000);
        call(token, "deleteWebhook", null, 15000);
        prefs.edit().putString("bot", "@" + me.optString("username", "bot")).apply();
    }

    private void poll(String token) throws Exception {
        long offset = prefs.getLong("offset", 0);
        boolean usbReady = UsbWriter.isReady(app);
        status = !hasOwner() ? "Send /start to " + botName()
                : usbReady ? "Ready" : "USB drive not ready";

        Map<String, String> p = new HashMap<>();
        p.put("offset", String.valueOf(offset));
        p.put("timeout", usbReady ? "50" : "0");
        p.put("allowed_updates", "[\"message\"]");
        JSONArray updates = call(token, "getUpdates", p, 70000).optJSONArray("result_array");

        boolean added = false, waiting = false, retry = false;
        for (int i = 0; updates != null && i < updates.length(); i++) {
            JSONObject u = updates.getJSONObject(i);
            long id = u.getLong("update_id");
            JSONObject msg = u.optJSONObject("message");
            Result r = msg == null ? Result.DONE : handle(token, msg, id, usbReady && !waiting);
            if (r == Result.RETRY) {
                retry = true;
                break;
            }
            if (r == Result.ADDED) added = true;
            if (r == Result.WAIT_FOR_USB) waiting = true;
            // A song waiting for the USB drive, and everything after it, is kept for later.
            if (!waiting) prefs.edit().putLong("offset", id + 1).apply();
        }
        if (added && onNewSongs != null) main.post(onNewSongs);
        if (waiting || !usbReady) sleep(30000);
        else if (retry) sleep(15000);
    }

    private enum Result { DONE, ADDED, RETRY, WAIT_FOR_USB }

    private Result handle(String token, JSONObject msg, long updateId, boolean canWrite)
            throws Exception {
        JSONObject from = msg.optJSONObject("from");
        JSONObject chat = msg.optJSONObject("chat");
        if (from == null || chat == null || !"private".equals(chat.optString("type"))) {
            return Result.DONE;
        }
        long user = from.getLong("id");
        long chatId = chat.getLong("id");
        int msgId = msg.optInt("message_id");
        long owner = prefs.getLong("owner", 0);

        if (owner == 0) {
            if (msg.optString("text").trim().startsWith("/start")) {
                prefs.edit().putLong("owner", user).putLong("chat", chatId).apply();
                reply(token, chatId, msgId, "✅ This bot is now linked to your car.\n\n"
                        + "Send or forward songs here (MP3, M4A, FLAC… up to 20 MB). "
                        + "When the car is on, each one is saved to the USB drive and I'll reply ✅.");
            }
            return Result.DONE;
        }
        if (user != owner) return Result.DONE;   // a private bot: strangers are ignored

        JSONObject file = msg.optJSONObject("audio");
        if (file == null) {
            JSONObject doc = msg.optJSONObject("document");
            if (doc != null && looksLikeAudio(doc)) file = doc;
        }
        if (file == null) {
            if (msg.has("text") || msg.has("document") || msg.has("voice")) {
                replyOnce(token, updateId, chatId, msgId, "Send me audio files (MP3, M4A, AAC, FLAC, WAV, OGG, OPUS) "
                        + "and I'll put them on the car's USB drive.");
            }
            return Result.DONE;
        }

        String name = fileName(file);
        if (name == null) {
            replyOnce(token, updateId, chatId, msgId, "❌ That format can't be played in the car. "
                    + "Send MP3, M4A, AAC, FLAC, WAV, OGG or OPUS.");
            return Result.DONE;
        }
        if (file.optLong("file_size", 0) > MAX_FILE) {
            replyOnce(token, updateId, chatId, msgId, "❌ " + name + " is over 20 MB, the most a Telegram bot can "
                    + "download. Send a smaller version (for example MP3 320 kbps).");
            return Result.DONE;
        }

        if (!canWrite) {
            {
                replyOnce(token, updateId, chatId, msgId, "⏳ The car's USB drive isn't ready. I'll save "
                        + name + " as soon as it is (Telegram keeps it for 24 hours).");
            }
            return Result.WAIT_FOR_USB;
        }

        try {
            if (UsbWriter.exists(app, name)) {
                reply(token, chatId, msgId, "Already in the car: " + name);
                return Result.DONE;
            }
            Map<String, String> p = new HashMap<>();
            p.put("file_id", file.getString("file_id"));
            String path = call(token, "getFile", p, 20000).getString("file_path");
            download(FILE_API + token + "/" + path, name);
            tries.remove(updateId);
            reply(token, chatId, msgId, "✅ Saved to car: " + name);
            main.post(() -> Toast.makeText(app, "Added from Telegram: " + name,
                    Toast.LENGTH_LONG).show());
            return Result.ADDED;
        } catch (UsbWriter.UsbException e) {
            return Result.WAIT_FOR_USB;
        } catch (Exception e) {
            int n = tries.containsKey(updateId) ? tries.get(updateId) + 1 : 1;
            tries.put(updateId, n);
            if (n < MAX_TRIES) return Result.RETRY;
            tries.remove(updateId);
            replyOnce(token, updateId, chatId, msgId, "❌ Couldn't save " + name + ". Please send it again.");
            return Result.DONE;
        }
    }

    private void download(String url, String name) throws Exception {
        HttpURLConnection c = open(url, 120000);
        current = c;
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                UsbWriter.write(app, name, in, MAX_FILE);
            }
        } finally {
            current = null;
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ names and formats

    private static final String[][] MIME_EXT = {
            {"audio/mpeg", ".mp3"}, {"audio/mp3", ".mp3"}, {"audio/mp4", ".m4a"},
            {"audio/x-m4a", ".m4a"}, {"audio/m4a", ".m4a"}, {"audio/aac", ".aac"},
            {"audio/flac", ".flac"}, {"audio/x-flac", ".flac"}, {"audio/ogg", ".ogg"},
            {"audio/opus", ".opus"}, {"audio/wav", ".wav"}, {"audio/x-wav", ".wav"},
            {"audio/vnd.wave", ".wav"}};
    private static final String[] PLAYABLE = {".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus"};

    private static boolean looksLikeAudio(JSONObject doc) {
        return doc.optString("mime_type").startsWith("audio/")
                || playableExt(doc.optString("file_name")) != null;
    }

    /** A safe file name with a playable extension, or null if the format can't be played. */
    static String fileName(JSONObject f) {
        String given = f.optString("file_name", "");
        String ext = playableExt(given);
        if (ext == null) {
            String mime = f.optString("mime_type").toLowerCase(Locale.ROOT);
            for (String[] me : MIME_EXT) if (me[0].equals(mime)) ext = me[1];
        }
        if (ext == null) return null;

        String base;
        if (!given.isEmpty()) {
            base = given.contains(".") ? given.substring(0, given.lastIndexOf('.')) : given;
        } else {
            String artist = f.optString("performer", "").trim();
            String title = f.optString("title", "").trim();
            base = artist.isEmpty() ? title : title.isEmpty() ? artist : artist + " - " + title;
            if (base.isEmpty()) base = "Telegram song " + System.currentTimeMillis() / 1000;
        }
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        while (base.startsWith(".")) base = base.substring(1).trim();
        if (base.length() > 120) base = base.substring(0, 120).trim();
        if (base.isEmpty()) base = "Telegram song " + System.currentTimeMillis() / 1000;
        return base + ext;
    }

    private static String playableExt(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (String e : PLAYABLE) if (n.endsWith(e)) return e;
        return null;
    }

    // ------------------------------------------------------------------ setup file on the USB

    /** Reads the token from a file named carhome-telegram(.txt/.rtf…) at the top of a USB drive. */
    private String tokenFromUsb() {
        String bad = prefs.getString("badToken", "");
        for (File root : Library.usbRoots()) {
            File[] files = root.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.getName().toLowerCase(Locale.ROOT).startsWith("carhome-telegram")
                        || f.length() > 64 * 1024) continue;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append('\n');
                } catch (Exception e) {
                    continue;
                }
                Matcher m = TOKEN.matcher(sb);
                if (m.find() && !m.group().equals(bad)) {
                    saveToken(m.group());
                    return m.group();
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ Bot API

    private static final class BadTokenException extends Exception {}

    /** For replies that could repeat when an update is read again later. */
    private void replyOnce(String token, long updateId, long chat, int replyTo, String text) {
        if (updateId <= prefs.getLong("replied", 0)) return;
        prefs.edit().putLong("replied", updateId).apply();
        reply(token, chat, replyTo, text);
    }

    private void reply(String token, long chat, int replyTo, String text) {
        try {
            Map<String, String> p = new HashMap<>();
            p.put("chat_id", String.valueOf(chat));
            p.put("text", text);
            if (replyTo > 0) {
                p.put("reply_to_message_id", String.valueOf(replyTo));
                p.put("allow_sending_without_reply", "true");
            }
            call(token, "sendMessage", p, 20000);
        } catch (Exception ignored) {
            // A missed reply is not worth failing the song for.
        }
    }

    /** POSTs a Bot API method. Results that are arrays come back under "result_array". */
    private JSONObject call(String token, String method, Map<String, String> params, int timeout)
            throws Exception {
        HttpURLConnection c = open(API + token + "/" + method, timeout);
        current = c;
        try {
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            StringBuilder body = new StringBuilder();
            if (params != null) {
                for (Map.Entry<String, String> e : params.entrySet()) {
                    if (body.length() > 0) body.append('&');
                    body.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                            .append(URLEncoder.encode(e.getValue(), "UTF-8"));
                }
            }
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.toString().getBytes("UTF-8"));
            }
            int code = c.getResponseCode();
            if (code == 401 || code == 404) throw new BadTokenException();
            if (code != 200) throw new Exception(method + " HTTP " + code);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    buf.write(b, 0, n);
                    if (buf.size() > 2 * 1024 * 1024) throw new Exception("response too big");
                }
            }
            JSONObject json = new JSONObject(buf.toString("UTF-8"));
            if (!json.optBoolean("ok")) throw new Exception(method + " failed");
            Object result = json.opt("result");
            if (result instanceof JSONObject) return (JSONObject) result;
            JSONObject wrap = new JSONObject();
            if (result instanceof JSONArray) wrap.put("result_array", result);
            return wrap;
        } finally {
            current = null;
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, int readTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(readTimeout);
        c.setRequestProperty("User-Agent", "CarHome");
        return c;
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            // woken up early on purpose
        }
    }
}
