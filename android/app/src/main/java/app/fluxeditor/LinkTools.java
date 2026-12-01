package app.fluxeditor;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.SubtitlesStream;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * YouTube and Twitch links on the phone. Nothing is downloaded to find the moments (Flux reads the captions);
 * then only the seconds of each Short are downloaded. Twitch streams have no captions, so for those only the
 * sound is downloaded (at low quality) so Flux can listen to it.
 */
final class LinkTools {
    interface Progress { void on(String stage, double value); }

    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";
    private static final String TWITCH_CLIENT = "kimne78kx3ncx6brgo4mv6wki5h1ko";
    private static boolean npReady = false;
    static volatile boolean cancel = false;

    private LinkTools() { }

    /* ---------------- small HTTP helpers ---------------- */
    static byte[] fetch(String url, String method, Map<String, String> headers, byte[] body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000); c.setReadTimeout(30000);
        c.setRequestMethod(method == null ? "GET" : method);
        c.setRequestProperty("User-Agent", UA);
        if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        if (body != null) { c.setDoOutput(true); try (OutputStream o = c.getOutputStream()) { o.write(body); } }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) { if (cancel) throw new IOException("cancelled"); out.write(b, 0, n); } in.close(); }
        if (code >= 400) throw new IOException("HTTP " + code);
        return out.toByteArray();
    }
    static String text(String url) throws IOException { return new String(fetch(url, "GET", null, null), "UTF-8"); }

    /** NewPipe (the open-source YouTube reader) needs a way to make web requests. */
    private static final class NpDownloader extends Downloader {
        @Override
        public Response execute(Request r) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(r.url()).openConnection();
            c.setConnectTimeout(20000); c.setReadTimeout(30000);
            c.setRequestMethod(r.httpMethod());
            c.setRequestProperty("User-Agent", UA);
            for (Map.Entry<String, List<String>> h : r.headers().entrySet())
                for (String v : h.getValue()) c.addRequestProperty(h.getKey(), v);
            byte[] data = r.dataToSend();
            if (data != null) { c.setDoOutput(true); try (OutputStream o = c.getOutputStream()) { o.write(data); } }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = "";
            if (in != null) { ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[1 << 15]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); in.close(); body = o.toString("UTF-8"); }
            Map<String, List<String>> hs = new HashMap<>();
            for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) if (h.getKey() != null) hs.put(h.getKey(), h.getValue());
            return new Response(code, c.getResponseMessage(), hs, body, c.getURL().toString());
        }
    }
    private static synchronized void np() { if (!npReady) { NewPipe.init(new NpDownloader()); npReady = true; } }

    static boolean isYouTube(String u) { return u.matches("(?i)^https?://([a-z0-9-]+\\.)?(youtube\\.com|youtu\\.be)/.*"); }
    static boolean isTwitch(String u) { return u.matches("(?i)^https?://([a-z0-9-]+\\.)?twitch\\.tv/.*"); }

    /* ---------------- reading a link ---------------- */
    static JSONObject info(String url, Progress p) throws Exception {
        if (isYouTube(url)) return ytInfo(url, p);
        if (isTwitch(url)) return twInfo(url, p);
        throw new Exception("Paste a YouTube or Twitch link.");
    }

    private static JSONObject ytInfo(String url, Progress p) throws Exception {
        np();
        p.on("Reading the video", 0.1);
        StreamInfo s = StreamInfo.getInfo(url);
        JSONObject o = new JSONObject();
        o.put("site", "yt"); o.put("id", s.getId()); o.put("url", url);
        o.put("name", s.getName()); o.put("duration", s.getDuration()); o.put("channel", s.getUploaderName());
        o.put("live", s.getStreamType() != null && s.getStreamType().name().contains("LIVE"));
        // captions: the creator's own ones first, then YouTube's automatic ones
        SubtitlesStream pick = null;
        for (SubtitlesStream st : s.getSubtitles()) { if (!st.isAutoGenerated()) { pick = st; break; } }
        if (pick == null) for (SubtitlesStream st : s.getSubtitles()) { pick = st; break; }
        if (pick != null) {
            p.on("Reading the captions", 0.5);
            try {
                String cu = pick.getContent();
                cu = cu.replaceAll("([?&])fmt=[^&]*", "$1fmt=json3");
                if (!cu.contains("fmt=")) cu += (cu.contains("?") ? "&" : "?") + "fmt=json3";
                JSONArray words = json3Words(text(cu));
                if (words.length() > 20) o.put("words", words);
            } catch (Exception ignored) { }
        }
        return o;
    }

    static JSONArray json3Words(String body) throws Exception {
        JSONObject d = new JSONObject(body);
        JSONArray evs = d.optJSONArray("events"), out = new JSONArray();
        if (evs == null) return out;
        for (int i = 0; i < evs.length(); i++) {
            JSONObject ev = evs.getJSONObject(i);
            JSONArray segs = ev.optJSONArray("segs");
            if (segs == null) continue;
            double t0 = ev.optLong("tStartMs") / 1000.0, end = t0 + ev.optLong("dDurationMs") / 1000.0;
            List<JSONObject> list = new ArrayList<>();
            for (int k = 0; k < segs.length(); k++) { JSONObject sg = segs.getJSONObject(k); String u = sg.optString("utf8"); if (!u.trim().isEmpty()) list.add(sg); }
            for (int k = 0; k < list.size(); k++) {
                JSONObject sg = list.get(k);
                double s = t0 + sg.optLong("tOffsetMs") / 1000.0;
                double e = k + 1 < list.size() ? t0 + list.get(k + 1).optLong("tOffsetMs") / 1000.0 : Math.min(end, s + 0.8);
                for (String w : sg.optString("utf8").trim().split("\\s+")) {
                    if (w.isEmpty() || w.matches("^\\[.*\\]$")) continue;
                    JSONArray a = new JSONArray(); a.put(w); a.put(s); a.put(Math.max(s + 0.12, e)); out.put(a);
                }
            }
        }
        return out;
    }

    /* ---------------- Twitch past streams (VODs) ---------------- */
    private static String twVodId(String url) throws Exception {
        Matcher m = Pattern.compile("twitch\\.tv/(?:[^/]+/)?videos?/(\\d+)").matcher(url);
        if (m.find()) return m.group(1);
        throw new Exception("Paste a link to a past Twitch stream (twitch.tv/videos/…). Live streams and clips aren’t supported yet.");
    }
    private static String twMaster(String id) throws Exception {
        String q = "{\"operationName\":\"PlaybackAccessToken_Template\",\"query\":\"query PlaybackAccessToken_Template($login: String!, $isLive: Boolean!, $vodID: ID!, $isVod: Boolean!, $playerType: String!) {  streamPlaybackAccessToken(channelName: $login, params: {platform: \\\"web\\\", playerBackend: \\\"mediaplayer\\\", playerType: $playerType}) @include(if: $isLive) {    value    signature   authorization { isForbidden forbiddenReasonCode }   __typename  }  videoPlaybackAccessToken(id: $vodID, params: {platform: \\\"web\\\", playerBackend: \\\"mediaplayer\\\", playerType: $playerType}) @include(if: $isVod) {    value    signature   __typename  }}\",\"variables\":{\"isLive\":false,\"login\":\"\",\"isVod\":true,\"vodID\":\"" + id + "\",\"playerType\":\"embed\"}}";
        Map<String, String> h = new HashMap<>(); h.put("Client-ID", TWITCH_CLIENT); h.put("Content-Type", "text/plain;charset=UTF-8");
        JSONObject r = new JSONObject(new String(fetch("https://gql.twitch.tv/gql", "POST", h, q.getBytes("UTF-8")), "UTF-8"));
        JSONObject tok = r.getJSONObject("data").optJSONObject("videoPlaybackAccessToken");
        if (tok == null) throw new Exception("This Twitch video isn’t available (it may be for subscribers only or deleted).");
        String u = "https://usher.ttvnw.net/vod/" + id + ".m3u8?allow_source=true&allow_audio_only=true&player=twitchweb&playlist_include_framerate=true"
                + "&sig=" + tok.getString("signature") + "&token=" + java.net.URLEncoder.encode(tok.getString("value"), "UTF-8");
        return text(u);
    }
    /** media playlists by name (e.g. "720p30", "audio_only", "chunked") */
    private static Map<String, String> twVariants(String master) {
        Map<String, String> out = new HashMap<>();
        String[] lines = master.split("\n"); String name = null;
        for (String l : lines) {
            l = l.trim();
            if (l.startsWith("#EXT-X-MEDIA")) { Matcher m = Pattern.compile("NAME=\"([^\"]+)\"").matcher(l); Matcher g = Pattern.compile("GROUP-ID=\"([^\"]+)\"").matcher(l); name = g.find() ? g.group(1) : (m.find() ? m.group(1) : null); }
            else if (l.startsWith("http") && name != null) { out.put(name, l); name = null; }
        }
        return out;
    }
    private static final class Seg { String url; double start, dur; }
    private static List<Seg> twSegments(String playlistUrl) throws Exception {
        String pl = text(playlistUrl);
        String base = playlistUrl.substring(0, playlistUrl.lastIndexOf('/') + 1);
        List<Seg> segs = new ArrayList<>(); double t = 0, d = 0;
        for (String l : pl.split("\n")) {
            l = l.trim();
            if (l.startsWith("#EXTINF:")) d = Double.parseDouble(l.substring(8).split(",")[0]);
            else if (!l.isEmpty() && !l.startsWith("#")) { Seg s = new Seg(); s.url = l.startsWith("http") ? l : base + l; s.start = t; s.dur = d; segs.add(s); t += d; }
        }
        return segs;
    }
    private static JSONObject twInfo(String url, Progress p) throws Exception {
        String id = twVodId(url);
        p.on("Reading the stream", 0.2);
        Map<String, String> v = twVariants(twMaster(id));
        String any = v.containsKey("audio_only") ? v.get("audio_only") : v.values().iterator().next();
        List<Seg> segs = twSegments(any);
        double dur = segs.isEmpty() ? 0 : segs.get(segs.size() - 1).start + segs.get(segs.size() - 1).dur;
        JSONObject o = new JSONObject();
        o.put("site", "twitch"); o.put("id", id); o.put("url", url); o.put("name", "Twitch stream " + id); o.put("duration", dur);
        return o;
    }

    /* ---------------- getting only the sound (for links without captions) ---------------- */
    static File sound(String url, File dir, Progress p) throws Exception {
        dir.mkdirs();
        if (isYouTube(url)) {
            np();
            StreamInfo s = StreamInfo.getInfo(url);
            AudioStream best = null;
            for (AudioStream a : s.getAudioStreams()) {
                if (a.getFormat() == null || !a.getFormat().getSuffix().equals("m4a") || !a.isUrl()) continue;
                if (best == null || a.getAverageBitrate() < best.getAverageBitrate()) best = a;
            }
            if (best == null) throw new Exception("Couldn’t get the sound of this video.");
            File f = new File(dir, "yt-" + s.getId() + "-sound.m4a");
            if (f.exists() && f.length() > 10000) return f;
            downloadRanges(best.getContent(), f, p, "Getting only the sound");
            return f;
        }
        String id = twVodId(url);
        File f = new File(dir, "tw-" + id + "-sound.m4a");
        if (f.exists() && f.length() > 10000) return f;
        Map<String, String> v = twVariants(twMaster(id));
        String pl = v.containsKey("audio_only") ? v.get("audio_only") : v.get("160p30");
        if (pl == null) pl = v.values().iterator().next();
        File ts = new File(dir, "tw-" + id + "-sound.ts");
        downloadSegments(twSegments(pl), 0, Double.MAX_VALUE, ts, p, "Getting only the sound");
        remux(ts, f, 0, Double.MAX_VALUE, false);
        ts.delete();
        return f;
    }

    /* ---------------- downloading only one moment ---------------- */
    /** returns {path, start} - start is where the file really begins (a little before the moment, at a keyframe) */
    static JSONObject cut(String url, double s, double e, File dir, Progress p) throws Exception {
        dir.mkdirs();
        String tag = (isYouTube(url) ? "yt" : "tw") + "-" + Math.round(s) + "-" + Math.round(e) + "-" + Integer.toHexString(url.hashCode());
        File out = new File(dir, tag + ".mp4");
        JSONObject r = new JSONObject();
        if (isYouTube(url)) {
            np();
            p.on("Finding the video", 0.02);
            StreamInfo info = StreamInfo.getInfo(url);
            VideoStream vbest = null;
            for (VideoStream vs : info.getVideoOnlyStreams()) {
                if (vs.getFormat() == null || !"mp4".equals(vs.getFormat().getSuffix()) || !vs.isUrl()) continue;
                int h = height(vs.getResolution());
                if (h > 1080) continue;
                if (vbest == null || h > height(vbest.getResolution())) vbest = vs;
            }
            AudioStream abest = null;
            for (AudioStream a : info.getAudioStreams()) {
                if (a.getFormat() == null || !"m4a".equals(a.getFormat().getSuffix()) || !a.isUrl()) continue;
                if (abest == null || a.getAverageBitrate() > abest.getAverageBitrate()) abest = a;
            }
            if (vbest == null || abest == null) throw new Exception("YouTube didn’t give Flux this video. Try again in a minute.");
            p.on("Downloading just this moment", 0.1);
            double start = muxRemote(vbest.getContent(), abest.getContent(), s, e, out, p);
            r.put("path", out.getName()); r.put("start", start);
            return r;
        }
        String id = twVodId(url);
        Map<String, String> v = twVariants(twMaster(id));
        String pl = null;
        for (String k : new String[]{"720p60", "720p30", "chunked", "480p30", "360p30"}) if (v.containsKey(k)) { pl = v.get(k); break; }
        if (pl == null) pl = v.values().iterator().next();
        List<Seg> segs = twSegments(pl);
        File ts = new File(dir, tag + ".ts");
        double first = downloadSegments(segs, s, e, ts, p, "Downloading just this moment");
        double start = remux(ts, out, Math.max(0, s - first), e - first, true) + first;
        ts.delete();
        r.put("path", out.getName()); r.put("start", start);
        return r;
    }
    private static int height(String res) { try { return Integer.parseInt(res.replaceAll("[^0-9].*$", "")); } catch (Exception x) { return 0; } }

    /** downloads the Twitch pieces that cover [s, e]; returns the time where the first piece starts */
    private static double downloadSegments(List<Seg> segs, double s, double e, File out, Progress p, String what) throws Exception {
        List<Seg> need = new ArrayList<>();
        for (Seg g : segs) if (g.start + g.dur > s && g.start < e) need.add(g);
        if (need.isEmpty()) throw new Exception("That part of the stream isn’t available.");
        try (FileOutputStream o = new FileOutputStream(out)) {
            for (int i = 0; i < need.size(); i++) {
                if (cancel) throw new Exception("cancelled");
                o.write(fetch(need.get(i).url, "GET", null, null));
                p.on(what, (i + 1) / (double) need.size());
            }
        }
        return need.get(0).start;
    }
    /** downloads a whole file in 8 MB pieces (YouTube is slow with one big request) */
    private static void downloadRanges(String url, File out, Progress p, String what) throws Exception {
        long size = -1, got = 0; final long CH = 8L << 20;
        try (FileOutputStream o = new FileOutputStream(out)) {
            while (size < 0 || got < size) {
                if (cancel) throw new Exception("cancelled");
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Range", "bytes=" + got + "-" + (got + CH - 1));
                c.setConnectTimeout(20000); c.setReadTimeout(30000);
                int code = c.getResponseCode();
                if (code >= 400) throw new IOException("HTTP " + code);
                String cr = c.getHeaderField("Content-Range");
                if (cr != null && cr.contains("/")) size = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim());
                else if (size < 0) size = c.getContentLengthLong();
                try (InputStream in = c.getInputStream()) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) { o.write(b, 0, n); got += n; } }
                if (size > 0) p.on(what, Math.min(1, got / (double) size));
                if (code == 200) break; // the server sent everything at once
            }
        }
    }

    /** Copies the video from s to e out of YouTube's separate picture and sound files, into one MP4. */
    private static double muxRemote(String videoUrl, String audioUrl, double s, double e, File out, Progress p) throws Exception {
        Map<String, String> h = new HashMap<>(); h.put("User-Agent", UA);
        MediaExtractor ve = new MediaExtractor(), ae = new MediaExtractor();
        ve.setDataSource(videoUrl, h); ae.setDataSource(audioUrl, h);
        int vt = track(ve, "video/"), at = track(ae, "audio/");
        if (vt < 0 || at < 0) throw new Exception("Couldn’t read this video.");
        ve.selectTrack(vt); ae.selectTrack(at);
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int mv = mux.addTrack(ve.getTrackFormat(vt)), ma = mux.addTrack(ae.getTrackFormat(at));
        mux.start();
        ve.seekTo((long) (s * 1e6), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        long base = ve.getSampleTime(); if (base < 0) base = (long) (s * 1e6);
        ae.seekTo(base, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
        copy(ve, mux, mv, base, (long) (e * 1e6), p, s, e);
        copy(ae, mux, ma, base, (long) (e * 1e6), null, s, e);
        mux.stop(); mux.release(); ve.release(); ae.release();
        return base / 1e6;
    }
    /** Turns downloaded Twitch pieces (.ts) into an MP4 (or an M4A for sound only), from s to e. Returns the real start. */
    private static double remux(File in, File out, double s, double e, boolean withVideo) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(in.getAbsolutePath());
        int vt = withVideo ? track(x, "video/") : -1, at = track(x, "audio/");
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        Map<Integer, Integer> map = new HashMap<>();
        if (vt >= 0) { x.selectTrack(vt); map.put(vt, mux.addTrack(x.getTrackFormat(vt))); }
        if (at >= 0) { x.selectTrack(at); map.put(at, mux.addTrack(x.getTrackFormat(at))); }
        if (map.isEmpty()) throw new Exception("Couldn’t read the stream.");
        mux.start();
        long first = -1;
        x.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        long t0 = x.getSampleTime();
        // find the keyframe just before s
        long from = t0 + (long) (s * 1e6), to = e >= Double.MAX_VALUE / 2 ? Long.MAX_VALUE : t0 + (long) (e * 1e6);
        x.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        ByteBuffer buf = ByteBuffer.allocate(4 << 20);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (true) {
            if (cancel) throw new Exception("cancelled");
            int ti = x.getSampleTrackIndex(); if (ti < 0) break;
            long t = x.getSampleTime(); if (t > to) break;
            if (first < 0) first = t;
            int n = x.readSampleData(buf, 0); if (n < 0) break;
            bi.set(0, n, Math.max(0, t - first), (x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            Integer mt = map.get(ti); if (mt != null) mux.writeSampleData(mt, buf, bi);
            x.advance();
        }
        mux.stop(); mux.release(); x.release();
        return first < 0 ? s : (first - t0) / 1e6;
    }
    private static int track(MediaExtractor x, String prefix) {
        for (int i = 0; i < x.getTrackCount(); i++) { String m = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME); if (m != null && m.startsWith(prefix)) return i; }
        return -1;
    }
    private static void copy(MediaExtractor x, MediaMuxer mux, int mt, long base, long end, Progress p, double s, double e) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(4 << 20);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long last = 0;
        while (true) {
            if (cancel) throw new Exception("cancelled");
            long t = x.getSampleTime(); if (t < 0 || t > end) break;
            int n = x.readSampleData(buf, 0); if (n < 0) break;
            if (t >= base) {
                bi.set(0, n, t - base, (x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                mux.writeSampleData(mt, buf, bi);
            }
            if (p != null && System.currentTimeMillis() - last > 300) { last = System.currentTimeMillis(); p.on("Downloading just this moment", Math.max(0, Math.min(1, (t / 1e6 - s) / Math.max(1, e - s)))); }
            x.advance();
        }
    }
}
