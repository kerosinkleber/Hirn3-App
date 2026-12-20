package org.hirn3.app;

import static org.junit.Assert.*;
import org.junit.Test;

public class PcAddressTest {
    @Test public void readsTheUsualForms() {
        for (String s : new String[]{"192.168.1.20", "192.168.1.20:8765", " http://192.168.1.20:8765/ ", "HTTP://192.168.1.20"})
            assertEquals("192.168.1.20:8765", PcAddress.parse(s).toString());
        assertEquals("http://10.0.0.2:99", PcAddress.parse("10.0.0.2:99").origin());
    }

    @Test public void refusesEverythingElse() {
        for (String s : new String[]{null, "", "example.com", "8.8.8.8", "172.32.0.1", "192.168.1.256", "192.168.1.5:0", "192.168.1.5:70000",
                "https://192.168.1.5", "192.168.1.5/x", "127.0.0.1", "http://a@192.168.1.5"})
            assertThrows(String.valueOf(s), IllegalArgumentException.class, () -> PcAddress.parse(s));
    }

    @Test public void knowsItsOwnPages() {
        PcAddress a = PcAddress.parse("192.168.1.20");
        assertTrue(a.owns("http", "192.168.1.20", 8765));
        assertFalse(a.owns("http", "192.168.1.20", 8000));
        assertFalse(a.owns("http", "192.168.1.20", -1));
        assertFalse(a.owns("https", "192.168.1.20", 8765));
        assertFalse(a.owns("http", "192.168.1.21", 8765));
        assertFalse(a.owns(null, null, -1));
    }

    @Test public void knowsHomeNetworks() {
        for (String h : new String[]{"192.168.1.45", "10.0.0.1", "172.16.0.9"}) assertTrue(h, PcAddress.isHome(h));
        for (String h : new String[]{null, "", "example.org", "8.8.8.8", "192.168.1.45:80", "172.32.0.1", "192.168.1.999"}) assertFalse(h, PcAddress.isHome(h));
    }
}
