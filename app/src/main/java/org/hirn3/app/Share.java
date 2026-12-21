package org.hirn3.app;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.provider.OpenableColumns;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What other apps shared with Hirn³ ("Share" in Android). Each link, text or picture becomes a find of its own in the Inbox,
 *  the same as when several pictures are added on the phone page.
 *  What waits to be sent is kept in a file, so that it survives when Android ends the app; it does not depend on the window.
 *  Everything here runs on the main thread, except reading what was shared and sending it, which run on threads of their own. */
final class Share {
    static final long MAX_PICTURE = 40L * 1024 * 1024;           // what Hirn³ takes (MAX_IMAGE in rb/inbox.py)
    private static final long MAX_PIXELS = 60_000_000L;           // larger pictures that must be converted are made smaller
    private static final long[] WAIT = {60_000, 5 * 60_000, 30 * 60_000};   // after Hirn³ had a problem, before trying again by itself
    private static final Pattern WEB = Pattern.compile("https?://[^\\s<>\"]+", Pattern.CASE_INSENSITIVE);
    private static final Set<String> TAKEN = Set.of("image/jpeg", "image/png", "image/webp", "image/gif");   // others are converted to JPEG

    /** A link, a text, or a picture copied into the app's own folder.
     *  owner: who was signed in when it was shared (a fingerprint of the cookie), so that it goes to nobody else unasked. */
    static final class Part {
        final String kind, value, name;
        String owner = "";
        int tries;
        long next;
        boolean fresh;                                            // shared just now: the person waits for an answer
        Part(String kind, String value, String name) { this.kind = kind; this.value = value; this.name = name; }
    }

    /** What was read from what another app shared. */
    static final class Read {
        final List<Part> parts = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
    }

    /** What happened when sending. */
    static final class Sent {
        final List<String> problems = new ArrayList<>(), notes = new ArrayList<>();
        int finds, askCount;
        boolean signedOut, unreachable;
        String askFor, askOwner;                                  // the profile to ask about, see confirm()
    }

    interface Listener {
        /** fresh: something in it was shared just now, so the person is waiting for an answer. */
        void shareSent(Sent s, boolean fresh);
        void shareRefused(List<String> why);
        void shareAsk(String profile, int count);
    }

    private final Context context;
    private final Vpn vpn;
    private final Store store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File dir, files, list;
    private final List<Part> queue = new ArrayList<>();
    private final List<String> unseen = new ArrayList<>();       // messages for when the app is opened again
    private Listener listener;
    private boolean sending, again, asking;
    private String askOwner;

    Share(Context c, Vpn vpn) {
        context = c;
        this.vpn = vpn;
        store = new Store(c);
        dir = new File(c.getNoBackupFilesDir(), "shared");
        files = new File(dir, "files");
        list = new File(dir, "waiting.json");
        if (load()) tidy();
    }

    void listen(Listener l) {
        listener = l;
        if (l == null || unseen.isEmpty()) return;
        List<String> say = new ArrayList<>(unseen);
        unseen.clear();
        save();
        l.shareRefused(say);
    }

    static boolean isShare(Intent i) {
        String a = i == null ? null : i.getAction();
        return (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a))
                && (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0;     // opened again from the recent apps: already sent
    }

    /** Another app shared something. Pictures are copied at once: Android lets this app read them only for a short time. */
    void receive(Intent i) {
        String owner = owner(pc(), cookies(pc()));
        new Thread(() -> {
            Read r;
            try { r = read(i); }
            catch (RuntimeException e) { r = new Read(); r.refused.add("What was shared could not be read."); }
            Read got = r;
            main.post(() -> {
                for (Part p : got.parts) { p.owner = owner; p.fresh = true; }
                queue.addAll(got.parts);
                if (!got.refused.isEmpty()) {
                    if (listener != null) listener.shareRefused(got.refused); else unseen.addAll(got.refused);
                }
                save();
                send();
            });
        }).start();
    }

    private PcAddress pc() {
        try { return PcAddress.parse(store.address()); } catch (IllegalArgumentException e) { return null; }
    }

    private static String cookies(PcAddress pc) { return pc == null ? null : CookieManager.getInstance().getCookie(pc.origin() + "/"); }

    /** A fingerprint of the sign-in cookie of Hirn³ (hirn3_<port>), or "" when nobody is signed in. */
    static String owner(PcAddress pc, String cookies) {
        if (pc == null || cookies == null) return "";
        String name = "hirn3_" + pc.port + "=";
        for (String c : cookies.split(";")) {
            c = c.trim();
            if (c.startsWith(name) && c.length() > name.length()) {
                try {
                    byte[] h = MessageDigest.getInstance("SHA-256").digest(c.substring(name.length()).getBytes(StandardCharsets.UTF_8));
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < 16; i++) b.append(String.format(Locale.ROOT, "%02x", h[i]));
                    return b.toString();
                } catch (NoSuchAlgorithmException e) { return ""; }
            }
        }
        return "";
    }

    /** Sends what waits, if the VPN is there or being made. Called again when the VPN is ready and after each page. */
    void send() {
        if (sending) { again = true; return; }
        if (asking || queue.isEmpty()) return;
        PcAddress pc = pc();
        if (pc == null) return;
        Vpn.Status st = vpn.status();
        if (st != Vpn.Status.READY && st != Vpn.Status.CONNECTING) return;
        long now = System.currentTimeMillis();
        List<Part> parts = new ArrayList<>();
        boolean fresh = false;
        for (Part p : queue) if (p.fresh || p.next <= now) { parts.add(p); fresh |= p.fresh; }
        if (parts.isEmpty()) return;
        String cookies = cookies(pc), agent = WebSettings.getDefaultUserAgent(context);
        boolean wasFresh = fresh;
        sending = true;
        vpn.hold();                                               // the VPN stays while sending, even if the app is left
        new Thread(() -> {
            Sent s;
            try { s = upload(pc, cookies, agent, parts); }
            catch (RuntimeException e) { s = new Sent(); s.unreachable = true; }
            Sent sent = s;
            main.post(() -> done(sent, parts, wasFresh));
        }).start();
    }

    private void done(Sent s, List<Part> parts, boolean wasFresh) {
        sending = false;
        vpn.release();
        for (Part p : parts) p.fresh = false;
        if (s.askFor != null) {
            save();
            if (listener != null && !asking) {
                asking = true;
                askOwner = s.askOwner;
                listener.shareAsk(s.askFor, s.askCount);
            }
            return;
        }
        if (listener != null) listener.shareSent(s, wasFresh);
        else {
            unseen.addAll(s.problems);
            if (s.finds > 0) Toast.makeText(context, s.finds == 1 ? "Sent to the Inbox of Hirn³." : s.finds + " finds sent to the Inbox of Hirn³.", Toast.LENGTH_LONG).show();
        }
        save();
        boolean retry = again || (!s.unreachable && !s.signedOut);
        again = false;
        if (retry) send();                                        // shared again meanwhile
    }

    /** The answer to "Send them to the Inbox of …?" */
    void confirm(boolean yes) {
        if (!asking) return;
        asking = false;
        List<Part> other = new ArrayList<>();
        for (Part p : queue) if (!p.owner.equals(askOwner) || p.owner.isEmpty()) other.add(p);
        if (yes) for (Part p : other) { p.owner = askOwner; p.fresh = true; }
        else { queue.removeAll(other); forget(other); }
        save();
        send();
    }

    /** The question was put aside: it comes again with the next page. */
    void askLater() { asking = false; }

    // ---------------------------------------------------------------- reading
    private Read read(Intent i) {
        Read r = new Read();
        for (Uri u : streams(i)) copy(u, i.getType(), r);
        CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String subject = i.getStringExtra(Intent.EXTRA_SUBJECT);
        Part p = text(t == null ? "" : t.toString(), r.parts.isEmpty() && r.refused.isEmpty() && subject != null ? subject : "");
        if (p != null) r.parts.add(p);                            // with pictures too: the words are kept, as a find of their own for now
        if (r.parts.isEmpty() && r.refused.isEmpty()) r.refused.add("There was nothing to send.");
        return r;
    }

    @SuppressWarnings("deprecation")
    private static List<Uri> streams(Intent i) {
        Set<Uri> all = new LinkedHashSet<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
                List<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
                if (l != null) for (Uri u : l) if (u != null) all.add(u);
            } else {
                Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
                if (u != null) all.add(u);
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            List<Parcelable> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) for (Object o : l) if (o instanceof Uri u) all.add(u);
        } else if (i.getParcelableExtra(Intent.EXTRA_STREAM) instanceof Uri u) all.add(u);
        ClipData clip = i.getClipData();
        if (all.isEmpty() && clip != null && i.getCharSequenceExtra(Intent.EXTRA_TEXT) == null)
            for (int n = 0; n < clip.getItemCount(); n++) if (clip.getItemAt(n).getUri() != null) all.add(clip.getItemAt(n).getUri());
        return new ArrayList<>(all);
    }

    /** A web address alone, or with only its title as subject (Chrome does that), is a link.
     *  Anything with more words is a text, so that nothing the person wrote is lost. */
    static Part text(String text, String subject) {
        text = text.replace("\r\n", "\n").trim();
        subject = subject.trim();
        if (text.isEmpty()) text = subject;
        if (text.isEmpty()) return null;
        List<String> urls = new ArrayList<>();
        Matcher m = WEB.matcher(text);
        while (m.find()) urls.add(trim(m.group()));
        if (urls.size() == 1) {
            String rest = text.replace(urls.get(0), "").trim();
            if (rest.isEmpty() || rest.equalsIgnoreCase(subject)) return new Part("link", urls.get(0), null);
        }
        if (!subject.isEmpty() && !text.contains(subject)) text = subject + "\n\n" + text;
        return new Part("text", text, null);
    }

    /** Takes off what ends a sentence, not what belongs to the address: "…/Mercury_(planet)" keeps its bracket. */
    static String trim(String url) {
        String open = "([{", close = ")]}";
        while (!url.isEmpty()) {
            char c = url.charAt(url.length() - 1);
            int k = close.indexOf(c);
            if (k >= 0) {
                if (count(url, close.charAt(k)) <= count(url, open.charAt(k))) break;
            } else if (".,;:!?'\"’”".indexOf(c) < 0) break;
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private static int count(String s, char c) { int n = 0; for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++; return n; }

    private void copy(Uri u, String sharedType, Read r) {
        ContentResolver cr = context.getContentResolver();
        // only what another app offers; never a file of this app itself (its settings, for example)
        if (!ContentResolver.SCHEME_CONTENT.equals(u.getScheme()) || u.getAuthority() == null || u.getAuthority().contains(context.getPackageName())) {
            r.refused.add("A file could not be read.");
            return;
        }
        String name = name(cr, u);
        String type = cr.getType(u);
        if (type == null) type = sharedType == null ? "" : sharedType;
        type = type.toLowerCase(Locale.ROOT);
        if (!type.startsWith("image/")) {
            r.refused.add(name + ": Hirn³ can take links, texts and pictures from other apps, not yet this kind of file.");
            return;
        }
        if (!files.isDirectory() && !files.mkdirs()) { r.refused.add(name + ": the phone has no room for it."); return; }
        File f = new File(files, UUID.randomUUID() + ".part");
        try {
            try (InputStream in = cr.openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                if (in == null) throw new IOException("nothing to read");
                byte[] b = new byte[64 * 1024];
                long total = 0, most = TAKEN.contains(type) ? MAX_PICTURE : 4 * MAX_PICTURE;     // a picture to convert may be larger at first
                for (int n; (n = in.read(b)) > 0; ) {
                    if ((total += n) > most) throw new TooBig();
                    out.write(b, 0, n);
                }
            }
            if (!TAKEN.contains(type)) name = toJpeg(f, name);   // HEIC, AVIF …: Hirn³ takes PNG, JPEG, WebP and GIF
            if (f.length() > MAX_PICTURE) throw new TooBig();
            r.parts.add(new Part("picture", f.getAbsolutePath(), name));
        } catch (TooBig e) {
            f.delete();
            r.refused.add(name + ": too big. Hirn³ takes pictures up to 40 MB.");
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            f.delete();
            r.refused.add(name + ": the picture could not be read.");
        }
    }

    private static final class TooBig extends IOException { }

    private static String name(ContentResolver cr, Uri u) {
        try (Cursor q = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst() && !q.isNull(0)) {
                String n = q.getString(0).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
                if (n.length() > 120) n = n.substring(0, 120);
                if (!n.isEmpty()) return n;
            }
        } catch (RuntimeException ignored) { }
        return "picture";
    }

    private static String toJpeg(File f, String name) throws IOException {
        Bitmap bm = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f), (d, info, src) -> {
            d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            long px = (long) info.getSize().getWidth() * info.getSize().getHeight();
            int sample = 1;
            while (px / ((long) sample * sample) > MAX_PIXELS) sample *= 2;
            if (sample > 1) d.setTargetSampleSize(sample);
        });
        try (OutputStream o = new FileOutputStream(f)) {
            if (!bm.compress(Bitmap.CompressFormat.JPEG, 92, o)) throw new IOException("not converted");
        } finally { bm.recycle(); }
        int dot = name.lastIndexOf('.');
        return (dot > 0 ? name.substring(0, dot) : name) + ".jpg";
    }

    // ---------------------------------------------------------------- the file of what waits
    private void save() {
        try {
            JSONArray a = new JSONArray();
            for (Part p : queue)
                a.put(new JSONObject().put("kind", p.kind).put("value", p.value).put("name", p.name == null ? "" : p.name)
                        .put("owner", p.owner).put("tries", p.tries).put("next", p.next));
            JSONObject all = new JSONObject().put("parts", a).put("unseen", new JSONArray(unseen));
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File tmp = new File(dir, "waiting.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(all.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), list.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JSONException ignored) { }
    }

    /** False when the file is there but cannot be read: then no copy of a picture may be deleted. */
    private boolean load() {
        if (!list.isFile()) return true;
        try {
            JSONObject all = new JSONObject(new String(Files.readAllBytes(list.toPath()), StandardCharsets.UTF_8));
            JSONArray a = all.getJSONArray("parts"), u = all.optJSONArray("unseen");
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Part p = new Part(o.getString("kind"), o.getString("value"), o.optString("name").isEmpty() ? null : o.getString("name"));
                p.owner = o.optString("owner");
                p.tries = o.optInt("tries");
                p.next = o.optLong("next");
                if (!p.kind.equals("picture") || new File(p.value).isFile()) queue.add(p);
            }
            if (u != null) for (int i = 0; i < u.length(); i++) unseen.add(u.getString(i));
            return true;
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    /** Copies that belong to nothing waiting, for example when the phone was switched off while reading. */
    private void tidy() {
        File[] all = files.listFiles();
        if (all == null) return;
        Set<String> kept = new HashSet<>();
        for (Part p : queue) if (p.kind.equals("picture")) kept.add(p.value);
        for (File f : all) if (!kept.contains(f.getAbsolutePath())) f.delete();
    }

    private static void forget(List<Part> parts) {
        for (Part p : parts) if (p.kind.equals("picture")) new File(p.value).delete();
    }

    /** From the sending thread: this one is done (sent, or refused for good). It is taken off the list at once, so that it
     *  is not sent again if Android ends the app before the rest is sent. */
    private void finished(Part p) {
        if (p.kind.equals("picture")) new File(p.value).delete();
        main.post(() -> { queue.remove(p); save(); });
    }

    // ---------------------------------------------------------------- sending
    private static final class SignedOut extends IOException { }
    private static final class Answer extends IOException { Answer(String m) { super(m); } }

    /** Off the main thread. The cookie of the browser is the key of this phone to Hirn³. */
    private Sent upload(PcAddress pc, String cookies, String agent, List<Part> parts) {
        Sent s = new Sent();
        String now = owner(pc, cookies);
        if (now.isEmpty()) { s.signedOut = true; return s; }
        String origin = pc.origin(), token;
        try {
            JSONObject me = session(origin, cookies, agent);
            token = me.getString("token");
            for (Part p : parts) if (!p.owner.equals(now)) s.askCount++;
            if (s.askCount > 0) {                                 // shared while somebody else, or nobody, was signed in
                s.askFor = me.optString("name", "this profile");
                s.askOwner = now;
                return s;
            }
        } catch (SignedOut e) { s.signedOut = true; return s; }
        catch (IOException | JSONException e) { s.unreachable = true; return s; }
        for (Part p : parts) {
            if (p.kind.equals("picture") && !new File(p.value).isFile()) {
                finished(p);
                s.problems.add(label(p) + ": the copy on the phone is gone. Share it again.");
                continue;
            }
            try {
                JSONObject answer = new JSONObject();
                int code = post(origin, cookies, agent, token, p, answer);
                if (code == 403) {                                // the key of the page changes after signing in again
                    token = session(origin, cookies, agent).getString("token");
                    code = post(origin, cookies, agent, token, p, answer);
                }
                if (code >= 500 && code != 507 || code == 429) {   // a passing problem of Hirn³: tried again later, the others go on
                    int tries = p.tries + 1;
                    long next = System.currentTimeMillis() + WAIT[Math.min(tries, WAIT.length) - 1];
                    main.post(() -> { p.tries = tries; p.next = next; save(); });
                    if (tries == 1) s.problems.add(label(p) + ": Hirn³ has a problem at the moment (error " + code + "). It is sent again later.");
                    continue;
                }
                finished(p);
                if (code != 200) s.problems.add(problem(p, code));
                else if (answer.optBoolean("existing")) s.notes.add(label(p) + " is already in the Inbox.");
                else s.finds++;
            } catch (SignedOut e) {
                s.signedOut = true;
                return s;
            } catch (Answer a) {                                  // Hirn³ said why, for example "this is not a web address"
                finished(p);
                s.problems.add(label(p) + ": " + a.getMessage());
            } catch (IOException | JSONException e) {
                s.unreachable = true;
                return s;
            }
        }
        return s;
    }

    private JSONObject session(String origin, String cookies, String agent) throws IOException, JSONException {
        HttpURLConnection c = open(origin + "/api/session", cookies, agent);
        try {
            int code = c.getResponseCode();
            if (code == 401 || code == 302) throw new SignedOut();
            if (code != 200) throw new IOException("status " + code);
            return new JSONObject(body(c.getInputStream()));
        } finally { c.disconnect(); }
    }

    private int post(String origin, String cookies, String agent, String token, Part p, JSONObject answer) throws IOException, JSONException {
        String path = switch (p.kind) {
            case "link" -> "/api/inbox/link";
            case "text" -> "/api/inbox/text";
            default -> "/api/inbox/upload?name=" + URLEncoder.encode(p.name == null ? "picture" : p.name, StandardCharsets.UTF_8.name());
        };
        HttpURLConnection c = open(origin + path, cookies, agent);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Origin", origin);              // Hirn³ takes changes only from its own pages
            c.setRequestProperty("X-RB-Token", token);
            if (p.kind.equals("picture")) {
                File f = new File(p.value);
                c.setRequestProperty("Content-Type", "application/octet-stream");   // Hirn³ looks at the picture itself
                c.setFixedLengthStreamingMode(f.length());
                try (InputStream in = new FileInputStream(f); OutputStream out = c.getOutputStream()) { android.os.FileUtils.copy(in, out); }
            } else {
                byte[] b = new JSONObject().put(p.kind.equals("link") ? "url" : "text", p.value).toString().getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream out = c.getOutputStream()) { out.write(b); }
            }
            int code = c.getResponseCode();
            if (code == 401) throw new SignedOut();
            if (code == 200) {
                try { answer.put("existing", new JSONObject(body(c.getInputStream())).optBoolean("existing")); } catch (JSONException ignored) { }
                return code;
            }
            JSONObject err;
            try { err = new JSONObject(body(c.getErrorStream())); } catch (IOException | JSONException e) { err = new JSONObject(); }
            if (code == 400) throw new Answer(err.optString("error").isEmpty() ? "Hirn³ did not take it." : err.optString("error"));
            if (code == 403) return "token".equals(err.optString("code")) ? 403 : 4030;     // 4030: refused for another reason; not tried again
            return code;
        } finally { c.disconnect(); }
    }

    /** Hirn³ has no encryption of its own: nothing goes to the PC unless the VPN is there, checked before each request. */
    private HttpURLConnection open(String url, String cookies, String agent) throws IOException {
        if (!vpn.awaitReady(30_000)) throw new IOException("no VPN");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15_000);
        c.setReadTimeout(120_000);
        c.setRequestProperty("Cookie", cookies);
        c.setRequestProperty("User-Agent", agent);
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    private static String body(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0 && out.size() < 1_000_000; ) out.write(b, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String label(Part p) {
        return switch (p.kind) {
            case "link" -> p.value.length() > 60 ? p.value.substring(0, 57) + "…" : p.value;
            case "text" -> "The text";
            default -> p.name;
        };
    }

    private static String problem(Part p, int code) {
        return label(p) + ": " + switch (code) {
            case 413 -> "too big for Hirn³.";
            case 415 -> "Hirn³ cannot take this kind of picture.";
            case 507 -> "your storage in Hirn³ is full.";
            case 4030 -> "Hirn³ refused it (error 403).";
            default -> "Hirn³ answered with error " + code + ".";
        };
    }
}
