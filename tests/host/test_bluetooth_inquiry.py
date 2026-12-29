# SPDX-License-Identifier: GPL-3.0-or-later
"""Replay Android broadcasts and the 24B156 inquiry deadline without a radio."""

from pathlib import Path
import subprocess
import tempfile
import unittest


PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"

STUBS = {
    "android.Manifest": 'public static class permission { public static final String BLUETOOTH_PRIVILEGED = ""; }',
    "android.os.Build": "public static class VERSION { public static int SDK_INT = 37; }",
    "android.os.SystemClock": "public static long now; public static long elapsedRealtime() { return now; }",
    "android.content.Context": """
        public static final int RECEIVER_EXPORTED = 1;
        public static BroadcastReceiver listener;
        public <T> T getSystemService(Class<T> type) {
            if (type == android.media.AudioManager.class) return type.cast(new android.media.AudioManager());
            return type.cast(new android.bluetooth.BluetoothManager());
        }
        public void registerReceiver(BroadcastReceiver r, IntentFilter f, String p, Object h, int flags) { listener=r; }
        public void unregisterReceiver(BroadcastReceiver r) { listener=null; }
    """,
    "android.media.AudioManager": """
        public static final int MODE_NORMAL=0, MODE_IN_CALL=2, MODE_IN_COMMUNICATION=3;
        public static int mode;
        public int getMode() { return mode; }
    """,
    "android.content.BroadcastReceiver": "public void onReceive(Context c, Intent i) {}",
    "android.content.Intent": """
        private final String action;
        private final java.util.Map<String, Object> extras = new java.util.HashMap<>();
        public Intent(String action) { this.action = action; }
        public String getAction() { return action; }
        public Intent putExtra(String name, Object value) { extras.put(name, value); return this; }
        public boolean hasExtra(String name) { return extras.containsKey(name); }
        @SuppressWarnings("unchecked")
        public <T> T getParcelableExtra(String name) { return (T) extras.get(name); }
        public String getStringExtra(String name) { return (String) extras.get(name); }
        public int getIntExtra(String name, int fallback) {
            return extras.get(name) instanceof Integer ? (Integer) extras.get(name) : fallback;
        }
        public short getShortExtra(String name, short fallback) {
            return extras.get(name) instanceof Short ? (Short) extras.get(name) : fallback;
        }
    """,
    "android.content.IntentFilter": "public IntentFilter(String action) {} public void addAction(String action) {}",
    "android.bluetooth.BluetoothManager": """
        public static boolean gatt;
        public java.util.List<BluetoothDevice> getConnectedDevices(int p) {
            return gatt && (p == 7 || p == 8) ? java.util.Collections.singletonList(new BluetoothDevice())
                    : java.util.Collections.emptyList();
        }
    """,
    "android.bluetooth.BluetoothProfile": """
        public static final int A2DP=2, HEADSET=1, GATT=7, GATT_SERVER=8, STATE_CONNECTED=2, STATE_DISCONNECTED=0;
    """,
    "android.bluetooth.BluetoothAdapter": """
        public static final String ACTION_CONNECTION_STATE_CHANGED="changed", ACTION_DISCOVERY_FINISHED="finished",
            ACTION_STATE_CHANGED="state";
        public static int connected;
        public static long started, cancelled;
        public static boolean bonded, discovering, reject;
        public boolean isEnabled() { return true; }
        public int getProfileConnectionState(int profile) { return profile == connected ? 2 : 0; }
        public java.util.Set<BluetoothDevice> getBondedDevices() {
            return bonded ? java.util.Collections.singleton(new BluetoothDevice()) : java.util.Collections.emptySet();
        }
        public boolean isDiscovering() { return discovering; }
        public boolean startDiscovery() {
            if (reject) return false;
            started = android.os.SystemClock.now;
            return true;
        }
        public void cancelDiscovery() { cancelled = android.os.SystemClock.now; }
    """,
    "android.bluetooth.BluetoothDevice": """
        public static final int TRANSPORT_BREDR=1, TRANSPORT_LE=2, DEVICE_TYPE_UNKNOWN=0, DEVICE_TYPE_CLASSIC=1,
            DEVICE_TYPE_LE=2, DEVICE_TYPE_DUAL=3;
        public static final String ACTION_FOUND="found", ACTION_NAME_CHANGED="name", ACTION_CLASS_CHANGED="class",
            ACTION_ACL_CONNECTED="acl", EXTRA_DEVICE="device", EXTRA_DISCOVERY_RESULT_TYPE="type", EXTRA_RSSI="rssi",
            EXTRA_NAME="name", EXTRA_CLASS="class";
        private final String address;
        public BluetoothDevice() { this("01:02:03:04:05:06"); }
        public BluetoothDevice(String address) { this.address = address; }
        public boolean equals(Object o) {
            return o instanceof BluetoothDevice && address.equals(((BluetoothDevice)o).address);
        }
        public int hashCode() { return address.hashCode(); }
        public static boolean linked;
        public boolean isConnected(int transport) { return linked; }
        public BluetoothClass cls = new BluetoothClass();
        public String name = "test";
        public BluetoothClass getBluetoothClass() { return cls; }
        public String getName() { return name; }
        public String getAddress() { return address; }
        public int getType() { return DEVICE_TYPE_CLASSIC; }
    """,
    "android.bluetooth.BluetoothClass": """
        public static class Device { public static class Major { public static final int AUDIO_VIDEO=1024; } }
        private final int cod;
        public BluetoothClass() { this(0x240418); }
        public BluetoothClass(int value) { cod = value; }
        public int getMajorDeviceClass() { return cod & 0x1f00; }
        public int getDeviceClass() { return cod & 0x1ffc; }
        public boolean hasService(int bit) { return (cod & bit) != 0; }
    """,
    "android.net.MacAddress": """
        public static MacAddress fromString(String value) { return new MacAddress(); }
        public byte[] toByteArray() { return new byte[]{1,2,3,4,5,6}; }
    """,
    "android.system.ErrnoException": "",
    "android.system.StructPollfd": "public java.io.FileDescriptor fd = new java.io.FileDescriptor();",
    "android.system.OsConstants": "public static final int SHUT_RDWR=2;",
    "android.util.Log": """
        public static String last;
        public static int i(String tag, String message) { last = message; return 0; }
    """,
    "android.system.Os": """
        public static boolean shortWrite, acl, ended, early;
        public static long written;
        public static Runnable tap;
        public static final java.util.List<byte[]> packets = new java.util.ArrayList<>();
        public static final java.util.List<android.content.Intent> broadcasts = new java.util.ArrayList<>();
        public static int poll(StructPollfd[] fds, int timeout) throws ErrnoException {
            if (timeout > 0 && early) {
                for (android.content.Intent i : broadcasts) android.content.Context.listener.onReceive(null, i);
                broadcasts.clear();
                if (tap != null) { Runnable r = tap; tap = null; r.run(); }
            }
            android.os.SystemClock.now += timeout;
            if (timeout > 0 && !early) {
                for (android.content.Intent i : broadcasts) android.content.Context.listener.onReceive(null, i);
                broadcasts.clear();
            }
            if (acl && android.os.SystemClock.now >= 2000) {
                acl = false;
                android.content.Context.listener.onReceive(null,
                        new android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED));
            }
            return ended || android.os.SystemClock.now >= 5120 ? 1 : 0;
        }
        public static void shutdown(java.io.FileDescriptor fd, int how) throws ErrnoException { ended=true; }
        public static int write(java.io.FileDescriptor fd, byte[] b, int offset, int size)
                throws java.io.IOException, ErrnoException {
            written = android.os.SystemClock.now;
            if (!shortWrite) packets.add(java.util.Arrays.copyOfRange(b, offset, offset + size));
            return shortWrite ? size-1 : size;
        }
    """,
    "dev.idroid.panel.Kernel": "static boolean carPlay = true; static boolean carPlayBluetooth() { return carPlay; }",
    "dev.idroid.panel.BluetoothLink": """
        static android.bluetooth.BluetoothAdapter adapter(android.content.Context c) {
            return new android.bluetooth.BluetoothAdapter();
        }
    """,
    "dev.idroid.panel.BluetoothOutput": """
        static android.bluetooth.BluetoothDevice active(android.content.Context c, android.bluetooth.BluetoothAdapter a) {
            return new android.bluetooth.BluetoothDevice();
        }
    """,
    "dev.idroid.panel.BluetoothCarPlay": """
        static class Candidate {
            byte[] record = new byte[14];
            boolean sent;
            void reported() { sent=true; }
        }
    """,
    "dev.idroid.panel.BluetoothPairing": """
        BluetoothDiscovery.AudioPeers<android.bluetooth.BluetoothDevice> audio = new BluetoothDiscovery.AudioPeers<>();
        BluetoothCarPlay.Candidate candidate;
        BluetoothCarPlay.Candidate carCandidate() { return android.os.SystemClock.now >= 3100 ? candidate : null; }
    """,
}

DRIVER = """package dev.idroid.panel;
import android.bluetooth.*;
import static android.bluetooth.BluetoothDevice.*;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.system.*;

public class InquiryReplay {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void results(BluetoothDevice device, Integer expectedRssi, Intent... events) throws Exception {
        SystemClock.now = 350;
        BluetoothAdapter.connected = 0;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.packets.clear();
        Os.broadcasts.clear();
        java.util.Collections.addAll(Os.broadcasts, events);
        BluetoothPairing pairing = new BluetoothPairing();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        check(Context.listener == null && Os.broadcasts.isEmpty());
        check(Os.packets.size() == (expectedRssi == null ? 0 : 1));
        if (expectedRssi != null) {
            byte[] packet = Os.packets.get(0);
            check(packet[6] == 0x18 && packet[7] == 0x04 && packet[8] == 0x24);
            check(packet[9] == expectedRssi);
            check("Headset".equals(new String(packet, 10, packet.length - 10, java.nio.charset.StandardCharsets.UTF_8)));
        }
        byte[] request = {'C',1,2,3,4,5,6};
        check(pairing.audio.take(request, SystemClock.now) == null);
        pairing.audio.input(SystemClock.now + 1);
        BluetoothDevice selected = pairing.audio.take(request, SystemClock.now + 2);
        check(expectedRssi == null ? selected == null : device.equals(selected));
    }
    private static void sightings() throws Exception {
        BluetoothDevice device = new BluetoothDevice();
        device.name = null;
        device.cls = null;
        Intent found = new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass()).putExtra(EXTRA_NAME, "Headset");
        // Android can deliver a different BluetoothDevice object for the same address.
        BluetoothDevice update = new BluetoothDevice(device.getAddress());
        update.cls = null;
        Intent named = new Intent(ACTION_NAME_CHANGED).putExtra(EXTRA_DEVICE, update).putExtra(EXTRA_NAME, "Headset");
        results(device, 0, found, found, named); // optional RSSI, repeated sightings
        check("Classic discovery: found=2 classic=2 missingRssi=2 forwarded=1".equals(android.util.Log.last));
        results(device, null, named); // a late name alone cannot create a sighting in another scan
        Intent measured = new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass()).putExtra(EXTRA_RSSI, (short)-74);
        results(device, -74, measured, named); // no class in the name update or the getter
        update.cls = new BluetoothClass(0);
        results(device, -74, measured, named); // an empty getter must not replace the broadcast class
        Intent unresolved = new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass(0)).putExtra(EXTRA_RSSI, (short)-66);
        update.cls = new BluetoothClass();
        results(device, -66, unresolved, named); // a later getter can resolve an initially empty class
        update.cls = null;
        results(device, -66, measured, unresolved, named); // a zero broadcast must not erase a known class
        results(device, -74, measured, found); // missing RSSI must not erase a measurement
        results(device, -57, found.putExtra(EXTRA_RSSI, (short)-57));
        results(device, null, found.putExtra(EXTRA_RSSI, (short)127), named);
        results(device, null, found.putExtra(EXTRA_RSSI, (short)-128), named);
        results(device, null, found.putExtra(EXTRA_RSSI, "bad"), named);
        Intent unnamed = new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass());
        results(device, 0, unnamed, named);
        results(device, null, unnamed, new Intent(ACTION_NAME_CHANGED)
                .putExtra(EXTRA_DEVICE, new BluetoothDevice("01:02:03:04:05:07")).putExtra(EXTRA_NAME, "Headset"));
        results(device, -61, unnamed, found.putExtra(EXTRA_RSSI, (short)-61));
        results(device, null, unnamed.putExtra(EXTRA_DISCOVERY_RESULT_TYPE, DEVICE_TYPE_LE), named);
    }
    private static void scan(int profile, boolean car, boolean shortWrite) throws Exception {
        scan(profile, car, shortWrite, android.media.AudioManager.MODE_NORMAL);
    }
    private static void scan(int profile, boolean car, boolean shortWrite, int audioMode) throws Exception {
        SystemClock.now = 350; // BluetoothLink's debounce
        BluetoothAdapter.connected = profile;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        Os.shortWrite = shortWrite;
        Os.ended = false;
        Os.acl = car && profile == 0;
        Os.packets.clear();
        Os.broadcasts.clear();
        android.media.AudioManager.mode = audioMode;
        android.util.Log.last = null;
        BluetoothPairing pairing = new BluetoothPairing();
        if (car) pairing.candidate = new BluetoothCarPlay.Candidate();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        check(Context.listener == null);
        boolean call = audioMode != android.media.AudioManager.MODE_NORMAL;
        check(BluetoothAdapter.started == (call ? -1 : 350));
        if (call) {
            // A voice call is the only link state that keeps inquiry from starting.
            check("Classic discovery skipped: voice call".equals(android.util.Log.last));
            // Without a radio inquiry, only the routed A2DP output is still reported.
            check(Os.written == (profile == BluetoothProfile.A2DP && !car ? 350 + 1280 : -1));
            check(BluetoothAdapter.cancelled == -1);
            return;
        }
        if (car) {
            check(Os.written >= 3100 && Os.written < 5120);
            check(pairing.candidate.sent != shortWrite);
            if (profile == 0) check(BluetoothAdapter.cancelled < 3100);
        } else if (profile == BluetoothProfile.A2DP) {
            // The routed headset is reported after one interval and the inquiry still runs.
            check(Os.written == 350 + 1280);
            check(BluetoothAdapter.cancelled >= 5120);
        } else {
            check(Os.written == -1 && BluetoothAdapter.cancelled >= 5120);
        }
    }
    private static void routedSighting(boolean named) throws Exception {
        android.os.Build.VERSION.SDK_INT = 37;
        SystemClock.now = 350;
        BluetoothAdapter.connected = BluetoothProfile.A2DP;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        Kernel.carPlay = true;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.packets.clear();
        Os.broadcasts.clear();
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        BluetoothDevice device = new BluetoothDevice();
        if (!named) device.name = null;
        Intent found = new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass());
        Os.broadcasts.add(found);
        BluetoothPairing pairing = new BluetoothPairing();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        // One record, whether the radio sighting arrived first or not.
        check(Os.packets.size() == 1);
        check(BluetoothAdapter.started == 350 && BluetoothAdapter.cancelled >= 5120);
        byte[] request = {'C',1,2,3,4,5,6};
        pairing.audio.input(SystemClock.now + 1);
        check(pairing.audio.routed(request, SystemClock.now + 2));
        check(pairing.audio.take(request, SystemClock.now + 2) == null);
    }
    private static void routedEarlyTap() throws Exception {
        android.os.Build.VERSION.SDK_INT = 37;
        SystemClock.now = 350;
        BluetoothAdapter.connected = BluetoothProfile.A2DP;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        Kernel.carPlay = true;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.packets.clear();
        Os.broadcasts.clear();
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        final byte[] request = {'C',1,2,3,4,5,6};
        final BluetoothPairing pairing = new BluetoothPairing();
        BluetoothDevice device = new BluetoothDevice();
        Os.broadcasts.add(new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_CLASS, new BluetoothClass()));
        final long[] tapAt = new long[1];
        Os.early = true;
        Os.tap = () -> {
            // The sighting was sent during the 1280ms delay, before routeActive.
            tapAt[0] = SystemClock.now + 2;
            pairing.audio.input(tapAt[0]);
            check(pairing.audio.routed(request, tapAt[0]));
            check(pairing.audio.take(request, tapAt[0]) == null);
        };
        try {
            BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()},
                    new BluetoothDiscovery(), pairing, 0);
        } finally {
            Os.early = false;
            Os.tap = null;
        }
        // One record; the delayed route check keeps the tap's routed selection.
        check(Os.packets.size() == 1);
        check(pairing.audio.routed(request, tapAt[0]));
        check(pairing.audio.take(request, tapAt[0]) == null);
    }
    private static void routedExternalDiscovery(boolean carPlay) throws Exception {
        android.os.Build.VERSION.SDK_INT = 37;
        SystemClock.now = 350;
        BluetoothAdapter.connected = BluetoothProfile.A2DP;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        BluetoothAdapter.discovering = true;
        BluetoothAdapter.reject = false;
        Kernel.carPlay = carPlay;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.packets.clear();
        Os.broadcasts.clear();
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        Os.broadcasts.add(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
        BluetoothPairing pairing = new BluetoothPairing();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        // The other discovery's end must not suppress the active-output report
        // or shut the guest socket down before it is sent.
        check(BluetoothAdapter.started == -1);
        check(!Os.ended);
        check(Os.packets.size() == 1);
        check("Classic discovery skipped: already discovering".equals(android.util.Log.last));
        byte[] request = {'C',1,2,3,4,5,6};
        pairing.audio.input(SystemClock.now + 1);
        check(pairing.audio.routed(request, SystemClock.now + 2));
        check(pairing.audio.take(request, SystemClock.now + 2) == null);
        BluetoothAdapter.discovering = false;
        Kernel.carPlay = true;
    }
    private static void routedDuringStop(boolean finished) throws Exception {
        android.os.Build.VERSION.SDK_INT = 37;
        SystemClock.now = 350;
        BluetoothAdapter.connected = BluetoothProfile.A2DP;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = Os.written = -1;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        Kernel.carPlay = false;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.packets.clear();
        Os.broadcasts.clear();
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        Os.broadcasts.add(new Intent(finished ? BluetoothAdapter.ACTION_DISCOVERY_FINISHED
                : BluetoothDevice.ACTION_ACL_CONNECTED));
        BluetoothPairing pairing = new BluetoothPairing();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(), pairing, 0);
        // A stop event during the delay still lets the active-output report out.
        check(BluetoothAdapter.started == 350);
        check(Os.packets.size() == 1);
        check(Os.written == 350 + 1280);
        check(Os.ended);
        byte[] request = {'C',1,2,3,4,5,6};
        pairing.audio.input(SystemClock.now + 1);
        check(pairing.audio.routed(request, SystemClock.now + 2));
        check(pairing.audio.take(request, SystemClock.now + 2) == null);
        Kernel.carPlay = true;
    }
    private static void refusals() throws Exception {
        BluetoothAdapter.connected = 0;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        Kernel.carPlay = true;
        Os.shortWrite = Os.ended = Os.acl = false;
        Os.broadcasts.clear();
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        BluetoothDiscovery shared = new BluetoothDiscovery();
        for (int i = 0; i < 4; i++) {
            SystemClock.now = 350;
            BluetoothAdapter.started = BluetoothAdapter.cancelled = -1;
            Os.packets.clear();
            BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, shared,
                    new BluetoothPairing(), 0);
            if (i < 3) {
                check(BluetoothAdapter.started == 350);
            } else {
                check(BluetoothAdapter.started == -1);
                check("Classic discovery skipped: rate limited".equals(android.util.Log.last));
            }
        }
        SystemClock.now = 350;
        BluetoothAdapter.started = BluetoothAdapter.cancelled = -1;
        BluetoothAdapter.reject = true;
        Os.packets.clear();
        BluetoothInquiry.scan(new Context(), new StructPollfd[]{new StructPollfd()}, new BluetoothDiscovery(),
                new BluetoothPairing(), 0);
        check(BluetoothAdapter.started == -1);
        check("Classic discovery skipped: startDiscovery refused".equals(android.util.Log.last));
        BluetoothAdapter.reject = false;
    }
    private static void eligibility() {
        android.os.Build.VERSION.SDK_INT = 37;
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
        BluetoothAdapter.discovering = BluetoothAdapter.reject = false;
        BluetoothAdapter.bonded = BluetoothDevice.linked = false;
        android.bluetooth.BluetoothManager.gatt = false;
        BluetoothAdapter.connected = 0;
        check(BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter()) == null);
        check(BluetoothInquiry.idle(new Context(), new BluetoothAdapter()));
        // Inquiry may run alongside established profile and bonded links;
        // visibility offers and outgoing bonds keep the idle-adapter policy.
        for (int profile : new int[]{BluetoothProfile.A2DP, BluetoothProfile.HEADSET}) {
            BluetoothAdapter.connected = profile;
            check(BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter()) == null);
            check(!BluetoothInquiry.idle(new Context(), new BluetoothAdapter()));
        }
        BluetoothAdapter.connected = 0;
        android.bluetooth.BluetoothManager.gatt = true;
        check(BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter()) == null);
        check(!BluetoothInquiry.idle(new Context(), new BluetoothAdapter()));
        android.bluetooth.BluetoothManager.gatt = false;
        BluetoothAdapter.bonded = BluetoothDevice.linked = true;
        check(BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter()) == null);
        check(!BluetoothInquiry.idle(new Context(), new BluetoothAdapter()));
        BluetoothAdapter.bonded = BluetoothDevice.linked = false;
        BluetoothAdapter.discovering = true;
        check("already discovering".equals(
                BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter())));
        check(!BluetoothInquiry.idle(new Context(), new BluetoothAdapter()));
        BluetoothAdapter.discovering = false;
        android.media.AudioManager.mode = android.media.AudioManager.MODE_IN_CALL;
        check("voice call".equals(
                BluetoothInquiry.inquiryBlockReason(new Context(), new BluetoothAdapter())));
        android.media.AudioManager.mode = android.media.AudioManager.MODE_NORMAL;
    }
    public static void main(String[] args) throws Exception {
        eligibility();
        scan(0, false, false);
        scan(BluetoothProfile.A2DP, false, false);
        scan(BluetoothProfile.HEADSET, false, false);
        // Connected BLE peers, a GATT client/server and API 37 bonded links no longer block.
        android.bluetooth.BluetoothManager.gatt = true;
        scan(0, false, false);
        android.bluetooth.BluetoothManager.gatt = false;
        BluetoothAdapter.bonded = BluetoothDevice.linked = true;
        scan(0, false, false);
        BluetoothAdapter.bonded = BluetoothDevice.linked = false;
        // A voice call still holds the radio.
        scan(0, false, false, android.media.AudioManager.MODE_IN_CALL);
        scan(BluetoothProfile.A2DP, false, false, android.media.AudioManager.MODE_IN_COMMUNICATION);
        android.os.Build.VERSION.SDK_INT = 31;
        sightings();
        android.os.Build.VERSION.SDK_INT = 36;
        sightings();
        scan(0, true, false);
        scan(BluetoothProfile.HEADSET, true, false);
        scan(BluetoothProfile.HEADSET, true, true);
        routedSighting(true);
        routedSighting(false);
        routedEarlyTap();
        routedExternalDiscovery(false);
        routedExternalDiscovery(true);
        routedDuringStop(false);
        routedDuringStop(true);
        refusals();
    }
}
"""


class BluetoothInquiryTest(unittest.TestCase):
    def test_sightings_and_guest_deadline(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for qualified, body in STUBS.items():
                package, name = qualified.rsplit(".", 1)
                base = " extends Exception" if name == "ErrnoException" else ""
                (folder / (name + ".java")).write_text(f"package {package}; public class {name}{base} {{{body}}}\n")
            (folder / "InquiryReplay.java").write_text(DRIVER)
            sources = [PANEL / "BluetoothDiscovery.java", PANEL / "BluetoothInquiry.java"]
            subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", tmp,
                            *folder.glob("*.java"), *sources], check=True)
            subprocess.run(["java", "-cp", tmp, "dev.idroid.panel.InquiryReplay"], check=True, timeout=15)
