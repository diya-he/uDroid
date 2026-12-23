// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.app.Application;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;

public final class UdroidApp extends Application {
    static final String TAG = "uDroid";

    @Override
    public void onCreate() {
        super.onCreate();
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            Log.e(TAG, "Uncaught exception on " + t.getName(), e);
            try {
                File f = new File(getFilesDir(), "crash.log");
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                try (FileWriter fw = new FileWriter(f, true)) {
                    fw.write("=== Crash (" + t.getName() + ") ===\n");
                    fw.write(sw.toString());
                    fw.write("\n");
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
}
