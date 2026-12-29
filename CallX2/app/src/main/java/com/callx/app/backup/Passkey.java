package com.callx.app.backup;

import android.app.Activity;
import android.os.Build;
import android.os.CancellationSignal;
import android.util.Base64;
import androidx.core.content.ContextCompat;
import androidx.credentials.*;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;
import java.security.SecureRandom;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A passkey (unlocked by fingerprint) whose PRF output is a stable secret. It syncs with the user's
 * password manager, so it survives a reinstall. The secret wraps the backup key like a recovery key.
 */
final class Passkey {
    interface Done { void ok(String secret); void fail(String why); }

    /** Must be the host that serves /.well-known/assetlinks.json for this app. */
    private static final String RP_ID = android.net.Uri.parse(com.callx.app.utils.Constants.SERVER_URL).getHost();

    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String random() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b64(b);
    }

    static void create(Activity a, Done done) {
        if (Build.VERSION.SDK_INT < 28) { done.fail("Fingerprint restore Android 9 ya upar par hi chalta hai"); return; }
        try {
            String uid = BackupEngine.uid();
            String request = new JSONObject()
                    .put("challenge", random())
                    .put("rp", new JSONObject().put("id", RP_ID).put("name", "CallX"))
                    .put("user", new JSONObject().put("id", b64(uid.getBytes("UTF-8")))
                            .put("name", "CallX backup").put("displayName", "CallX backup"))
                    .put("pubKeyCredParams", new JSONArray()
                            .put(new JSONObject().put("type", "public-key").put("alg", -7))
                            .put(new JSONObject().put("type", "public-key").put("alg", -257)))
                    .put("authenticatorSelection", new JSONObject()
                            .put("residentKey", "required").put("userVerification", "required"))
                    .put("extensions", new JSONObject().put("prf", new JSONObject()))
                    .toString();
            CredentialManager.create(a).createCredentialAsync(a, new CreatePublicKeyCredentialRequest(request),
                    new CancellationSignal(), ContextCompat.getMainExecutor(a),
                    new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
                        @Override public void onResult(CreateCredentialResponse r) { get(a, done); }
                        @Override public void onError(CreateCredentialException e) {
                            done.fail("Passkey nahi bani: " + e.getMessage());
                        }
                    });
        } catch (Exception e) { done.fail("Passkey nahi bani: " + e.getMessage()); }
    }

    static void get(Activity a, Done done) {
        if (Build.VERSION.SDK_INT < 28) { done.fail("Fingerprint restore Android 9 ya upar par hi chalta hai"); return; }
        try {
            String salt = b64("callx-backup-v1".getBytes("UTF-8"));
            String request = new JSONObject()
                    .put("challenge", random()).put("rpId", RP_ID).put("userVerification", "required")
                    .put("extensions", new JSONObject().put("prf",
                            new JSONObject().put("eval", new JSONObject().put("first", salt))))
                    .toString();
            CredentialManager.create(a).getCredentialAsync(a,
                    new GetCredentialRequest.Builder()
                            .addCredentialOption(new GetPublicKeyCredentialOption(request)).build(),
                    new CancellationSignal(), ContextCompat.getMainExecutor(a),
                    new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                        @Override public void onResult(GetCredentialResponse r) {
                            try {
                                String json = ((PublicKeyCredential) r.getCredential()).getAuthenticationResponseJson();
                                byte[] out = Base64.decode(new JSONObject(json)
                                        .getJSONObject("clientExtensionResults").getJSONObject("prf")
                                        .getJSONObject("results").getString("first"), Base64.URL_SAFE);
                                StringBuilder hex = new StringBuilder();
                                for (int i = 0; i < 16; i++) hex.append(String.format("%02X", out[i] & 0xff));
                                done.ok(hex.toString());
                            } catch (Exception e) {
                                done.fail("Is phone ka password manager fingerprint backup support nahi karta");
                            }
                        }
                        @Override public void onError(GetCredentialException e) {
                            done.fail("Fingerprint se nahi khula: " + e.getMessage());
                        }
                    });
        } catch (Exception e) { done.fail("Fingerprint se nahi khula: " + e.getMessage()); }
    }
}
