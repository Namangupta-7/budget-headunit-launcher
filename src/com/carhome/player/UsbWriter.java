package com.carhome.player;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Writes songs to the top level of the USB drive, never to the unit's own storage.
 *
 * Some units let apps write to the drive directly; on the rest (normal Android 10) the user
 * picks the drive once in Android's folder picker and Car Home keeps that permission.
 */
final class UsbWriter {

    static final class UsbException extends Exception {
        UsbException(String m) {
            super(m);
        }
    }

    private UsbWriter() {}

    // ------------------------------------------------------------------ which drive

    /** A USB root the app can write to with plain files, or null. */
    private static File directRoot() {
        for (File root : Library.usbRoots()) {
            File probe = new File(root, ".carhome-write-test");
            try {
                new FileOutputStream(probe).close();
                //noinspection ResultOfMethodCallIgnored
                probe.delete();
                return root;
            } catch (Exception ignored) {
                // not writable this way
            }
        }
        return null;
    }

    /** The USB drive the user picked in Android's folder picker, if it's plugged in now. */
    private static Uri treeRoot(Context c) {
        String s = c.getSharedPreferences(TelegramSync.PREFS, Context.MODE_PRIVATE)
                .getString("tree", null);
        if (s == null) return null;
        Uri tree = Uri.parse(s);
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree,
                DocumentsContract.getTreeDocumentId(tree));
        try (Cursor cur = c.getContentResolver().query(root,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
            return cur != null && cur.moveToFirst() ? root : null;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isReady(Context c) {
        return directRoot() != null || treeRoot(c) != null;
    }

    /** True when a USB drive is plugged in but Car Home still needs permission to write to it. */
    static boolean needsPermission(Context c) {
        return !Library.usbRoots().isEmpty() && !isReady(c);
    }

    static boolean anyUsbPresent() {
        return !Library.usbRoots().isEmpty();
    }

    /**
     * Checks the folder picked in Android's picker. Returns null if it's fine, else why not.
     */
    static String checkPicked(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        if (id.startsWith("primary") || id.startsWith("home")) {
            return "That's the unit's own storage. Choose the USB drive instead.";
        }
        if (!id.endsWith(":")) {
            return "That's a folder inside the drive. Choose the USB drive itself, then tap Allow.";
        }
        return null;
    }

    static void savePicked(Context c, Uri tree) {
        SharedPreferences p = c.getSharedPreferences(TelegramSync.PREFS, Context.MODE_PRIVATE);
        p.edit().putString("tree", tree.toString()).apply();
    }

    // ------------------------------------------------------------------ files

    static boolean exists(Context c, String name) throws UsbException {
        File dir = directRoot();
        if (dir != null) {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) if (f.getName().equalsIgnoreCase(name)) return true;
            return false;
        }
        Uri root = treeRoot(c);
        if (root == null) throw new UsbException("no drive");
        return findChild(c, root, name) != null;
    }

    /** Streams a song onto the drive under a hidden temporary name, then gives it its real name. */
    static void write(Context c, String name, InputStream in, long max) throws Exception {
        String temp = ".part-" + name;
        File dir = directRoot();
        if (dir != null) {
            File part = new File(dir, temp);
            try (OutputStream out = new FileOutputStream(part)) {
                copy(in, out, max);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw e;
            }
            if (!part.renameTo(new File(dir, name))) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw new Exception("rename failed");
            }
            return;
        }

        Uri root = treeRoot(c);
        if (root == null) throw new UsbException("no drive");
        ContentResolver cr = c.getContentResolver();
        Uri old = findChild(c, root, temp);
        if (old != null) DocumentsContract.deleteDocument(cr, old);
        Uri doc = DocumentsContract.createDocument(cr, root, mimeFor(name), temp);
        if (doc == null) throw new UsbException("can't create file");
        try {
            try (OutputStream out = cr.openOutputStream(doc)) {
                if (out == null) throw new Exception("can't open file");
                copy(in, out, max);
            }
            if (DocumentsContract.renameDocument(cr, doc, name) == null) {
                throw new Exception("rename failed");
            }
        } catch (Exception e) {
            try {
                DocumentsContract.deleteDocument(cr, doc);
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    private static Uri findChild(Context c, Uri root, String name) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(root,
                DocumentsContract.getDocumentId(root));
        try (Cursor cur = c.getContentResolver().query(kids, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            while (cur != null && cur.moveToNext()) {
                if (name.equalsIgnoreCase(cur.getString(1))) {
                    return DocumentsContract.buildDocumentUriUsingTree(root, cur.getString(0));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** octet-stream keeps the exact file name (audio types can make Android change the extension). */
    private static String mimeFor(String name) {
        return "application/octet-stream";
    }

    private static void copy(InputStream in, OutputStream out, long max) throws Exception {
        byte[] buf = new byte[32 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) throw new Exception("file too big");
            out.write(buf, 0, n);
        }
        out.flush();
    }
}
