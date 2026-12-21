package org.hirn3.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

/** Sends to a Hirn³ on this PC, as the app does. Runs only when HIRN3_TEST_URL names one, e.g. http://127.0.0.1:8769 (with
 *  sign_up: true): it makes a profile of its own there. Never point it at the Hirn³ in use. */
public class InboxTest {
    private static String origin, cookie, token;
    private static File folder;

    /** What Inbox told, in order. */
    private static final class Told implements Inbox.Events {
        final List<String> said = new ArrayList<>();
        final Map<String, String> ids = new HashMap<>();
        @Override public void finished(Part p) { said.add("finished " + p.kind); }
        @Override public void later(Part p, int tries, long next) { said.add("later " + p.kind); }
        @Override public void started(String group, String id) { said.add("started"); ids.put(group, id); }
        @Override public void regroup(String group) { said.add("regroup"); }
        @Override public void alone(Part p) { said.add("alone " + p.kind); }
    }

    @BeforeClass public static void signUp() throws Exception {
        origin = System.getenv("HIRN3_TEST_URL");
        assumeTrue("no HIRN3_TEST_URL", origin != null && !origin.isEmpty());
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");     // Java on the PC leaves out "Origin" otherwise; Android sends it
        HttpURLConnection c = (HttpURLConnection) new URL(origin + "/api/signup").openConnection();
        byte[] b = new JSONObject().put("name", "apptest" + System.nanoTime() % 1_000_000)
                .put("password", UUID.randomUUID().toString()).toString().getBytes(StandardCharsets.UTF_8);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Origin", origin);
        c.setRequestProperty("Content-Type", "application/json");
        c.setFixedLengthStreamingMode(b.length);
        try (OutputStream o = c.getOutputStream()) { o.write(b); }
        assertEquals(200, c.getResponseCode());
        for (String h : c.getHeaderFields().getOrDefault("Set-Cookie", List.of()))
            if (h.startsWith("hirn3_")) cookie = h.substring(0, h.indexOf(';'));
        assertNotNull(cookie);
        token = inbox().session().getString("token");
        HttpURLConnection d = (HttpURLConnection) new URL(origin + "/api/databases").openConnection();   // a new profile has none
        byte[] db = new JSONObject().put("op", "create").put("name", "Tests").put("about", "").toString().getBytes(StandardCharsets.UTF_8);
        d.setRequestMethod("POST");
        d.setDoOutput(true);
        d.setRequestProperty("Origin", origin);
        d.setRequestProperty("Cookie", cookie);
        d.setRequestProperty("X-RB-Token", token);
        d.setRequestProperty("Content-Type", "application/json");
        d.setFixedLengthStreamingMode(db.length);
        try (OutputStream o = d.getOutputStream()) { o.write(db); }
        assertEquals(200, d.getResponseCode());
        folder = Files.createTempDirectory("share").toFile();
    }

    private static Inbox inbox() { return new Inbox(origin, cookie, "InboxTest", () -> { }); }

    private static Part file(String kind, String name, byte[] bytes, String type) throws IOException {
        File f = new File(folder, UUID.randomUUID() + ".part");
        Files.write(f.toPath(), bytes);
        return new Part(kind, f.getAbsolutePath(), name, type);
    }

    /** A small PNG picture, made by hand (no picture tools in tests on the PC). */
    private static byte[] png(int shade) throws IOException {
        int w = 40, h = 30;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (DeflaterOutputStream z = new DeflaterOutputStream(raw)) {
            for (int y = 0; y < h; y++) {
                z.write(0);
                for (int x = 0; x < w; x++) { z.write(shade); z.write(x * 6); z.write(y * 8); }
            }
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        chunk(o, "IHDR", new byte[]{0, 0, 0, (byte) w, 0, 0, 0, (byte) h, 8, 2, 0, 0, 0});
        chunk(o, "IDAT", raw.toByteArray());
        chunk(o, "IEND", new byte[0]);
        return o.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream o, String type, byte[] data) {
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        int n = data.length;
        o.write(n >>> 24); o.write(n >>> 16); o.write(n >>> 8); o.write(n);
        o.write(t, 0, 4);
        o.write(data, 0, n);
        CRC32 c = new CRC32();
        c.update(t);
        c.update(data);
        long v = c.getValue();
        o.write((int) (v >>> 24)); o.write((int) (v >>> 16)); o.write((int) (v >>> 8)); o.write((int) v);
    }

    private static byte[] pdf(String words) {
        StringBuilder b = new StringBuilder("%PDF-1.4\n%");
        for (int i = 0; i < 20; i++) b.append(words).append(' ');
        return b.append("\n%%EOF").toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static List<Part> group(Part... parts) {
        String key = UUID.randomUUID().toString();
        List<Part> all = new ArrayList<>(List.of(parts));
        Part end = new Part(Part.FINISH, "", null);
        all.add(end);
        for (Part p : all) p.group = key;
        return all;
    }

    private static JSONObject draft(String id) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(origin + "/api/inbox").openConnection();
        c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("Accept", "application/json");
        try (InputStream in = c.getInputStream()) {
            JSONArray all = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getJSONArray("drafts");
            for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).getString("id").equals(id)) return all.getJSONObject(i);
        }
        return null;
    }

    @Test public void eachThingAloneIsAFind() throws Exception {
        Told t = new Told();
        Inbox.Sent s = inbox().send(List.of(file(Part.PICTURE, "red.png", png(200), null),
                file(Part.DOC, "Annual report.pdf", pdf("alone"), "application/pdf"),
                new Part(Part.TEXT, "Words alone\nand more", null),
                new Part(Part.LINK, "https://example.org/alone", null)), token, Map.of(), t);
        assertEquals(s.problems.toString(), 4, s.finds);
        assertEquals(List.of("finished picture", "finished doc", "finished text", "finished link"), t.said);
    }

    @Test public void aFindInOnePartIsLikeOneAlone() throws Exception {
        Told t = new Told();
        Inbox.Sent s = inbox().send(group(file(Part.DOC, "Alone in parts.pdf", pdf("one part"), "application/pdf")), token, Map.of(), t);
        assertEquals(s.problems.toString(), 1, s.finds);
        assertEquals(List.of("started", "finished doc", "finished finish"), t.said);
        JSONObject d = draft(t.ids.values().iterator().next());
        assertFalse(d.toString(), d.has("incoming"));
    }

    @Test public void sharedTogetherIsOneFind() throws Exception {
        Told t = new Told();
        List<Part> parts = group(file(Part.PICTURE, "blue.png", png(20), null), new Part(Part.TEXT, "Together\nwith a note", null),
                new Part(Part.LINK, "https://example.org/together", null), file(Part.DOC, "Paper.pdf", pdf("together"), "application/pdf"));
        Inbox.Sent s = inbox().send(parts, token, Map.of(), t);
        assertEquals(s.problems.toString(), 1, s.finds);
        assertEquals(List.of("started", "finished picture", "finished text", "finished link", "finished doc", "finished finish"), t.said);
        JSONObject d = draft(t.ids.values().iterator().next());
        assertNotNull(d);
        assertFalse(d.toString(), d.has("incoming"));
        assertTrue(d.toString(), d.toString().contains("with a note"));
    }

    @Test public void aFirstPartSentAgainIsTheSameFind() throws Exception {
        Part pic = file(Part.PICTURE, "green.png", png(90), null);
        List<Part> parts = group(pic);
        Told a = new Told(), b = new Told();
        inbox().send(List.of(parts.get(0)), token, Map.of(), a);    // the answer "got lost": nothing was kept
        inbox().send(parts, token, Map.of(), b);
        assertEquals(new ArrayList<>(a.ids.values()), new ArrayList<>(b.ids.values()));
        assertEquals(1, a.ids.size());
        assertEquals("finished finish", b.said.get(b.said.size() - 1));
    }

    @Test public void aSecondDocumentGoesAlone() throws Exception {
        Told t = new Told();
        List<Part> parts = group(file(Part.DOC, "First.pdf", pdf("first"), "application/pdf"),
                file(Part.DOC, "Second.pdf", pdf("second"), "application/pdf"));
        Inbox.Sent s = inbox().send(parts, token, Map.of(), t);
        assertEquals(List.of("started", "finished doc", "alone doc", "finished finish"), t.said);
        assertEquals(1, s.finds);
    }

    @Test public void partsAfterTheFindWasPreparedBecomeAFindOfTheirOwn() throws Exception {
        Told t = new Told();
        List<Part> first = group(new Part(Part.TEXT, "Prepared early", null));
        inbox().send(first, token, Map.of(), t);
        Part late = new Part(Part.LINK, "https://example.org/late", null);
        late.group = first.get(0).group;
        Told u = new Told();
        inbox().send(List.of(late), token, t.ids, u);
        assertEquals(List.of("regroup"), u.said);
    }

    @Test public void aFindThatIsGoneIsNoProblem() throws Exception {
        Part end = new Part(Part.FINISH, "", null);
        end.group = "gone-" + UUID.randomUUID();
        Told t = new Told();
        Inbox.Sent s = inbox().send(List.of(end), token, Map.of(end.group, "20200101-000000-00000000"), t);
        assertEquals(List.of("finished finish"), t.said);
        assertTrue(s.problems.isEmpty());
        assertEquals(0, s.finds);
    }

    @Test public void whatHirnRefusesIsSaid() throws Exception {
        Told t = new Told();
        Inbox.Sent s = inbox().send(List.of(file(Part.DOC, "notes.pdf", "just some text".getBytes(StandardCharsets.UTF_8), "application/pdf"),
                file(Part.PICTURE, "x.png", "not a picture".getBytes(StandardCharsets.UTF_8), null)), token, Map.of(), t);
        assertEquals(List.of("finished doc", "finished picture"), t.said);
        assertEquals(2, s.problems.size());
        assertTrue(s.problems.toString(), s.problems.get(0).startsWith("notes.pdf: "));
    }

    @Test public void aWrongCookieIsSignedOut() throws Exception {
        try {
            new Inbox(origin, "hirn3_0=nothing", "InboxTest", () -> { }).session();
            throw new AssertionError("no SignedOut");
        } catch (Inbox.SignedOut expected) { }
    }

    @Test public void withoutTheVpnNothingIsSent() {
        Told t = new Told();
        Inbox.Sent s = new Inbox(origin, cookie, "InboxTest", () -> { throw new IOException("no VPN"); })
                .send(List.of(new Part(Part.TEXT, "Must not arrive", null)), token, Map.of(), t);
        assertTrue(s.unreachable);
        assertTrue(t.said.isEmpty());
    }
}
