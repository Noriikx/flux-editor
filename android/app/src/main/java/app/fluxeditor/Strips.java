package app.fluxeditor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;

/** Little pictures of a video for the timeline: one sheet, 10 per row, 90 px high (like the PC app). */
class Strips {
    static JSONObject sheet(Context c, String path, double start, double len, int n, File dir) throws Exception {
        dir.mkdirs();
        int cols = 10, rows = (int) Math.ceil(n / (double) cols);
        String key = md5(path + "|" + start + "|" + len + "|" + n);
        File out = new File(dir, key + ".jpg");
        JSONObject r = new JSONObject().put("file", out.getAbsolutePath()).put("n", n).put("cols", cols).put("rows", rows);
        if (out.exists() && out.length() > 0) return r;
        MediaMetadataRetriever mr = new MediaMetadataRetriever();
        try {
            if (path.startsWith("content://")) mr.setDataSource(c, Uri.parse(path)); else mr.setDataSource(path);
            int vw = parse(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 16);
            int vh = parse(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 9);
            int rot = parse(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
            if (rot == 90 || rot == 270) { int t = vw; vw = vh; vh = t; }
            int ch = 90, cw = Math.max(2, Math.round(ch * vw / (float) Math.max(1, vh)) / 2 * 2);
            Bitmap sheet = Bitmap.createBitmap(cw * cols, ch * rows, Bitmap.Config.RGB_565);
            Canvas cv = new Canvas(sheet);
            cv.drawColor(Color.BLACK);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            double step = len / n;
            int got = 0;
            for (int i = 0; i < n; i++) {
                long us = Math.round((start + (i + 0.5) * step) * 1e6);
                Bitmap f = null;
                try {
                    if (Build.VERSION.SDK_INT >= 27) f = mr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, cw, ch);
                    else f = mr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) { }
                if (f == null) continue;
                int x = (i % cols) * cw, y = (i / cols) * ch;
                cv.drawBitmap(f, null, new Rect(x, y, x + cw, y + ch), p);
                f.recycle();
                got++;
            }
            if (got == 0) return null;
            try (FileOutputStream o = new FileOutputStream(out)) { sheet.compress(Bitmap.CompressFormat.JPEG, 78, o); }
            sheet.recycle();
            return r;
        } finally { try { mr.release(); } catch (Exception ignored) { } }
    }
    private static int parse(String s, int d) { try { return Integer.parseInt(s); } catch (Exception e) { return d; } }
    static String md5(String s) throws Exception {
        byte[] h = MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8"));
        StringBuilder b = new StringBuilder();
        for (byte x : h) b.append(String.format("%02x", x));
        return b.toString();
    }
}
