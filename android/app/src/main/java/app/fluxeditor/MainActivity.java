package app.fluxeditor;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

/**
 * Flux for Android: the full Flux editor (the same HTML/JS as the PC app) inside the app.
 * The PC parts (files, export, voices, links…) are done by {@link Bridge} in Java.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String HOME = "https://" + HOST + "/index.html";
    static final String SITE = "https://flux-editor.netlify.app";

    WebView web;
    Bridge bridge;
    private ValueCallback<Uri[]> chooserCallback;
    private PermissionRequest pendingMic;
    static final int REQ_CHOOSER = 40, REQ_MIC = 50;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (showLastCrash()) return;
        getWindow().getDecorView().setBackgroundColor(Color.rgb(11, 10, 15));
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(11, 10, 15));
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(11, 10, 15));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // keep the editor clear of the status bar, the navigation bar, camera cut-outs and the keyboard
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop(); r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return insets;
        });

        // test builds can be driven from a computer (automatic tests on GitHub)
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) WebView.setWebContentsDebuggingEnabled(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        s.setUserAgentString(s.getUserAgentString() + " FluxApp/" + Version.NAME + " FluxEditor");

        final WebViewAssetLoader assets = new WebViewAssetLoader.Builder().setDomain(HOST)
                .addPathHandler("/", new WebViewAssetLoader.AssetsPathHandler(this)).build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                String path = u.getEncodedPath() == null ? "/" : u.getEncodedPath();
                // files on the phone (your videos, exports, downloads): served with seeking support
                if (path.startsWith("/fs/")) return serveFile(path.substring(4), r.getRequestHeaders());
                // the editor itself lives in assets/www
                return assets.shouldInterceptRequest(u.buildUpon().encodedPath("/www" + path).build());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) {
                    String p = u.getPath() == null ? "/" : u.getPath();
                    if (p.equals("/") || p.equals("/index.html")) return false;
                    // other pages of the Flux website (privacy, terms…) open in the browser
                    u = Uri.parse(SITE + p);
                }
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (chooserCallback != null) chooserCallback.onReceiveValue(null);
                chooserCallback = cb;
                try { startActivityForResult(p.createIntent(), REQ_CHOOSER); return true; }
                catch (Exception e) { chooserCallback = null; return false; }
            }

            @Override
            public void onPermissionRequest(PermissionRequest req) {
                boolean audioOnly = true;
                for (String res : req.getResources()) if (!PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) audioOnly = false;
                if (!audioOnly) { req.deny(); return; }
                // recording a voiceover needs the microphone
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { req.grant(req.getResources()); return; }
                pendingMic = req;
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            }
        });

        bridge = new Bridge(this);
        web.addJavascriptInterface(bridge, "FluxNative");
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        web.loadUrl(HOME);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_MIC && pendingMic != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pendingMic.grant(pendingMic.getResources());
            else pendingMic.deny();
            pendingMic = null;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CHOOSER) {
            if (chooserCallback != null) chooserCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            chooserCallback = null;
            return;
        }
        if (bridge != null) bridge.onActivityResult(req, res, data);
    }

    // back: close a window/menu in the editor first, or leave the editor for the project list
    private void handleBack() {
        if (web == null) { finish(); return; }
        web.evaluateJavascript("(window.fluxBack && window.fluxBack()) ? 'yes' : 'no'", (v) -> {
            if (v == null || !v.contains("yes")) moveTaskToBack(true);
        });
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    @Override
    protected void onPause() {
        // save right away when the app goes to the background
        if (web != null) {
            web.evaluateJavascript("try { window.fluxSaveNow && window.fluxSaveNow(); } catch (e) {}", null);
            web.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() { super.onResume(); if (web != null) web.onResume(); }

    @Override
    protected void onDestroy() { if (bridge != null) bridge.shutdown(); super.onDestroy(); }

    /* ---------------- serving files to the editor (with seeking, so long videos play smoothly) ---------------- */
    private WebResourceResponse serveFile(String enc, Map<String, String> headers) {
        String ref;
        try { ref = URLDecoder.decode(enc.replace("+", "%2B"), "UTF-8"); } catch (Exception e) { return notFound(); }
        int q = ref.indexOf('?');
        if (q >= 0 && !ref.startsWith("content://")) ref = ref.substring(0, q);
        try {
            long size;
            InputStream in;
            String mime;
            if (ref.startsWith("content://")) {
                Uri uri = Uri.parse(ref);
                AssetFileDescriptor fd = getContentResolver().openAssetFileDescriptor(uri, "r");
                if (fd == null) return notFound();
                size = fd.getLength();
                if (size < 0) size = fd.getParcelFileDescriptor().getStatSize();
                in = fd.createInputStream();
                mime = getContentResolver().getType(uri);
            } else {
                File f = new File(ref);
                if (!bridge.allowed(f) || !f.isFile()) return notFound();
                size = f.length();
                in = new FileInputStream(f);
                mime = null;
            }
            if (mime == null) mime = mimeOf(ref);
            Map<String, String> out = new HashMap<>();
            out.put("Accept-Ranges", "bytes");
            out.put("Access-Control-Allow-Origin", "*");
            out.put("Cache-Control", "no-cache");
            String range = headers == null ? null : headers.get("Range");
            if (range == null && headers != null) range = headers.get("range");
            if (range != null && range.startsWith("bytes=") && size > 0) {
                String[] p = range.substring(6).split(",")[0].trim().split("-", -1);
                long a, b;
                if (p[0].isEmpty()) { long n = Long.parseLong(p[1]); a = Math.max(0, size - n); b = size - 1; }
                else { a = Long.parseLong(p[0]); b = p.length > 1 && !p[1].isEmpty() ? Math.min(size - 1, Long.parseLong(p[1])) : size - 1; }
                if (a >= size) { in.close(); out.put("Content-Range", "bytes */" + size); return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable", out, null); }
                long skipped = 0;
                while (skipped < a) { long k = in.skip(a - skipped); if (k <= 0) break; skipped += k; }
                long len = b - a + 1;
                out.put("Content-Range", "bytes " + a + "-" + b + "/" + size);
                out.put("Content-Length", String.valueOf(len));
                return new WebResourceResponse(mime, null, 206, "Partial Content", out, new Limited(in, len));
            }
            if (size >= 0) out.put("Content-Length", String.valueOf(size));
            return new WebResourceResponse(mime, null, 200, "OK", out, in);
        } catch (Exception e) {
            return notFound();
        }
    }

    private static WebResourceResponse notFound() {
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new java.io.ByteArrayInputStream(new byte[0]));
    }

    static String mimeOf(String name) {
        String n = name.toLowerCase();
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "mov": return "video/quicktime";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "mp3": return "audio/mpeg";
            case "m4a": case "aac": return "audio/mp4";
            case "wav": return "audio/wav";
            case "ogg": case "opus": return "audio/ogg";
            case "flac": return "audio/flac";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "woff2": return "font/woff2";
            case "json": return "application/json";
            case "f32": case "pcm": return "application/octet-stream";
        }
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return m != null ? m : "application/octet-stream";
    }

    /** a stream that ends after n bytes (for range answers) */
    static class Limited extends FilterInputStream {
        long left;
        Limited(InputStream in, long n) { super(in); left = n; }
        @Override public int read() throws IOException { if (left <= 0) return -1; int c = super.read(); if (c >= 0) left--; return c; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }
    @SuppressWarnings("unused") private static void noop(View v) { }

    /** if Flux crashed last time, show why (and let it be copied) before starting again */
    private boolean showLastCrash() {
        java.io.File f = FluxApp.crashFile(this);
        if (!f.exists()) return false;
        String text;
        try { text = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8); } catch (Throwable e) { text = String.valueOf(e); }
        f.delete();
        final String report = text;
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(report);
        tv.setTextIsSelectable(true);
        tv.setTextSize(11);
        tv.setPadding(40, 20, 40, 20);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new android.app.AlertDialog.Builder(this)
            .setTitle("Flux closed last time")
            .setMessage("Please send this to flux.editing.app@gmail.com so it gets fixed:")
            .setView(sv)
            .setCancelable(false)
            .setNeutralButton("Copy", (d, w) -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Flux crash", report));
                recreate();
            })
            .setPositiveButton("Open Flux", (d, w) -> recreate())
            .show();
        return true;
    }
}
