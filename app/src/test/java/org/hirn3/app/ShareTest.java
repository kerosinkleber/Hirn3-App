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

    @Test public void nothingIsNothing() {
        assertNull(Share.text("  ", " "));
    }
}
