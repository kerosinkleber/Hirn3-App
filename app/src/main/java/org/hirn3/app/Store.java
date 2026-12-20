package org.hirn3.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** What the app remembers. The VPN settings are encrypted with a key that cannot leave this phone (Android Keystore). */
final class Store {
    private static final String ALIAS = "vpn-settings", VPN = "vpn", ADDRESS = "address";
    private final SharedPreferences prefs;

    Store(Context c) { prefs = c.getSharedPreferences("connection", Context.MODE_PRIVATE); }

    String address() { return prefs.getString(ADDRESS, BuildConfig.PC_ADDRESS); }

    void setAddress(String a) { prefs.edit().putString(ADDRESS, a).apply(); }

    boolean hasVpn() { return prefs.contains(VPN); }

    void forgetVpn() { prefs.edit().remove(VPN).commit(); }

    void setVpn(String settings) throws GeneralSecurityException, IOException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] body = c.doFinal(settings.getBytes(StandardCharsets.UTF_8));
        prefs.edit().putString(VPN, Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(body, Base64.NO_WRAP)).commit();
    }

    /** null = none, or it can no longer be read */
    String vpn() {
        String[] s = prefs.getString(VPN, "").split(":");
        if (s.length != 2) return null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(s[0], Base64.NO_WRAP)));
            return new String(c.doFinal(Base64.decode(s[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.getKey(ALIAS, null) instanceof SecretKey k) return k;
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return g.generateKey();
    }
}
