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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What other apps shared with Hirn³ ("Share" in Android): links, texts, pictures and documents.
 *  One thing becomes a find of its own. Several things shared at once: the person chooses one find of them all, or one find each.
 *  What waits to be sent is kept in a file, so that it survives when Android ends the app; it does not depend on the window.
 *  Everything here runs on the main thread, except reading what was shared and sending it (Inbox), which run on threads of their own. */
final class Share {
    static final long MAX_PICTURE = 40L * 1024 * 1024;           // what Hirn³ takes (MAX_IMAGE in rb/inbox.py)
    static final long MAX_DOC = 100L * 1024 * 1024;               // documents (docs/api.md)
    private static final long MAX_TEXT_FILE = 400 * 1024;         // a shared .txt file becomes a text
    private static final int MAX_TEXT = 100_000;                  // characters of a text (docs/api.md)
    private static final long MAX_PIXELS = 60_000_000L;           // larger pictures that must be converted are made smaller
    private static final Pattern WEB = Pattern.compile("https?://[^\\s<>\"]+", Pattern.CASE_INSENSITIVE);
    private static final Set<String> TAKEN = Set.of("image/jpeg", "image/png", "image/webp", "image/gif");   // others are converted to JPEG
    /** What Hirn³ takes as a document; it looks at the bytes itself. The same list is in AndroidManifest.xml. */
    static final Set<String> DOCS = Set.of("application/pdf", "application/epub+zip", "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation", "application/vnd.oasis.opendocument.text",
            "application/vnd.oasis.opendocument.spreadsheet", "application/vnd.oasis.opendocument.presentation",
            "application/rtf", "text/rtf", "image/vnd.djvu", "image/x-djvu",
            "multipart/related", "application/x-mimearchive", "application/octet-stream");
    private static final Map<String, String> BY_EXTENSION = Map.ofEntries(
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("png", "image/png"), Map.entry("webp", "image/webp"),
            Map.entry("gif", "image/gif"), Map.entry("heic", "image/heic"), Map.entry("heif", "image/heif"), Map.entry("avif", "image/avif"),
            Map.entry("txt", "text/plain"), Map.entry("pdf", "application/pdf"), Map.entry("epub", "application/epub+zip"),
            Map.entry("doc", "application/msword"), Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xls", "application/vnd.ms-excel"), Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"), Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("odt", "application/vnd.oasis.opendocument.text"), Map.entry("ods", "application/vnd.oasis.opendocument.spreadsheet"),
            Map.entry("odp", "application/vnd.oasis.opendocument.presentation"),
            Map.entry("rtf", "application/rtf"), Map.entry("djvu", "image/vnd.djvu"), Map.entry("mhtml", "multipart/related"),
            Map.entry("mht", "multipart/related"));

    /** What was read from what another app shared. */
    static final class Read {
        final List<Part> parts = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
    }

    interface Listener {
        /** fresh: something in it was shared just now, so the person is waiting for an answer. */
        void shareSent(Inbox.Sent s, boolean fresh);
        void shareRefused(List<String> why);
        void shareAsk(String profile, int count);
        /** Several things were shared at once: one find of them all, or one find each? See choose(). */
        void shareChoose(int count, int documents);
    }

    private final Context context;
    private final Vpn vpn;
    private final Store store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File dir, files, list;
    private final List<Part> queue = new ArrayList<>();
    private final Map<String, String> ids = new HashMap<>();    // group → Hirn³'s id of its find, once its first part arrived
    private final List<String> unseen = new ArrayList<>();       // messages for when the app is opened again
    private Listener listener, asked;                            // asked: the window that got the open question
    private boolean sending, again, asking;
    private String askOwner, choosing;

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
        if (l == null) return;
        if (l != asked) { choosing = null; asking = false; }     // the question went with the window that showed it: asked again
        if (!unseen.isEmpty()) {
            List<String> say = new ArrayList<>(unseen);
            unseen.clear();
            save();
            l.shareRefused(say);
        }
        askChoice();
    }

    static boolean isShare(Intent i) {
        String a = i == null ? null : i.getAction();
        return (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a))
                && (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0;     // opened again from the recent apps: already sent
    }

    /** Another app shared something. Files are copied at once: Android lets this app read them only for a short time. */
    void receive(Intent i) {
        String owner = owner(pc(), cookies(pc()));
        new Thread(() -> {
            Read r;
            try { r = read(i); }
            catch (RuntimeException e) { r = new Read(); r.refused.add("What was shared could not be read."); }
            Read got = r;
            main.post(() -> {
                for (Part p : got.parts) { p.owner = owner; p.fresh = true; }
                if (got.parts.size() > 1 && listener != null) {   // asked; nobody to ask (the app was left): one find each
                    String pick = UUID.randomUUID().toString();
                    for (Part p : got.parts) p.pick = pick;
                    queue.addAll(got.parts);
                } else queue.addAll(arrange(got.parts, false));
                if (!got.refused.isEmpty()) {
                    if (listener != null) listener.shareRefused(got.refused); else unseen.addAll(got.refused);
                }
                save();
                askChoice();
                send();
            });
        }).start();
    }

    /** Puts the question for the first things shared together whose answer is open. */
    private void askChoice() {
        if (listener == null || choosing != null) return;
        String pick = null;
        int count = 0, docs = 0;
        for (Part p : queue) {
            if (p.pick.isEmpty() || pick != null && !pick.equals(p.pick)) continue;
            pick = p.pick;
            count++;
            if (p.kind.equals(Part.DOC)) docs++;
        }
        if (pick == null) return;
        choosing = pick;
        asked = listener;
        listener.shareChoose(count, docs);
    }

    /** The answer: together = one find of them all (with one document at most; further documents are finds of their own). */
    void choose(boolean together) {
        if (choosing == null) return;
        String pick = choosing;
        choosing = null;
        List<Part> batch = new ArrayList<>();
        int at = -1;
        for (int n = 0; n < queue.size(); n++) {
            Part p = queue.get(n);
            if (!pick.equals(p.pick)) continue;
            if (at < 0) at = n;
            p.pick = "";
            p.fresh = true;
            batch.add(p);
        }
        if (at >= 0) {
            queue.removeAll(batch);
            queue.addAll(at, arrange(batch, together));
        }
        save();
        send();
        askChoice();
    }

    /** The order to send them in: each find's parts, then its "finish". Pictures, documents and texts alone are a find in one
     *  part with a key too, so that one whose answer got lost is not made twice when it is sent again. Links alone are sent
     *  plainly: then Hirn³ says when the address is in the Inbox already. */
    static List<Part> arrange(List<Part> batch, boolean together) {
        List<Part> out = new ArrayList<>();
        if (!together || batch.size() < 2) {
            for (Part p : batch) out.addAll(own(p));
            return out;
        }
        String group = UUID.randomUUID().toString();
        boolean doc = false;
        List<Part> more = new ArrayList<>();
        for (Part p : batch) {
            if (p.kind.equals(Part.DOC) && doc) { more.add(p); continue; }
            doc |= p.kind.equals(Part.DOC);
            p.group = group;
            out.add(p);
        }
        out.add(end(group, batch.get(0).owner, true));
        for (Part p : more) out.addAll(own(p));
        return out;
    }

    private static List<Part> own(Part p) {
        if (p.kind.equals(Part.LINK)) { p.group = null; return List.of(p); }
        p.group = UUID.randomUUID().toString();
        return List.of(p, end(p.group, p.owner, p.fresh));
    }

    private static Part end(String group, String owner, boolean fresh) {
        Part e = new Part(Part.FINISH, "", null);
        e.group = group;
        e.owner = owner;
        e.fresh = fresh;
        return e;
    }

    /** The question was put aside: it comes again when the app is opened again. */
    void chooseLater() { choosing = null; }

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
        Set<String> waiting = new HashSet<>();                   // a find in parts goes only when all its parts may go
        for (Part p : queue) if (p.group != null && !p.fresh && p.next > now) waiting.add(p.group);
        List<Part> parts = new ArrayList<>();
        boolean fresh = false;
        for (Part p : queue) {
            if (!p.pick.isEmpty() || p.group != null && waiting.contains(p.group) || !p.fresh && p.next > now) continue;
            parts.add(p);
            fresh |= p.fresh;
        }
        if (parts.isEmpty()) return;
        String cookies = cookies(pc), agent = WebSettings.getDefaultUserAgent(context);
        Map<String, String> known = new HashMap<>(ids);
        boolean wasFresh = fresh;
        sending = true;
        vpn.hold();                                               // the VPN stays while sending, even if the app is left
        new Thread(() -> {
            Inbox.Sent s;
            try { s = upload(pc, cookies, agent, parts, known); }
            catch (RuntimeException e) { s = new Inbox.Sent(); s.unreachable = true; }
            Inbox.Sent sent = s;
            main.post(() -> done(sent, parts, wasFresh));
        }).start();
    }

    private void done(Inbox.Sent s, List<Part> parts, boolean wasFresh) {
        sending = false;
        vpn.release();
        for (Part p : parts) p.fresh = false;
        if (s.askFor != null) {
            save();
            if (listener != null && !asking) {
                asking = true;
                askOwner = s.askOwner;
                asked = listener;
                listener.shareAsk(s.askFor, others().size() - (int) others().stream().filter(p -> p.kind.equals(Part.FINISH)).count());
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
        if (retry) send();                                        // shared again meanwhile, or the rest of a find in parts
    }

    /** The answer to "Send them to the Inbox of …?" */
    void confirm(boolean yes) {
        if (!asking) return;
        asking = false;
        List<Part> other = others();
        if (yes) for (Part p : other) { p.owner = askOwner; p.fresh = true; }
        else { queue.removeAll(other); forget(other); }
        save();
        send();
    }

    /** The question was put aside: it comes again with the next page. */
    void askLater() { asking = false; }

    /** What the question "Send them to the Inbox of …?" is about: shared while somebody else, or nobody, was signed in. */
    private List<Part> others() {
        List<Part> other = new ArrayList<>();
        for (Part p : queue) if (p.pick.isEmpty() && (p.owner.isEmpty() || !p.owner.equals(askOwner))) other.add(p);
        return other;
    }

    // ---------------------------------------------------------------- reading
    private Read read(Intent i) {
        Read r = new Read();
        for (Uri u : streams(i)) copy(u, i.getType(), r);
        CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String subject = i.getStringExtra(Intent.EXTRA_SUBJECT);
        Part p = text(t == null ? "" : t.toString(), r.parts.isEmpty() && r.refused.isEmpty() && subject != null ? subject : "");
        if (p != null) r.parts.add(p);                            // with files too: the words are kept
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
            if (rest.isEmpty() || rest.equalsIgnoreCase(subject)) return new Part(Part.LINK, urls.get(0), null);
        }
        if (!subject.isEmpty() && !text.contains(subject)) text = subject + "\n\n" + text;
        return new Part(Part.TEXT, text, null);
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

    /** The type of a shared file: what its provider says, else what the sharing app said, else what its name says
     *  ("" when none knows). "application/octet-stream" only says that nobody knows better. */
    static String typeOf(String said, String shared, String name) {
        String a = said == null ? "" : said.trim().toLowerCase(Locale.ROOT), b = shared == null ? "" : shared.trim().toLowerCase(Locale.ROOT);
        String octet = "application/octet-stream";
        if (!a.isEmpty() && !a.contains("*") && !a.equals(octet)) return a;
        int dot = name == null ? -1 : name.lastIndexOf('.');
        String byName = dot < 0 ? null : BY_EXTENSION.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (byName != null) return byName;
        if (!b.isEmpty() && !b.contains("*") && !b.equals(octet) && !b.equals("text/plain")) return b;   // text/plain: the type of the words beside it
        if (a.equals(octet) || b.equals(octet)) return octet;
        if (a.startsWith("image/") || b.startsWith("image/")) return "image/*";   // some picture: converted to JPEG
        return "";
    }

    /** The type of a picture by its first bytes: one of the four Hirn³ takes, or null. */
    static String sniff(byte[] h) {
        if (h.length >= 3 && (h[0] & 0xff) == 0xFF && (h[1] & 0xff) == 0xD8 && (h[2] & 0xff) == 0xFF) return "image/jpeg";
        if (h.length >= 8 && (h[0] & 0xff) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return "image/png";
        if (h.length >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') return "image/gif";
        if (h.length >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F' && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') return "image/webp";
        return null;
    }

    /** The words of a text file: UTF-8 or UTF-16 (with its mark), else the Windows code page. */
    static String decode(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xff) == 0xEF && (b[1] & 0xff) == 0xBB && (b[2] & 0xff) == 0xBF) return new String(b, 3, b.length - 3, StandardCharsets.UTF_8);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xFE) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFE && (b[1] & 0xff) == 0xFF) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return new String(b, Charset.forName("windows-1252"));
        }
    }

    /** What a shared file of this type is for Hirn³: a picture, a document, a text, or nothing (null). */
    static String kindOf(String type) {
        if (type.equals("image/vnd.djvu") || type.equals("image/x-djvu")) return Part.DOC;
        if (type.startsWith("image/")) return Part.PICTURE;
        if (type.equals("text/plain")) return Part.TEXT;
        if (DOCS.contains(type)) return Part.DOC;
        return null;
    }

    private void copy(Uri u, String sharedType, Read r) {
        ContentResolver cr = context.getContentResolver();
        // only what another app offers; never a file of this app itself (its settings, for example)
        if (!ContentResolver.SCHEME_CONTENT.equals(u.getScheme()) || u.getAuthority() == null || u.getAuthority().contains(context.getPackageName())) {
            r.refused.add("A file could not be read.");
            return;
        }
        String name = name(cr, u);
        String said = null;
        try { said = cr.getType(u); } catch (RuntimeException ignored) { }
        String type = typeOf(said, sharedType, name);
        String kind = kindOf(type);
        if (kind == null) {
            r.refused.add(name + ": Hirn³ takes links, texts, pictures and documents (PDF, EPUB, Word, Excel, PowerPoint, OpenDocument, RTF, DjVu), not this kind of file.");
            return;
        }
        if (!files.isDirectory() && !files.mkdirs()) { r.refused.add(name + ": the phone has no room for it."); return; }
        File f = new File(files, UUID.randomUUID() + ".part");
        long most = switch (kind) {
            case Part.DOC -> MAX_DOC;
            case Part.TEXT -> MAX_TEXT_FILE;
            default -> TAKEN.contains(type) ? MAX_PICTURE : 4 * MAX_PICTURE;   // a picture to convert may be larger at first
        };
        try {
            try (InputStream in = cr.openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                if (in == null) throw new IOException("nothing to read");
                byte[] b = new byte[64 * 1024];
                long total = 0;
                for (int n; (n = in.read(b)) > 0; ) {
                    if ((total += n) > most) throw new TooBig();
                    out.write(b, 0, n);
                }
                if (total == 0) throw new IOException("empty");
            }
            if (kind.equals(Part.TEXT)) {                        // a .txt file: its words, named after the file
                String words = decode(Files.readAllBytes(f.toPath()));
                f.delete();
                int dot = name.lastIndexOf('.');
                Part p = text(words, dot > 0 ? name.substring(0, dot) : name);
                if (p != null && p.value.length() > MAX_TEXT) r.refused.add(name + ": too long. Hirn³ takes texts up to 100,000 characters.");
                else if (p != null) r.parts.add(p);
                return;
            }
            if (kind.equals(Part.PICTURE)) {
                if (!TAKEN.contains(type)) {                     // what the bytes say: a JPEG without a type stays as it is
                    byte[] head = new byte[12];
                    int n;
                    try (InputStream in = new java.io.FileInputStream(f)) { n = in.read(head); }
                    String real = sniff(n > 0 ? java.util.Arrays.copyOf(head, n) : new byte[0]);
                    if (real != null) type = real;
                }
                if (!TAKEN.contains(type)) name = toJpeg(f, name);   // HEIC, AVIF …: Hirn³ takes PNG, JPEG, WebP and GIF
                if (f.length() > MAX_PICTURE) throw new TooBig();
            }
            r.parts.add(new Part(kind, f.getAbsolutePath(), name, kind.equals(Part.DOC) ? type : null));
        } catch (TooBig e) {
            f.delete();
            r.refused.add(name + ": too big. Hirn³ takes " + switch (kind) {
                case Part.DOC -> "documents up to 100 MB.";
                case Part.TEXT -> "text files up to 400 KB.";
                default -> "pictures up to 40 MB.";
            });
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            f.delete();
            r.refused.add(name + ": the file could not be read.");
        }
    }

    private static final class TooBig extends IOException { }

    private static String name(ContentResolver cr, Uri u) {
        try (Cursor q = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst() && !q.isNull(0)) {
                String n = clean(q.getString(0));
                if (!n.isEmpty()) return n;
            }
        } catch (RuntimeException ignored) { }
        String last = u.getLastPathSegment();
        return last != null && last.matches("[\\w .()-]{1,120}\\.\\w{2,5}") ? last : "file";
    }

    /** A file name without characters Windows refuses, at most 120 characters, keeping its extension. */
    static String clean(String n) {
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.length() > 120) {
            int dot = n.lastIndexOf('.');
            String ext = dot > 0 && n.length() - dot <= 8 ? n.substring(dot) : "";
            n = n.substring(0, 120 - ext.length()).trim() + ext;   // Word, Excel … are known by their extension
        }
        return n;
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
        Set<String> groups = new HashSet<>();
        for (Part p : queue) if (p.group != null) groups.add(p.group);
        ids.keySet().retainAll(groups);
        try {
            JSONArray a = new JSONArray();
            for (Part p : queue)
                a.put(new JSONObject().put("kind", p.kind).put("value", p.value).put("name", p.name == null ? "" : p.name)
                        .put("type", p.type == null ? "" : p.type).put("owner", p.owner).put("group", p.group == null ? "" : p.group)
                        .put("pick", p.pick).put("tries", p.tries).put("next", p.next));
            JSONObject known = new JSONObject();
            for (Map.Entry<String, String> e : ids.entrySet()) known.put(e.getKey(), e.getValue());
            JSONObject all = new JSONObject().put("parts", a).put("ids", known).put("unseen", new JSONArray(unseen));
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File tmp = new File(dir, "waiting.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(all.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), list.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JSONException ignored) { }
    }

    /** False when the file is there but cannot be read: then no copy of a file may be deleted. */
    private boolean load() {
        if (!list.isFile()) return true;
        try {
            JSONObject all = new JSONObject(new String(Files.readAllBytes(list.toPath()), StandardCharsets.UTF_8));
            JSONArray a = all.getJSONArray("parts"), u = all.optJSONArray("unseen");
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Part p = new Part(o.getString("kind"), o.getString("value"), o.optString("name").isEmpty() ? null : o.getString("name"),
                        o.optString("type").isEmpty() ? null : o.getString("type"));
                p.owner = o.optString("owner");
                p.group = o.optString("group").isEmpty() ? null : o.getString("group");
                p.pick = o.optString("pick");
                p.tries = o.optInt("tries");
                p.next = o.optLong("next");
                if (!p.isFile() || new File(p.value).isFile()) queue.add(p);
            }
            JSONObject known = all.optJSONObject("ids");
            if (known != null) for (Iterator<String> k = known.keys(); k.hasNext(); ) { String g = k.next(); ids.put(g, known.getString(g)); }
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
        for (Part p : queue) if (p.isFile()) kept.add(p.value);
        for (File f : all) if (!kept.contains(f.getAbsolutePath())) f.delete();
    }

    private static void forget(List<Part> parts) {
        for (Part p : parts) if (p.isFile()) new File(p.value).delete();
    }

    // ---------------------------------------------------------------- sending
    /** Off the main thread. The cookie of the browser is the key of this phone to Hirn³. What happened to each part is taken
     *  over on the main thread at once, so that nothing is sent twice if Android ends the app before the rest is sent. */
    private Inbox.Sent upload(PcAddress pc, String cookies, String agent, List<Part> parts, Map<String, String> known) {
        Inbox.Sent s = new Inbox.Sent();
        String now = owner(pc, cookies);
        if (now.isEmpty()) { s.signedOut = true; return s; }
        Inbox in = new Inbox(pc.origin(), cookies, agent, () -> { if (!vpn.awaitReady(30_000)) throw new IOException("no VPN"); });
        String token;
        try {
            JSONObject me = in.session();
            token = me.getString("token");
            for (Part p : parts) if (!p.owner.equals(now) && !p.kind.equals(Part.FINISH)) s.askCount++;
            if (s.askCount > 0) {                                 // shared while somebody else, or nobody, was signed in
                s.askFor = me.optString("name", "this profile");
                s.askOwner = now;
                return s;
            }
        } catch (Inbox.SignedOut e) { s.signedOut = true; return s; }
        catch (IOException | JSONException e) { s.unreachable = true; return s; }
        return in.send(parts, token, known, new Inbox.Events() {
            @Override public void finished(Part p) {
                if (p.isFile()) new File(p.value).delete();
                main.post(() -> { queue.remove(p); save(); });
            }
            @Override public void later(Part p, int tries, long next) { main.post(() -> { p.tries = tries; p.next = next; save(); }); }
            @Override public void started(String group, String id) { main.post(() -> { ids.put(group, id); save(); }); }
            @Override public void regroup(String group) {
                main.post(() -> {
                    String fresh = UUID.randomUUID().toString();
                    for (Part p : queue) if (group.equals(p.group)) p.group = fresh;
                    ids.remove(group);
                    save();
                });
            }
            @Override public void alone(Part p) {
                main.post(() -> {
                    int at = queue.indexOf(p);
                    if (at < 0) return;
                    queue.remove(at);
                    p.fresh = false;
                    queue.addAll(at, own(p));
                    save();
                });
            }
        });
    }
}
