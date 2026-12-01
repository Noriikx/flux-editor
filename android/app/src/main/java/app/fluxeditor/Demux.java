package app.fluxeditor;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;

/**
 * Hands a video's frames (still compressed) to the editor in order, so it can decode them itself with the
 * phone's video decoder while exporting - no seeking for every frame, never a wrong frame.
 */
class Demux {
    private final MediaExtractor x;
    private final byte[] csd;          // the decoder settings (SPS/PPS), put before every keyframe
    private final boolean annexB;
    private ByteBuffer buf = ByteBuffer.allocate(1 << 20);
    private boolean eof = false;

    private Demux(MediaExtractor x, byte[] csd, boolean annexB) { this.x = x; this.csd = csd; this.annexB = annexB; }

    static Object[] open(Context c, String path, double start) throws Exception {
        MediaExtractor x = AudioTools.open(c, path);
        int track = -1;
        MediaFormat f = null;
        for (int i = 0; i < x.getTrackCount(); i++) {
            MediaFormat t = x.getTrackFormat(i);
            String m = t.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("video/")) { track = i; f = t; break; }
        }
        if (track < 0) { x.release(); throw new Exception("no video"); }
        x.selectTrack(track);
        String mime = f.getString(MediaFormat.KEY_MIME);
        JSONObject info = new JSONObject();
        info.put("mime", mime);
        info.put("width", f.getInteger(MediaFormat.KEY_WIDTH));
        info.put("height", f.getInteger(MediaFormat.KEY_HEIGHT));
        info.put("rotation", f.containsKey(MediaFormat.KEY_ROTATION) ? f.getInteger(MediaFormat.KEY_ROTATION) : 0);
        byte[] csd = null;
        boolean annexB = false;
        JSONArray codecs = new JSONArray();
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
            annexB = true;
            byte[] a = bytes(f, "csd-0"), b = bytes(f, "csd-1");
            csd = concat(a, b);
            // avc1.PPCCLL from the SPS (after the start code: NAL header, profile, constraints, level)
            int s = startLen(a);
            if (a != null && a.length > s + 3) codecs.put(String.format("avc1.%02x%02x%02x", a[s + 1] & 0xff, a[s + 2] & 0xff, a[s + 3] & 0xff));
            for (String k : new String[]{"avc1.640033", "avc1.64002a", "avc1.4d4033", "avc1.42e01f"}) codecs.put(k);
        } else if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)) {
            annexB = true;
            csd = bytes(f, "csd-0");
            for (String k : new String[]{"hev1.1.6.L93.B0", "hev1.1.6.L120.90", "hev1.1.6.L150.90", "hev1.2.4.L120.90", "hev1.2.4.L150.90", "hvc1.1.6.L93.B0"}) codecs.put(k);
        } else if (MediaFormat.MIMETYPE_VIDEO_VP9.equals(mime)) {
            codecs.put("vp09.00.10.08"); codecs.put("vp09.00.40.08"); codecs.put("vp09.02.10.10");
        } else if (MediaFormat.MIMETYPE_VIDEO_VP8.equals(mime)) {
            codecs.put("vp8");
        } else if ("video/av01".equals(mime)) {
            codecs.put("av01.0.08M.08"); codecs.put("av01.0.12M.08"); codecs.put("av01.0.04M.08");
        } else { x.release(); throw new Exception("unsupported"); }
        info.put("codecs", codecs);
        long us = Math.max(0, Math.round(start * 1e6));
        x.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        return new Object[]{new Demux(x, csd, annexB), info};
    }

    /** the next samples, up to about maxBytes: [{t: microseconds, k: keyframe, d: base64}], [] at the end */
    synchronized String read(int maxBytes) throws Exception {
        JSONArray out = new JSONArray();
        int total = 0;
        while (!eof && total < maxBytes) {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                long size = x.getSampleSize();
                if (size > buf.capacity()) buf = ByteBuffer.allocate((int) size + 1024);
            } else if (buf.capacity() < (8 << 20)) buf = ByteBuffer.allocate(8 << 20); // older Android can't say the size first
            buf.clear();
            int n = x.readSampleData(buf, 0);
            if (n < 0) { eof = true; break; }
            long t = x.getSampleTime();
            boolean key = (x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
            byte[] d = new byte[n];
            buf.position(0); buf.get(d, 0, n);
            if (key && annexB && csd != null) d = concat(csd, d);
            out.put(new JSONObject().put("t", t).put("k", key).put("d", Base64.encodeToString(d, Base64.NO_WRAP)));
            total += d.length;
            x.advance();
        }
        return out.toString();
    }

    synchronized void close() { try { x.release(); } catch (Exception ignored) { } }

    private static byte[] bytes(MediaFormat f, String key) {
        if (!f.containsKey(key)) return null;
        ByteBuffer b = f.getByteBuffer(key);
        if (b == null) return null;
        b = b.duplicate(); b.rewind();
        byte[] d = new byte[b.remaining()];
        b.get(d);
        return d;
    }
    private static int startLen(byte[] a) {
        if (a == null) return 0;
        if (a.length > 4 && a[0] == 0 && a[1] == 0 && a[2] == 0 && a[3] == 1) return 4;
        if (a.length > 3 && a[0] == 0 && a[1] == 0 && a[2] == 1) return 3;
        return 0;
    }
    private static byte[] concat(byte[] a, byte[] b) {
        if (a == null) return b;
        if (b == null) return a;
        byte[] o = new byte[a.length + b.length];
        System.arraycopy(a, 0, o, 0, a.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }
}
