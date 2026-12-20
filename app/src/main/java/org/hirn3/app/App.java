package org.hirn3.app;

import android.app.Application;

public final class App extends Application {
    private Vpn vpn;

    synchronized Vpn vpn() { return vpn == null ? vpn = new Vpn(this) : vpn; }
}
