package org.hirn3.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.os.FileUtils;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.widget.Toast;

import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Saves a file of Hirn³ (a PDF, for example) in Downloads/Hirn3 and opens it. The download manager of Android cannot use the VPN of this app. */
final class Download {
    private static final Pattern NAME = Pattern.compile("filename\\*\\s*=\\s*UTF-8''([^;]+)", Pattern.CASE_INSENSITIVE);

    private static final class SignedOut extends IOException { }

    private Download() { }

    static String name(String url, String disposition, String type) {
        Matcher m = NAME.matcher(disposition == null ? "" : disposition);
        String n = m.find() ? Uri.decode(m.group(1)) : URLUtil.guessFileName(url, disposition, type);
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return n.isEmpty() || n.startsWith(".") ? "file" + n : n;
    }

    static void start(Activity a, Vpn vpn, String url, String agent, String disposition, String type) {
        String name = name(url, disposition, type), cookies = CookieManager.getInstance().getCookie(url);
        Toast.makeText(a, "Downloading " + name, Toast.LENGTH_SHORT).show();
        ContentResolver files = a.getApplicationContext().getContentResolver();
        new Thread(() -> {
            Uri place = null;
            String told;
            try {
                if (!vpn.awaitReady(30_000)) throw new IOException("no VPN");
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15_000);
                c.setReadTimeout(60_000);
                c.setRequestProperty("User-Agent", agent);
                if (cookies != null) c.setRequestProperty("Cookie", cookies);
                try (InputStream in = c.getInputStream()) {
                    if (c.getResponseCode() == 302) throw new SignedOut();       // Hirn³ sends to the sign-in page
                    if (c.getResponseCode() != 200) throw new IOException("status " + c.getResponseCode());
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    v.put(MediaStore.Downloads.MIME_TYPE, type);
                    v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hirn3");
                    v.put(MediaStore.Downloads.IS_PENDING, 1);
                    place = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (place == null) throw new IOException("no place");
                    try (OutputStream out = files.openOutputStream(place)) {
                        if (out == null) throw new IOException("no place");
                        FileUtils.copy(in, out);
                    }
                    ContentValues ready = new ContentValues();
                    ready.put(MediaStore.Downloads.IS_PENDING, 0);
                    files.update(place, ready, null, null);
                } finally { c.disconnect(); }
                told = "Saved in Downloads/Hirn3: " + name;
            } catch (IOException | RuntimeException e) {
                if (place != null) files.delete(place, null, null);
                place = null;
                told = e instanceof SignedOut ? "You are signed out of Hirn³. Sign in and try again." : "The download did not work.";
            }
            Uri open = place;
            String say = told;
            a.runOnUiThread(() -> {
                Toast.makeText(a, say, Toast.LENGTH_LONG).show();
                if (open == null || a.isFinishing() || a.isDestroyed()) return;
                try { a.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(open, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
                catch (RuntimeException ignored) { }     // no app for this kind of file; it is saved all the same
            });
        }).start();
    }
}
