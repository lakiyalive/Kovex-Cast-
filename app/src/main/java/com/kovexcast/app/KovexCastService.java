package com.kovexcast.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

public class KovexCastService extends Service {
    public static final int DISCOVERY_PORT = 46464;
    public static final int CTRL_PORT = 46465;
    public static final int STREAM_PORT = 46466;
    public static final int AUDIO_PORT = 46467;
    private static final String CHANNEL_ID = "kovexcast_live";

    public static volatile boolean casting = false;
    private static final String DEVICE_ID = "kca-" + UUID.randomUUID().toString().substring(0, 8);

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private DisplayManager.DisplayListener displayListener;

    private volatile int targetMaxW = 960;
    private volatile int targetFps = 30;
    private volatile int targetQuality = 60;
    private volatile long lastFrameNs = 0L;
    private volatile byte[] lastJpeg = null;
    private final Object frameLock = new Object();

    private Bitmap rawBmp = null;
    private Bitmap cropBmp = null;
    private Canvas cropCanvas = null;
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream(98304);

    private volatile boolean running = false;
    private ServerSocket mjpegServer, ctrlServer, audioServer;
    private DatagramSocket udpSocket;
    private AudioRecord audioRecord;
    private final List<OutputStream> audioClients = new CopyOnWriteArrayList<>();

    private int capW = 1280, capH = 720, lastRawW = 0, lastRawH = 0, lastRot = -1;
    private int savedMediaVol = -1;
    private boolean phoneSpeakerMuted = false;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "STOP".equals(intent.getAction())) {
            stopCasting();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundNotif();
        int resCode = intent.getIntExtra("code", Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra("data");
        if (resCode == Activity.RESULT_OK && data != null) {
            running = true;
            casting = true;
            startProjection(resCode, data);
            startServers();
            startAudioCapture();
            startUdpBeacon();
        }
        return START_STICKY;
    }

    private void startForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "Kovex Cast Live", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        Notification n = nb.setContentTitle("Kovex Cast Active")
                .setContentText("Casting screen & audio to PC")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(202, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(202, n);
        }
    }

    private void startProjection(int resCode, Intent data) {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        mediaProjection = mpm.getMediaProjection(resCode, data);
        if (mediaProjection == null) return;
        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopCasting(); stopSelf(); }
        }, null);

        captureThread = new HandlerThread("KovexCastCapture", Process.THREAD_PRIORITY_DISPLAY);
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());

        DisplayManager dman = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        if (dman != null) {
            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {}
                @Override public void onDisplayRemoved(int id) {}
                @Override public void onDisplayChanged(int id) { checkRotationChange(); }
            };
            dman.registerDisplayListener(displayListener, captureHandler);
        }
        rebuildVirtualDisplay();
    }

    private void checkRotationChange() {
        if (!running || mediaProjection == null) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return;
            Display d = wm.getDefaultDisplay();
            int rot = d.getRotation();
            Point pt = new Point();
            d.getRealSize(pt);
            if (rot != lastRot || (pt.x > 0 && pt.y > 0 && (pt.x != lastRawW || pt.y != lastRawH))) {
                rebuildVirtualDisplay();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (captureHandler != null) captureHandler.postDelayed(this::checkRotationChange, 150);
    }

    private synchronized void rebuildVirtualDisplay() {
        if (mediaProjection == null) return;
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int sw = dm.widthPixels, sh = dm.heightPixels;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display disp = wm.getDefaultDisplay();
                Point pt = new Point();
                disp.getRealSize(pt);
                if (pt.x > 0 && pt.y > 0) { sw = pt.x; sh = pt.y; }
                lastRot = disp.getRotation();
            }
        } catch (Throwable ignored) {}
        lastRawW = sw; lastRawH = sh;

        float maxSide = Math.max(sw, sh);
        float scale = maxSide > targetMaxW ? (targetMaxW / maxSide) : 1f;
        capW = Math.max(320, Math.round(sw * scale) & ~1);
        capH = Math.max(240, Math.round(sh * scale) & ~1);

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(reader -> {
            Image img = null;
            try {
                img = reader.acquireLatestImage();
                if (img == null) return;
                long nowNs = System.nanoTime();
                long minIntervalNs = 1_000_000_000L / Math.max(10, targetFps);
                if (nowNs - lastFrameNs < (minIntervalNs - 2_500_000L)) return;
                lastFrameNs = nowNs;

                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int bmpW = capW + Math.max(0, (rowStride - pixelStride * capW) / Math.max(1, pixelStride));

                if (rawBmp == null || rawBmp.getWidth() != bmpW || rawBmp.getHeight() != capH) {
                    if (rawBmp != null) rawBmp.recycle();
                    rawBmp = Bitmap.createBitmap(bmpW, capH, Bitmap.Config.ARGB_8888);
                }
                buf.rewind();
                rawBmp.copyPixelsFromBuffer(buf);

                Bitmap outBmp = rawBmp;
                if (bmpW != capW) {
                    if (cropBmp == null || cropBmp.getWidth() != capW || cropBmp.getHeight() != capH) {
                        if (cropBmp != null) cropBmp.recycle();
                        cropBmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888);
                        cropCanvas = new Canvas(cropBmp);
                    }
                    cropCanvas.drawBitmap(rawBmp, 0, 0, null);
                    outBmp = cropBmp;
                }
                baos.reset();
                outBmp.compress(Bitmap.CompressFormat.JPEG, targetQuality, baos);
                byte[] jpeg = baos.toByteArray();
                synchronized (frameLock) { lastJpeg = jpeg; frameLock.notifyAll(); }
            } catch (Throwable ignored) {
            } finally {
                if (img != null) { try { img.close(); } catch (Throwable ignored) {} }
            }
        }, captureHandler);

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "KovexCastDisplay", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, captureHandler
        );
    }

    private void startServers() {
        new Thread(() -> {
            try {
                mjpegServer = new ServerSocket(STREAM_PORT);
                while (running) {
                    Socket s = mjpegServer.accept();
                    new Thread(() -> handleMjpeg(s)).start();
                }
            } catch (Throwable ignored) {}
        }).start();

        new Thread(() -> {
            try {
                ctrlServer = new ServerSocket(CTRL_PORT);
                while (running) {
                    Socket s = ctrlServer.accept();
                    new Thread(() -> handleCtrlWs(s)).start();
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void handleMjpeg(Socket s) {
        try {
            s.setTcpNoDelay(true);
            try { s.setSendBufferSize(128 * 1024); } catch (Throwable ignored) {}
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {}
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=kcframe\r\nCache-Control: no-cache, no-store, must-revalidate\r\nPragma: no-cache\r\nConnection: close\r\nAccess-Control-Allow-Origin: *\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final byte[] crlf = "\r\n".getBytes(StandardCharsets.US_ASCII);
            byte[] last = null;
            while (running && !s.isClosed()) {
                byte[] frame;
                synchronized (frameLock) {
                    if (lastJpeg == null || lastJpeg == last) frameLock.wait(100);
                    frame = lastJpeg;
                }
                if (frame == null || frame == last) continue;
                last = frame;
                out.write(("--kcframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + frame.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(frame);
                out.write(crlf);
                out.flush();
            }
        } catch (Throwable ignored) {
        } finally { try { s.close(); } catch (Throwable ignored) {} }
    }

    private void handleCtrlWs(Socket s) {
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
            String line, key = null;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("sec-websocket-key:")) key = line.substring(18).trim();
            }
            if (key == null) { s.close(); return; }
            String accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)),
                    Base64.NO_WRAP);
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            while (running && !s.isClosed()) {
                int b1 = in.read(), b2 = in.read();
                if (b1 == -1 || b2 == -1) break;
                int op = b1 & 0x0F;
                if (op == 8) break;
                boolean masked = (b2 & 0x80) != 0;
                int len = b2 & 0x7F;
                if (len == 126) len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                else if (len == 127) break;
                byte[] mask = new byte[4];
                if (masked) { int r = 0; while (r < 4) { int n = in.read(mask, r, 4 - r); if (n <= 0) break; r += n; } }
                byte[] payload = new byte[len];
                int pr = 0;
                while (pr < len) { int n = in.read(payload, pr, len - pr); if (n <= 0) break; pr += n; }
                if (masked) for (int i = 0; i < len; i++) payload[i] ^= mask[i % 4];
                if (op == 1) handleCtrlCmd(new String(payload, StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        } finally { try { s.close(); } catch (Throwable ignored) {} }
    }

    private void handleCtrlCmd(String json) {
        try {
            JSONObject obj = new JSONObject(json);
            String t = obj.optString("t", "");
            if ("rot".equals(t)) {
                if (captureHandler != null) captureHandler.post(this::rebuildVirtualDisplay);
            } else if ("cfg".equals(t)) {
                targetFps = Math.max(10, Math.min(60, obj.optInt("fps", 30)));
                targetQuality = Math.max(30, Math.min(95, obj.optInt("q", 60)));
                int w = obj.optInt("w", 960);
                if (w != targetMaxW) {
                    targetMaxW = Math.max(480, Math.min(1920, w));
                    if (captureHandler != null) captureHandler.post(this::rebuildVirtualDisplay);
                }
            } else if ("mute".equals(t)) {
                setPhoneSpeakerMuted(obj.optBoolean("v", false));
            }
        } catch (Throwable ignored) {}
    }

    private void setPhoneSpeakerMuted(boolean mute) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            if (mute && !phoneSpeakerMuted) {
                savedMediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
                phoneSpeakerMuted = true;
            } else if (!mute && phoneSpeakerMuted) {
                if (savedMediaVol >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMediaVol, 0);
                phoneSpeakerMuted = false;
            }
        } catch (Throwable ignored) {}
    }

    private void startAudioCapture() {
        new Thread(() -> {
            try {
                audioServer = new ServerSocket(AUDIO_PORT);
                while (running) {
                    Socket s = audioServer.accept();
                    new Thread(() -> handleAudioWs(s)).start();
                }
            } catch (Throwable ignored) {}
        }).start();

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || mediaProjection == null) return;
        new Thread(() -> {
            try {
                int sr = 48000, ch = AudioFormat.CHANNEL_IN_MONO, enc = AudioFormat.ENCODING_PCM_16BIT;
                int bufSz = Math.max(AudioRecord.getMinBufferSize(sr, ch, enc), 4096);
                AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
                AudioFormat fmt = new AudioFormat.Builder().setEncoding(enc).setSampleRate(sr).setChannelMask(ch).build();
                audioRecord = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(bufSz).setAudioPlaybackCaptureConfig(cfg).build();
                if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                    audioRecord.release(); audioRecord = null; return;
                }
                audioRecord.startRecording();
                byte[] pcm = new byte[2048];
                while (running && audioRecord != null) {
                    int r = audioRecord.read(pcm, 0, pcm.length);
                    if (r > 0 && !audioClients.isEmpty()) {
                        byte[] frame = wsBinFrame(pcm, r);
                        for (OutputStream os : audioClients) {
                            try { synchronized (os) { os.write(frame); os.flush(); } }
                            catch (Throwable dead) { audioClients.remove(os); }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void handleAudioWs(Socket s) {
        OutputStream out = null;
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            out = s.getOutputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
            String line, key = null;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("sec-websocket-key:")) key = line.substring(18).trim();
            }
            if (key == null) { s.close(); return; }
            String accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)),
                    Base64.NO_WRAP);
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            audioClients.add(out);
            while (running && !s.isClosed()) { if (in.read() == -1) break; }
        } catch (Throwable ignored) {
        } finally {
            if (out != null) audioClients.remove(out);
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private byte[] wsBinFrame(byte[] d, int len) {
        int hdr = len <= 125 ? 2 : 4;
        byte[] f = new byte[hdr + len];
        f[0] = (byte) 0x82;
        if (len <= 125) f[1] = (byte) len;
        else { f[1] = 126; f[2] = (byte) ((len >> 8) & 0xFF); f[3] = (byte) (len & 0xFF); }
        System.arraycopy(d, 0, f, hdr, len);
        return f;
    }

    private void startUdpBeacon() {
        new Thread(() -> {
            try {
                udpSocket = new DatagramSocket();
                udpSocket.setBroadcast(true);
                InetAddress bcast = InetAddress.getByName("255.255.255.255");
                while (running) {
                    JSONObject b = new JSONObject();
                    b.put("type", "KOVEXCAST_BEACON");
                    b.put("role", "phone");
                    b.put("id", DEVICE_ID);
                    b.put("name", Build.MANUFACTURER + " " + Build.MODEL);
                    b.put("ctrlPort", CTRL_PORT);
                    b.put("streamPort", STREAM_PORT);
                    b.put("audioPort", AUDIO_PORT);
                    b.put("w", capW);
                    b.put("h", capH);
                    byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
                    udpSocket.send(new DatagramPacket(bytes, bytes.length, bcast, DISCOVERY_PORT));
                    Thread.sleep(1500);
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void stopCasting() {
        running = false;
        casting = false;
        if (phoneSpeakerMuted) setPhoneSpeakerMuted(false);
        try { if (udpSocket != null) udpSocket.close(); } catch (Throwable ignored) {}
        try { if (mjpegServer != null) mjpegServer.close(); } catch (Throwable ignored) {}
        try { if (ctrlServer != null) ctrlServer.close(); } catch (Throwable ignored) {}
        try { if (audioServer != null) audioServer.close(); } catch (Throwable ignored) {}
        audioClients.clear();
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); audioRecord = null; } } catch (Throwable ignored) {}
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dm != null && displayListener != null) { dm.unregisterDisplayListener(displayListener); displayListener = null; }
        } catch (Throwable ignored) {}
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        try { if (mediaProjection != null) mediaProjection.stop(); } catch (Throwable ignored) {}
        try { if (captureThread != null) captureThread.quitSafely(); } catch (Throwable ignored) {}
        if (rawBmp != null) { try { rawBmp.recycle(); } catch (Throwable ignored) {} rawBmp = null; }
        if (cropBmp != null) { try { cropBmp.recycle(); } catch (Throwable ignored) {} cropBmp = null; cropCanvas = null; }
    }

    @Override
    public void onDestroy() { stopCasting(); super.onDestroy(); }
}
