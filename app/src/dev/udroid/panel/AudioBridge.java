// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Streams 48 kHz 16-bit stereo PCM from Ubuntu PulseAudio (module-simple-protocol-tcp)
 * directly to a low-latency Android AudioTrack.
 */
final class AudioBridge {
    private static final String TAG = "uDroidAudio";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private final int port;
    private volatile boolean running;
    private volatile boolean muted;
    private volatile Socket socket;
    private Thread thread;

    AudioBridge(int port) {
        this.port = port;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "udroid-audio");
        thread.start();
    }

    synchronized void stop() {
        running = false;
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    void setMuted(boolean m) {
        muted = m;
    }

    boolean isMuted() {
        return muted;
    }

    private void loop() {
        int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNELS, ENCODING);
        int bufSize = Math.max(minBuf * 2, 16384);
        byte[] chunk = new byte[16384];

        while (running) {
            Socket s = null;
            AudioTrack track = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                s.setTcpNoDelay(true);
                socket = s;

                AudioTrack.Builder b = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(CHANNELS)
                                .setEncoding(ENCODING)
                                .build())
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM);
                if (Build.VERSION.SDK_INT >= 26) {
                    b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                }
                track = b.build();
                boolean playing = false;
                long silentChunks = 0;

                InputStream in = s.getInputStream();
                while (running) {
                    int n = in.read(chunk);
                    if (n <= 0) break;
                    if (muted) {
                        if (playing) {
                            track.pause();
                            track.flush();
                            playing = false;
                        }
                        continue;
                    }
                    boolean nonZero = hasSignal(chunk, n);
                    if (nonZero) {
                        silentChunks = 0;
                        if (!playing) {
                            track.play();
                            playing = true;
                        }
                        track.write(chunk, 0, n);
                    } else if (playing) {
                        silentChunks++;
                        if (silentChunks > 15) {
                            track.pause();
                            track.flush();
                            playing = false;
                        } else {
                            track.write(chunk, 0, n);
                        }
                    }
                }
            } catch (Throwable e) {
                if (running) {
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) { break; }
                }
            } finally {
                socket = null;
                if (track != null) {
                    try { track.stop(); } catch (Throwable ignored) {}
                    try { track.release(); } catch (Throwable ignored) {}
                }
                if (s != null) {
                    try { s.close(); } catch (IOException ignored) {}
                }
            }
        }
    }

    private static boolean hasSignal(byte[] buf, int len) {
        for (int i = 0; i + 1 < len; i += 8) {
            if (buf[i] != 0 || buf[i + 1] != 0) return true;
        }
        return false;
    }
}
