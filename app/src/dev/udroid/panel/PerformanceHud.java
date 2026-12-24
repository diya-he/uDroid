// SPDX-License-Identifier: GPL-3.0-or-later
package dev.udroid.panel;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** On-demand device counters. No polling while hidden or paused. */
final class PerformanceHud extends TextView {
    private static final String GPU = "/sys/kernel/gpu/";
    private final AtomicLong frames = new AtomicLong();
    private ScheduledExecutorService executor;

    PerformanceHud(Context c) {
        super(c);
        float dp = getResources().getDisplayMetrics().density;
        int margin = Math.round(12 * dp);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.BOTTOM);
        lp.setMargins(margin, margin, margin, margin);
        setLayoutParams(lp);
        setPadding(margin, margin / 2, margin, margin / 2);
        setTextSize(12);
        setTextColor(0xffe2f8ed);
        setTypeface(Typeface.MONOSPACE);
        setSingleLine(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xdf151c21);
        bg.setCornerRadius(10 * dp);
        setBackground(bg);
        setVisibility(GONE);
    }

    void frame() { frames.incrementAndGet(); }
    long desktopDraws() { return frames.get(); }

    void active(boolean enabled) {
        if (enabled == (executor != null)) return;
        setVisibility(enabled ? VISIBLE : GONE);
        if (!enabled) {
            executor.shutdownNow();
            executor = null;
            return;
        }
        setText("正在采样整机负载…");
        executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "udroid-metrics"));
        executor.scheduleWithFixedDelay(new Sampler(executor), 0, 250, TimeUnit.MILLISECONDS);
    }

    private final class Sampler implements Runnable {
        final ScheduledExecutorService owner;
        final List<String> states = new ArrayList<>();
        final byte[] buf = new byte[40];
        int cores, samples, busySum, maxClock;
        long lastMs, lastIdle, lastFrames;

        Sampler(ScheduledExecutorService owner) { this.owner = owner; }

        // Read decimal prefixes including Samsung's "42 %" format.
        private long number(String path) {
            try (FileInputStream in = new FileInputStream(path)) {
                int n = in.read(buf);
                long value = 0;
                int i = 0;
                while (i < n && (buf[i] == ' ' || buf[i] == '\t')) i++;
                int begin = i;
                while (i < n && buf[i] >= '0' && buf[i] <= '9') {
                    value = value * 10 + buf[i++] - '0';
                }
                return i > begin ? value : -1;
            } catch (IOException | SecurityException ignored) {
                return -1;
            }
        }

        private void discoverIdle() {
            for (int cpu = 0; cpu < 32; cpu++) {
                String prefix = "/sys/devices/system/cpu/cpu" + cpu + "/cpuidle/state";
                int state = 0;
                for (; state < 32; state++) {
                    String path = prefix + state + "/time";
                    if (number(path) < 0) break;
                    states.add(path);
                }
                if (state == 0) break;
                cores++;
            }
        }

        private long idleUs() {
            if (cores == 0) return -1;
            long sum = 0;
            for (String path : states) {
                long v = number(path);
                if (v < 0) return -1;
                sum += v;
            }
            return sum;
        }

        @Override public void run() {
            if (lastMs == 0) {
                discoverIdle();
                lastIdle = idleUs();
                lastFrames = frames.get();
                lastMs = SystemClock.uptimeMillis();
                return;
            }
            long busy = number(GPU + "gpu_busy");
            if (busy >= 0 && busy <= 100) {
                busySum += (int)busy;
                samples++;
            }
            long clock = number(GPU + "gpu_clock");
            if (clock > 0) maxClock = Math.max(maxClock, (int)(clock / 1000));
            long now = SystemClock.uptimeMillis();
            long ms = now - lastMs;
            if (ms < 960) return;
            long idle = idleUs();
            long count = frames.get();
            String cpu = "—";
            if (cores > 0 && lastIdle >= 0 && idle >= lastIdle) {
                long pct = Math.round(100 - (idle - lastIdle) / (10.0 * ms * cores));
                cpu = "≈" + Math.max(0, Math.min(100, pct)) + "%";
            }
            String gpu = samples == 0 ? "—" : Math.round((float)busySum / samples) + "%";
            String label = "整机 CPU " + cpu + "  GPU " + gpu +
                    (maxClock > 0 ? "  峰值 " + maxClock + " MHz" : "") +
                    "  ·  桌面 " + Math.round((count - lastFrames) * 1000.0 / ms) + " 帧/s";
            lastIdle = idle;
            lastFrames = count;
            lastMs = now;
            samples = busySum = maxClock = 0;
            post(() -> { if (executor == owner) setText(label); });
        }
    }
}
