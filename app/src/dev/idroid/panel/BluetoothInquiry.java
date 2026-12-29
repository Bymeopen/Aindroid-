// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.MacAddress;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** A single foreground BR/EDR inquiry, scoped to the guest's open socket. */
final class BluetoothInquiry extends BroadcastReceiver {
    // ACTION_FOUND carries the class, but Android may resolve the name later.
    private static final class Sighting {
        int cod = -1;  // absent, distinct from an all-zero 24-bit Class of Device
        int rssi;  // zero, as for an active output, until Android supplies a measurement

        void updateClass(BluetoothClass cls) {
            if (cls == null) return;
            int value = deviceClass(cls);
            // A zero class can be resolved later. Never lose a known class to it.
            if (cod < 0 || value != 0) cod = value;
        }
    }

    private final FileDescriptor fd;
    private final BluetoothDiscovery.AudioPeers<BluetoothDevice> audio;
    // The connected output reported by routeActive; an earlier sighting of
    // the same headset is still a routed selection, never a new bond.
    private final BluetoothDevice routedDevice;
    private final Map<BluetoothDevice, Sighting> found = new HashMap<>();
    // onReceive runs on the main thread while routeActive runs on the
    // inquiry worker: sighting publication and segmented selection share it.
    private final Object lock = new Object();
    private final boolean observeAccessory;
    private volatile boolean started, stopped, finished, routePending;
    private volatile int broadcasts, classic, missingRssi, forwarded;

    private BluetoothInquiry(FileDescriptor fd, BluetoothDiscovery.AudioPeers<BluetoothDevice> audio,
                             boolean observeAccessory, BluetoothDevice routedDevice) {
        this.fd = fd;
        this.audio = audio;
        this.observeAccessory = observeAccessory;
        this.routedDevice = routedDevice;
    }

    // A phone keeps headsets, watches and other LE peers connected all day.
    // Inquiry shares the radio with those links (the controller time-slices
    // BR/EDR inquiry with page and service slots), so only a disabled adapter,
    // another discovery or an active voice call keeps it from starting.
    // Never return the adapter's list of bonds.
    static String inquiryBlockReason(Context context, BluetoothAdapter adapter) {
        if (!adapter.isEnabled()) return "adapter off";
        if (adapter.isDiscovering()) return "already discovering";
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio != null && (audio.getMode() == AudioManager.MODE_IN_CALL
                || audio.getMode() == AudioManager.MODE_IN_COMMUNICATION)) return "voice call";
        return null;
    }

    // Visibility offers and outgoing bonds keep the idle-adapter policy:
    // they wait while another discovery or an established profile link
    // occupies the adapter.
    static boolean idle(Context context, BluetoothAdapter adapter) {
        if (!adapter.isEnabled() || adapter.isDiscovering()
                || adapter.getProfileConnectionState(BluetoothProfile.A2DP) != BluetoothProfile.STATE_DISCONNECTED
                || adapter.getProfileConnectionState(BluetoothProfile.HEADSET) != BluetoothProfile.STATE_DISCONNECTED)
            return false;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        if (manager == null || !manager.getConnectedDevices(BluetoothProfile.GATT).isEmpty()
                || !manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).isEmpty()) return false;
        if (Build.VERSION.SDK_INT >= 37) {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                if (device.isConnected(BluetoothDevice.TRANSPORT_BREDR)
                        || device.isConnected(BluetoothDevice.TRANSPORT_LE)) return false;
            }
        }
        return true;
    }

    static void scan(Context context, StructPollfd[] fds, BluetoothDiscovery inquiry,
                     BluetoothPairing pairing, long requested) throws ErrnoException {
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null) return;
        BluetoothDiscovery.AudioPeers<BluetoothDevice> audio = pairing.audio;
        boolean observeAccessory = Build.VERSION.SDK_INT >= 36 && Kernel.carPlayBluetooth();
        // Android 17 can already route media to a connected A2DP output.
        // Report that output after the first inquiry interval, as before,
        // but let the inquiry run as well for other devices.
        boolean routed = Build.VERSION.SDK_INT >= 37
                && adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED;
        BluetoothInquiry receiver = new BluetoothInquiry(fds[0].fd, audio, observeAccessory,
                routed ? BluetoothOutput.active(context, adapter) : null);
        receiver.routePending = routed;
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_CLASS_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        // The Bluetooth service can run outside the system UID. Require the
        // sender (not the panel) to hold the platform Bluetooth permission.
        context.registerReceiver(receiver, filter, Manifest.permission.BLUETOOTH_PRIVILEGED, null,
                Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0);
        try {
            String reason = inquiryBlockReason(context, adapter);
            if (reason == null && !receiver.stopped && Os.poll(fds, 0) == 0) {
                String refused = inquiry.tryStartReason(SystemClock.elapsedRealtime(), adapter::startDiscovery);
                receiver.started = refused == null;
                if (refused != null) reason = refused;
            }
            if (reason != null) Log.i("iDroidBluetooth", "Classic discovery skipped: " + reason);
            // Keep the headset's original one-interval delay. The local
            // accessory and the routed headset have separate selection state.
            // A broadcast that stops the inquiry does not cancel this report.
            if (routed) {
                try {
                    if (Os.poll(fds, 1280) == 0) receiver.routeActive(fds, context, adapter);
                } finally {
                    receiver.routePending = false;
                    if (receiver.stopped && !observeAccessory)
                        Os.shutdown(fds[0].fd, OsConstants.SHUT_RDWR);
                }
            }
            // An existing link may prevent a radio inquiry. The accessory
            // socket can still arrive, including after ACTION_ACL_CONNECTED.
            if (observeAccessory) receiver.awaitAccessory(fds, adapter, pairing, requested);
            else if (receiver.started) Os.poll(fds, BluetoothDiscovery.SCAN_MS);
        } finally {
            receiver.stopped = true;
            context.unregisterReceiver(receiver);
            receiver.cancelRadio(adapter);
        }
    }

    // Report the active encrypted A2DP output with the placeholder RSSI zero.
    // An inquiry sighting of the same headset may arrive first: whatever was
    // sent is still registered as the routed selection and never sent twice.
    // AudioPeers.route keeps the first publication time of that output, so
    // a tap before this delayed report keeps its routed selection.
    private void routeActive(StructPollfd[] fds, Context context, BluetoothAdapter adapter)
            throws ErrnoException {
        BluetoothDevice device = BluetoothOutput.active(context, adapter);
        BluetoothClass cls = device == null ? null : device.getBluetoothClass();
        if (cls == null || cls.getMajorDeviceClass() != BluetoothClass.Device.Major.AUDIO_VIDEO) return;
        byte[] record = BluetoothDiscovery.accessory(MacAddress.fromString(device.getAddress()).toByteArray(),
                deviceClass(cls), 0, device.getName());
        if (record == null) return;
        synchronized (lock) {
            // A null value marks a sent sighting; containsKey separates it
            // from a device that has not been seen at all.
            boolean sent = found.containsKey(device) && found.get(device) == null;
            if (!sent) {
                if (!write(fds, record)) return;
                found.put(device, null);
                ++forwarded;
            }
            audio.route(record, SystemClock.elapsedRealtime());
        }
    }

    private void cancelRadio(BluetoothAdapter adapter) {
        if (!started) return;
        started = false;
        if (!finished) adapter.cancelDiscovery();
        Log.i("iDroidBluetooth", "Classic discovery: found=" + broadcasts + " classic=" + classic
                + " missingRssi=" + missingRssi + " forwarded=" + forwarded);
    }

    private static boolean write(StructPollfd[] fds, byte[] record) throws ErrnoException {
        try {
            return Os.poll(fds, 0) == 0 && Os.write(fds[0].fd, record, 0, record.length) == record.length;
        } catch (IOException ignored) {
            return false;
        }
    }

    private void awaitAccessory(StructPollfd[] fds, BluetoothAdapter adapter, BluetoothPairing pairing,
                                long requested) throws ErrnoException {
        for (;;) {
            if (stopped) cancelRadio(adapter);
            long now = SystemClock.elapsedRealtime();
            int wait = BluetoothDiscovery.accessoryWait(requested, now);
            if (wait == 0) return;
            if (now - requested >= 1280) {
                BluetoothCarPlay.Candidate candidate = pairing.carCandidate();
                if (candidate != null) {
                    if (write(fds, candidate.record)) candidate.reported();
                    return;
                }
            }
            if (Os.poll(fds, wait) != 0) return;
        }
    }

    static int deviceClass(BluetoothClass cls) {
        int cod = cls.getDeviceClass();
        for (int bit = 1 << 13; bit < 1 << 24; bit <<= 1)
            if (cls.hasService(bit)) cod |= bit;
        return cod;
    }

    @Override public void onReceive(Context context, Intent intent) {
        synchronized (lock) {
            if (stopped) return;
            String action = intent.getAction();
            try {
                if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    // Another discovery's finish says nothing about ours or
                    // about the pending active-output report.
                    if (!started) return;
                    finished = true;
                    stopped = true;
                    if (!observeAccessory && !routePending) Os.shutdown(fd, OsConstants.SHUT_RDWR);
                    return;
                }
                if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                        || BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                        || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                    stopped = true;
                    boolean adapter = BluetoothAdapter.ACTION_STATE_CHANGED.equals(action);
                    if (adapter || (!observeAccessory && !routePending))
                        Os.shutdown(fd, OsConstants.SHUT_RDWR);
                    return;
                }
                if (!started) return;
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device == null) return;
                Sighting seen = found.get(device);
                if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                    ++broadcasts;
                    // API 36.1+ reports the transport of this sighting.
                    // Older versions only expose the remote's supported transports.
                    int type = intent.getIntExtra(BluetoothDevice.EXTRA_DISCOVERY_RESULT_TYPE,
                            BluetoothDevice.DEVICE_TYPE_UNKNOWN);
                    if (type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) type = device.getType();
                    if (type != BluetoothDevice.DEVICE_TYPE_CLASSIC && type != BluetoothDevice.DEVICE_TYPE_DUAL) return;
                    ++classic;
                    // EXTRA_RSSI is optional. A malformed or out-of-range measurement
                    // is still invalid, and a later omission must not erase a real one.
                    boolean measured = intent.hasExtra(BluetoothDevice.EXTRA_RSSI);
                    int signal = measured ? intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE) : 0;
                    if (signal < -127 || signal > 20) return;
                    if (!measured) ++missingRssi;
                    if (seen == null) {
                        // A null entry marks a result already sent.
                        if (found.containsKey(device) || found.size() >= 255) return;
                        seen = new Sighting();
                        found.put(device, seen);
                    }
                    if (measured) seen.rssi = signal;
                }
                if (seen == null) return;
                seen.updateClass(intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS));
                if (seen.cod <= 0) seen.updateClass(device.getBluetoothClass());
                if (seen.cod < 0) return;
                String name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                if (name == null) name = device.getName();
                if (name == null) return;
                byte[] packet = BluetoothDiscovery.accessory(MacAddress.fromString(device.getAddress()).toByteArray(),
                        seen.cod, seen.rssi, name);
                if (packet != null && !stopped && Os.write(fd, packet, 0, packet.length) == packet.length) {
                    found.put(device, null);
                    ++forwarded;
                    long now = SystemClock.elapsedRealtime();
                    // An early sighting of the active A2DP output is already
                    // the routed selection; a tap before the delayed report
                    // must reuse that connection instead of starting a bond.
                    if (device.equals(routedDevice)
                            && (seen.cod & 0x1f00) == BluetoothClass.Device.Major.AUDIO_VIDEO)
                        audio.route(packet, now);
                    else
                        audio.report(packet, device, now);
                }
            } catch (ErrnoException | IOException | RuntimeException ignored) {
                // Permission revoked, late callback or full socket. Never log the device.
            }
        }
    }
}
