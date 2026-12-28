package com.hootywhooo86.bitmail;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.api.Scope;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Gmail access through Google's sign-in on the phone. bitmail only ever receives a short-lived
 * access token; the password stays with Google. Also saves attachments, which web views can't do.
 */
@CapacitorPlugin(name = "GoogleMail")
public class GoogleMail extends Plugin {

    private static final Scope[] SCOPES = {
        new Scope("https://www.googleapis.com/auth/gmail.modify"),
        new Scope("https://www.googleapis.com/auth/gmail.send")
    };
    private ActivityResultLauncher<IntentSenderRequest> consent;
    private PluginCall waiting;

    @Override
    public void load() {
        consent = getBridge().registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), this::onConsent);
        link(getActivity().getIntent());
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        link(intent);
    }

    /** bitmail://connect links go to the app, kept until it's ready to listen. */
    private void link(Intent intent) {
        Uri u = intent == null ? null : intent.getData();
        if (u == null || !"bitmail".equals(u.getScheme())) return;
        JSObject o = new JSObject();
        o.put("url", u.toString());
        notifyListeners("link", o, true);
        intent.setData(null);
    }

    /** Opens a web page in the phone's browser. */
    @PluginMethod
    public void openUrl(PluginCall call) {
        Uri u = Uri.parse(call.getString("url", ""));
        if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) { call.reject("Not a web address"); return; }
        try {
            getContext().startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            call.resolve();
        } catch (Exception e) {
            call.reject("No browser found");
        }
    }

    /** interactive=false never shows a screen: it only succeeds if access was already granted. */
    @PluginMethod
    public void signIn(PluginCall call) {
        boolean interactive = call.getBoolean("interactive", true);
        AuthorizationRequest req = AuthorizationRequest.builder().setRequestedScopes(Arrays.asList(SCOPES)).build();
        Identity.getAuthorizationClient(getActivity()).authorize(req)
            .addOnSuccessListener(result -> {
                if (!result.hasResolution()) { finish(call, result); return; }
                if (!interactive || result.getPendingIntent() == null) { call.reject("Sign in to continue", "NEEDS_SIGN_IN"); return; }
                waiting = call;
                consent.launch(new IntentSenderRequest.Builder(result.getPendingIntent().getIntentSender()).build());
            })
            .addOnFailureListener(e -> fail(call, e));
    }

    private void onConsent(ActivityResult r) {
        PluginCall call = waiting;
        waiting = null;
        if (call == null) return;
        if (r.getResultCode() != Activity.RESULT_OK && r.getData() == null) { call.reject("Sign-in closed", "CANCELLED"); return; }
        try {
            finish(call, Identity.getAuthorizationClient(getActivity()).getAuthorizationResultFromIntent(r.getData()));
        } catch (Exception e) {
            fail(call, e);
        }
    }

    private void finish(PluginCall call, AuthorizationResult result) {
        if (result.getAccessToken() == null) { call.reject("Google didn't return access to Gmail", "NO_TOKEN"); return; }
        JSObject o = new JSObject();
        o.put("token", result.getAccessToken());
        call.resolve(o);
    }

    private void fail(PluginCall call, Exception e) {
        int code = e instanceof ApiException ? ((ApiException) e).getStatusCode() : -1;
        if (code == CommonStatusCodes.CANCELED) call.reject("Sign-in closed", "CANCELLED");
        else if (code == CommonStatusCodes.DEVELOPER_ERROR) call.reject("Google doesn't know this app yet. Finish the setup steps.", "NOT_REGISTERED");
        else if (code == CommonStatusCodes.NETWORK_ERROR) call.reject("No internet connection", "NETWORK");
        else call.reject("Google sign-in failed (" + code + "): " + e.getMessage(), "FAILED");
    }

    /** Forgets a token Gmail no longer accepts, so the next signIn fetches a fresh one. */
    @PluginMethod
    public void clearToken(PluginCall call) {
        String token = call.getString("token", "");
        new Thread(() -> {
            try { GoogleAuthUtil.clearToken(getContext(), token); } catch (Exception ignored) {}
            call.resolve();
        }).start();
    }

    /** Saves an attachment to Downloads and opens it. */
    @PluginMethod
    public void saveFile(PluginCall call) {
        String name = call.getString("name", "attachment").replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        String mime = call.getString("mime", "application/octet-stream");
        new Thread(() -> {
            try {
                byte[] data = Base64.decode(call.getString("data", ""), Base64.DEFAULT);
                Uri uri;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    v.put(MediaStore.Downloads.MIME_TYPE, mime);
                    uri = getContext().getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    try (OutputStream os = getContext().getContentResolver().openOutputStream(uri)) { os.write(data); }
                } else {
                    File f = new File(getContext().getCacheDir(), name);
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
                    uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", f);
                }
                Intent open = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                try { getContext().startActivity(open); } catch (Exception ignored) {} // nothing installed that opens it; it's still saved
                call.resolve();
            } catch (Exception e) {
                call.reject("Couldn't save the file: " + e.getMessage());
            }
        }).start();
    }
}
