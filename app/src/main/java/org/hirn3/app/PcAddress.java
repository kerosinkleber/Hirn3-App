package org.hirn3.app;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The address of the PC: an IPv4 address of a home network and a port. Names are refused, because they could lead elsewhere. */
public final class PcAddress {
    private static final Pattern FORM = Pattern.compile(
            "(?:http://)?(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?::(\\d{1,5}))?/?", Pattern.CASE_INSENSITIVE);
    public final String host;
    public final int port;

    private PcAddress(String host, int port) { this.host = host; this.port = port; }

    /** @throws IllegalArgumentException with a message for the user */
    public static PcAddress parse(String text) {
        Matcher m = FORM.matcher(text == null ? "" : text.trim());
        if (!m.matches()) throw new IllegalArgumentException("Enter the address of the PC as numbers, for example 192.168.1.50:8765.");
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            n[i] = Integer.parseInt(m.group(i + 1));
            if (n[i] > 255) throw new IllegalArgumentException("Each number of the address can be 255 at most.");
        }
        boolean home = n[0] == 10 || (n[0] == 172 && n[1] >= 16 && n[1] <= 31) || (n[0] == 192 && n[1] == 168);
        if (!home) throw new IllegalArgumentException("This is not an address in a home network. It usually starts with 192.168.");
        int port = m.group(5) == null ? 8765 : Integer.parseInt(m.group(5));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("The number after the colon must be between 1 and 65535.");
        return new PcAddress(String.format(Locale.ROOT, "%d.%d.%d.%d", n[0], n[1], n[2], n[3]), port);
    }

    /** Is this an address of a home network, whichever device it belongs to? */
    static boolean isHome(String host) {
        try { return host != null && parse(host).host.equals(host); } catch (IllegalArgumentException e) { return false; }
    }

    public String origin() { return "http://" + this; }

    /** Does this web address belong to the PC? */
    public boolean owns(String scheme, String otherHost, int otherPort) {
        return "http".equalsIgnoreCase(scheme) && host.equals(otherHost) && port == (otherPort < 0 ? 80 : otherPort);
    }

    @Override public String toString() { return host + ":" + port; }
}
