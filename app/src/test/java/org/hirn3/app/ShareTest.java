package org.hirn3.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class ShareTest {
    private static String kind(String text, String subject) { return Share.text(text, subject).kind; }
    private static String value(String text, String subject) { return Share.text(text, subject).value; }

    @Test public void aWebAddressAloneIsALink() {
        assertEquals("link", kind("https://example.com/page", ""));
        assertEquals("https://example.com/page", value("  https://example.com/page \n", ""));
    }

    @Test public void aTitleLineWithAnAddressIsALink() {
        assertEquals("https://example.org/a?b=1", value("Some page title\nhttps://example.org/a?b=1", "Some page title"));
        assertEquals("link", kind("https://example.org/x", "A subject"));
        assertEquals("https://example.org/x", value("A subject https://example.org/x", "A subject"));
    }

    @Test public void wordsOfThePersonAreKept() {
        assertEquals("text", kind("Look at this: https://example.org/x.", ""));
        assertEquals("text", kind("For Anna's birthday, ask about size 38 first https://shop.example/item", ""));
        assertEquals("text", kind("Anna wants size 38, ask first\nhttps://shop.example/item", ""));
    }

    @Test public void bracketsOfTheAddressStay() {
        assertEquals("https://en.wikipedia.org/wiki/Mercury_(planet)", Share.trim("https://en.wikipedia.org/wiki/Mercury_(planet)"));
        assertEquals("https://x.org/a", Share.trim("https://x.org/a)."));
        assertEquals("https://x.org/a?b=1", Share.trim("https://x.org/a?b=1!\u201d"));
    }

    @Test public void longerTextStaysAText() {
        assertEquals("text", kind("First line\nSecond line\nhttps://example.org/x", ""));
        assertEquals("text", kind("Two addresses: https://a.example and https://b.example", ""));
        assertEquals("text", kind("Just some words", ""));
    }

    @Test public void theSubjectBecomesTheFirstLine() {
        assertEquals("A title\n\nSome words", value("Some words", "A title"));
        assertEquals("A title and more", value("A title and more", "A title"));
        assertEquals("Only a subject", value("", "Only a subject"));
    }

    @Test public void theOwnerIsTheSignInCookie() {
        PcAddress pc = PcAddress.parse("192.168.1.20:8765");
        String a = Share.owner(pc, "x=1; hirn3_8765=abc.def; y=2"), b = Share.owner(pc, "hirn3_8765=abc.def");
        assertEquals(a, b);
        assertEquals(32, a.length());
        assertEquals("", Share.owner(pc, "hirn3_8766=abc.def; x=1"));
        assertEquals("", Share.owner(pc, null));
        assertEquals(false, a.equals(Share.owner(pc, "hirn3_8765=other")));
    }

    @Test public void aFileIsKnownByItsTypeOrItsName() {
        assertEquals("application/pdf", Share.typeOf("application/pdf", null, "x"));
        assertEquals("application/pdf", Share.typeOf(null, null, "Report.PDF"));
        assertEquals("application/pdf", Share.typeOf("application/octet-stream", null, "a.pdf"));
        assertEquals("application/octet-stream", Share.typeOf("application/octet-stream", null, "a.bin"));
        assertEquals("image/jpeg", Share.typeOf(null, "image/*", "photo.jpg"));
        assertEquals("image/*", Share.typeOf(null, "image/*", "12345"));          // some picture: converted to JPEG
        assertEquals("application/msword", Share.typeOf("application/octet-stream", "application/msword", "Report"));
        assertEquals("", Share.typeOf(null, "*/*", "nothing"));
        assertEquals("application/pdf", Share.typeOf(null, "text/plain", "a.pdf"));        // the type of the words beside it
        assertEquals("", Share.typeOf(null, "text/plain", "file"));
        assertEquals("image/jpeg", Share.sniff(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}));
        assertEquals("image/png", Share.sniff(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10}));
        assertEquals("image/webp", Share.sniff("RIFF1234WEBPVP8 ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        assertNull(Share.sniff("ftypheic".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        assertEquals("doc", Share.kindOf(Share.typeOf(null, null, "letter.docx")));
        assertEquals("doc", Share.kindOf("image/vnd.djvu"));
        assertEquals("picture", Share.kindOf("image/heic"));
        assertEquals("picture", Share.kindOf("image/*"));
        assertEquals("text", Share.kindOf("text/plain"));
        assertNull(Share.kindOf("video/mp4"));
        assertNull(Share.kindOf("message/rfc822"));
        assertNull(Share.kindOf("application/vnd.oasis.opendocument.graphics"));
        assertNull(Share.kindOf(""));
    }

    @Test public void aTextFileIsReadInItsOwnEncoding() {
        assertEquals("Grüße", Share.decode("Grüße".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("Grüße", Share.decode(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'G', 'r', (byte) 0xC3, (byte) 0xBC, (byte) 0xC3, (byte) 0x9F, 'e'}));
        assertEquals("Hi", Share.decode(new byte[]{(byte) 0xFF, (byte) 0xFE, 'H', 0, 'i', 0}));
        assertEquals("Grüße", Share.decode(new byte[]{'G', 'r', (byte) 0xFC, (byte) 0xDF, 'e'}));   // Windows
    }

    private static java.util.List<String> order(java.util.List<Part> parts) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Part p : parts) out.add(p.kind + (p.group == null ? "" : "@" + p.group.substring(0, 4)));
        return out;
    }

    @Test public void eachAloneIsAFindInOnePartExceptLinks() {
        java.util.List<Part> a = Share.arrange(java.util.List.of(new Part("picture", "x", "a.jpg"), new Part("link", "https://e.org", null)), false);
        assertEquals(3, a.size());
        assertEquals("picture", a.get(0).kind);
        assertEquals("finish", a.get(1).kind);
        assertEquals(a.get(0).group, a.get(1).group);
        assertNull(a.get(2).group);
    }

    @Test public void togetherIsOneFindWithOneDocument() {
        Part pic = new Part("picture", "x", "a.jpg"), d1 = new Part("doc", "y", "a.pdf"), d2 = new Part("doc", "z", "b.pdf"), l = new Part("link", "https://e.org", null);
        java.util.List<Part> a = Share.arrange(java.util.List.of(pic, d1, d2, l), true);
        java.util.List<String> kinds = new java.util.ArrayList<>();
        for (Part p : a) kinds.add(p.kind);
        assertEquals(java.util.List.of("picture", "doc", "link", "finish", "doc", "finish"), kinds);
        assertEquals(pic.group, l.group);
        assertEquals(pic.group, a.get(3).group);
        assertEquals(d2.group, a.get(5).group);
        assertEquals(false, pic.group.equals(d2.group));
        assertEquals(4, order(a).stream().filter(s -> s.endsWith(pic.group.substring(0, 4))).count());
    }

    @Test public void aLongFileNameKeepsItsExtension() {
        String n = Share.clean("a".repeat(200) + ".docx");
        assertEquals(120, n.length());
        assertEquals(true, n.endsWith(".docx"));
        assertEquals("a_b_c.pdf", Share.clean("a/b:c.pdf"));
    }

    @Test public void nothingIsNothing() {
        assertNull(Share.text("  ", " "));
    }
}
