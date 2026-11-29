package com.panchajanya.ashatest;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressLint("MissingPermission")
public class MainActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout deviceList;
    private TextView logView, deviceLabel, volumeLabel;
    private ScrollView logScroll;
    private BluetoothDevice selected;
    private AshaClient client;
    private int volume = -100;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView warn = new TextView(this);
        warn.setText("Experimental. Keep hearing aids OUT of your ears for the first test; "
                + "hold them near your ear to listen. Volume is capped in code.");
        root.addView(warn);

        Button refresh = new Button(this);
        refresh.setText("1. List paired devices");
        refresh.setOnClickListener(v -> listDevices());
        root.addView(refresh);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        root.addView(deviceList);

        deviceLabel = new TextView(this);
        deviceLabel.setText("Selected: none");
        root.addView(deviceLabel);

        Button probe = new Button(this);
        probe.setText("2. Probe (connect + read ASHA info)");
        probe.setOnClickListener(v -> probe());
        root.addView(probe);

        volumeLabel = new TextView(this);
        root.addView(volumeLabel);
        SeekBar vol = new SeekBar(this);
        vol.setMax(AshaClient.MAX_VOLUME + 128); // 0..80 maps to -128..-48
        vol.setProgress(volume + 128);
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { volume = p - 128; updateVolLabel(); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                AshaClient c = client;
                if (c != null) worker.execute(() -> { try { c.setVolume(volume); } catch (Exception e) { log("Volume: " + e.getMessage()); } });
            }
        });
        root.addView(vol);
        updateVolLabel();

        Button tone = new Button(this);
        tone.setText("3. Play 5 s test tone");
        tone.setOnClickListener(v -> playTone());
        root.addView(tone);

        Button stop = new Button(this);
        stop.setText("Stop");
        stop.setOnClickListener(v -> { if (client != null) client.stopStreaming(); });
        root.addView(stop);

        Button disc = new Button(this);
        disc.setText("Disconnect");
        disc.setOnClickListener(v -> disconnect());
        root.addView(disc);

        Button copy = new Button(this);
        copy.setText("Copy log");
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ASHA log", logView.getText()));
        });
        root.addView(copy);

        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextSize(11);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        ensurePermission();
    }

    private void updateVolLabel() {
        volumeLabel.setText("Stream volume: " + volume + "  (-128 = silent, cap " + AshaClient.MAX_VOLUME + ")");
    }

    private boolean ensurePermission() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 1);
            return false;
        }
        return true;
    }

    private void listDevices() {
        if (!ensurePermission()) return;
        BluetoothAdapter ad = getSystemService(BluetoothManager.class).getAdapter();
        if (ad == null || !ad.isEnabled()) { log("Bluetooth is off."); return; }
        deviceList.removeAllViews();
        Set<BluetoothDevice> bonded = ad.getBondedDevices();
        if (bonded.isEmpty()) log("No paired devices. Pair the hearing aids with the HearLink 2 app first.");
        for (BluetoothDevice d : bonded) {
            Button btn = new Button(this);
            String name = d.getName() == null ? "(no name)" : d.getName();
            btn.setText(name + "  " + d.getAddress());
            btn.setAllCaps(false);
            btn.setOnClickListener(v -> { selected = d; deviceLabel.setText("Selected: " + name + " " + d.getAddress()); });
            deviceList.addView(btn);
        }
        log("Found " + bonded.size() + " paired device(s). Tap ONE hearing aid.");
    }

    private void probe() {
        if (selected == null) { log("Select a device first."); return; }
        disconnect();
        client = new AshaClient(getApplicationContext(), selected, this::log);
        AshaClient c = client;
        worker.execute(() -> {
            try { c.connectAndProbe(); }
            catch (Exception e) { log("PROBE FAILED: " + e.getMessage()); }
        });
    }

    private void playTone() {
        if (client == null) {
            if (selected == null) { log("Select a device first."); return; }
            client = new AshaClient(getApplicationContext(), selected, this::log);
        }
        AshaClient c = client;
        int v = volume;
        worker.execute(() -> {
            try { log("Playing tone at volume " + v + " ..."); c.playTestTone(5, v, 500); log("Tone finished."); }
            catch (Exception e) { log("STREAM FAILED: " + e.getMessage()); }
        });
    }

    private void disconnect() {
        if (client != null) { AshaClient c = client; client = null; c.stopStreaming(); worker.execute(c::close); log("Disconnected."); }
    }

    private void log(String msg) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + msg + "\n";
        ui.post(() -> {
            logView.append(line);
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    @Override protected void onDestroy() {
        if (client != null) client.close();
        worker.shutdown();
        super.onDestroy();
    }
}
