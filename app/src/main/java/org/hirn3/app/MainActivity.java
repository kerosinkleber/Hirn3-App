package org.hirn3.app;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The browser: shows Hirn³ and nothing else. Links to other sites open in the normal browser of the phone. */
public final class MainActivity extends Activity implements Vpn.Listener, Share.Listener {
    private static final int ASK_VPN = 1, FILES = 2, CAMERA = 3;
    private Vpn vpn;
    private Store store;
    private WebView web;
    private FilePicker picker;
    private volatile PcAddress pc;                       // also read by the threads of the browser
    private String shown;                                // the address of the PC whose page is in the browser
    private boolean asking, setupShown, failed, needsLoad = true;
    private boolean forget;                              // the next page is a new start: Back must not lead to what was before it
    private Bundle saved;
    private String savedFor;                             // the address of the PC that "saved" belongs to
    private Share share;
    private android.app.AlertDialog choice, ask;          // the open questions about shared things

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.main);
        fitToScreen(this);
        vpn = ((App) getApplication()).vpn();
        store = new Store(this);
        saved = b == null ? null : b.getBundle("web");
        savedFor = b == null ? null : b.getString("pc");
        setupShown = b != null;
        asking = b != null && b.getBoolean("asking");
        picker = new FilePicker(this, FILES, CAMERA);
        web = new WebView(this);
        ((ViewGroup) findViewById(R.id.web_place)).addView(web, new ViewGroup.LayoutParams(-1, -1));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setBlockNetworkLoads(true);                    // until the VPN is there
        web.setWebViewClient(new Pages());
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> done, FileChooserParams p) { return picker.show(done, p); }
        });
        web.setDownloadListener((url, agent, disposition, type, size) -> {
            PcAddress a = pc;
            Uri u = Uri.parse(url);
            if (a == null || !a.owns(u.getScheme(), u.getHost(), u.getPort())) {
                Toast.makeText(this, "This file cannot be downloaded here.", Toast.LENGTH_LONG).show();
                return;
            }
            Download.start(this, vpn, url, agent, disposition, type);
            if (!ours(web.getUrl()) || !"/signin".equals(Uri.parse(web.getUrl()).getPath())) return;
            if (web.canGoBack()) web.goBack(); else start();       // the file was opened by signing in, and the sign-in page would stay
        });
        findViewById(R.id.again).setOnClickListener(v -> { needsLoad = true; connect(); });
        findViewById(R.id.settings).setOnClickListener(v -> startActivity(new Intent(this, SetupActivity.class)));
        share = ((App) getApplication()).share();
        if (b == null) receive(getIntent());
    }

    // ---------------------------------------------------------------- shared by other apps
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        receive(i);
    }

    /** Another app shared something with Hirn³: each link, text and picture becomes a find in the Inbox. */
    private void receive(Intent i) {
        if (!Share.isShare(i)) return;
        setIntent(new Intent(Intent.ACTION_MAIN));       // Android may give the same Intent again later: it must not be sent twice
        Toast.makeText(this, "Sending to Hirn³…", Toast.LENGTH_SHORT).show();
        share.receive(i);
    }

    private boolean onSignIn() {
        String u = web.getUrl();
        return ours(u) && "/signin".equals(Uri.parse(u).getPath());
    }

    /** Not while the sign-in page is open: after signing in, the next page sends. */
    private void sendShared() { if (!onSignIn()) share.send(); }

    @Override public void shareSent(Inbox.Sent s, boolean fresh) {
        List<String> say = new ArrayList<>();
        if (s.finds > 0) say.add(s.finds == 1 ? "Sent to the Inbox of Hirn³." : s.finds + " finds sent to the Inbox of Hirn³.");
        say.addAll(s.notes);
        say.addAll(s.problems);
        if (s.signedOut) say.add("Sign in to Hirn³. Then what was shared is sent.");
        else if (s.unreachable && s.problems.isEmpty()) say.add("Hirn³ could not be reached. What was shared is sent when the connection is back.");
        if (fresh && (!s.problems.isEmpty() || s.signedOut || s.unreachable)) tell(String.join("\n\n", say));
        else if (!s.problems.isEmpty()) {                        // a later try: what was not taken is said too
            List<String> late = new ArrayList<>(s.problems);
            if (s.finds > 0) late.add(0, say.get(0));
            tell(String.join("\n\n", late));
        } else if (!say.isEmpty() && (fresh || s.finds > 0)) Toast.makeText(this, String.join("\n", say), Toast.LENGTH_LONG).show();
        if (fresh && (s.finds > 0 || !s.notes.isEmpty() || s.signedOut) && pc != null && !onSignIn()) web.loadUrl(pc.origin() + "/?p=inbox");
    }

    @Override public void shareRefused(List<String> why) { tell(String.join("\n\n", why)); }

    /** Shared while somebody else, or nobody, was signed in: it goes only where the person agrees. */
    @Override public void shareAsk(String profile, int count) {
        if (isFinishing() || isDestroyed()) { share.askLater(); return; }
        ask = new android.app.AlertDialog.Builder(this).setTitle("Hirn³")
                .setMessage((count == 1 ? "One thing was" : count + " things were") + " shared while somebody else, or nobody, was signed in. Send to the Inbox of " + profile + "?")
                .setPositiveButton("Send", (d, w) -> share.confirm(true))
                .setNegativeButton("Discard", (d, w) -> share.confirm(false))
                .setOnCancelListener(d -> share.askLater())
                .show();
    }

    /** Several things shared at once (the person decided: ask each time). */
    @Override public void shareChoose(int count, int documents) {
        if (isFinishing() || isDestroyed()) { share.chooseLater(); return; }
        String text = "You shared " + count + " things. Make them one find in the Inbox, or one find each?";
        if (documents > 1) text += "\n\nA find holds one document: in one find, the other documents still become finds of their own.";
        choice = new android.app.AlertDialog.Builder(this).setTitle("Hirn³").setMessage(text)
                .setPositiveButton("One find", (d, w) -> share.choose(true))
                .setNegativeButton("One each", (d, w) -> share.choose(false))
                .setCancelable(false)                            // nothing is sent until it is answered
                .show();
    }

    private void tell(String text) {
        if (isFinishing() || isDestroyed()) return;
        new android.app.AlertDialog.Builder(this).setTitle("Hirn³").setMessage(text).setPositiveButton(android.R.string.ok, null).show();
    }

    /** From Android 15 on, apps draw behind the bars of the system and the keyboard; this keeps the content between them. */
    static void fitToScreen(Activity a) {
        if (Build.VERSION.SDK_INT < 35) return;
        a.findViewById(R.id.root).setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        boolean night = (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int dark = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        WindowInsetsController c = a.getWindow().getDecorView().getWindowInsetsController();
        if (c != null) c.setSystemBarsAppearance(night ? 0 : dark, dark);
    }

    private boolean ours(String url) {
        Uri u = url == null ? null : Uri.parse(url);
        return u != null && pc != null && pc.owns(u.getScheme(), u.getHost(), u.getPort());
    }

    private void start() {
        forget = true;
        web.loadUrl(pc.origin() + "/");
    }

    // ---------------------------------------------------------------- connection
    @Override protected void onStart() {
        super.onStart();
        vpn.stay();
        share.listen(this);
        if (!asking) connect();
        vpn.listen(this);
    }

    @Override protected void onStop() {
        super.onStop();
        vpn.listen(null);
        share.listen(null);
        CookieManager.getInstance().flush();
        if (!isChangingConfigurations()) vpn.leaveLater();
    }

    private void connect() {
        try { pc = PcAddress.parse(store.address()); } catch (IllegalArgumentException e) { pc = null; }
        if (pc == null || !store.hasVpn()) {
            vpn.disconnect();
            if (!setupShown) startActivity(new Intent(this, SetupActivity.class));
            setupShown = true;
            return;
        }
        if (!pc.toString().equals(shown)) needsLoad = true;
        Intent ask = VpnService.prepare(this);
        if (ask == null) { vpn.connect(); return; }
        asking = true;
        startActivityForResult(ask, ASK_VPN);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code == ASK_VPN) {
            asking = false;
            if (result == RESULT_OK) vpn.connect(); else vpn.refused();
        } else if (!picker.result(code, result, data)) super.onActivityResult(code, result, data);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] given) { picker.permission(code, given); }

    @Override public void onVpn(Vpn.Status s, Vpn.Problem p) {
        web.getSettings().setBlockNetworkLoads(s == Vpn.Status.OFF || s == Vpn.Status.FAILED);
        switch (s) {
            case CONNECTING -> panel(true, "Connecting to your home…", "");
            case READY -> {
                sendShared();
                if (!needsLoad) {
                    if (failed) return;
                    findViewById(R.id.panel).setVisibility(View.GONE);
                    // "The first profile is made on the PC": that page does not look again by itself
                    if (ours(web.getUrl())) web.evaluateJavascript("{ const f = document.getElementById('f'); if (location.pathname === '/signin' && f && f.hidden) location.replace('/'); }", null);
                    return;
                }
                panel(true, "Opening Hirn³…", "");
                boolean same = pc.toString().equals(shown);
                needsLoad = failed = false;
                Bundle b = pc.toString().equals(savedFor) ? saved : null;
                saved = null;
                shown = pc.toString();
                if (b != null && web.restoreState(b) != null) return;
                if (same && ours(web.getUrl())) web.reload(); else start();
            }
            case OFF -> {
                if (pc == null || !store.hasVpn()) panel(false, "Not set up yet", "The app needs the VPN key from your FRITZ!Box and the address of the PC. Open the connection settings.");
                else panel(false, "Not connected", "The VPN of this app is closed. This also happens when another VPN app is switched on: Android allows only one VPN at a time.");
            }
            case FAILED -> {
                switch (p) {
                    case SETTINGS -> panel(false, "The connection settings do not work", "Open the connection settings and scan the QR code of the FRITZ!Box again.");
                    case NO_CONSENT -> panel(false, "Android needs your permission", "Tap “Try again”, then “OK” when Android asks about the VPN connection. Only this app will use it.");
                    case NO_INTERNET -> panel(false, "Your home was not found", "The address of your FRITZ!Box could not be looked up. Check that the phone has internet.");
                    case ROUTER_SILENT -> panel(false, "The FRITZ!Box does not answer", "Check that the phone has internet, that the FRITZ!Box is on, and that the connection for this phone still exists in it (Internet → Permit Access → VPN (WireGuard)).\n\nSome public Wi-Fi networks block VPNs. Then try mobile data.");
                    case PC_SILENT -> panel(false, "The PC does not answer", "The VPN to your home works, but Hirn³ does not answer at " + pc + ". Check that the PC is on and awake, that you are signed in to Windows and that Hirn³ is running.");
                    default -> panel(false, "The VPN could not be started", "Try again. If it keeps failing, restart the phone.");
                }
            }
        }
    }

    private void panel(boolean busy, String title, String text) {
        findViewById(R.id.panel).setVisibility(View.VISIBLE);
        findViewById(R.id.busy).setVisibility(busy ? View.VISIBLE : View.GONE);
        findViewById(R.id.again).setVisibility(busy ? View.GONE : View.VISIBLE);
        findViewById(R.id.settings).setVisibility(busy ? View.GONE : View.VISIBLE);
        TextView t = findViewById(R.id.title), x = findViewById(R.id.text);
        if (!title.contentEquals(t.getText())) t.setText(title);
        x.setText(text);
        x.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void pageFailed() {
        failed = true;
        if (vpn.status() == Vpn.Status.READY) panel(false, "The page could not be loaded", "The connection was interrupted. Tap “Try again”.");
        else needsLoad = true;
    }

    // ---------------------------------------------------------------- pages
    private final class Pages extends WebViewClient {
        /** Hirn³ has no encryption of its own. Without the VPN, a request would go to whatever has this address in the network the
         *  phone is in, with the cookie of the user. So nothing goes to a PC address unless the VPN is there, and nothing at
         *  all to another address of a home network: that could be an earlier address of the PC. */
        @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            PcAddress a = pc;
            Uri u = r.getUrl();
            if (!PcAddress.isHome(u.getHost())) return null;
            if (a != null && a.owns(u.getScheme(), u.getHost(), u.getPort()) && vpn.awaitReady(30_000)) return null;
            return new WebResourceResponse("text/plain", "utf-8", 503, "No VPN", Map.of("Cache-Control", "no-store"),
                    new ByteArrayInputStream("The VPN is not connected.".getBytes(StandardCharsets.UTF_8)));
        }

        @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            PcAddress a = pc;
            Uri u = r.getUrl();
            String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!r.isForMainFrame() || (a != null && a.owns(s, u.getHost(), u.getPort()))) return false;
            if (s.equals("http") || s.equals("https") || s.equals("mailto")) {
                try { startActivity(new Intent(s.equals("mailto") ? Intent.ACTION_SENDTO : Intent.ACTION_VIEW, u)); }
                catch (RuntimeException e) { Toast.makeText(MainActivity.this, "No app on this phone can open this link.", Toast.LENGTH_LONG).show(); }
            }
            return true;
        }

        @Override public void onPageCommitVisible(WebView v, String url) {
            if (!failed && vpn.status() == Vpn.Status.READY) findViewById(R.id.panel).setVisibility(View.GONE);
        }

        /** The key of this device is a cookie. Android may end the app at any time, so it is written to the phone at once. */
        @Override public void onPageFinished(WebView v, String url) {
            CookieManager.getInstance().flush();
            if (!ours(url)) return;
            Uri u = Uri.parse(url);
            if (forget || ("/signin".equals(u.getPath()) && u.getQuery() == null)) v.clearHistory();     // signed out: the next person does not go back to these pages
            forget = false;
            if (!"/signin".equals(u.getPath())) sendShared();                // signed in again: what was shared meanwhile goes now
        }

        @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) { if (r.isForMainFrame()) pageFailed(); }

        @Override public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse e) {
            if (!r.isForMainFrame()) return;
            int code = e.getStatusCode();
            if ("No VPN".equals(e.getReasonPhrase())) pageFailed();
            else if (code == 404 && "/pair".equals(r.getUrl().getPath())) v.post(() -> { if (pc != null) start(); });      // the page of older versions, before profiles
            else if (code == 403 || (code >= 500 && !"text/html".equals(e.getMimeType()))) {      // a page of Hirn³ itself says more: "Sign in as somebody else"
                failed = true;
                panel(false, code == 403 ? "Hirn³ refused the connection" : "Hirn³ has a problem", code == 403
                        ? "The VPN works and the PC answers, but Hirn³ does not accept the address " + pc + ". If the PC just got a new network address, wait a few seconds and tap “Try again”. If that does not help, restart Hirn³ on the PC and check the address in the connection settings."
                        : "The VPN works, but Hirn³ answered with error " + code + ". Try again, or restart Hirn³ on the PC.");
            }
        }

        @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
            ((ViewGroup) v.getParent()).removeView(v);   // Android closed the browser part, usually for lack of memory
            v.destroy();
            web = new WebView(MainActivity.this);        // only until the new window is there
            recreate();
            return true;
        }
    }

    @SuppressWarnings("deprecation")                     // see enableOnBackInvokedCallback in the manifest
    @Override public void onBackPressed() {
        if (findViewById(R.id.panel).getVisibility() != View.VISIBLE && web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putBoolean("asking", asking);
        b.putString("pc", saved != null ? savedFor : shown);
        Bundle w = new Bundle();
        if (saved != null) b.putBundle("web", saved); else if (web.saveState(w) != null) b.putBundle("web", w);
    }

    @Override protected void onDestroy() {
        // a question open in this window is put again in the next one (Share.listen)
        if (choice != null && choice.isShowing()) { choice.dismiss(); share.chooseLater(); }
        if (ask != null && ask.isShowing()) { ask.dismiss(); share.askLater(); }
        picker.cancel();
        web.destroy();
        super.onDestroy();
    }
}
