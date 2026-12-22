package com.carhome.player;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Finds songs on USB drives and internal storage, and caches the list so startup is instant. */
final class Library {
    private static final String[] AUDIO_EXT = {
            ".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus", ".amr"
    };
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
            "Android", "LOST.DIR", "System Volume Information", "$RECYCLE.BIN",
            "Notifications", "Ringtones", "Alarms", "DCIM", "Pictures"));
    private static final Set<String> SKIP_MNT = new HashSet<>(Arrays.asList(
            "runtime", "user", "asec", "obb", "secure", "expand", "pass_through",
            "installer", "androidwritable", "appfuse", "product", "vendor", "shell"));
    private static final int MAX_DEPTH = 12;
    private static final int MAX_SONGS = 30000;
    private static final long MIN_BYTES = 30 * 1024;
    private static final String CACHE = "library.txt";

    private Library() {}

    static List<String> scan() {
        Set<String> seenDirs = new HashSet<>();
        List<String> out = new ArrayList<>();
        for (File root : roots()) walk(root, 0, seenDirs, out);
        Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    private static List<File> roots() {
        List<File> roots = new ArrayList<>();
        // USB drives and SD cards first, so their paths win when the same folder is reachable twice.
        addChildren(roots, new File("/storage"), new HashSet<>(Arrays.asList("self", "emulated")));
        addChildren(roots, new File("/mnt/media_rw"), Collections.<String>emptySet());
        addChildren(roots, new File("/mnt"), SKIP_MNT);
        for (String p : new String[]{"/udisk", "/usb", "/mnt/usbhost", "/mnt/usb_storage"}) {
            roots.add(new File(p));
        }
        roots.add(new File("/storage/emulated/0"));
        return roots;
    }

    /** Top folders of plugged-in USB drives / SD cards (never the unit's own storage). */
    static List<File> usbRoots() {
        List<File> out = new ArrayList<>();
        File[] kids = new File("/storage").listFiles();
        if (kids != null) {
            for (File k : kids) {
                String n = k.getName();
                if (!n.equals("self") && !n.equals("emulated") && k.isDirectory() && k.canRead()) out.add(k);
            }
        }
        for (String p : new String[]{"/udisk", "/usb", "/mnt/usbhost", "/mnt/usb_storage"}) {
            File f = new File(p);
            if (f.isDirectory() && f.canRead() && f.list() != null) out.add(f);
        }
        return out;
    }

    private static void addChildren(List<File> roots, File dir, Set<String> skip) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (!skip.contains(k.getName()) && k.isDirectory()) roots.add(k);
        }
    }

    private static void walk(File dir, int depth, Set<String> seenDirs, List<String> out) {
        if (depth > MAX_DEPTH || out.size() >= MAX_SONGS) return;
        String canon;
        try {
            canon = dir.getCanonicalPath();
        } catch (IOException e) {
            return;
        }
        if (!seenDirs.add(canon)) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (!SKIP_DIRS.contains(name)) walk(f, depth + 1, seenDirs, out);
            } else if (isAudio(name) && f.length() >= MIN_BYTES) {
                out.add(f.getAbsolutePath());
                if (out.size() >= MAX_SONGS) return;
            }
        }
    }

    private static boolean isAudio(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String ext : AUDIO_EXT) if (n.endsWith(ext)) return true;
        return false;
    }

    static List<String> loadCache(Context c) {
        List<String> list = new ArrayList<>();
        File f = new File(c.getFilesDir(), CACHE);
        if (!f.exists()) return list;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.isEmpty()) list.add(line);
            }
        } catch (IOException ignored) {
        }
        return list;
    }

    static void saveCache(Context c, List<String> list) {
        File tmp = new File(c.getFilesDir(), CACHE + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new FileWriter(tmp))) {
            for (String p : list) {
                w.write(p);
                w.write('\n');
            }
        } catch (IOException e) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(new File(c.getFilesDir(), CACHE));
    }

    static String displayName(String path) {
        String name = new File(path).getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    static String folderName(String path) {
        File parent = new File(path).getParentFile();
        return parent == null ? "" : parent.getName();
    }
}
