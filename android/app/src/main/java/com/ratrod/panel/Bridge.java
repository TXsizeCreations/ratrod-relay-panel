package com.ratrod.panel;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.webkit.JavascriptInterface;

/**
 * The surface the web UI sees inside the app: window.RatRodNative.
 * Every method returns a JSON string so the page never has to guess.
 */
public class Bridge {

    private static final String PREFS = "ratrod_ui";

    private final RelayLink link;
    private final Context ctx;

    public Bridge(RelayLink link, Context ctx) {
        this.link = link;
        this.ctx = ctx;
    }

    /**
     * Small key/value store for UI settings (button names). Kept in
     * SharedPreferences so it cannot depend on the WebView allowing
     * localStorage for the file:// origin.
     */
    @JavascriptInterface
    public String storeGet(String key) {
        if (key == null || key.isEmpty()) return "";
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, "");
    }

    @JavascriptInterface
    public void storeSet(String key, String value) {
        if (key == null || key.isEmpty()) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
           .edit()
           .putString(key, value == null ? "" : value)
           .apply();
    }

    @JavascriptInterface
    public String status() {
        return link.statusJson();
    }

    @JavascriptInterface
    public String connect() {
        link.tryOpen();
        return link.statusJson();
    }

    @JavascriptInterface
    public String relay(int ch, int on) {
        if (ch < 1 || ch > 8) return RelayLink.errorJson("channel");
        if (!link.mcuAlive()) return RelayLink.errorJson("no-mcu");
        link.setRelay(ch, on != 0);
        return link.statusJson();
    }

    @JavascriptInterface
    public String allOff() {
        link.allOff();
        return link.statusJson();
    }

    @JavascriptInterface
    public String disconnect() {
        link.close();
        return link.statusJson();
    }

    /**
     * Opens an app on the phone (Spotify, YouTube, Maps). If the app is not
     * installed, or the action fails, opens the web fallback in the browser.
     * Returns {"ok":true} or {"error":"no-app"}.
     */
    @JavascriptInterface
    public String open(String pkg, String uri, String fallbackUrl) {
        try {
            Intent i = null;
            if (uri != null && !uri.isEmpty()) {
                i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
                if (pkg != null && !pkg.isEmpty()) i.setPackage(pkg);
            } else if (pkg != null && !pkg.isEmpty()) {
                i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            }
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return "{\"ok\":true}";
            }
        } catch (Exception ignored) {
        }
        try {
            if (fallbackUrl != null && !fallbackUrl.isEmpty()) {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return "{\"ok\":true}";
            }
        } catch (Exception ignored) {
        }
        return RelayLink.errorJson("no-app");
    }
}
