package org.hirn3.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

/** The VPN key and the address of the PC. The key is never shown again. */
public final class SetupActivity extends Activity {
    private static final int FILE = 1, MOST = 64 * 1024;
    private Store store;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.setup);
        MainActivity.fitToScreen(this);
        store = new Store(this);
        if (b == null) ((EditText) findViewById(R.id.address)).setText(store.address());
        findViewById(R.id.scan).setOnClickListener(v -> new IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("Point the camera at the QR code that the FRITZ!Box shows").setBeepEnabled(false).setOrientationLocked(false).initiateScan());
        findViewById(R.id.file).setOnClickListener(v -> {
            try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), FILE); }
            catch (RuntimeException e) { say("No app on this phone can choose files."); }
        });
        findViewById(R.id.forget).setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Delete the VPN key?")
                .setMessage("This phone can then no longer reach Hirn³ until you scan a QR code again. Your finds are not touched.")
                .setPositiveButton("Delete", (d, w) -> { store.forgetVpn(); vpn().disconnect(); say("The key is deleted."); show(); })
                .setNegativeButton("Cancel", null).show());
        findViewById(R.id.open).setOnClickListener(v -> save());
        show();
    }

    private Vpn vpn() { return ((App) getApplication()).vpn(); }

    private void say(String text) { ((TextView) findViewById(R.id.message)).setText(text); }

    private void show() {
        boolean has = store.hasVpn();
        ((TextView) findViewById(R.id.key_state)).setText(has ? "✓ A key is stored on this phone."
                : "No key yet. On a computer, open the FRITZ!Box page: Internet → Permit Access → VPN (WireGuard) → Add Connection → Connect a single device. It shows a QR code.");
        findViewById(R.id.forget).setVisibility(has ? View.VISIBLE : View.GONE);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code == FILE) {
            if (result == RESULT_OK && data != null && data.getData() != null) take(read(data.getData()), true);
            return;
        }
        IntentResult r = IntentIntegrator.parseActivityResult(code, result, data);
        if (r != null && r.getContents() != null) take(r.getContents(), false);
        else if (r == null) super.onActivityResult(code, result, data);
    }

    private String read(Uri u) {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            byte[] b = new byte[MOST];
            int have = 0, n;
            while (in != null && have < MOST && (n = in.read(b, have, MOST - have)) > 0) have += n;
            return new String(b, 0, have, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) { return ""; }
    }

    private void take(String settings, boolean file) {
        try {
            TunnelConfig.narrow(settings, PcAddress.parse("10.0.0.1"), getPackageName());     // only to check them
            store.setVpn(settings);
            vpn().disconnect();                          // the next start uses the new key
            say(file ? "The key is stored. Now delete the settings file: whoever has it can get into your home network." : "The key is stored.");
        } catch (IllegalArgumentException e) { say(e.getMessage()); }
        catch (GeneralSecurityException | IOException e) { say("The phone could not store the key."); }
        show();
    }

    private void save() {
        try {
            String a = PcAddress.parse(((EditText) findViewById(R.id.address)).getText().toString()).toString();
            if (!store.hasVpn()) { say("The VPN key is still missing. Scan the QR code of the FRITZ!Box first."); return; }
            if (!a.equals(store.address())) vpn().disconnect();
            store.setAddress(a);
        } catch (IllegalArgumentException e) { say(e.getMessage()); return; }
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }
}
