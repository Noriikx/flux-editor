package app.fluxeditor;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Makes the MP4. The editor encodes every frame as H.264 (WebCodecs, Annex-B) and mixes the sound
 * (48 kHz stereo float). This splits the picture into frames, turns the sound into AAC, and puts both
 * into an MP4 with Android's own muxer.
 */
class Exporter {
    private final File dir, vFile, aFile;
    private final FileOutputStream vOut, aOut;
    private volatile boolean cancelled;

    Exporter(File dir) throws IOException {
        this.dir = dir;
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        vFile = new File(dir, "video.h264");
        aFile = new File(dir, "sound.f32");
        vOut = new FileOutputStream(vFile);
        aOut = new FileOutputStream(aFile);
    }

    synchronized void video(byte[] b) throws IOException { if (!cancelled) vOut.write(b); }
    synchronized void audio(byte[] b) throws IOException { if (!cancelled) aOut.write(b); }

    void cancel() {
        cancelled = true;
        try { vOut.close(); } catch (Exception ignored) { }
        try { aOut.close(); } catch (Exception ignored) { }
        vFile.delete(); aFile.delete();
    }

    /* ---------------- reading the H.264 stream frame by frame ---------------- */
    /** one NAL unit (without its start code) */
    private static final class Nal { final byte[] d; Nal(byte[] d) { this.d = d; } int type() { return d.length > 0 ? d[0] & 0x1f : -1; } }

    /** reads NAL units from an Annex-B file without loading it all */
    private static final class NalReader {
        private final InputStream in;
        private final byte[] buf = new byte[1 << 20];
        private int len = 0, pos = 0;
        private boolean eof = false;
        NalReader(InputStream in) { this.in = in; }
        private boolean fill() throws IOException {
            if (eof) return false;
            if (pos > 0) { System.arraycopy(buf, pos, buf, 0, len - pos); len -= pos; pos = 0; }
            int n = in.read(buf, len, buf.length - len);
            if (n <= 0) { eof = true; return false; }
            len += n;
            return true;
        }
        /** finds the next start code at or after pos; returns index of the first byte after it, or -1 */
        private int findStart(int from) {
            for (int i = from; i + 2 < len; i++) if (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1) return i + 3;
            return -1;
        }
        Nal next() throws IOException {
            // skip to the first start code
            int s;
            while ((s = findStart(pos)) < 0) { if (len - pos > 3) pos = len - 3; if (!fill()) return null; }
            pos = s;
            ByteArrayOutputStream nal = new ByteArrayOutputStream();
            for (;;) {
                int e = findStart(pos);
                if (e >= 0) {
                    int end = e - 3;
                    if (end > pos && buf[end - 1] == 0) end--; // 4-byte start code 00 00 00 01
                    nal.write(buf, pos, end - pos);
                    pos = e - 3; // leave the next start code for the next call
                    return new Nal(trimZeros(nal.toByteArray()));
                }
                int keep = Math.max(pos, len - 3);
                nal.write(buf, pos, keep - pos);
                pos = keep;
                if (!fill()) {
                    nal.write(buf, pos, len - pos);
                    pos = len;
                    byte[] d = trimZeros(nal.toByteArray());
                    return d.length > 0 ? new Nal(d) : null;
                }
            }
        }
        private static byte[] trimZeros(byte[] d) {
            int n = d.length;
            while (n > 0 && d[n - 1] == 0) n--;
            if (n == d.length) return d;
            byte[] o = new byte[n]; System.arraycopy(d, 0, o, 0, n); return o;
        }
    }

    private static boolean firstSliceOfPicture(Nal n) {
        // first_mb_in_slice is the first ue(v) after the header: 0 is written as a single '1' bit
        return n.d.length > 1 && (n.d[1] & 0x80) != 0;
    }

    /** groups NAL units into access units (one per frame) */
    private static final class AuReader {
        private final NalReader r; private Nal held; private boolean done;
        AuReader(NalReader r) { this.r = r; }
        List<Nal> next() throws IOException {
            if (done) return null;
            List<Nal> au = new ArrayList<>();
            boolean hasVcl = false;
            for (;;) {
                Nal n = held != null ? held : r.next();
                held = null;
                if (n == null) { done = true; return au.isEmpty() ? null : au; }
                int t = n.type();
                boolean vcl = t >= 1 && t <= 5;
                if (hasVcl && (!vcl || firstSliceOfPicture(n)) && (t == 9 || t == 7 || t == 8 || t == 6 || (vcl && firstSliceOfPicture(n)))) { held = n; return au; }
                au.add(n);
                if (vcl) hasVcl = true;
            }
        }
    }

    /* ---------------- the sound → AAC ---------------- */
    private static final class AacSample { long off; int size; long pts; }

    private List<AacSample> encodeAudio(File aac, MediaFormat[] fmtOut, double duration, Progress p) throws Exception {
        final int SR = 48000, CH = 2;
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, CH);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 192000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
        List<AacSample> out = new ArrayList<>();
        long totalFrames = Math.max(0, Math.round(duration * SR));
        long fed = 0;
        boolean inDone = false, outDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(aFile), 1 << 16));
             RandomAccessFile w = new RandomAccessFile(aac, "rw")) {
            w.setLength(0);
            byte[] f32 = new byte[4];
            while (!outDone) {
                if (cancelled) throw new Exception("cancelled");
                if (!inDone) {
                    int ix = enc.dequeueInputBuffer(10000);
                    if (ix >= 0) {
                        ByteBuffer ib = enc.getInputBuffer(ix);
                        ib.clear();
                        ib.order(ByteOrder.LITTLE_ENDIAN);
                        int frames = Math.min(ib.capacity() / (2 * CH), 1024);
                        long startFrame = fed;
                        int n = 0;
                        for (; n < frames && fed < totalFrames; n++, fed++) {
                            for (int c = 0; c < CH; c++) {
                                float v;
                                try { in.readFully(f32); v = Float.intBitsToFloat((f32[0] & 0xff) | (f32[1] & 0xff) << 8 | (f32[2] & 0xff) << 16 | (f32[3] & 0xff) << 24); }
                                catch (EOFException eof) { v = 0; } // the mix was a little short: silence
                                if (Float.isNaN(v)) v = 0;
                                int s = Math.round(Math.max(-1f, Math.min(1f, v)) * 32767f);
                                ib.putShort((short) s);
                            }
                        }
                        long pts = startFrame * 1000000L / SR;
                        boolean last = fed >= totalFrames;
                        enc.queueInputBuffer(ix, 0, n * 2 * CH, pts, last ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        if (last) inDone = true;
                        if (totalFrames > 0) p.on("audio", (double) fed / totalFrames);
                    }
                }
                int ox = enc.dequeueOutputBuffer(info, 10000);
                if (ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmtOut[0] = enc.getOutputFormat();
                else if (ox >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(ox);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        byte[] d = new byte[info.size];
                        ob.position(info.offset); ob.get(d);
                        AacSample s = new AacSample();
                        s.off = w.getFilePointer(); s.size = d.length; s.pts = info.presentationTimeUs;
                        w.write(d);
                        out.add(s);
                    }
                    enc.releaseOutputBuffer(ox, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
        } finally {
            try { enc.stop(); } catch (Exception ignored) { }
            enc.release();
        }
        if (fmtOut[0] == null) throw new Exception("The sound couldn’t be saved.");
        return out;
    }

    interface Progress { void on(String stage, double v); }

    void finish(File out, int w, int h, double fps, double duration, String quality, Progress p) throws Exception {
        synchronized (this) { vOut.close(); aOut.close(); }
        if (cancelled) throw new Exception("cancelled");
        // 1) sound
        File aac = new File(dir, "sound.aac");
        MediaFormat[] aFmt = new MediaFormat[1];
        List<AacSample> audio = encodeAudio(aac, aFmt, duration, (s, v) -> p.on("mux", v * 0.3));
        // 2) the picture's settings (SPS / PPS) from the first frames
        byte[] sps = null, pps = null;
        try (InputStream in = new BufferedInputStream(new FileInputStream(vFile), 1 << 16)) {
            NalReader r = new NalReader(in);
            Nal n;
            int seen = 0;
            while ((n = r.next()) != null && (sps == null || pps == null) && seen++ < 200) {
                if (n.type() == 7 && sps == null) sps = n.d;
                if (n.type() == 8 && pps == null) pps = n.d;
            }
        }
        if (sps == null || pps == null) throw new Exception("The video stream is incomplete.");
        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        vf.setByteBuffer("csd-0", ByteBuffer.wrap(withStart(sps)));
        vf.setByteBuffer("csd-1", ByteBuffer.wrap(withStart(pps)));
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, (int) Math.round(fps));
        // 3) put it together
        if (out.exists()) out.delete();
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        try {
            int vt = mux.addTrack(vf);
            int at = mux.addTrack(aFmt[0]);
            mux.start();
            started = true;
            long frames = Math.max(1, Math.round(duration * fps));
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            int ai = 0;
            try (InputStream in = new BufferedInputStream(new FileInputStream(vFile), 1 << 16);
                 RandomAccessFile ar = new RandomAccessFile(aac, "r")) {
                AuReader aur = new AuReader(new NalReader(in));
                List<Nal> au;
                long k = 0;
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                while ((au = aur.next()) != null && k < frames) {
                    if (cancelled) throw new Exception("cancelled");
                    b.reset();
                    boolean key = false, any = false;
                    for (Nal n : au) {
                        int t = n.type();
                        if (t == 9 || t == 7 || t == 8 || t == 12) continue; // delimiters and settings live in the file header
                        if (t == 5) key = true;
                        if (t >= 1 && t <= 5) any = true;
                        b.write(0); b.write(0); b.write(0); b.write(1);
                        b.write(n.d);
                    }
                    if (!any) continue;
                    long pts = Math.round(k * 1e6 / fps);
                    // keep sound and picture interleaved
                    while (ai < audio.size() && audio.get(ai).pts <= pts) { writeAudio(mux, at, ar, audio.get(ai++), bi); }
                    byte[] d = b.toByteArray();
                    bi.set(0, d.length, pts, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    mux.writeSampleData(vt, ByteBuffer.wrap(d), bi);
                    k++;
                    if (k % 15 == 0) p.on("mux", 0.3 + 0.7 * k / frames);
                }
                while (ai < audio.size()) writeAudio(mux, at, ar, audio.get(ai++), bi);
            }
            mux.stop();
            started = false;
            p.on("mux", 1);
        } finally {
            if (started) { try { mux.stop(); } catch (Exception ignored) { } }
            mux.release();
            vFile.delete(); aFile.delete(); aac.delete();
        }
    }

    private static void writeAudio(MediaMuxer mux, int track, RandomAccessFile ar, AacSample s, MediaCodec.BufferInfo bi) throws IOException {
        byte[] d = new byte[s.size];
        ar.seek(s.off); ar.readFully(d);
        bi.set(0, d.length, s.pts, MediaCodec.BUFFER_FLAG_KEY_FRAME);
        mux.writeSampleData(track, ByteBuffer.wrap(d), bi);
    }

    private static byte[] withStart(byte[] nal) {
        byte[] o = new byte[nal.length + 4];
        o[3] = 1;
        System.arraycopy(nal, 0, o, 4, nal.length);
        return o;
    }
}
