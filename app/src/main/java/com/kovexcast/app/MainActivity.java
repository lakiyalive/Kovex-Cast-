package com.kovexcast.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {
    private static final int REQ_CAST = 8001;

    private TextView tvStatus, tvIp, tvAudio, tvPcs;
    private Button btnCast;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean listening = true;
    private DatagramSocket listenSock;
    private final Map<String, String> nearbyPcs = new ConcurrentHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        tvIp = findViewById(R.id.tv_ip);
        tvAudio = findViewById(R.id.tv_audio);
        tvPcs = findViewById(R.id.tv_pcs);
        btnCast = findViewById(R.id.btn_cast);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.RECORD_AUDIO"
            }, 20);
        } else if (Build.VERSION.SDK_INT >= 29) {
            requestPermissions(new String[]{"android.permission.RECORD_AUDIO"}, 20);
        }

        btnCast.setOnClickListener(v -> {
            if (KovexCastService.casting) {
                Intent stop = new Intent(this, KovexCastService.class);
                stop.setAction("STOP");
                startService(stop);
                ui.postDelayed(this::refreshUi, 400);
            } else {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm != null) startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
            }
        });

        startPcListener();
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
    }

    private String getWifiIp() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                return Formatter.formatIpAddress(wm.getConnectionInfo().getIpAddress());
            }
        } catch (Throwable ignored) {}
        return "0.0.0.0";
    }

    private void refreshUi() {
        tvIp.setText("Phone Wi-Fi IP: " + getWifiIp());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tvAudio.setText("Audio Capture: Android 10+ Internal (Game + Media)");
            tvAudio.setTextColor(Color.parseColor("#86EFAC"));
        } else {
            tvAudio.setText("Audio Capture: Requires Android 10+");
            tvAudio.setTextColor(Color.parseColor("#FCD34D"));
        }

        if (KovexCastService.casting) {
            tvStatus.setText("● Casting Live — Visible to Nearby PCs");
            tvStatus.setTextColor(Color.parseColor("#22C55E"));
            btnCast.setText("Stop Casting");
        } else {
            tvStatus.setText("● Ready to Cast");
            tvStatus.setTextColor(Color.parseColor("#F59E0B"));
            btnCast.setText("Start Casting");
        }
    }

    private void startPcListener() {
        new Thread(() -> {
            try {
                listenSock = new DatagramSocket(null);
                listenSock.setReuseAddress(true);
                listenSock.bind(new InetSocketAddress(KovexCastService.DISCOVERY_PORT));
                byte[] buf = new byte[2048];
                while (listening) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    listenSock.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                    try {
                        JSONObject obj = new JSONObject(msg);
                        if ("KOVEXCAST_BEACON".equals(obj.optString("type")) && "pc".equals(obj.optString("role"))) {
                            String id = obj.optString("id");
                            String name = obj.optString("name", "Kovex Cast PC");
                            String ip = pkt.getAddress().getHostAddress();
                            nearbyPcs.put(id, "💻 " + name + " (" + ip + ")");
                            ui.post(this::renderPcs);
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void renderPcs() {
        if (nearbyPcs.isEmpty()) {
            tvPcs.setText("Open Kovex Cast on your PC (Wi-Fi or USB cable).");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : nearbyPcs.values()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(line).append("  ✓ Ready");
        }
        tvPcs.setText(sb.toString());
        tvPcs.setTextColor(Color.parseColor("#E2E8F0"));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAST && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, KovexCastService.class);
            svc.putExtra("code", resultCode);
            svc.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "Kovex Cast started!", Toast.LENGTH_SHORT).show();
            ui.postDelayed(this::refreshUi, 600);
        }
    }

    @Override
    protected void onDestroy() {
        listening = false;
        try { if (listenSock != null) listenSock.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
