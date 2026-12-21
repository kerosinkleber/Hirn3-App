package org.hirn3.app;

import android.app.Application;

public final class App extends Application {
    private Vpn vpn;
    private Share share;

    synchronized Vpn vpn() { return vpn == null ? vpn = new Vpn(this) : vpn; }

    /** Main thread only. */
    synchronized Share share() { return share == null ? share = new Share(this, vpn()) : share; }
}
