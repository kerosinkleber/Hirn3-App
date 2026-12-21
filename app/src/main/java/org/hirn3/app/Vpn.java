package org.hirn3.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.wireguard.android.backend.BackendException;
import com.wireguard.android.backend.GoBackend;
import com.wireguard.android.backend.Statistics;
import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;
import com.wireguard.crypto.Key;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The VPN of this app. Everything that changes it runs one after the other on one thread. */
final class Vpn implements Tunnel {
    enum Status { OFF, CONNECTING, READY, FAILED }
    enum Problem { NONE, SETTINGS, NO_CONSENT, NO_INTERNET, ROUTER_SILENT, PC_SILENT, OTHER }
    interface Listener { void onVpn(Status status, Problem problem); }

    private static final long LINGER = 3 * 60_000;       // after leaving the app, so that uploads can finish
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final Store store;
    private final GoBackend backend;
    private final Runnable off = this::closeIfIdle;
    private int busy;                                    // main thread: sendings of shared things that still need the VPN
    private boolean offWhenDone;
    private final Object lock = new Object();
    private Status status = Status.OFF;
    private Problem problem = Problem.NONE;
    private Listener listener;                           // main thread only
    private volatile boolean changing;                   // the app itself takes the tunnel down or up

    Vpn(Context c) { context = c; store = new Store(c); backend = new GoBackend(c); }

    void listen(Listener l) { listener = l; tell(); }

    private void tell() {
        Status s; Problem p;
        synchronized (lock) { s = status; p = problem; }
        if (listener != null) listener.onVpn(s, p);
    }

    Status status() { synchronized (lock) { return status; } }

    private void set(Status s, Problem p) {
        synchronized (lock) { status = s; problem = p; lock.notifyAll(); }
        main.post(this::tell);
    }

    /** Called off the main thread: waits while the connection is being made. False = the PC must not be contacted now. */
    boolean awaitReady(long ms) {
        long end = System.nanoTime() + ms * 1_000_000;
        synchronized (lock) {
            while (status == Status.CONNECTING) {
                long left = (end - System.nanoTime()) / 1_000_000;
                if (left <= 0) return false;
                try { lock.wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            return status == Status.READY;
        }
    }

    void leaveLater() { main.removeCallbacks(off); main.postDelayed(off, LINGER); }

    void stay() { main.removeCallbacks(off); offWhenDone = false; }

    /** Main thread. While shared things are being sent, the VPN stays even after the app was left. */
    void hold() { busy++; }

    void release() {
        if (busy > 0) busy--;
        if (busy == 0 && offWhenDone) { offWhenDone = false; main.postDelayed(off, 30_000); }
    }

    private void closeIfIdle() { if (busy > 0) offWhenDone = true; else disconnect(); }

    void refused() { set(Status.FAILED, Problem.NO_CONSENT); }

    /** Make the connection, or check the one there is. The user must have allowed the VPN already. */
    void connect() {
        stay();
        synchronized (lock) {
            if (status == Status.CONNECTING) return;
            if (status != Status.READY) { status = Status.CONNECTING; problem = Problem.NONE; }
        }
        main.post(this::tell);
        work.execute(() -> {
            if (status() == Status.READY && answers(4000)) return;      // still fine after a pause
            set(Status.CONNECTING, Problem.NONE);
            open();
        });
    }

    private void open() {
        Config config;
        try {
            config = TunnelConfig.narrow(store.vpn(), PcAddress.parse(store.address()), context.getPackageName());
        } catch (IllegalArgumentException e) {
            down();
            set(Status.FAILED, Problem.SETTINGS);
            return;
        }
        down();                                          // a new start also looks up the address of the router again
        try {
            backend.setState(this, Tunnel.State.UP, config);
        } catch (Exception e) {
            BackendException.Reason why = e instanceof BackendException b ? b.getReason() : null;
            Log.w("Hirn3", "VPN: " + (why != null ? why : e.getClass().getSimpleName()));
            down();
            set(Status.FAILED, why == BackendException.Reason.VPN_NOT_AUTHORIZED ? Problem.NO_CONSENT
                    : why == BackendException.Reason.DNS_RESOLUTION_FAILURE ? Problem.NO_INTERNET : Problem.OTHER);
            return;
        }
        if (answers(15_000)) {
            synchronized (lock) {                        // not if the tunnel was closed in this moment
                if (status == Status.CONNECTING) status = Status.READY;
            }
            main.post(this::tell);
            return;
        }
        boolean router = routerAnswered();
        down();
        set(Status.FAILED, router ? Problem.PC_SILENT : Problem.ROUTER_SILENT);
    }

    private boolean routerAnswered() {
        Statistics s = backend.getStatistics(this);
        for (Key k : s.peers()) {
            Statistics.PeerStats p = s.peer(k);
            if (p != null && p.latestHandshakeEpochMillis() > 0) return true;
        }
        return false;
    }

    /** Does the PC take a connection through the tunnel? */
    private boolean answers(long ms) {
        PcAddress pc = PcAddress.parse(store.address());
        long end = System.nanoTime() + ms * 1_000_000, left;
        while ((left = (end - System.nanoTime()) / 1_000_000) > 0) {
            if (backend.getState(this) != Tunnel.State.UP) return false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(pc.host, pc.port), (int) Math.min(left, 4000));
                return true;
            } catch (IOException e) {
                try { Thread.sleep(300); } catch (InterruptedException i) { Thread.currentThread().interrupt(); return false; }
            }
        }
        return false;
    }

    void disconnect() {
        stay();
        work.execute(() -> { set(Status.OFF, Problem.NONE); down(); });
    }

    private void down() {
        changing = true;
        try { backend.setState(this, Tunnel.State.DOWN, null); }
        catch (Exception e) { Log.w("Hirn3", "VPN off: " + e.getClass().getSimpleName()); }
        finally { changing = false; }
    }

    @Override public String getName() { return "Hirn3"; }

    /** Android or another VPN app closed the tunnel: the PC must not be contacted any more. */
    @Override public void onStateChange(Tunnel.State s) { if (s == Tunnel.State.DOWN && !changing) set(Status.OFF, Problem.NONE); }
}
