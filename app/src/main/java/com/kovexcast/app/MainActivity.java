package com.kovexcast.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {
    private static final int REQ_CAST = 8001;

    private TextView tvStatus, tvTimer, tvIp, tvAudio, tvPcs;
    private Button btnCast, btnCopyIp;
    private CheckBox chkKeepOn;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean listening = true;
    private DatagramSocket listenSock;
    private final Map<String, String> nearbyPcs = new ConcurrentHashMap<>();
    private long castStartMs = 0L;

    private final Runnable timerTick = new Runnable() {
        @Override
        public void run() {
            if (KovexCastService.casting && castStartMs > 0L) {
                long sec = (System.currentTimeMillis() - castStartMs) / 1000L;
                long m = sec / 60L;
                long s = sec % 60L;
                tvTimer.setText(String.format(Locale.US, "%02d:%02d", m, s));
                ui.postDelayed(this, 1000);
            } else {
                tvTimer.setText("");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        tvTimer = findViewById(R.id.tv_timer);
        tvIp = findViewById(R.id.tv_ip);
        tvAudio = findViewById(R.id.tv_audio);
        tvPcs = findViewById(R.id.tv_pcs);
        btnCast = findViewById(R.id.btn_cast);
        btnCopyIp = findViewById(R.id.btn_copy_ip);
        chkKeepOn = findViewById(R.id.chk_keep_on);

        applyKeepScreenOn(chkKeepOn.isChecked());
        chkKeepOn.setOnCheckedChangeListener((buttonView, isChecked) -> applyKeepScreenOn(isChecked));

        tvIp.setOnClickListener(v -> copyIpToClipboard());
        btnCopyIp.setOnClickListener(v -> copyIpToClipboard());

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
                castStartMs = 0L;
                ui.postDelayed(this::refreshUi, 400);
            } else {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm != null) startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
            }
        });

        startPcListener();
        refreshUi();
    }

    private void applyKeepScreenOn(boolean keep) {
        if (keep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void copyIpToClipboard() {
        String ip = getWifiIp();
        if ("0.0.0.0".equals(ip)) {
            Toast.makeText(this, "Connect to Wi-Fi first", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Kovex Cast IP", ip));
            Toast.makeText(this, "Copied IP: " + ip, Toast.LENGTH_SHORT).show();
        }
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
        tvIp.setText("Wi-Fi IP: " + getWifiIp() + "  (tap to copy)");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tvAudio.setText("Audio: Android 10+ Internal (Game + Media)");
            tvAudio.setTextColor(Color.parseColor("#86EFAC"));
        } else {
            tvAudio.setText("Audio: Requires Android 10+");
            tvAudio.setTextColor(Color.parseColor("#FCD34D"));
        }

        if (KovexCastService.casting) {
            if (castStartMs == 0L) castStartMs = System.currentTimeMillis();
            tvStatus.setText("● LIVE CASTING");
            tvStatus.setTextColor(Color.parseColor("#86EFAC"));
            tvStatus.setBackgroundResource(R.drawable.bg_pill_live);
            btnCast.setText("■  Stop Casting");
            btnCast.setBackgroundResource(R.drawable.bg_btn_stop);
            ui.removeCallbacks(timerTick);
            ui.post(timerTick);
        } else {
            castStartMs = 0L;
            tvTimer.setText("");
            tvStatus.setText("● Ready to Cast");
            tvStatus.setTextColor(Color.parseColor("#FCD34D"));
            tvStatus.setBackgroundResource(R.drawable.bg_pill_ready);
            btnCast.setText("▶  Start Casting");
            btnCast.setBackgroundResource(R.drawable.bg_btn_primary);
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
            tvPcs.setTextColor(Color.parseColor("#94A3B8"));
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
            castStartMs = System.currentTimeMillis();
            Toast.makeText(this, "Kovex Cast v2.0 started!", Toast.LENGTH_SHORT).show();
            ui.postDelayed(this::refreshUi, 600);
        }
    }

    @Override
    protected void onDestroy() {
        listening = false;
        ui.removeCallbacks(timerTick);
        try { if (listenSock != null) listenSock.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
