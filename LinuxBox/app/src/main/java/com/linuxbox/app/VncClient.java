package com.linuxbox.app;

import android.graphics.Bitmap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 极简 VNC（RFB 3.8）客户端。
 *
 * 只服务于「本机回环 + 无密码认证 + Raw 编码」这一种情况：
 * 桌面服务由 App 自己带 -SecurityTypes None -localhost yes 启动在 127.0.0.1:5901，
 * 因此这里不需要实现 VNC 密码认证（DES），也不需要 Tight/ZRLE 解码。
 * 目标是让 App 内部直接显示 Ubuntu 桌面，而不必再装第三方 VNC Viewer。
 */
public final class VncClient implements Runnable {

    public interface Listener {
        /** 握手完成，拿到远端桌面尺寸 */
        void onConnected(int width, int height);

        /** 有新的一帧可绘制（在主线程回调前需自行切线程） */
        void onFrame();

        void onError(String message);
    }

    /** 绘制用的位图，UI 线程 onDraw 时需 synchronized (lock) 读 */
    public final Object lock = new Object();
    private Bitmap frame;

    private static final int SEC_NONE = 1;

    private final String host;
    private final int port;
    private final Listener listener;

    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;

    private volatile boolean running = true;

    /** 所有客户端→服务端消息都走这个队列，由后台线程串行写出（避免主线程网络操作崩溃） */
    private final java.util.ArrayDeque<byte[]> sendQueue = new java.util.ArrayDeque<byte[]>();
    private final Object sendLock = new Object();
    private volatile boolean senderRun = true;

    /** 最近一次收到服务端消息的时间（ms）。空闲桌面也会因增量请求拿到空更新，长时间无消息＝真的卡住 */
    public volatile long lastMsgAt = 0L;

    private int width;
    private int height;
    private int[] pixels;
    private byte[] rectBuf;

    public VncClient(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
    }

    public Bitmap getFrame() {
        return frame;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public void stop() {
        running = false;
        senderRun = false;
        synchronized (sendLock) {
            sendLock.notifyAll();
        }
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void run() {
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            // 不设读超时：桌面静止时服务端可能长时间不发帧，靠读取阻塞等待即可
            socket.setSoTimeout(0);
            socket.connect(new InetSocketAddress(host, port), 6000);
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());

            handshake();
            if (!running) {
                return;
            }
            listener.onConnected(width, height);
            startHeartbeat();
            loop();
        } catch (Exception e) {
            if (running) {
                String m = e.getMessage();
                listener.onError(m == null ? e.getClass().getSimpleName() : m);
            }
        } finally {
            stop();
        }
    }

    // ---------------- 握手 ----------------

    private void handshake() throws IOException {
        byte[] ver = new byte[12];
        in.readFully(ver);
        // 不论服务端报 3.3 / 3.7 / 3.8，统一按 3.8 应答
        out.write("RFB 003.008\n".getBytes("US-ASCII"));
        out.flush();

        int count = in.readUnsignedByte();
        if (count == 0) {
            int len = in.readInt();
            byte[] reason = new byte[len];
            in.readFully(reason);
            throw new IOException("桌面服务拒绝连接：" + new String(reason, "UTF-8"));
        }
        boolean none = false;
        for (int i = 0; i < count; i++) {
            if (in.readUnsignedByte() == SEC_NONE) {
                none = true;
            }
        }
        if (!none) {
            throw new IOException("桌面服务要求密码认证。请确认由 App 启动桌面（-SecurityTypes None）。");
        }
        out.writeByte(SEC_NONE);
        out.flush();

        int result = in.readInt();
        if (result != 0) {
            throw new IOException("认证被拒绝（code=" + result + "）");
        }

        out.writeByte(1); // ClientInit：共享会话
        out.flush();

        width = in.readUnsignedShort();
        height = in.readUnsignedShort();
        in.skipBytes(16); // 服务端像素格式，稍后用 SetPixelFormat 覆盖
        int nameLen = in.readInt();
        if (nameLen > 0) {
            byte[] name = new byte[nameLen];
            in.readFully(name);
        }
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096) {
            throw new IOException("桌面尺寸异常：" + width + "x" + height);
        }
        pixels = new int[width * height];
        frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);

        sendSetPixelFormat();
        sendSetEncodings();
        sendUpdateRequest(false, 0, 0, width, height);
        startSender();
    }

    /** 启动后台发送线程：此后所有消息都经队列串行写出 */
    private void startSender() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (senderRun && running) {
                    byte[] msg;
                    synchronized (sendLock) {
                        msg = sendQueue.poll();
                        if (msg == null) {
                            try {
                                sendLock.wait(500);
                            } catch (InterruptedException e) {
                                return;
                            }
                            continue;
                        }
                    }
                    try {
                        out.write(msg);
                        out.flush();
                    } catch (IOException e) {
                        return;
                    }
                }
            }
        }, "vnc-sender");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 1.16.0：心跳。TigerVNC 在桌面静止时不会回任何消息（实测空闲 50 秒连接数不变），
     * 所以「多久没消息」不能直接当成卡死。这里每 6 秒要一块 1×1 的**非增量**区域 ——
     * 服务端必须回一个 4 字节像素，回不来就是真卡住了。
     */
    private void startHeartbeat() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        Thread.sleep(6000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!running) {
                        return;
                    }
                    enqueue(updateMsg(false, 0, 0, 1, 1));
                }
            }
        }, "vnc-heartbeat");
        t.setDaemon(true);
        t.start();
    }

    private void enqueue(byte[] msg) {
        if (out == null) {
            return;
        }
        synchronized (sendLock) {
            sendQueue.add(msg);
            sendLock.notifyAll();
        }
    }

    private static byte[] pointerMsg(int x, int y, int buttonMask) {
        byte[] b = new byte[6];
        b[0] = 5;
        b[1] = (byte) buttonMask;
        b[2] = (byte) (x >> 8);
        b[3] = (byte) x;
        b[4] = (byte) (y >> 8);
        b[5] = (byte) y;
        return b;
    }

    private static byte[] keyMsg(int keysym, boolean down) {
        byte[] b = new byte[8];
        b[0] = 4;
        b[1] = (byte) (down ? 1 : 0);
        b[2] = 0;
        b[3] = 0;
        b[4] = (byte) (keysym >> 24);
        b[5] = (byte) (keysym >> 16);
        b[6] = (byte) (keysym >> 8);
        b[7] = (byte) keysym;
        return b;
    }

    private static byte[] updateMsg(boolean incremental, int x, int y, int w, int h) {
        byte[] b = new byte[10];
        b[0] = 3;
        b[1] = (byte) (incremental ? 1 : 0);
        b[2] = (byte) (x >> 8);
        b[3] = (byte) x;
        b[4] = (byte) (y >> 8);
        b[5] = (byte) y;
        b[6] = (byte) (w >> 8);
        b[7] = (byte) w;
        b[8] = (byte) (h >> 8);
        b[9] = (byte) h;
        return b;
    }

    /** 统一成 32bpp / RGB888，这样解码只需按字节顺序取 BGR */
    private void sendSetPixelFormat() throws IOException {
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(32);   // bits-per-pixel
        out.writeByte(24);   // depth
        out.writeByte(0);    // big-endian
        out.writeByte(1);    // true-colour
        out.writeShort(255); // red-max
        out.writeShort(255); // green-max
        out.writeShort(255); // blue-max
        out.writeByte(16);   // red-shift
        out.writeByte(8);    // green-shift
        out.writeByte(0);    // blue-shift
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.flush();
    }

    private void sendSetEncodings() throws IOException {
        out.writeByte(2);
        out.writeByte(0);
        out.writeShort(3);
        out.writeInt(0);      // Raw
        out.writeInt(1);      // CopyRect：滚动/拖动窗口时只传一块区域的位置，省掉整屏像素
        out.writeInt(-223);   // DesktopSize 伪编码（分辨率变化时通知客户端）
        out.flush();
    }

    /** 把一段文本塞到远端的剪贴板（中文按 UTF-8 发，远端 Ctrl+V / 中键即可粘贴） */
    public void sendClientCutText(String text) {
        if (text == null || out == null) {
            return;
        }
        try {
            byte[] utf8 = text.getBytes("UTF-8");
            if (utf8.length > 1 << 20) {
                return;
            }
            byte[] b = new byte[8 + utf8.length];
            b[0] = 6;
            b[1] = 0;
            b[2] = 0;
            b[3] = 0;
            b[4] = (byte) (utf8.length >> 24);
            b[5] = (byte) (utf8.length >> 16);
            b[6] = (byte) (utf8.length >> 8);
            b[7] = (byte) utf8.length;
            System.arraycopy(utf8, 0, b, 8, utf8.length);
            enqueue(b);
        } catch (Exception ignored) {
        }
    }

    // ---------------- 主循环 ----------------

    private void loop() throws IOException {
        while (running) {
            int type = in.readUnsignedByte();
            lastMsgAt = System.currentTimeMillis();
            switch (type) {
                case 0: { // FramebufferUpdate
                    in.readUnsignedByte(); // padding
                    int rects = in.readUnsignedShort();
                    for (int i = 0; i < rects && running; i++) {
                        int x = in.readUnsignedShort();
                        int y = in.readUnsignedShort();
                        int w = in.readUnsignedShort();
                        int h = in.readUnsignedShort();
                        int enc = in.readInt();
                        if (enc == 0) {
                            int need = w * h * 4;
                            if (rectBuf == null || rectBuf.length < need) {
                                rectBuf = new byte[need];
                            }
                            in.readFully(rectBuf, 0, need);
                            decodeRaw(x, y, w, h);
                        } else if (enc == 1) { // CopyRect：把源区域整块搬到目标区域
                            int srcX = in.readUnsignedShort();
                            int srcY = in.readUnsignedShort();
                            decodeCopyRect(srcX, srcY, x, y, w, h);
                        } else if (enc == -223) { // DesktopSize 伪编码
                            if (w != width || h != height) {
                                resize(w, h);
                            }
                        } else {
                            throw new IOException("服务端返回了不支持的编码 " + enc);
                        }
                    }
                    publish();
                    enqueue(updateMsg(true, 0, 0, width, height));
                    try {
                        Thread.sleep(16);
                    } catch (InterruptedException ignored) {
                    }
                    break;
                }
                case 1: { // SetColourMapEntries
                    in.readUnsignedByte();
                    int first = in.readUnsignedShort();
                    int n = in.readUnsignedShort();
                    in.skipBytes(n * 6);
                    break;
                }
                case 2: // Bell
                    break;
                case 3: { // ServerCutText
                    in.skipBytes(3);
                    int len = in.readInt();
                    if (len > 0) {
                        in.skipBytes(len);
                    }
                    break;
                }
                default:
                    throw new IOException("未知的服务端消息类型 " + type);
            }
        }
    }

    private void decodeRaw(int x, int y, int w, int h) {
        int[] px = pixels;
        byte[] buf = rectBuf;
        int i = 0;
        for (int row = 0; row < h; row++) {
            int base = (y + row) * width + x;
            for (int col = 0; col < w; col++) {
                int b = buf[i] & 0xFF;
                int g = buf[i + 1] & 0xFF;
                int r = buf[i + 2] & 0xFF;
                px[base + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
                i += 4;
            }
        }
    }

    /** CopyRect：源与目标可能重叠，按方向决定拷贝顺序，避免自己覆盖自己 */
    private void decodeCopyRect(int srcX, int srcY, int dstX, int dstY, int w, int h) {
        int[] px = pixels;
        if (srcX == dstX && srcY == dstY) {
            return;
        }
        boolean topDown = dstY <= srcY;
        boolean leftRight = dstX <= srcX;
        for (int i = 0; i < h; i++) {
            int row = topDown ? i : (h - 1 - i);
            int srcBase = (srcY + row) * width + srcX;
            int dstBase = (dstY + row) * width + dstX;
            if (leftRight) {
                for (int col = 0; col < w; col++) {
                    px[dstBase + col] = px[srcBase + col];
                }
            } else {
                for (int col = w - 1; col >= 0; col--) {
                    px[dstBase + col] = px[srcBase + col];
                }
            }
        }
    }

    private void resize(int w, int h) {
        width = w;
        height = h;
        pixels = new int[w * h];
        synchronized (lock) {
            frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }
        enqueue(updateMsg(false, 0, 0, w, h));
    }

    private void publish() {        Bitmap bmp = frame;
        if (bmp == null) {
            return;
        }
        synchronized (lock) {
            bmp.setPixels(pixels, 0, width, 0, 0, width, height);
        }
        listener.onFrame();
    }

    private void sendUpdateRequest(boolean incremental, int x, int y, int w, int h) throws IOException {
        out.writeByte(3);
        out.writeByte(incremental ? 1 : 0);
        out.writeShort(x);
        out.writeShort(y);
        out.writeShort(w);
        out.writeShort(h);
        out.flush();
    }

    // ---------------- 输入事件 ----------------

    /**
     * 1.24.0：判断"桌面真的画出来了"。
     *
     * VNC 端口一开、第一帧回来时，服务端给的其实是一张纯色（黑 / 灰）的空画布，
     * XFCE 还要 20–30 秒才把壁纸、顶栏、图标铺上去。以前 App 拿"端口通了"当完成，
     * 于是转屏 / 启动后的那半分钟里用户只看到一整块死灰，以为坏了。
     *
     * 判据用"整屏颜色的丰富程度"而不是"跟第一个采样点差多少"：空画布是纯一色（蓝灰 / 黑），
     * 壁纸 + 顶栏 + 图标 + Dock 一铺开，量化到 3bit/通道后能数出十几种颜色。
     * 1.24.0 实测：按"和第一点比差异"的做法在这张深蓝壁纸上永远数不够，卡片挂死在屏上，
     * 所以改成网格采样 + 颜色桶计数。
     */
    public boolean looksPainted() {
        int[] px;
        int w;
        int h;
        synchronized (lock) {
            px = pixels;
            w = width;
            h = height;
        }
        if (px == null || w < 16 || h < 16 || px.length < w * h) {
            return false;
        }
        final int cols = 24;
        final int rows = 16;
        java.util.HashSet<Integer> center = new java.util.HashSet<Integer>();
        java.util.HashSet<Integer> all = new java.util.HashSet<Integer>();
        for (int j = 0; j < rows; j++) {
            // 中心区：纵向 20%–80%（顶栏和 Dock 排除在外）
            int y = h * (20 + 60 * (2 * j + 1) / (2 * rows)) / 100;
            if (y >= h) y = h - 1;
            for (int i = 0; i < cols; i++) {
                int x = w * (20 + 60 * (2 * i + 1) / (2 * cols)) / 100;
                if (x >= w) x = w - 1;
                int c = px[y * w + x];
                int b = ((c >> 17) & 0x7) << 6 | ((c >> 9) & 0x7) << 3 | ((c >> 1) & 0x7);
                center.add(b);
                all.add(b);
            }
        }
        // 纯灰空画布中心只有 1 桶；壁纸（深蓝渐变 + 橙色曲线）一铺开就是 4 桶以上。
        // 另外留一个兜底：万一正好有个大窗口把中心盖成一片，全屏色彩够丰富也算画出来了。
        return center.size() >= 4 || all.size() >= 14;
    }

    /** buttonMask：1=左键，2=中键，4=右键 */
    public void sendPointer(int x, int y, int buttonMask) {
        enqueue(pointerMsg(x, y, buttonMask));
    }

    /** key 为 X11 keysym */
    public void sendKey(int keysym, boolean down) {
        android.util.Log.i("LinuxBox", "key " + Integer.toHexString(keysym) + (down ? " down" : " up"));
        enqueue(keyMsg(keysym, down));
    }
}
