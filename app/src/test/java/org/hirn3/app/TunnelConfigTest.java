package org.hirn3.app;

import static org.junit.Assert.*;

import com.wireguard.config.Config;
import com.wireguard.crypto.KeyPair;
import org.junit.Test;

public class TunnelConfigTest {
    private static final PcAddress PC = PcAddress.parse("192.168.1.20");
    private static final KeyPair PHONE = new KeyPair(), ROUTER = new KeyPair(), SHARED = new KeyPair();

    private static String settings() {      // the usual WireGuard form with everything a router may put in
        return "[Interface]\nPrivateKey = " + PHONE.getPrivateKey().toBase64() + "\nAddress = 192.168.1.201/24,fd00::201/64\n"
                + "DNS = 192.168.1.1,fd00::1\nDNS = fritz.box\n\n[Peer]\nPublicKey = " + ROUTER.getPublicKey().toBase64() + "\nPresharedKey = "
                + SHARED.getPrivateKey().toBase64() + "\nAllowedIPs = 192.168.1.0/24,0.0.0.0/0,fd00::/64,::/0\n"
                + "Endpoint = example.myfritz.net:51820\nPersistentKeepalive = 25\n";
    }

    @Test public void onlyThisAppAndOnlyThePc() {
        Config c = TunnelConfig.narrow(settings(), PC, "org.hirn3.app");
        assertEquals("[org.hirn3.app]", c.getInterface().getIncludedApplications().toString());
        assertTrue(c.getInterface().getExcludedApplications().isEmpty());
        assertEquals("[192.168.1.20/32]", c.getPeers().get(0).getAllowedIps().toString());
        assertTrue(c.getInterface().getDnsServers().isEmpty());
    }

    @Test public void keepsWhatTheRouterNeeds() {
        Config c = TunnelConfig.narrow(settings(), PC, "org.hirn3.app");
        assertEquals(PHONE.getPrivateKey(), c.getInterface().getKeyPair().getPrivateKey());
        assertEquals(ROUTER.getPublicKey(), c.getPeers().get(0).getPublicKey());
        assertEquals(SHARED.getPrivateKey(), c.getPeers().get(0).getPreSharedKey().get());
        assertEquals("example.myfritz.net:51820", c.getPeers().get(0).getEndpoint().get().toString());
        assertEquals(Integer.valueOf(25), c.getPeers().get(0).getPersistentKeepalive().get());
        assertEquals(2, c.getInterface().getAddresses().size());
        assertTrue(c.getInterface().getAddresses().toString().contains("192.168.1.201/32"));
    }

    @Test public void refusesOtherTextWithoutRepeatingIt() {
        String key = PHONE.getPrivateKey().toBase64();
        for (String s : new String[]{null, "", "https://example.com", "[Interface]\nPrivateKey = " + key + "x\n",
                "[Interface]\nPrivateKey = " + key + "\nAddress = 192.168.1.201/24\n"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> TunnelConfig.narrow(s, PC, "org.hirn3.app"));
            assertFalse(e.getMessage().contains(key));
            assertNull(e.getCause());
        }
    }
}
