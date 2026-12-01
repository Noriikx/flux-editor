package app.fluxeditor;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/** Reads the sound of a video or song (Android's own decoders). */
class AudioTools {

    interface Sink { void put(float[] interleaved, int frames, int channels, int rate) throws Exception; }

    static MediaExtractor open(Context c, String path) throws Exception {
        MediaExtractor x = new MediaExtractor();
        if (path.startsWith("content://")) x.setDataSource(c, Uri.parse(path), null);
        else x.setDataSource(path);
        return x;
    }

    /** decodes [start, start+dur) of the first sound track and hands the samples to the sink; returns false if there's no sound */
    static boolean decode(Context c, String path, double start, double dur, Sink sink) throws Exception {
        MediaExtractor x = open(c, path);
        MediaCodec dec = null;
        try {
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < x.getTrackCount(); i++) {
                MediaFormat f = x.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) return false;
            x.selectTrack(track);
            long startUs = Math.max(0, Math.round(start * 1e6));
            long endUs = dur > 0 ? startUs + Math.round(dur * 1e6) : Long.MAX_VALUE;
            if (startUs > 0) x.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            dec.configure(fmt, null, null, 0);
            dec.start();
            int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            float[] tmp = new float[0];
            while (!outDone) {
                if (!inDone) {
                    int ix = dec.dequeueInputBuffer(10000);
                    if (ix >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ix);
                        int n = x.readSampleData(ib, 0);
                        long t = x.getSampleTime();
                        if (n < 0 || (endUs != Long.MAX_VALUE && t > endUs + 200000)) { dec.queueInputBuffer(ix, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else { dec.queueInputBuffer(ix, 0, n, t, 0); x.advance(); }
                    }
                }
                int ox = dec.dequeueOutputBuffer(info, 10000);
                if (ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                } else if (ox >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(ox);
                    if (info.size > 0 && ob != null) {
                        ob.position(info.offset); ob.limit(info.offset + info.size);
                        ob.order(ByteOrder.LITTLE_ENDIAN);
                        int bytesPer = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : encoding == AudioFormat.ENCODING_PCM_8BIT ? 1 : 2;
                        int frames = info.size / (bytesPer * ch);
                        if (tmp.length < frames * ch) tmp = new float[frames * ch];
                        for (int i = 0; i < frames * ch; i++) {
                            if (bytesPer == 4) tmp[i] = ob.getFloat();
                            else if (bytesPer == 1) tmp[i] = ((ob.get() & 0xff) - 128) / 128f;
                            else tmp[i] = ob.getShort() / 32768f;
                        }
                        // trim to [start, end)
                        long t0 = info.presentationTimeUs;
                        int skip = 0, keep = frames;
                        if (t0 < startUs) skip = (int) Math.min(frames, Math.round((startUs - t0) * rate / 1e6));
                        long tEnd = t0 + Math.round(frames * 1e6 / rate);
                        if (tEnd > endUs) keep = (int) Math.max(0, Math.round((endUs - t0) * rate / 1e6));
                        if (keep > skip) {
                            if (skip > 0) { System.arraycopy(tmp, skip * ch, tmp, 0, (keep - skip) * ch); }
                            sink.put(tmp, keep - skip, ch, rate);
                        }
                        if (t0 >= endUs) { outDone = true; }
                    }
                    dec.releaseOutputBuffer(ox, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
            return true;
        } finally {
            if (dec != null) { try { dec.stop(); } catch (Exception ignored) { } dec.release(); }
            x.release();
        }
    }

    /** a growable float buffer */
    static final class Floats {
        float[] a = new float[1 << 16]; int n = 0;
        void add(float v) { if (n == a.length) { float[] b = new float[a.length * 2]; System.arraycopy(a, 0, b, 0, n); a = b; } a[n++] = v; }
    }

    /**
     * Part of a file's sound, as 32-bit float samples (interleaved) at the given rate and channel count,
     * sped up or slowed down with the pitch kept (like ffmpeg's atempo). Returns the number of frames written.
     */
    static long extract(Context c, String path, double start, double dur, double speed, int outRate, int outCh, File out) throws Exception {
        double sp0 = speed > 0 ? speed : 1;
        // long pieces (captions for a whole video): stream it, so memory stays small
        if (Math.abs(sp0 - 1) <= 1e-4 && (dur <= 0 || dur > 180)) return extractStream(c, path, start, dur, outRate, outCh, out);
        // 1) decode and mix to the wanted channels at the source rate
        final Floats[] chans = new Floats[outCh];
        for (int i = 0; i < outCh; i++) chans[i] = new Floats();
        final int[] srcRate = {0};
        boolean any = decode(c, path, start, dur, (buf, frames, ch, rate) -> {
            srcRate[0] = rate;
            for (int f = 0; f < frames; f++) {
                if (outCh == 1) { float s = 0; for (int k = 0; k < ch; k++) s += buf[f * ch + k]; chans[0].add(s / ch); }
                else for (int k = 0; k < outCh; k++) chans[k].add(buf[f * ch + Math.min(k, ch - 1)]);
            }
        });
        if (!any || srcRate[0] == 0 || chans[0].n == 0) return 0;
        // 2) to the wanted rate
        float[][] res = new float[outCh][];
        for (int k = 0; k < outCh; k++) res[k] = resample(chans[k].a, chans[k].n, srcRate[0], outRate);
        // 3) speed, pitch kept
        double sp = speed > 0 ? speed : 1;
        if (Math.abs(sp - 1) > 1e-4) for (int k = 0; k < outCh; k++) res[k] = stretch(res[k], sp, outRate);
        int frames = res[0].length;
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out), 1 << 16)) {
            ByteBuffer bb = ByteBuffer.allocate(4 * outCh * 4096).order(ByteOrder.LITTLE_ENDIAN);
            for (int f = 0; f < frames; f++) {
                for (int k = 0; k < outCh; k++) bb.putFloat(res[k][f]);
                if (!bb.hasRemaining()) { o.write(bb.array(), 0, bb.position()); bb.clear(); }
            }
            o.write(bb.array(), 0, bb.position());
        }
        return frames;
    }

    /** streaming version: averages away what's above the new rate, then interpolates (fine for speech) */
    static long extractStream(Context c, String path, double start, double dur, int outRate, int outCh, File out) throws Exception {
        final long[] written = {0};
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out), 1 << 16)) {
            final ByteBuffer bb = ByteBuffer.allocate(4 * outCh * 4096).order(ByteOrder.LITTLE_ENDIAN);
            final double[] pos = {0};          // where the next output sample falls, in source samples since the start
            final long[] srcSeen = {0};        // source frames handed over so far
            final float[][] prev = {new float[outCh]};
            decode(c, path, start, dur, (buf, frames, ch, rate) -> {
                double step = rate / (double) outRate;
                int box = Math.max(1, (int) Math.floor(step));
                for (;;) {
                    double p = pos[0];
                    long base = (long) Math.floor(p);
                    long rel = base - srcSeen[0];
                    if (rel + box >= frames) break;
                    for (int k = 0; k < outCh; k++) {
                        double s = 0;
                        for (int b = 0; b < box; b++) {
                            int f = (int) Math.max(0, rel + b);
                            if (outCh == 1) { float m = 0; for (int q = 0; q < ch; q++) m += buf[f * ch + q]; s += m / ch; }
                            else s += buf[f * ch + Math.min(k, ch - 1)];
                        }
                        bb.putFloat((float) (s / box));
                    }
                    if (!bb.hasRemaining()) { o.write(bb.array(), 0, bb.position()); bb.clear(); }
                    written[0]++;
                    pos[0] = p + step;
                }
                srcSeen[0] += frames;
            });
            o.write(bb.array(), 0, bb.position());
        }
        return written[0];
    }

    /** sample-rate conversion (windowed-sinc, good enough for speech and music) */
    static float[] resample(float[] in, int n, int from, int to) {
        if (from == to) { float[] o = new float[n]; System.arraycopy(in, 0, o, 0, n); return o; }
        int m = (int) Math.floor((long) n * to / (double) from);
        float[] o = new float[m];
        double ratio = (double) from / to;
        double cutoff = Math.min(1.0, 1.0 / ratio);
        int half = 8;
        for (int i = 0; i < m; i++) {
            double pos = i * ratio;
            int c = (int) Math.floor(pos);
            double sum = 0, wsum = 0;
            for (int j = c - half + 1; j <= c + half; j++) {
                if (j < 0 || j >= n) continue;
                double x = (pos - j) * cutoff;
                double sinc = x == 0 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                double win = 0.5 + 0.5 * Math.cos(Math.PI * (pos - j) / (half + 1));
                double w = sinc * win;
                sum += in[j] * w; wsum += w;
            }
            o[i] = (float) (wsum != 0 ? sum / wsum : 0);
        }
        return o;
    }

    /** WSOLA time-stretch: plays `speed` times faster without changing the pitch */
    static float[] stretch(float[] x, double speed, int rate) {
        int N = x.length;
        int win = Math.max(256, rate / 25);            // ~40 ms window
        int hop = win / 2;                              // synthesis hop
        int search = Math.max(32, rate / 200);          // ±5 ms search
        int outLen = (int) Math.round(N / speed);
        float[] y = new float[outLen + win];
        float[] w = new float[win];
        for (int i = 0; i < win; i++) w[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / win));
        float[] norm = new float[outLen + win];
        int prevIn = 0;
        for (int outPos = 0; outPos < outLen; outPos += hop) {
            int nominal = (int) Math.round(outPos * speed);
            int best = nominal;
            if (outPos > 0) {
                // the natural continuation of the last piece
                int target = prevIn + hop;
                double bestScore = -1e30;
                for (int d = -search; d <= search; d++) {
                    int cand = nominal + d;
                    if (cand < 0 || cand + hop >= N || target + hop >= N) continue;
                    double s = 0;
                    for (int i = 0; i < hop; i += 2) s += x[cand + i] * x[target + i];
                    if (s > bestScore) { bestScore = s; best = cand; }
                }
            }
            if (best < 0) best = 0;
            for (int i = 0; i < win; i++) {
                int si = best + i, oi = outPos + i;
                if (si >= N || oi >= y.length) break;
                y[oi] += x[si] * w[i];
                norm[oi] += w[i];
            }
            prevIn = best;
        }
        float[] o = new float[outLen];
        for (int i = 0; i < outLen; i++) o[i] = norm[i] > 1e-3 ? y[i] / norm[i] : y[i];
        return o;
    }

    /** loudness 40 times a second, for waveforms: { peaks: [...] } or { peaks: [], silent: true } */
    static JSONObject peaks(Context c, String path) throws Exception {
        final JSONArray out = new JSONArray();
        final double[] cur = {0};
        final int[] n = {0}, per = {0};
        boolean any = decode(c, path, 0, 0, (buf, frames, ch, rate) -> {
            if (per[0] == 0) per[0] = Math.max(1, rate / 40);
            for (int f = 0; f < frames; f++) {
                float m = 0;
                for (int k = 0; k < ch; k++) m += buf[f * ch + k];
                m = Math.abs(m / ch);
                if (m > cur[0]) cur[0] = m;
                if (++n[0] >= per[0]) { out.put(Math.round(cur[0] * 10000) / 10000.0); cur[0] = 0; n[0] = 0; }
            }
        });
        if (n[0] > 0) out.put(Math.round(cur[0] * 10000) / 10000.0);
        JSONObject o = new JSONObject().put("peaks", out);
        if (!any) o.put("silent", true);
        return o;
    }

    @SuppressWarnings("unused") private static void unused(ShortBuffer b) { }
}
