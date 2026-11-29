package com.panchajanya.ashatest;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Build;

import java.io.IOException;
import java.io.OutputStream;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Minimal ASHA (Audio Streaming for Hearing Aids) central, implemented in app space.
 * Spec: https://source.android.com/docs/core/connect/bluetooth/asha
 *
 * All public methods block and must be called from a background thread.
 */
@SuppressLint("MissingPermission")
public class AshaClient extends BluetoothGattCallback {

    public interface Logger { void log(String msg); }

    static final UUID ASHA_SERVICE = UUID.fromString("0000fdf0-0000-1000-8000-00805f9b34fb");
    static final UUID READ_ONLY_PROPS = UUID.fromString("6333651e-c481-4a3e-9169-7c902aad37bb");
    static final UUID AUDIO_CONTROL_POINT = UUID.fromString("f0d4de7e-4a88-476c-9d9f-1937b0996cc0");
    static final UUID AUDIO_STATUS = UUID.fromString("38663f1a-e711-4cac-b641-326b56404837");
    static final UUID VOLUME = UUID.fromString("00e4ca9e-ab14-41e4-8823-f9e70c7e91df");
    static final UUID LE_PSM_OUT = UUID.fromString("2d410339-82b6-42aa-b34e-e2e01df8cc1a");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** Safety cap: never send a stream volume louder than this (-128 = mute, 0 = max). */
    public static final int MAX_VOLUME = -48;

    private static final long OP_TIMEOUT_MS = 8000;

    private static final class Event {
        final String type; final int status; final byte[] value;
        Event(String type, int status, byte[] value) { this.type = type; this.status = status; this.value = value; }
    }

    private final Context ctx;
    private final BluetoothDevice device;
    private final Logger log;
    private final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<byte[]> statusNotifications = new LinkedBlockingQueue<>();

    private BluetoothGatt gatt;
    private BluetoothGattService asha;
    private BluetoothSocket socket;
    private volatile boolean streaming;
    private volatile boolean connected;

    public boolean isConnected() { return connected && gatt != null && asha != null; }

    public int psm = -1;
    public boolean isRight;
    public boolean binaural;
    public boolean supportsG722_16k;
    public boolean coCStreamingSupported;

    public AshaClient(Context ctx, BluetoothDevice device, Logger log) {
        this.ctx = ctx; this.device = device; this.log = log;
    }

    // ---------------- GATT callbacks -> event queue ----------------

    @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
        connected = newState == BluetoothProfile.STATE_CONNECTED;
        if (!connected) streaming = false;
        events.offer(new Event(connected ? "connected" : "disconnected", status, null));
        if (newState != BluetoothProfile.STATE_CONNECTED) log.log("GATT disconnected (status " + status + ")");
    }
    @Override public void onServicesDiscovered(BluetoothGatt g, int status) { events.offer(new Event("services", status, null)); }
    @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
        events.offer(new Event("read", status, value));
    }
    @SuppressWarnings("deprecation")
    @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
        events.offer(new Event("read", status, c.getValue()));
    }
    @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
        events.offer(new Event("write", status, null));
    }
    @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
        events.offer(new Event("descwrite", status, null));
    }
    @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
        onStatus(c, value);
    }
    @SuppressWarnings("deprecation")
    @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
        onStatus(c, c.getValue());
    }

    private void onStatus(BluetoothGattCharacteristic c, byte[] value) {
        if (!AUDIO_STATUS.equals(c.getUuid())) return;
        log.log("AudioStatus notification: " + describeStatus(value));
        statusNotifications.offer(value == null ? new byte[0] : value);
    }
    @Override public void onPhyUpdate(BluetoothGatt g, int txPhy, int rxPhy, int status) {
        log.log("PHY update: tx=" + txPhy + " rx=" + rxPhy + " status=" + status);
    }

    private Event await(String type) throws IOException {
        long deadline = System.currentTimeMillis() + OP_TIMEOUT_MS;
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) throw new IOException("Timed out waiting for " + type);
            Event e;
            try { e = events.poll(left, TimeUnit.MILLISECONDS); }
            catch (InterruptedException ie) { throw new IOException("Interrupted"); }
            if (e == null) throw new IOException("Timed out waiting for " + type);
            if (e.type.equals("disconnected")) throw new IOException("Disconnected while waiting for " + type);
            if (e.type.equals(type)) return e;
        }
    }

    // ---------------- Public steps ----------------

    /** Connects GATT, verifies the ASHA service and reads its properties. */
    public void connectAndProbe() throws IOException {
        events.clear();
        log.log("Connecting GATT to " + device.getAddress() + " ...");
        gatt = device.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE);
        await("connected");
        log.log("GATT connected. Discovering services ...");
        if (!gatt.discoverServices()) throw new IOException("discoverServices() refused");
        Event s = await("services");
        if (s.status != BluetoothGatt.GATT_SUCCESS) throw new IOException("Service discovery failed: " + s.status);
        asha = gatt.getService(ASHA_SERVICE);
        if (asha == null) throw new IOException("This device has no ASHA service (0xFDF0).");
        log.log("ASHA service found.");

        byte[] p = read(READ_ONLY_PROPS);
        if (p == null || p.length < 17) throw new IOException("ReadOnlyProperties too short");
        int caps = p[1] & 0xff;
        isRight = (caps & 1) != 0;
        binaural = (caps & 2) != 0;
        coCStreamingSupported = (p[10] & 1) != 0;
        int renderDelay = (p[11] & 0xff) | ((p[12] & 0xff) << 8);
        int codecs = (p[15] & 0xff) | ((p[16] & 0xff) << 8);
        supportsG722_16k = (codecs & 0x02) != 0;
        log.log("ASHA version " + (p[0] & 0xff) + ", side=" + (isRight ? "RIGHT" : "LEFT")
                + ", binaural=" + binaural + ", CoC streaming=" + coCStreamingSupported
                + ", renderDelay=" + renderDelay + "ms, codecs=0x" + Integer.toHexString(codecs)
                + (supportsG722_16k ? " (G.722 16kHz OK)" : " (no G.722 16kHz!)"));

        byte[] ps = read(LE_PSM_OUT);
        if (ps == null || ps.length == 0) throw new IOException("Could not read PSM");
        psm = ps.length == 1 ? (ps[0] & 0xff) : ((ps[0] & 0xff) | ((ps[1] & 0xff) << 8));
        log.log("Audio channel PSM = " + psm);

        enableStatusNotifications();
        securityWarmUp();

        boolean prio = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
        log.log("Requested high connection priority: " + prio);
        gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK,
                BluetoothDevice.PHY_OPTION_NO_PREFERRED);
        log.log("Probe complete.");
    }

    /** Plays a sine test tone for the given duration. volume: -128 (mute) .. MAX_VOLUME. */
    public void playTestTone(int seconds, int volume, double freqHz) throws IOException {
        if (!isConnected()) {
            log.log("Not connected - reconnecting first.");
            close();
            connectAndProbe();
        }
        volume = clampVolume(volume);

        openSocket();
        OutputStream out = socket.getOutputStream();
        log.log("Socket max TX packet size: " + socket.getMaxTransmitPacketSize());

        statusNotifications.clear();
        // Start: opcode 1, codec 1 (G.722 16 kHz), audio type 3 (media), volume, other side state 0
        writeChar(AUDIO_CONTROL_POINT, new byte[]{1, 1, 3, (byte) volume, 0}, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        log.log("Start written; streaming immediately (status is logged when it arrives).");

        G722Encoder enc = new G722Encoder();
        short[] pcm = new short[320];
        byte[] pkt = new byte[161];
        int seq = 0;
        long phase = 0;
        final double amp = 1600; // about -26 dBFS: deliberately quiet
        int frames = seconds * 50;
        long t0 = System.nanoTime();
        streaming = true;
        int sent = 0;
        try {
            for (int f = 0; f < frames && streaming; f++) {
                byte[] st = statusNotifications.poll();
                if (st != null && st.length > 0 && st[0] != 0) { log.log("Hearing aid rejected stream."); break; }
                for (int i = 0; i < 320; i++, phase++) {
                    double env = Math.min(1.0, Math.min(phase, (long) frames * 320 - phase) / 1600.0); // fade in/out
                    pcm[i] = (short) (amp * env * Math.sin(2 * Math.PI * freqHz * phase / 16000.0));
                }
                pkt[0] = (byte) seq;
                enc.encode(pcm, 320, pkt, 1);
                try { out.write(pkt); }
                catch (IOException e) { log.log("Write failed after " + sent + " packets: " + e.getMessage()); throw e; }
                seq = (seq + 1) & 0xff;
                sent++;
                long due = t0 + (long) (f + 1) * 20_000_000L;
                long sleepNs = due - System.nanoTime();
                if (sleepNs > 0) {
                    try { Thread.sleep(sleepNs / 1_000_000, (int) (sleepNs % 1_000_000)); }
                    catch (InterruptedException e) { break; }
                }
            }
        } finally {
            streaming = false;
            long ms = (System.nanoTime() - t0) / 1_000_000;
            log.log("Sent " + sent + " packets in " + ms + " ms (expected " + sent * 20 + " ms)");
            if (isConnected()) {
                try {
                    writeChar(AUDIO_CONTROL_POINT, new byte[]{2}, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    log.log("Stop written.");
                } catch (IOException e) { log.log("Stop failed: " + e.getMessage()); }
            }
            closeSocket();
        }
    }

    public void setVolume(int volume) throws IOException {
        if (asha == null) return;
        writeChar(VOLUME, new byte[]{(byte) clampVolume(volume)}, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
    }

    public void stopStreaming() { streaming = false; }

    public void close() {
        streaming = false;
        connected = false;
        closeSocket();
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }
        asha = null;
    }

    /**
     * Reads every readable characteristic outside the ASHA service. If any of them
     * requires encryption, Android encrypts the (already bonded) link automatically,
     * which the hearing aid may need before it accepts audio.
     */
    private void securityWarmUp() {
        int ok = 0, fail = 0;
        for (BluetoothGattService svc : gatt.getServices()) {
            if (ASHA_SERVICE.equals(svc.getUuid())) continue;
            for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) continue;
                events.clear();
                if (!gatt.readCharacteristic(c)) { fail++; continue; }
                try {
                    Event e = await("read");
                    if (e.status == BluetoothGatt.GATT_SUCCESS) ok++;
                    else { fail++; log.log("  read " + shortUuid(c.getUuid()) + " status " + e.status); }
                } catch (IOException ex) {
                    fail++; log.log("  read " + shortUuid(c.getUuid()) + ": " + ex.getMessage());
                    if (!connected) return;
                }
            }
        }
        log.log("Security warm-up: " + ok + " reads ok, " + fail + " failed.");
    }

    private static String shortUuid(UUID u) { return u.toString().substring(0, 8); }

    // ---------------- Helpers ----------------

    static int clampVolume(int v) { return Math.max(-128, Math.min(MAX_VOLUME, v)); }

    private void openSocket() throws IOException {
        log.log("Opening L2CAP audio channel (PSM " + psm + ") ...");
        // createL2capChannel() demands an authenticated (MITM) bond, which these aids
        // don't have; link encryption, if any, comes from the bond via securityWarmUp().
        socket = device.createInsecureL2capChannel(psm);
        socket.connect();
        log.log("L2CAP channel connected.");
    }

    private void closeSocket() {
        if (socket != null) { try { socket.close(); } catch (IOException ignored) {} socket = null; }
    }

    private BluetoothGattCharacteristic ch(UUID u) throws IOException {
        BluetoothGattCharacteristic c = asha.getCharacteristic(u);
        if (c == null) throw new IOException("Missing characteristic " + u);
        return c;
    }

    private byte[] read(UUID u) throws IOException {
        events.clear();
        if (!gatt.readCharacteristic(ch(u))) throw new IOException("read refused: " + u);
        Event e = await("read");
        if (e.status != BluetoothGatt.GATT_SUCCESS) throw new IOException("read failed " + e.status);
        return e.value;
    }

    @SuppressWarnings("deprecation")
    private void writeChar(UUID u, byte[] value, int writeType) throws IOException {
        BluetoothGattCharacteristic c = ch(u);
        events.clear();
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(c, value, writeType) == BluetoothGatt.GATT_SUCCESS;
        } else {
            c.setWriteType(writeType);
            c.setValue(value);
            ok = gatt.writeCharacteristic(c);
        }
        if (!ok) throw new IOException("write refused: " + u);
        if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
            Event e = await("write");
            if (e.status != BluetoothGatt.GATT_SUCCESS) throw new IOException("write failed " + e.status);
        } else {
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private void enableStatusNotifications() throws IOException {
        BluetoothGattCharacteristic c = ch(AUDIO_STATUS);
        gatt.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d == null) { log.log("AudioStatus has no CCCD; skipping notifications"); return; }
        events.clear();
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS;
        } else {
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            ok = gatt.writeDescriptor(d);
        }
        if (!ok) throw new IOException("CCCD write refused");
        await("descwrite");
        log.log("AudioStatus notifications enabled.");
    }

    private static String describeStatus(byte[] v) {
        if (v == null || v.length == 0) return "(no reply)";
        switch (v[0]) {
            case 0: return "0 (OK)";
            case -1: return "-1 (unknown command)";
            case -2: return "-2 (illegal parameters)";
            default: return String.valueOf(v[0]);
        }
    }
}
