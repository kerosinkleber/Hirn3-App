package org.hirn3.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Sends shared things to the Inbox of Hirn³ (docs/api.md of Hirn³: /api/inbox/link, text, upload, finish).
 *  A thing alone becomes a find of its own. Things in a group become one find: the first part says "hold" and the key of
 *  the group, the others name the find, and "finish" ends it. Plain Java without Android, so that it can be tried on the PC.
 *  Runs on a thread of its own; it changes no Part, it tells what happened through Events. */
final class Inbox {
    private static final long[] WAIT = {60_000, 5 * 60_000, 30 * 60_000};   // after Hirn³ had a problem, before trying again by itself
    private static final int GIVE_UP = 6;                                    // tries, about two hours

    /** Called before each request: Hirn³ has no encryption of its own, so nothing goes to the PC unless the VPN is there. */
    interface Gate { void check() throws IOException; }

    interface Events {
        /** Sent, or refused for good: it leaves the list. */
        void finished(Part p);
        /** A passing problem of Hirn³: tried again at that time. */
        void later(Part p, int tries, long next);
        /** Hirn³'s id of the find that the group becomes. */
        void started(String group, String id);
        /** The find of the group was prepared or saved before all its parts came: the rest becomes a find of its own. */
        void regroup(String group);
        /** A second document: it becomes a find of its own. */
        void alone(Part p);
    }

    /** What happened when sending. */
    static final class Sent {
        final List<String> problems = new ArrayList<>(), notes = new ArrayList<>();
        int finds, askCount;
        boolean signedOut, unreachable;
        String askFor, askOwner;                                  // the profile to ask about, see Share.confirm()
    }

    static final class SignedOut extends IOException { }

    private static final class Reply {
        final int code;
        final JSONObject body;
        Reply(int code, JSONObject body) { this.code = code; this.body = body; }
        String error() { return body.optString("error"); }
        boolean says(String words) { return error().toLowerCase(Locale.ROOT).contains(words); }
    }

    private final String origin, cookies, agent;
    private final Gate gate;

    Inbox(String origin, String cookies, String agent, Gate gate) {
        this.origin = origin; this.cookies = cookies; this.agent = agent; this.gate = gate;
    }

    /** The signed-in profile: {profile, name, token, owner}. */
    JSONObject session() throws IOException, JSONException {
        HttpURLConnection c = open("/api/session");
        try {
            int code = c.getResponseCode();
            if (code == 401 || code == 302) throw new SignedOut();
            if (code != 200) throw new IOException("status " + code);
            return new JSONObject(body(c.getInputStream()));
        } finally { c.disconnect(); }
    }

    /** ids: Hirn³'s ids of the groups that were begun already. Stops at the first sign that Hirn³ cannot be reached. */
    Sent send(List<Part> parts, String token, Map<String, String> known, Events ev) {
        Sent s = new Sent();
        Map<String, String> ids = new HashMap<>(known);
        Map<Part, String> groups = new IdentityHashMap<>();       // as they were: the main thread may change them meanwhile
        for (Part p : parts) groups.put(p, p.group);
        Set<String> stop = new HashSet<>();                      // groups that wait for a later try
        for (Part p : parts) {
            String g = groups.get(p);
            if (g != null && stop.contains(g)) continue;
            if (p.isFile() && !new File(p.value).isFile()) {
                ev.finished(p);
                s.problems.add(label(p) + ": the copy on the phone is gone. Share it again.");
                continue;
            }
            String id = g == null ? null : ids.get(g);
            if (p.kind.equals(Part.FINISH) && id == null) { ev.finished(p); continue; }   // nothing of the find arrived
            Reply r;
            try {
                r = post(p, g, token, id);
                if (r.code == 403 && "token".equals(r.body.optString("code"))) {   // the key of the page changes after signing in again
                    token = session().getString("token");
                    r = post(p, g, token, id);
                }
            } catch (SignedOut e) {
                s.signedOut = true;
                return s;
            } catch (IOException | JSONException e) {
                s.unreachable = true;
                return s;
            }
            if (r.code >= 500 && r.code != 507 || r.code == 429) {  // a passing problem: tried again later; the others go on
                int tries = p.tries + 1;
                if (tries >= GIVE_UP) {                          // not passing after all: the rest of its find goes on without it
                    ev.finished(p);                              // a find whose "finish" never came is prepared by Hirn³ after an hour
                    if (!p.kind.equals(Part.FINISH)) s.problems.add(label(p) + ": Hirn³ could not take it (error " + r.code + ").");
                    continue;
                }
                ev.later(p, tries, System.currentTimeMillis() + WAIT[Math.min(tries, WAIT.length) - 1]);
                if (tries == 1) s.problems.add(label(p) + ": Hirn³ has a problem at the moment (error " + r.code + "). It is sent again later.");
                if (g != null) stop.add(g);                      // the find is finished only after all its parts
                continue;
            }
            if (p.kind.equals(Part.FINISH)) {                    // 404: discarded or saved on the PC meanwhile; nothing is lost
                ev.finished(p);
                if (r.code == 200) s.finds++;
                else if (r.code != 404 && r.code != 409) s.problems.add(problem(p, r));
                continue;
            }
            if (g != null) {
                if (r.code == 200) {
                    if (id == null) {
                        String fresh = r.body.optString("id");
                        if (fresh.isEmpty()) { s.unreachable = true; return s; }   // the answer did not arrive whole: sent again with its key
                        ids.put(g, fresh);
                        ev.started(g, fresh);
                    }
                    ev.finished(p);
                    continue;
                }
                if (r.code == 409 && r.says("has a document already")) { ev.alone(p); continue; }
                boolean gone = r.code == 404 && (r.says("no longer in the inbox") || r.says("unknown draft"));
                if (gone && id == null) {                        // the first part again, after its answer was lost: it is in that find
                    ev.finished(p);
                    ev.regroup(g);
                    stop.add(g);
                    continue;
                }
                if (gone || r.code == 409 && (r.says("prepared already") || r.says("already in the database"))) {
                    ev.regroup(g);                               // this part and the rest: a find of their own
                    stop.add(g);
                    continue;
                }
            }
            ev.finished(p);
            if (r.code != 200) s.problems.add(problem(p, r));
            else if (r.body.optBoolean("existing")) s.notes.add(label(p) + " is already in the Inbox.");
            else s.finds++;
        }
        return s;
    }

    private Reply post(Part p, String group, String token, String id) throws IOException, JSONException {
        boolean held = group != null && !p.kind.equals(Part.FINISH);
        String path;
        byte[] json = null;
        if (p.isFile()) {
            StringBuilder q = new StringBuilder("/api/inbox/upload?");
            if (p.kind.equals(Part.DOC)) q.append("doc=1&");
            if (held) q.append("hold=1&").append(id == null ? "share=" + enc(group) : "draft=" + enc(id)).append('&');
            q.append("name=").append(enc(p.name == null || p.name.isEmpty() ? (p.kind.equals(Part.DOC) ? "Document" : "picture") : p.name));
            path = q.toString();
        } else {
            JSONObject o = new JSONObject();
            switch (p.kind) {
                case Part.LINK -> { path = "/api/inbox/link"; o.put("url", p.value); }
                case Part.TEXT -> { path = "/api/inbox/text"; o.put("text", p.value); }
                default -> { path = "/api/inbox/finish"; o.put("id", id); }
            }
            if (held) {
                o.put("hold", true);
                if (id == null) o.put("share", group); else o.put("draft", id);
            }
            json = o.toString().getBytes(StandardCharsets.UTF_8);
        }
        HttpURLConnection c = open(path);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Origin", origin);              // Hirn³ takes changes only from its own pages
            c.setRequestProperty("X-RB-Token", token);
            if (json == null) {
                File f = new File(p.value);
                // pictures: Hirn³ looks at the bytes; Word, Excel … are known by their type too
                c.setRequestProperty("Content-Type", p.kind.equals(Part.DOC) && p.type != null && !p.type.isEmpty() ? p.type : "application/octet-stream");
                c.setFixedLengthStreamingMode(f.length());       // Hirn³ refuses uploads without their size
                try (InputStream in = new FileInputStream(f); OutputStream out = c.getOutputStream()) {
                    byte[] b = new byte[64 * 1024];
                    for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
                }
            } else {
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(json.length);
                try (OutputStream out = c.getOutputStream()) { out.write(json); }
            }
            int code = c.getResponseCode();
            if (code == 401) throw new SignedOut();
            JSONObject body;
            try { body = new JSONObject(body(code < 400 ? c.getInputStream() : c.getErrorStream())); }
            catch (IOException | JSONException e) { body = new JSONObject(); }
            return new Reply(code, body);
        } finally { c.disconnect(); }
    }

    private HttpURLConnection open(String path) throws IOException {
        gate.check();
        HttpURLConnection c = (HttpURLConnection) new URL(origin + path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15_000);
        c.setReadTimeout(120_000);
        c.setRequestProperty("Cookie", cookies);
        c.setRequestProperty("User-Agent", agent);
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }

    private static String body(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0 && out.size() < 1_000_000; ) out.write(b, 0, n);
            return out.toString("UTF-8");
        }
    }

    static String label(Part p) {
        return switch (p.kind) {
            case Part.LINK -> p.value.length() > 60 ? p.value.substring(0, 57) + "…" : p.value;
            case Part.TEXT -> "The text";
            case Part.FINISH -> "The find";
            default -> p.name == null || p.name.isEmpty() ? (p.kind.equals(Part.DOC) ? "The document" : "The picture") : p.name;
        };
    }

    private static String problem(Part p, Reply r) {
        String why = r.error();
        if (!why.isEmpty() && r.code != 403) return label(p) + ": " + why;     // Hirn³ says why, e.g. "this is not a PDF"
        return label(p) + ": " + switch (r.code) {
            case 403 -> "Hirn³ refused it (error 403).";
            case 413 -> "too big for Hirn³.";
            case 415 -> "Hirn³ cannot take this kind of file.";
            case 507 -> "your storage in Hirn³ is full.";
            default -> "Hirn³ answered with error " + r.code + ".";
        };
    }
}
