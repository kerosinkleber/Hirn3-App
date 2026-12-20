package org.hirn3.app;

import com.wireguard.config.BadConfigException;
import com.wireguard.config.Config;
import com.wireguard.config.InetNetwork;
import com.wireguard.config.Interface;
import com.wireguard.config.ParseException;
import com.wireguard.config.Peer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.Inet4Address;

/** Turns the settings of the FRITZ!Box into a narrower VPN: only this app may use it, and it only leads to the PC. */
public final class TunnelConfig {
    private TunnelConfig() { }

    /** @throws IllegalArgumentException with a message for the user */
    public static Config narrow(String settings, PcAddress pc, String appPackage) {
        Config c;
        try {
            c = Config.parse(new BufferedReader(new StringReader(settings == null ? "" : settings)));
        } catch (BadConfigException | IOException | RuntimeException e) {       // the message of e could hold the key
            throw new IllegalArgumentException("These are not VPN settings from the FRITZ!Box.");
        }
        if (c.getPeers().size() != 1 || c.getPeers().get(0).getEndpoint().isEmpty() || c.getInterface().getAddresses().isEmpty())
            throw new IllegalArgumentException("These VPN settings are incomplete. Make a new connection for a single device in the FRITZ!Box.");
        try {
            Interface.Builder in = new Interface.Builder().setKeyPair(c.getInterface().getKeyPair()).includeApplication(appPackage);
            for (InetNetwork a : c.getInterface().getAddresses())
                in.addAddress(InetNetwork.parse(a.getAddress().getHostAddress() + (a.getAddress() instanceof Inet4Address ? "/32" : "/128")));
            if (c.getInterface().getMtu().isPresent()) in.setMtu(c.getInterface().getMtu().get());
            Peer p = c.getPeers().get(0);
            Peer.Builder out = new Peer.Builder().setPublicKey(p.getPublicKey()).setEndpoint(p.getEndpoint().get())
                    .addAllowedIp(InetNetwork.parse(pc.host + "/32"));
            if (p.getPreSharedKey().isPresent()) out.setPreSharedKey(p.getPreSharedKey().get());
            if (p.getPersistentKeepalive().isPresent()) out.setPersistentKeepalive(p.getPersistentKeepalive().get());
            return new Config.Builder().setInterface(in.build()).addPeer(out.build()).build();
        } catch (BadConfigException | ParseException e) {
            throw new IllegalArgumentException("These VPN settings cannot be used.");
        }
    }
}
