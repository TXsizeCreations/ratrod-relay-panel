package com.ratrod.panel;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the USB serial link to the Arduino Uno.
 *
 * Frames are plain newline terminated ASCII, identical to the protocol in
 * firmware/uno_relay_controller:
 *
 *   -> S            request state
 *   -> K            heartbeat (Uno cuts non-essential relays after 3 s of silence)
 *   -> R<ch>:<0|1>  set relay 1..8
 *   -> X            all off
 *
 *   <- S:01010000   8 bit state, channel 1 first
 *   <- A:<ch>:<0|1> acknowledgement
 *   <- BOOT:rat-rod-relay r=POR|EXT|BOR|WDT  reset banner
 *   <- W:...        warning, e.g. link-lost
 *   <- E:...        error
 *
 * The Uno never answers the K heartbeat, so the ticker also sends an S
 * request every second. That keeps the state fresh and keeps the app from
 * timing out a board that is answering perfectly well.
 */
public class RelayLink implements SerialInputOutputManager.Listener {

    static final String TAG = "RelayLink";
    static final String ACTION_PERMISSION = "com.ratrod.panel.USB_PERMISSION";

    private static final int BAUD = 115200;
    private static final long MCU_TIMEOUT_MS = 4000;
    private static final int MAX_PENDING_WRITES = 8;

    private final Context ctx;
    private final UsbManager usb;

    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService ticker;
    private int tick = 0;

    private final StringBuilder rx = new StringBuilder();
    private final int[] state = new int[8];
    private final AtomicInteger pendingWrites = new AtomicInteger();

    private UsbSerialPort port;
    private SerialInputOutputManager io;
    private volatile boolean open = false;
    private volatile long lastMcu = 0;
    private volatile String boot = "";
    private volatile String evt = "";
    private volatile int evtSeq = 0;

    public RelayLink(Context context) {
        this.ctx = context.getApplicationContext();
        this.usb = (UsbManager) this.ctx.getSystemService(Context.USB_SERVICE);
    }

    // ---------------------------------------------------------------- status

    public boolean isOpen() {
        return open;
    }

    public boolean mcuAlive() {
        return open && (System.currentTimeMillis() - lastMcu) < MCU_TIMEOUT_MS;
    }

    public String statusJson() {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"ch\":[");
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append(',');
            sb.append(state[i]);
        }
        sb.append("],\"link\":").append(mcuAlive());
        sb.append(",\"usb\":").append(open);
        sb.append(",\"boot\":\"").append(boot).append('"');
        sb.append(",\"evt\":\"").append(evt).append('"');
        sb.append(",\"evtseq\":").append(evtSeq);
        sb.append('}');
        return sb.toString();
    }

    public static String errorJson(String what) {
        return "{\"error\":\"" + what + "\"}";
    }

    // ---------------------------------------------------------------- connect

    /** Idempotent: opens the port, or asks for permission, or quietly does nothing. */
    public boolean tryOpen() {
        if (open) return true;
        if (usb == null) return false;

        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb);
        if (drivers.isEmpty()) return false;

        UsbSerialDriver driver = drivers.get(0);
        UsbDevice device = driver.getDevice();

        if (!usb.hasPermission(device)) {
            usb.requestPermission(device, permissionIntent());
            return false;
        }

        UsbDeviceConnection conn = usb.openDevice(device);
        if (conn == null) {
            Log.w(TAG, "openDevice returned null");
            return false;
        }

        try {
            UsbSerialPort p = driver.getPorts().get(0);
            p.open(conn);
            p.setParameters(BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try {
                // DTR high is what the Uno's USB bridge expects; note that
                // asserting it resets the ATmega, so the board reboots (all
                // relays off) the instant we connect.
                p.setDTR(true);
                p.setRTS(true);
            } catch (Exception ignored) {
            }
            port = p;
        } catch (IOException e) {
            Log.w(TAG, "port open failed", e);
            close();
            return false;
        }

        io = new SerialInputOutputManager(port, this);
        io.start();

        open = true;
        lastMcu = System.currentTimeMillis();
        write("S\n");
        startTicker();
        Log.i(TAG, "connected to " + device.getDeviceName());
        return true;
    }

    private PendingIntent permissionIntent() {
        Intent i = new Intent(ACTION_PERMISSION).setPackage(ctx.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(ctx, 0, i, flags);
    }

    private void startTicker() {
        stopTicker();
        tick = 0;
        ticker = Executors.newSingleThreadScheduledExecutor();
        // K feeds the Uno's 3 s link watchdog. S asks for the relay states:
        // the Uno does not answer K, so without a periodic S the app hears
        // nothing between commands and calls the board dead after 4 s.
        ticker.scheduleAtFixedRate(() -> {
            write("K\n");
            if ((tick++ & 1) == 0) write("S\n");
        }, 300, 500, TimeUnit.MILLISECONDS);
    }

    private void stopTicker() {
        if (ticker != null) {
            ticker.shutdownNow();
            ticker = null;
        }
    }

    public void close() {
        open = false;
        stopTicker();
        if (io != null) {
            try {
                io.stop();
            } catch (Exception ignored) {
            }
            io = null;
        }
        if (port != null) {
            try {
                port.close();
            } catch (IOException ignored) {
            }
            port = null;
        }
        synchronized (rx) {
            rx.setLength(0);
        }
    }

    // ---------------------------------------------------------------- commands

    public void setRelay(int ch, boolean on) {
        if (ch < 1 || ch > 8) return;
        write("R" + ch + ":" + (on ? 1 : 0) + "\n");
    }

    public void allOff() {
        write("X\n");
    }

    private void write(final String s) {
        if (!open || port == null) return;
        if (pendingWrites.get() >= MAX_PENDING_WRITES) return;  // stalled port: drop, do not queue forever
        pendingWrites.incrementAndGet();
        writer.execute(() -> {
            try {
                UsbSerialPort p = port;
                if (p == null) return;
                p.write(s.getBytes(StandardCharsets.US_ASCII), 300);
            } catch (IOException e) {
                Log.w(TAG, "write failed", e);
                // a dead port must not leave the UI believing the link is up
                close();
            } finally {
                pendingWrites.decrementAndGet();
            }
        });
    }

    // ---------------------------------------------------------------- reading

    @Override
    public void onNewData(byte[] data) {
        synchronized (rx) {
            for (byte b : data) {
                char c = (char) (b & 0xFF);
                if (c == '\n') {
                    handleLine(rx.toString());
                    rx.setLength(0);
                } else if (c != '\r' && rx.length() < 64) {
                    rx.append(c);
                }
            }
        }
    }

    private void handleLine(String line) {
        if (line.isEmpty()) return;
        lastMcu = System.currentTimeMillis();

        if (line.startsWith("S:") && line.length() >= 10) {
            for (int i = 0; i < 8; i++) {
                state[i] = line.charAt(i + 2) == '1' ? 1 : 0;
            }
        } else if (line.startsWith("A:")) {
            String[] parts = line.split(":");
            if (parts.length == 3) {
                try {
                    int ch = Integer.parseInt(parts[1].trim());
                    int v = Integer.parseInt(parts[2].trim());
                    if (ch >= 1 && ch <= 8) state[ch - 1] = v != 0 ? 1 : 0;
                } catch (NumberFormatException ignored) {
                }
            }
        } else if (line.startsWith("BOOT:")) {
            boot = resetWord(line);
            markEvent("boot: " + boot);
        } else if (line.startsWith("W:")) {
            Log.w(TAG, "uno warning: " + line);
            markEvent("warn: " + line.substring(2));
        } else if (line.startsWith("E:")) {
            Log.w(TAG, "uno error: " + line);
            markEvent("error: " + line.substring(2));
        }
    }

    private void markEvent(String what) {
        evt = safe(what);
        evtSeq++;
    }

    /** Printable ASCII only, no quotes or backslashes, so it is safe inside JSON. */
    private static String safe(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 48; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c <= 0x7E && c != '"' && c != '\\') b.append(c);
        }
        return b.toString();
    }

    /** "BOOT:rat-rod-relay r=BOR" -> "brown-out" */
    private static String resetWord(String line) {
        int i = line.indexOf("r=");
        if (i < 0 || i + 5 > line.length()) return "unknown";
        String c = line.substring(i + 2, i + 5);
        if ("POR".equals(c)) return "power-on";
        if ("BOR".equals(c)) return "brown-out";
        if ("WDT".equals(c)) return "watchdog";
        if ("EXT".equals(c)) return "reset";
        return safe(c);
    }

    @Override
    public void onRunError(Exception e) {
        Log.w(TAG, "io thread died", e);
        close();
    }
}
