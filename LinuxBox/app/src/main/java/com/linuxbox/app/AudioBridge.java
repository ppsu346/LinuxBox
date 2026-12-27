package com.linuxbox.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.io.File;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 1.20.0：声音过桥（Linux → 平板扬声器）。
 *
 * 容器里没有声卡（/proc/asound 都不存在），所以：
 *   容器侧 pulseaudio 只挂一个 null sink（tablet），audiod.py 用 parec 抓
 *   tablet.monitor 的 PCM，从 127.0.0.1:47130 推出来；本类连上去读流，
 *   喂给 Android 的 AudioTrack —— 平板的扬声器就是 Linux 的扬声器。
 * 48kHz / 立体声 / 16bit 两边必须一致。
 *
 * 为什么是 TCP 不是 FIFO：FIFO 没有读端时写端会永久堵死整个模块，
 * App 切后台或被杀一次就再也活不过来；TCP 断开只是服务端换一路 parec。
 *
 * 生命周期：前台且没静音才连（喇叭真的出声），切后台或点「声音」静音就断开，
 * 这样也不会一直空转烧电。
 */
public final class AudioBridge {

    private static final int PORT = 47130;
    private static final int RATE = 48000;
    private static final int CHANNELS = 2;

    private static volatile boolean playing;
    private static volatile long bytesFed;
    private static long lastLog;
    private static Thread thread;
    private static AudioTrack track;
    private static volatile Socket sock;
    private static long silentMs;
    private static boolean paused;

    private AudioBridge() {
    }

    public static boolean isOn() {
        return playing;
    }

    public static long bytesFed() {
        return bytesFed;
    }

    public static synchronized void start(Context c) {
        if (thread != null && thread.isAlive()) {
            return;
        }
        final Context app = c.getApplicationContext();
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop(app);
            }
        }, "audio-bridge");
        thread.setDaemon(true);
        thread.start();
    }

    /** 静音开关：关的时候断开连接，Linux 里的程序照常在跑，只是不送喇叭 */
    public static void setPlaying(boolean on) {
        playing = on;
        if (!on) {
            disconnect();
            flushTrack();
        }
    }

    public static synchronized void stop() {
        playing = false;
        thread = null;
        disconnect();
        releaseTrack();
    }

    private static void disconnect() {
        Socket s = sock;
        sock = null;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void loop(Context c) {
        final File rootfs = Config.rootfsDir(c);
        final File flag = new File(rootfs, "root/.config/linuxbox/audio.ok");
        final File fifo = new File(rootfs, "root/.config/linuxbox/snd.fifo"); // 老版本残留，仅用于提示
        android.util.Log.i("LinuxBoxAudio", "loop start ok=" + flag.exists()
                + " legacyFifo=" + fifo.exists());
        while (thread == Thread.currentThread()) {
            if (!playing) {
                sleep(400);
                continue;
            }
            Socket s = null;
            InputStream in = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 1200);
                s.setSoTimeout(6000);
                s.setTcpNoDelay(true);
                sock = s;
                in = s.getInputStream();
                android.util.Log.i("LinuxBoxAudio", "bridge connected");
                byte[] buf = new byte[8192];
                int n;
                while (playing && (n = in.read(buf)) > 0) {
                    // 静音门：null sink 一直在产帧，全是 0 的时候没必要喂喇叭
                    // （省电；有声音进来的第一帧就立刻恢复播放）
                    boolean zero = true;
                    for (int i = 0; i < n; i++) {
                        if (buf[i] != 0) {
                            zero = false;
                            break;
                        }
                    }
                    if (zero) {
                        silentMs += n / 192; // 48000Hz × 4 字节 = 192 字节/毫秒
                        if (silentMs > 1200) {
                            AudioTrack cur = track;
                            if (cur != null && !paused) {
                                paused = true;
                                try {
                                    cur.pause();
                                    cur.flush();
                                } catch (Exception ignored) {
                                }
                            }
                            continue;
                        }
                    } else {
                        silentMs = 0;
                    }
                    AudioTrack t = ensureTrack();
                    if (t == null) {
                        continue;
                    }
                    if (paused) {
                        paused = false;
                        try {
                            t.play();
                        } catch (Exception ignored) {
                        }
                    }
                    int off = 0;
                    while (off < n && playing) {
                        int w = t.write(buf, off, n - off);
                        if (w <= 0) {
                            break;
                        }
                        off += w;
                    }
                    bytesFed += n;
                    long now = System.currentTimeMillis();
                    if (now - lastLog > 5000) {
                        lastLog = now;
                        android.util.Log.w("LinuxBoxAudio", "fed=" + bytesFed
                                + " track=" + (t == null ? "null" : "ok"));
                    }
                }
            } catch (Exception e) {
                // 服务端还没起 / 容器重启 / 我们主动断开：等一秒重连
                android.util.Log.i("LinuxBoxAudio", "bridge err " + e);
            } finally {
                sock = null;
                try {
                    if (in != null) {
                        in.close();
                    }
                } catch (Exception ignored) {
                }
                try {
                    if (s != null) {
                        s.close();
                    }
                } catch (Exception ignored) {
                }
            }
            flushTrack();
            if (playing) {
                sleep(1000);
            }
        }
        releaseTrack();
    }

    private static AudioTrack ensureTrack() {
        AudioTrack t = track;
        if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) {
            return t;
        }
        releaseTrack();
        try {
            int frame = RATE / 50; // 20ms 一帧，作 bufSize 的基石
            int min = AudioTrack.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int size = Math.max(min, frame * CHANNELS * 2 * 3);
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                t = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build())
                        .setBufferSizeInBytes(size)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
            } else {
                t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE,
                        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                        size, AudioTrack.MODE_STREAM);
            }
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                return null;
            }
            t.play();
            track = t;
            android.util.Log.i("LinuxBoxAudio", "AudioTrack up " + t.getSampleRate()
                    + "Hz buf=" + size);
            return t;
        } catch (Exception e) {
            android.util.Log.e("LinuxBoxAudio", "trackFail", e);
            return null;
        }
    }

    private static void flushTrack() {
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
                t.flush();
                t.play();
            } catch (Exception ignored) {
            }
        }
    }

    private static void releaseTrack() {
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Exception ignored) {
            }
            try {
                t.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
