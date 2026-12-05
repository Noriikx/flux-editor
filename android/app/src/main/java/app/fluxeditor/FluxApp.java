package app.fluxeditor;

import android.app.Application;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

/**
 * Starts before anything else. If Flux ever crashes, the reason is written to a file,
 * and the next time Flux opens it shows it (so it can be sent to us and fixed).
 */
public class FluxApp extends Application {
    static File crashFile(android.content.Context c) { return new File(c.getFilesDir(), "last-crash.txt"); }

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String text = "Flux " + Version.NAME + " on Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                        + Build.MANUFACTURER + " " + Build.MODEL + "\nThread: " + t.getName() + "\n\n" + sw;
                try (FileOutputStream o = new FileOutputStream(crashFile(this))) { o.write(text.getBytes(StandardCharsets.UTF_8)); }
            } catch (Throwable ignored) { }
            if (old != null) old.uncaughtException(t, e); else System.exit(2);
        });
    }
}
