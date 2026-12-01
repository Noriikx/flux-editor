package app.fluxeditor;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Everything the editor asks the phone to do. Quick things answer straight away; slow things run in the
 * background and answer later through window.__fluxCb(id, error, result) (progress: window.__fluxProg).
 */
public class Bridge {
    private final MainActivity act;
    private final File files, cache;
    private final ExecutorService work = Executors.newFixedThreadPool(3);
    private final ExecutorService heavy = Executors.newSingleThreadExecutor();
    private final Map<Integer, Pending> pending = new HashMap<>();
    private int nextReq = 1000;
    private Exporter exporter;
    private Speech speech;

    interface Job { Object go() throws Exception; }
    interface Pending { void done(int res, Intent data); }

    Bridge(MainActivity a) {
        act = a;
        files = a.getFilesDir();
        cache = a.getCacheDir();
    }

    void shutdown() { work.shutdownNow(); heavy.shutdownNow(); if (speech != null) speech.close(); }

    /** only Flux's own folders can be read or written by path (your videos are reached through what you picked) */
    boolean allowed(File f) {
        try {
            String p = f.getCanonicalPath();
            File ext = act.getExternalFilesDir(null);
            return p.startsWith(files.getCanonicalPath()) || p.startsWith(cache.getCanonicalPath())
                    || (ext != null && p.startsWith(ext.getCanonicalPath()));
        } catch (Exception e) { return false; }
    }
    private File safe(String path) throws Exception {
        File f = new File(path);
        if (!allowed(f)) throw new SecurityException("Not allowed: " + path);
        return f;
    }

    /* ---------------- answering ---------------- */
    private void answer(String cb, String err, Object val) {
        String v = val == null ? "null" : (val instanceof JSONObject || val instanceof JSONArray) ? val.toString() : JSONObject.quote(String.valueOf(val));
        if (val instanceof Boolean || val instanceof Number) v = String.valueOf(val);
        act.js("window.__fluxCb && __fluxCb(" + JSONObject.quote(cb) + ", " + (err == null ? "null" : JSONObject.quote(err)) + ", " + v + ")");
    }
    private void run(ExecutorService ex, String cb, Job job) {
        ex.execute(() -> {
            try { answer(cb, null, job.go()); }
            catch (Throwable t) {
                String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                answer(cb, m, null);
            }
        });
    }
    Progress prog(String cb) {
        final long[] last = {0};
        return (stage, v) -> {
            long now = System.currentTimeMillis();
            if (now - last[0] < 200 && v < 1) return;
            last[0] = now;
            act.js("window.__fluxProg && __fluxProg(" + JSONObject.quote(cb) + ", " + JSONObject.quote(stage) + ", " + (Double.isNaN(v) ? "null" : String.valueOf(v)) + ")");
        };
    }
    interface Progress extends LinkTools.Progress { }

    void onActivityResult(int req, int res, Intent data) {
        Pending p = pending.remove(req);
        if (p != null) p.done(res, data);
    }
    private int startForResult(Intent i, Pending p) {
        final int req = nextReq++;
        pending.put(req, p);
        act.runOnUiThread(() -> {
            try { act.startActivityForResult(i, req); }
            catch (Exception e) { Pending q = pending.remove(req); if (q != null) q.done(Activity.RESULT_CANCELED, null); }
        });
        return req;
    }

    /* ---------------- app ---------------- */
    @JavascriptInterface public String version() { return Version.NAME; }
    @JavascriptInterface public String dataDir() { return files.getAbsolutePath(); }
    @JavascriptInterface public String cacheDir() { return cache.getAbsolutePath(); }
    @JavascriptInterface public void keepAwake(boolean on) {
        act.runOnUiThread(() -> {
            if (on) act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }
    @JavascriptInterface public void openUrl(String url) {
        act.runOnUiThread(() -> { try { act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { } });
    }
    @JavascriptInterface public void toast(String text) { act.runOnUiThread(() -> Toast.makeText(act, text, Toast.LENGTH_SHORT).show()); }

    /* ---------------- files (Flux's own folders) ---------------- */
    @JavascriptInterface public String fsRead(String path) {
        try { return new String(readAll(new FileInputStream(safe(path))), StandardCharsets.UTF_8); } catch (Exception e) { return null; }
    }
    @JavascriptInterface public boolean fsWrite(String path, String text) {
        try {
            File f = safe(path);
            f.getParentFile().mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(text.getBytes(StandardCharsets.UTF_8)); o.getFD().sync(); }
            if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) return false; } // write-then-rename: a crash never leaves half a file
            return true;
        } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean fsWriteB64(String path, String b64, boolean append) {
        try {
            File f = safe(path);
            f.getParentFile().mkdirs();
            try (FileOutputStream o = new FileOutputStream(f, append)) { o.write(Base64.decode(b64, Base64.DEFAULT)); }
            return true;
        } catch (Exception e) { return false; }
    }
    @JavascriptInterface public String fsList(String path) {
        JSONArray out = new JSONArray();
        try {
            File[] list = safe(path).listFiles();
            if (list != null) for (File f : list) out.put(new JSONObject().put("name", f.getName()).put("dir", f.isDirectory()).put("size", f.length()).put("mtime", f.lastModified()));
        } catch (Exception ignored) { }
        return out.toString();
    }
    @JavascriptInterface public boolean fsExists(String path) {
        if (path == null) return false;
        if (path.startsWith("content://")) {
            try (InputStream in = act.getContentResolver().openInputStream(Uri.parse(path))) { return in != null; } catch (Exception e) { return false; }
        }
        try { return safe(path).exists(); } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean fsDelete(String path) { try { File f = safe(path); return !f.exists() || f.delete(); } catch (Exception e) { return false; } }
    @JavascriptInterface public boolean fsMove(String a, String b) {
        try { File x = safe(a), y = safe(b); y.getParentFile().mkdirs(); return x.renameTo(y); } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean fsMkdir(String path) { try { File f = safe(path); return f.isDirectory() || f.mkdirs(); } catch (Exception e) { return false; } }
    @JavascriptInterface public String fsInfo(String path) {
        try {
            if (path.startsWith("content://")) { JSONObject o = uriInfo(Uri.parse(path)); return o.toString(); }
            File f = safe(path);
            return new JSONObject().put("name", f.getName()).put("size", f.length()).put("mtime", f.lastModified()).put("exists", f.exists()).toString();
        } catch (Exception e) { return null; }
    }

    static byte[] readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16]; int n;
            while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }
    private JSONObject uriInfo(Uri u) throws Exception {
        String name = null; long size = -1;
        try (Cursor c = act.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        }
        if (name == null) name = u.getLastPathSegment();
        return new JSONObject().put("name", name).put("size", size).put("exists", true).put("mime", act.getContentResolver().getType(u));
    }

    /* ---------------- picking your videos, photos and music ---------------- */
    /** Opens the phone's picker. Your files stay where they are: Flux remembers its permission to read them. */
    @JavascriptInterface public void pickMedia(String cb, boolean multiple, String kinds) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        String k = kinds == null ? "" : kinds;
        String[] types = k.equals("audio") ? new String[]{"audio/*"} : k.equals("image") ? new String[]{"image/*"} : k.equals("video") ? new String[]{"video/*"}
                : new String[]{"video/*", "audio/*", "image/*"};
        i.putExtra(Intent.EXTRA_MIME_TYPES, types);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startForResult(i, (res, data) -> work.execute(() -> {
            JSONArray out = new JSONArray();
            try {
                if (res == Activity.RESULT_OK && data != null) {
                    java.util.List<Uri> uris = new java.util.ArrayList<>();
                    if (data.getClipData() != null) for (int n = 0; n < data.getClipData().getItemCount(); n++) uris.add(data.getClipData().getItemAt(n).getUri());
                    else if (data.getData() != null) uris.add(data.getData());
                    for (Uri u : uris) {
                        try { act.getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
                        JSONObject info = uriInfo(u);
                        out.put(new JSONObject().put("path", u.toString()).put("name", info.optString("name", "file")).put("size", info.optLong("size", 0)).put("mime", info.optString("mime", "")));
                    }
                }
                answer(cb, null, out);
            } catch (Exception e) { answer(cb, e.getMessage(), null); }
        }));
    }

    /** Opens a document (a .flux project file) and gives back its text. */
    @JavascriptInterface public void pickText(String cb) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startForResult(i, (res, data) -> work.execute(() -> {
            try {
                if (res != Activity.RESULT_OK || data == null || data.getData() == null) { answer(cb, null, null); return; }
                Uri u = data.getData();
                String text = new String(readAll(act.getContentResolver().openInputStream(u)), StandardCharsets.UTF_8);
                answer(cb, null, new JSONObject().put("path", u.toString()).put("text", text));
            } catch (Exception e) { answer(cb, e.getMessage(), null); }
        }));
    }

    /** "Save as": you pick where (Downloads, Drive…). The text or the file is written there. */
    @JavascriptInterface public void saveDocument(String cb, String name, String mime, String text, String srcPath) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_TITLE, name);
        startForResult(i, (res, data) -> work.execute(() -> {
            try {
                if (res != Activity.RESULT_OK || data == null || data.getData() == null) { answer(cb, null, null); return; }
                Uri u = data.getData();
                try (OutputStream o = act.getContentResolver().openOutputStream(u, "wt")) {
                    if (srcPath != null && !srcPath.isEmpty()) { try (InputStream in = openAny(srcPath)) { copy(in, o); } }
                    else o.write(text.getBytes(StandardCharsets.UTF_8));
                }
                answer(cb, null, u.toString());
            } catch (Exception e) { answer(cb, e.getMessage(), null); }
        }));
    }

    InputStream openAny(String path) throws Exception {
        if (path.startsWith("content://")) return act.getContentResolver().openInputStream(Uri.parse(path));
        return new FileInputStream(safe(path));
    }
    static void copy(InputStream in, OutputStream o) throws Exception {
        byte[] buf = new byte[1 << 16]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
    }

    /** Puts a finished video or picture into the phone's gallery (Movies/Flux or Pictures/Flux). */
    @JavascriptInterface public void saveToGallery(String cb, String srcPath, String name, String mime) {
        run(work, cb, () -> galleryCopy(safe(srcPath), name, mime).toString());
    }
    @JavascriptInterface public void saveB64ToGallery(String cb, String b64, String name, String mime) {
        run(work, cb, () -> {
            File tmp = new File(cache, "gallery-" + System.nanoTime());
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(Base64.decode(b64, Base64.DEFAULT)); }
            try { return galleryCopy(tmp, name, mime).toString(); } finally { tmp.delete(); }
        });
    }
    Uri galleryCopy(File f, String name, String mime) throws Exception {
        boolean img = mime != null && mime.startsWith("image/");
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, (img ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_MOVIES) + "/Flux");
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri col = img ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            Uri u = act.getContentResolver().insert(col, cv);
            if (u == null) throw new Exception("The gallery didn’t accept the file.");
            try (OutputStream o = act.getContentResolver().openOutputStream(u); InputStream in = new FileInputStream(f)) { copy(in, o); }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            act.getContentResolver().update(u, done, null, null);
            return u;
        }
        // Android 8 and 9: Flux keeps the file in its own folder on the phone and shows it in the gallery
        File dir = new File(act.getExternalFilesDir(img ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_MOVIES), "Flux");
        dir.mkdirs();
        File out = new File(dir, name);
        try (InputStream in = new FileInputStream(f); OutputStream o = new FileOutputStream(out)) { copy(in, o); }
        android.media.MediaScannerConnection.scanFile(act, new String[]{out.getAbsolutePath()}, new String[]{mime}, null);
        return Uri.fromFile(out);
    }

    /** Opens the phone's share menu (TikTok, YouTube, WhatsApp…). */
    @JavascriptInterface public void share(String path, String mime) {
        act.runOnUiThread(() -> {
            try {
                Uri u;
                if (path.startsWith("content://")) u = Uri.parse(path);
                else u = FileProvider.getUriForFile(act, act.getPackageName() + ".files", safe(path));
                Intent i = new Intent(Intent.ACTION_SEND).setType(mime == null || mime.isEmpty() ? "video/mp4" : mime)
                        .putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                act.startActivity(Intent.createChooser(i, "Share"));
            } catch (Exception e) { Toast.makeText(act, "Couldn’t share it", Toast.LENGTH_SHORT).show(); }
        });
    }
    /** Opens a video Flux saved, in the phone's video player. */
    @JavascriptInterface public void view(String path, String mime) {
        act.runOnUiThread(() -> {
            try {
                Uri u = path.startsWith("content://") || path.startsWith("file://") ? Uri.parse(path) : FileProvider.getUriForFile(act, act.getPackageName() + ".files", safe(path));
                act.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(u, mime == null || mime.isEmpty() ? "video/mp4" : mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (Exception e) { Toast.makeText(act, "Open it from your gallery (Movies › Flux)", Toast.LENGTH_LONG).show(); }
        });
    }

    /* ---------------- internet (for music, fonts, AI and the Flux account) ---------------- */
    @JavascriptInterface public void http(String cb, String method, String url, String headersJson, String body) {
        run(work, cb, () -> {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method == null || method.isEmpty() ? "GET" : method);
            c.setConnectTimeout(20000); c.setReadTimeout(120000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Flux video editor");
            if (headersJson != null && !headersJson.isEmpty()) {
                JSONObject h = new JSONObject(headersJson);
                for (Iterator<String> it = h.keys(); it.hasNext(); ) { String k = it.next(); c.setRequestProperty(k, h.getString(k)); }
            }
            if (body != null && !body.isEmpty()) { c.setDoOutput(true); try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); } }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
            return new JSONObject().put("status", code).put("text", text).put("type", c.getContentType() == null ? "" : c.getContentType());
        });
    }
    /** Downloads a file into Flux's folders (music, fonts). */
    @JavascriptInterface public void download(String cb, String url, String dest, String headersJson) {
        run(work, cb, () -> {
            File out = safe(dest);
            out.getParentFile().mkdirs();
            if (out.exists() && out.length() > 1000) return out.getAbsolutePath();
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000); c.setReadTimeout(120000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36");
            if (headersJson != null && !headersJson.isEmpty()) {
                JSONObject h = new JSONObject(headersJson);
                for (Iterator<String> it = h.keys(); it.hasNext(); ) { String k = it.next(); c.setRequestProperty(k, h.getString(k)); }
            }
            int code = c.getResponseCode();
            if (code >= 400) throw new Exception("HTTP " + code);
            long total = c.getContentLengthLong(), got = 0;
            Progress p = prog(cb);
            File tmp = new File(out.getPath() + ".part");
            try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16]; int n;
                while ((n = in.read(buf)) > 0) { o.write(buf, 0, n); got += n; if (total > 0) p.on("download", (double) got / total); }
            }
            if (total > 0 && got < total) { tmp.delete(); throw new Exception("The download was cut off. Try again."); }
            if (!tmp.renameTo(out)) throw new Exception("Couldn’t save the download");
            return out.getAbsolutePath();
        });
    }

    /* ---------------- export: Flux renders every frame; this puts the picture and the sound into an MP4 ---------------- */
    @JavascriptInterface public boolean muxBegin() {
        try { if (exporter != null) exporter.cancel(); exporter = new Exporter(new File(cache, "export")); return true; } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean muxVideo(String b64) { try { exporter.video(Base64.decode(b64, Base64.DEFAULT)); return true; } catch (Exception e) { return false; } }
    @JavascriptInterface public boolean muxAudio(String b64) { try { exporter.audio(Base64.decode(b64, Base64.DEFAULT)); return true; } catch (Exception e) { return false; } }
    @JavascriptInterface public void muxCancel() { if (exporter != null) exporter.cancel(); exporter = null; }
    /** finishes the MP4 and saves it to the gallery; answers { ok, path, uri, name } */
    @JavascriptInterface public void muxFinish(String cb, String json) {
        final Exporter ex = exporter;
        run(heavy, cb, () -> {
            if (ex == null) throw new Exception("No export in progress");
            JSONObject o = new JSONObject(json);
            final Progress pr = prog(cb);
            String name = o.optString("name", "Flux video.mp4");
            File out = new File(new File(cache, "exports"), name);
            out.getParentFile().mkdirs();
            ex.finish(out, o.getInt("w"), o.getInt("h"), o.getDouble("fps"), o.getDouble("duration"), o.optString("quality", "standard"), (st, v) -> pr.on(st, v));
            if (exporter == ex) exporter = null;
            Uri u = galleryCopy(out, name, "video/mp4");
            return new JSONObject().put("ok", true).put("path", out.getAbsolutePath()).put("uri", u.toString()).put("name", name);
        });
    }

    /* ---------------- export: video frames in order (decoded by the editor) ---------------- */
    private final Map<Integer, Demux> demuxers = new HashMap<>();
    private int nextDemux = 1;
    @JavascriptInterface public String demuxOpen(String path, double start) {
        try {
            Object[] r = Demux.open(act, path, start);
            int id;
            synchronized (demuxers) { id = nextDemux++; demuxers.put(id, (Demux) r[0]); }
            return ((JSONObject) r[1]).put("id", id).toString();
        } catch (Exception e) { return null; }
    }
    @JavascriptInterface public String demuxRead(int id, int maxBytes) {
        Demux d; synchronized (demuxers) { d = demuxers.get(id); }
        if (d == null) return "[]";
        try { return d.read(Math.max(65536, maxBytes)); } catch (Exception e) { return "[]"; }
    }
    @JavascriptInterface public void demuxClose(int id) {
        Demux d; synchronized (demuxers) { d = demuxers.remove(id); }
        if (d != null) d.close();
    }

    /* ---------------- sound ---------------- */
    /** part of a file's sound as raw float samples in a temp file (rate/channels as asked, speed with the pitch kept) */
    @JavascriptInterface public void audioExtract(String cb, String path, double start, double dur, double speed, int rate, int channels) {
        run(work, cb, () -> {
            File out = new File(new File(cache, "pcm"), "a" + System.nanoTime() + ".f32");
            out.getParentFile().mkdirs();
            long n = AudioTools.extract(act, path, start, dur, speed, rate, channels, out);
            return n <= 0 ? null : out.getAbsolutePath();
        });
    }
    /** how loud the sound is, 40 times a second (for waveforms) */
    @JavascriptInterface public void peaks(String cb, String path) { run(work, cb, () -> AudioTools.peaks(act, path)); }
    /** the song's own info (artist, album…) for the copyright check */
    @JavascriptInterface public void mediaTags(String cb, String path) {
        run(work, cb, () -> {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                if (path.startsWith("content://")) r.setDataSource(act, Uri.parse(path)); else r.setDataSource(safe(path).getAbsolutePath());
                JSONObject o = new JSONObject();
                int[] keys = {MediaMetadataRetriever.METADATA_KEY_TITLE, MediaMetadataRetriever.METADATA_KEY_ARTIST, MediaMetadataRetriever.METADATA_KEY_ALBUM,
                        MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST, MediaMetadataRetriever.METADATA_KEY_AUTHOR, MediaMetadataRetriever.METADATA_KEY_COMPOSER,
                        MediaMetadataRetriever.METADATA_KEY_GENRE, MediaMetadataRetriever.METADATA_KEY_YEAR, MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
                        MediaMetadataRetriever.METADATA_KEY_WRITER, MediaMetadataRetriever.METADATA_KEY_DATE};
                String[] names = {"title", "artist", "album", "album_artist", "author", "composer", "genre", "date", "track", "writer", "creation_date"};
                for (int k = 0; k < keys.length; k++) { String v = r.extractMetadata(keys[k]); if (v != null && !v.trim().isEmpty()) o.put(names[k], v.trim()); }
                return o;
            } finally { try { r.release(); } catch (Exception ignored) { } }
        });
    }

    /* ---------------- timeline pictures ---------------- */
    @JavascriptInterface public void strip(String cb, String path, double duration, int count) {
        run(work, cb, () -> Strips.sheet(act, path, 0, duration, Math.max(4, Math.min(600, count)), new File(cache, "strips")));
    }
    @JavascriptInterface public void stripRange(String cb, String path, double start, double len, double iv) {
        run(work, cb, () -> Strips.sheet(act, path, start, len, Math.max(1, Math.min(200, (int) Math.round(len / iv))), new File(cache, "strips")));
    }

    /* ---------------- text to speech (the phone's own voices) ---------------- */
    @JavascriptInterface public void ttsVoices(String cb) { run(work, cb, () -> speech().voices()); }
    @JavascriptInterface public void ttsSpeak(String cb, String text, String voice, double rate, String outPath) {
        run(work, cb, () -> speech().speak(text, voice, (float) rate, safe(outPath)));
    }
    private synchronized Speech speech() throws Exception { if (speech == null) speech = new Speech(act); speech.ready(); return speech; }

    /* ---------------- YouTube / Twitch links (Viral Shorts) ---------------- */
    @JavascriptInterface public void linkInfo(String cb, String url) { LinkTools.cancel = false; run(work, cb, () -> LinkTools.info(url, prog(cb))); }
    @JavascriptInterface public void linkSound(String cb, String url, String dir) {
        LinkTools.cancel = false;
        run(work, cb, () -> LinkTools.sound(url, safe(dir), prog(cb)).getAbsolutePath());
    }
    @JavascriptInterface public void linkCut(String cb, String url, double s, double e, String dir) {
        LinkTools.cancel = false;
        run(work, cb, () -> { JSONObject r = LinkTools.cut(url, s, e, safe(dir), prog(cb)); r.put("path", new File(safe(dir), r.getString("path")).getAbsolutePath()); return r; });
    }
    @JavascriptInterface public void linkCancel() { LinkTools.cancel = true; }
}
