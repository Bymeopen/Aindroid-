// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.params.MeteringRectangle;
import android.util.Range;
import android.util.Rational;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;
import dev.idroid.panel.CameraSelection.Request;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    /** Settings switch, off by default: 60 fps for films that ask for them. */
    static final String FAST_FILMS = "camera_60fps";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames", android.os.Process.THREAD_PRIORITY_DISPLAY);
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket", android.os.Process.THREAD_PRIORITY_DISPLAY);
    private final Handler sender;
    /** Photos are decoded and merged behind what the preview and iOS need: it draws and stores them meanwhile. */
    private final HandlerThread jpegThread = new HandlerThread("camera-jpeg", 4);
    private final Handler jpegDecoder;
    private static final class FpsRequest {
        final int min, max;
        FpsRequest(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }
    private static final class Client {
        final LocalSocket socket;
        final int peerPid;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        /** Camera handler only. How long after it was taken the first frame was sent, in ns: iOS counts how late others are from there. */
        long firstAge = -1;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        final CameraMetering.Point point = new CameraMetering.Point();
        int bias;
        boolean scanning;
        int rotation;
        // Camera handler only. Tracks preview-only plain and flashed still captures independently.
        final CameraFlash.PreviewShotTracker previewShots = new CameraFlash.PreviewShotTracker();
        boolean retryingPreviewFlash;
        // Camera handler only. Shutters deferred during an AF scan survive pause/resume.
        final ArrayDeque<Integer> pendingStillShots = new ArrayDeque<>();
        // Camera handler only. Acquired JPEG stills still decoding or awaiting socket delivery.
        int inFlightJpegStills;
        // Set by camera-peer when the guest opts in to tag-2 scene metadata packets.
        volatile boolean sceneMetaEnabled;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        Boolean sentStillJpeg;
        Float userGuestZoom;
        volatile float maxGuestZoom = -1f;
        // Written only by the stream's socket reader thread; read by camera handler and mode 8 encoder.
        volatile FpsRequest requestedFps;
        // Written only by camera handler after validating the live Camera2 source and preview size.
        volatile boolean supportsHighFps;
        Client(LocalSocket socket, int peerPid, boolean front, boolean wide) {
            this.socket = socket;
            this.peerPid = peerPid;
            this.front = front;
            this.wide = wide;
        }
    }

    // Activities can overlap. Only the newest link may reclaim camera.sock.
    // A token avoids keeping the old Activity alive across recreation.
    private static Object listenerOwner;
    private final Object owner = new Object();
    private final File path;
    private boolean rebound;
    private LocalSocket bound;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private final List<LocalSocket> zoomPeers = new ArrayList<>();
    private long zoomEpoch;
    private volatile long currentZoomEpoch;
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final TorchLink.CameraTorch torch = this::setTorch;
    private boolean torchOn; // Camera handler only
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private CameraCharacteristics cameraInfo;
    private Source activeSource;
    private boolean cameraHasAutoFocus;
    private boolean cameraHasFlash;
    private float cameraAperture = 1.8f;
    private boolean stillReaderIsJpeg;
    private boolean previewDowngraded;
    private boolean stillDowngradedToYuv;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** Baseline CONTROL_ZOOM_RATIO of the selected source (e.g., 0.6x for ultra-wide), or null for 1x. */
    private Float baseZoomRatio;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** CONTROL_AE_TARGET_FPS_RANGE for high-FPS (> 30) preview/video requests, or null for default. */
    private android.util.Range<Integer> targetFpsRange;
    private int lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
    private int lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
    private CameraFlash.SceneMeta lastSceneMeta;
    private CameraFlash.SceneMeta lastSentSceneMeta;
    private int framesSinceSceneMeta;
    private int unstableAeFrames;
    private boolean lastKnownDarkScene;
    private boolean lastDarkCameraFront;
    private boolean afTimeoutScheduled;
    private final Runnable afCaptureTimeout = this::firePendingAfCaptures;
    private volatile Float pendingGuestZoom;
    private final Runnable applyZoomTask = this::applyPendingZoom;
    private String lastPhysicalId;
    // Camera handler only. The longest lens of the open logical camera, its ratio to the main one, and when the zoom last changed.
    private String teleId;
    private float teleRatio = 1;
    private long zoomedAt;
    private volatile boolean zooming;  // a zoom is on its way: a step with every frame
    private static final String ZOOM_FRAME = "zoom";
    private int zoomAhead;  // how many of those frames the camera has yet to give
    private int activeFlashCaptureMode;
    private boolean waitingForAePrecapture;
    private boolean deferredFocusRelease;
    private long precaptureTriggerFrame = -1;
    private final Runnable aePrecaptureTimeout = this::finishAePrecapture;
    private static final long AE_PRECAPTURE_TIMEOUT_MS = 1500;
    private final Runnable previewFlashTimeout = this::recoverPreviewFlash;
    private static final long PREVIEW_FLASH_TIMEOUT_MS = 3000;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;

    /** Steadies the preview stream with the gyroscope, or null. Then `reader` may be larger than `shown`, what the guest gets. */
    private volatile CameraSteady steady;
    private Size shown;
    /** Degrees the picture is turned, by the camera or by us. */
    private int turned;
    private static volatile boolean sourceRefused;
    /** Encoder sessions of the camera's own process: a recording is running while there is one. */
    private volatile int recordings;
    /** Camera handler only. The 4K pictures for films, where the user wants them and the camera has them. */
    private CameraFilm film;
    /** What the user set of the camera, as it was when this preview was opened. */
    private volatile CameraTune tune = CameraTune.now();
    /** Camera handler only. Frames sent, and how long iOS took to accept them, in ns. */
    private int written, lagging, uneven, backlog;
    /** The most drawn frames of a recording that wait for iOS, 4 MB each, and how far apart they go to it then. */
    private static final int WAITING = 14;
    private static final long CATCH_UP_NS = 16_000_000;
    private long writing, longestWrite, firstWrite, lastWrite;

    /** What was sent to iOS since the last time this was asked. */
    private String sent() {
        if (written == 0) return "";
        double seconds = (System.nanoTime() - firstWrite) / 1e9;
        String told = String.format(java.util.Locale.ROOT, "; before that %d frames sent in %.1f s, %d ms each and %d at most, %d over 100 ms late, %d unevenly spaced, up to %d waiting",
                written, seconds, writing / written / 1_000_000, longestWrite / 1_000_000, lagging, uneven, backlog);
        written = lagging = uneven = backlog = 0;
        writing = longestWrite = 0;
        return told;
    }
    /** When the preview was opened, and a photo last asked for, in uptime ms. */
    private volatile long openedAt, shotAt;

    /**
     * How long to wait between photos deleted in iOS, in ms, or -1 for not now. With each iOS's Camera reads its library anew and
     * the viewfinder stands still: not as it opens, nor beside a film or photos.
     */
    private long erasePause() {
        if (current == null || paused) return 300;
        long now = android.os.SystemClock.uptimeMillis();
        return recordings > 0 || now - openedAt < 30_000 || now - shotAt < 15_000 ? -1 : 4000;
    }

    private long lastExposure;
    // Camera handler only. The preview's sensitivity, and how many single JPEGs the still reader has yet to give.
    private Integer lastIso, lastBoost;
    private int singlesOut;
    private final java.util.HashSet<Long> burstTimes = new java.util.HashSet<>();  // the sensor's, of this session's bursts
    private Night night;  // the burst whose photos are coming, or null
    private boolean hurried;  // shutters pressed during a burst get single photos, or iOS would wait too long
    private Integer steadyLogged;  // the video stabilization the camera last reported
    private final CameraCaptureSession.CaptureCallback previewCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            CameraSteady to = steady;
            if (to != null) {
                to.timing(result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW));
                if (Build.VERSION.SDK_INT >= 30) to.zoomed(result.get(CaptureResult.SENSOR_TIMESTAMP), result.get(CaptureResult.CONTROL_ZOOM_RATIO));
            }
            Integer mode = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE);
            if (mode != null && !mode.equals(steadyLogged))
                Log.i("iDroidCamera", "video stabilization now " + (steadyLogged = mode) + " (0 off, 1 on, 2 whole stream)");
            if (s != session) return;
            if (ZOOM_FRAME.equals(req.getTag()) && zoomAhead > 0) zoomAhead--;
            if (zooming) applyPendingZoom();
            Long exposed = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (exposed != null) lastExposure = exposed;
            lastIso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            lastBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (af != null) {
                lastAfState = af;
            }
            Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
            if (ae != null) {
                lastAeState = ae;
            }
            maybeSendSceneMeta(result);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                String phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (phys != null && !phys.equals(lastPhysicalId)) {
                    lastPhysicalId = phys;
                    Log.i("iDroidCamera", "active physical camera -> " + phys
                            + (zoomRatio == null ? "" : " (zoom " + zoomRatio + ")"));
                }
            }
            if (waitingForAePrecapture) {
                if (precaptureTriggerFrame >= 0 && result.getFrameNumber() >= precaptureTriggerFrame
                        && ae != null && CameraFlash.isAePrecaptureDone(ae)) {
                    finishAePrecapture();
                }
                return;
            }
            if (af != null && activeFlashCaptureMode == 0) {
                Client active = activeClient;
                if (active != null && !active.pendingStillShots.isEmpty()
                        && af != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                        && af != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN && !lensComing()) {
                    firePendingAfCaptures();
                }
            }
        }
    };

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        LocalServerSocket server = null;
        CameraManager manager = null;
        boolean availabilityRegistered = false;
        try {
            server = bindListener(socket, false);
            thread.start();
            handler = new Handler(thread.getLooper());
            manager = activity.getSystemService(CameraManager.class);
            if (manager != null) {
                manager.registerAvailabilityCallback(availability, handler);
                availabilityRegistered = true;
            }
            socketThread.start();
            sender = new Handler(socketThread.getLooper());
            jpegThread.start();
            jpegDecoder = new Handler(jpegThread.getLooper());
            startListener(socket, server);
        } catch (IOException | RuntimeException e) {
            bound = null;
            if (availabilityRegistered && manager != null) {
                try { manager.unregisterAvailabilityCallback(availability); } catch (RuntimeException ignored) {}
            }
            if (thread.isAlive()) thread.quitSafely();
            if (socketThread.isAlive()) socketThread.quitSafely();
            if (jpegThread.isAlive()) jpegThread.quitSafely();
            if (server != null) try { server.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private LocalServerSocket bindListener(LocalSocket socket, boolean retry) throws IOException {
        synchronized (CameraLink.class) {
            if (retry && listenerOwner != owner) throw new IOException("Camera link superseded");
            path.delete();
            socket.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
            LocalServerSocket server = new LocalServerSocket(socket.getFileDescriptor());
            listenerOwner = owner;
            return server;
        }
    }

    private void startListener(LocalSocket socket, LocalServerSocket server) {
        bound = socket;
        Log.i("iDroidCamera", "listening on " + path);
        new Thread(() -> serve(socket, server), "camera-link").start();
    }

    // Reuse the existing workers and peer. Closing a connected iOS stream
    // here would freeze its preview even after the listener recovered.
    private synchronized void recoverListener() {
        if (closed || paused || bound != null) return;
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        LocalServerSocket server = null;
        try {
            server = bindListener(socket, true);
            startListener(socket, server);
        } catch (IOException | RuntimeException e) {
            bound = null;
            if (server != null) try { server.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
            Log.w("iDroidCamera", "Could not reopen capture listener", e);
        }
    }

    private static final int ACCEPT_RETRIES = 3;
    private static final long ACCEPT_RETRY_MS = 100;

    private void serve(LocalSocket socket, LocalServerSocket server) {
        int failures = 0;
        try {
            while (!closed) {
                LocalSocket peer;
                try {
                    peer = server.accept();
                    failures = 0;
                    synchronized (this) { rebound = false; }
                } catch (IOException e) {
                    if (closed) break;
                    if (++failures > ACCEPT_RETRIES) {
                        Log.w("iDroidCamera", "Capture listener closed", e);
                        break;
                    }
                    Log.w("iDroidCamera", "Capture accept failed, retrying", e);
                    synchronized (this) {
                        if (closed) break;
                        try { wait(ACCEPT_RETRY_MS); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    continue;
                }
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            }
        } finally {
            synchronized (this) {
                if (bound == socket) {
                    bound = null;
                    // One automatic rebind until accept succeeds or the user returns.
                    if (!closed && !paused && !rebound) {
                        rebound = true;
                        handler.postDelayed(this::recoverListener, 1000);
                    }
                }
            }
            try { server.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            android.net.Credentials creds = socket.getPeerCredentials();
            if (creds.getUid() != android.os.Process.myUid()) return;
            int peerPid = creds.getPid();
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == VideoEncoderLink.MODE_CAMERA_AVC
                    || mode == VideoEncoderLink.MODE_SCREEN_HEVC
                    || mode == VideoEncoderLink.MODE_CARPLAY_AVC) {
                int cameraRate = 30;
                boolean films = false;
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                    // Mode 8 is shared by cameracaptured and airplayd's ftvc display encoder;
                    // apply the camera's 60 fps rate only to encoder connections from the same
                    // process that owns a live 60 fps-capable camera stream.
                    if (mode == VideoEncoderLink.MODE_CAMERA_AVC && !paused && current != null
                            && current.peerPid == peerPid && current.supportsHighFps) {
                        FpsRequest req = current.requestedFps;
                        if (req != null && req.max == 60) cameraRate = 60;
                    }
                    // H.264 or HEVC from the camera's process (the screen's HEVC is another's).
                    if (mode != VideoEncoderLink.MODE_CARPLAY_AVC && current != null && current.peerPid == peerPid) {
                        films = true;
                        recordings++;
                        if (recordings == 1) recordingChanged(true);
                    }
                }
                try { VideoEncoderLink.serve(socket, mode, cameraRate, films); }
                finally {
                    synchronized (this) {
                        encoders.remove(socket);
                        if (films && --recordings == 0) recordingChanged(false);
                    }
                }
                return;
            }
            if (mode == 12) {  // iOS's Camera or Photos, which delete what the gallery has a copy of
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                }
                try { GalleryErase.serve(activity.getApplicationContext(), socket, this::erasePause); }
                finally { synchronized (this) { encoders.remove(socket); } }
                return;
            }
            if (mode == 10) {
                // Rear zoom channel from /dev/idroid-camera-zoom:
                //   host -> guest handshake: float32 LE maxGuestZoom (1.0f if unavailable)
                //   guest -> host commands:  [1, float32 LE guestZoom]
                final Client owner;
                final long peerEpoch;
                synchronized (this) {
                    if (closed) return;
                    owner = current;
                    peerEpoch = zoomEpoch;
                    if (owner == null || owner.front) {
                        // Do not advertise hardware zoom or accept commands before a rear stream
                        // exists; closing the socket prompts the guest to renegotiate once ready.
                        byte[] unavailable = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                                .putFloat(1.0f).array();
                        socket.getOutputStream().write(unavailable);
                        return;
                    }
                    zoomPeers.add(socket);
                }
                try {
                    float maxZoom = rearMaxGuestZoom(owner);
                    if (peerEpoch != currentZoomEpoch) return;
                    byte[] handshake = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                            .putFloat(maxZoom).array();
                    socket.getOutputStream().write(handshake);
                    // The limit is not known yet: the guest would keep 1x for as long as this
                    // socket lasts and enlarge the picture itself. Closed, it asks again.
                    if (maxZoom <= 1.001f && owner.maxGuestZoom <= 0f) return;
                    socket.setSoTimeout(0);
                    int tag;
                    while ((tag = in.read()) == 1) {
                        byte[] raw = new byte[4];
                        if (!readFully(in, raw)) break;
                        float zoom = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getFloat();
                        if (Float.isFinite(zoom) && zoom > 0f) setZoomRatio(zoom, peerEpoch);
                    }
                } finally {
                    synchronized (this) { zoomPeers.remove(socket); }
                }
                return;
            }
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            // Room for about one frame (Android doubles this): with less, iOS being late to read holds up the ones after it
            // and they are lost; with more, the viewfinder would lag behind.
            try { socket.setSendBufferSize(5 << 19); }
            catch (IOException e) { Log.w("iDroidCamera", "small socket buffer", e); }
            client = new Client(socket, peerPid, mode == 7, mode == 6);
            Client previous;
            List<LocalSocket> staleZoomPeers = null;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
                currentZoomEpoch = ++zoomEpoch;
                pendingGuestZoom = null;
                if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
            }
            if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            DataInputStream commands = new DataInputStream(in);
            for (;;) {
                int command = commands.read();
                if (CameraFlash.isStillCommand(command)) {
                    final int flashMode = command;
                    handler.post(() -> captureStill(active, flashMode));
                } else if (command == CameraFlash.CMD_ENABLE_SCENE_META) {
                    active.sceneMetaEnabled = true;
                    handler.post(() -> {
                        if (activeClient == active) lastSentSceneMeta = null;
                    });
                } else if (command == CameraFlash.CMD_TARGET_FPS) {
                    int minFps = commands.readUnsignedByte(), maxFps = commands.readUnsignedByte();
                    active.requestedFps = new FpsRequest(minFps, maxFps);
                    Log.i("iDroidCamera", "iOS asks for " + minFps + " to " + maxFps + " fps");
                    handler.post(() -> applyTargetFps(active));
                } else if (command >= 128) {
                    int width = commands.readUnsignedShort(), height = commands.readUnsignedShort();
                    handler.post(() -> meter(active, command, width, height));
                } else if (command == CameraMetering.CLEAR_POINT || command >= 64)
                    handler.post(() -> meter(active, command, 0, 0));
                else break;
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                List<LocalSocket> staleZoomPeers = null;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) {
                        current = null;
                        currentZoomEpoch = ++zoomEpoch;
                        pendingGuestZoom = null;
                        if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
                    }
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        if (closed || paused || current != client || !granted()) return;
        releaseCamera();
        lost = false;
        handler.removeCallbacks(retry);
        final int opened = generation;
        activeClient = client;
        if (client.front != lastDarkCameraFront) {
            lastKnownDarkScene = false;
            lastDarkCameraFront = client.front;
        }
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                    && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
            Request request = client.front ? Request.FRONT : client.wide ? Request.WIDE
                    : preferWide ? Request.PREFER_WIDE : Request.BACK;
            Source source = sources(activity, manager, request, client.sentCameraId).selected();
            if (source != null) {
                CameraCharacteristics info = source.info;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                boolean hasFlash = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
                TorchLink.cameraOpening(source.id, !client.front && hasFlash, torch);
                manager.openCamera(source.id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        client.rotation = degrees;
                        cameraInfo = info;
                        activeSource = source;
                        Float minFocus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                        cameraHasAutoFocus = minFocus != null && minFocus > 0f;
                        cameraHasFlash = hasFlash;
                        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                        cameraAperture = (apertures != null && apertures.length > 0 && apertures[0] > 0f)
                                ? apertures[0] : 1.8f;
                        cameraRotation = rotation;
                        baseZoomRatio = source.zoom;
                        if (!client.front) {
                            float maxGuest = sourceMaxGuestZoom(source);
                            float prevMax = client.maxGuestZoom;
                            client.maxGuestZoom = maxGuest;
                            if (prevMax > 0f && Math.abs(prevMax - maxGuest) > 0.01f)
                                resetZoomPeers();
                        }
                        Float guestZoom = !client.front ? pendingGuestZoom : null;
                        if (guestZoom == null && !client.front) guestZoom = client.userGuestZoom;
                        zoomRatio = resolveZoom(info, baseZoomRatio, guestZoom);
                        zoomedAt = android.os.SystemClock.uptimeMillis();
                        findTele(manager, info);
                        if (guestZoom != null && zoomRatio != null) client.userGuestZoom = guestZoom;
                        targetFpsRange = null;
                        copyRotation = softwareRotation;
                        turned = degrees;
                        startPreview(client, source);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (opened != generation) { device.close(); return; }
                        if (camera == device || camera == null) releaseCamera();
                        if (camera != device) device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device || camera == null) releaseCamera();
                        if (camera != device) device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            releaseCamera();
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size[] jpegSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
    }

    private static boolean supportsSize(Size[] sizes, Size wanted) {
        if (sizes == null || wanted == null) return false;
        for (Size s : sizes) if (s.equals(wanted)) return true;
        return false;
    }

    private static Size previewSize(Context context, Size[] sizes) {
        if (!constrainedMemory(context)) {
            // On 12 GB+ phones, prefer 1920x1440 (2K 4:3) for a sharper viewfinder.
            Size hiRes = selectSize(sizes, 1920, 1440);
            if (hiRes != null) return hiRes;
        }
        return displayPreviewSize(context, sizes);
    }

    private static Size displayPreviewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null || range.getLower() >= 0.95f) return null;
        return range.getLower();
    }

    private static final class Source {
        final String id;
        final CameraCharacteristics info;
        final Size[] sizes;
        final Size still;
        final Float zoom;

        Source(String id, CameraCharacteristics info, Size[] sizes, Size still, Float zoom) {
            this.id = id;
            this.info = info;
            this.sizes = sizes;
            this.still = still;
            this.zoom = zoom;
        }
    }

    // Use the same selection for fwprep's inventory and the live stream. At open, stop
    // on the requested lens. Keep the first rear source as fallback for a stale preference.
    private static CameraSelection<Source> sources(Context context, CameraManager manager,
            Request request, String fixedId) throws CameraAccessException {
        CameraSelection<Source> cameras = new CameraSelection<>(request);
        for (String id : manager.getCameraIdList()) {
            // A resumed connection cannot renegotiate sizes if a preference changed while away.
            if (fixedId != null && !fixedId.equals(id)) continue;
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                // This ID disappeared after getCameraIdList(). Keep any rear fallback
                // and check the remaining IDs for the requested lens.
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            boolean front = facing == CameraCharacteristics.LENS_FACING_FRONT;
            Float zoom = !front && request != Request.BACK && request != Request.FRONT ? widestZoom(info) : null;
            if (!cameras.needs(front, zoom != null)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            cameras.add(new Source(id, info, sizes, still, zoom), front, zoom != null);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        CameraSelection<Source> cameras = sources(context, manager, Request.INVENTORY, null);
        boolean preferWide = Device.current(context) == Device.PHONE
                && context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
        Source backFpsSource = CameraSelection.rearCapabilitySource(preferWide, cameras.back, cameras.wide);
        if (cameras.front != null) lenses.put("Front Camera", lens(context, cameras.front, cameras.front));
        if (cameras.back != null) lenses.put("Back Camera", lens(context, cameras.back, backFpsSource));
        if (!noUltraWide && cameras.wide != null) {
            CameraCharacteristics info = cameras.wide.info;
            Size still = cameras.wide.still;
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Float zoom = cameras.wide.zoom;
            // The logical camera's stream at its widest zoom: its size, and a focal length
            // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
            // own where Camera2 names it (the widest of the physical cameras), else left out
            // rather than taken from the wide lens.
            JSONObject wide = new JSONObject();
            wide.put("width", still.getWidth()).put("height", still.getHeight());
            int maxFps = advertisedMaxFrameRate(context, cameras.wide);
            if (maxFps > 30) wide.put("maxFrameRate", maxFps);
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                double uPixelSize = uPhysical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                        uPhysical.getWidth(), uPhysical.getHeight(), still.getWidth(), still.getHeight());
                if (uPixelSize > 0.0) wide.put("PixelSize", uPixelSize);
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        }
        return lenses;
    }

    private static JSONObject lens(Context context, Source source, Source fpsSource) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        int maxFps = advertisedMaxFrameRate(context, fpsSource);
        if (maxFps > 30) lens.put("maxFrameRate", maxFps);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        double pixelSize = physical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                physical.getWidth(), physical.getHeight(), still.getWidth(), still.getHeight());
        if (pixelSize > 0.0) lens.put("PixelSize", pixelSize);
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        return lens;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private void meter(Client client, int command, int width, int height) {
        if (current != client) return;
        boolean clear = command == CameraMetering.CLEAR_POINT;
        if (clear || command >= 128) {
            if (!clear && (width == 0 || height == 0)) return;
            client.point.update(command, width, height);
        } else client.bias = command;
        if (activeClient != client || session == null || activeFlashCaptureMode != 0) return;
        if (clear && client.scanning) {
            handler.removeCallbacks(releaseFocus);
            releaseFocus.run();
            return;
        }
        try {
            repeatPreview(client, command >= 128);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot update metering", e);
        }
    }

    // Cancel in AUTO before rebuilding the repeating request with the
    // template's normal AF mode. A session close discards the pending release.
    private final Runnable releaseFocus = () -> {
        if (activeClient == null || session == null) return;
        if (activeFlashCaptureMode != 0) {
            deferredFocusRelease = true;
            return;
        }
        try {
            try {
                triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            } finally {
                activeClient.scanning = false;
                repeatPreview(activeClient, false);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot release focus", e);
        }
    };

    private void triggerFocus(int action) throws CameraAccessException {
        CaptureRequest.Builder builder = requestBuilder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action);
        session.capture(builder.build(), null, handler);
    }

    private void repeatPreview(Client client, boolean focus) throws CameraAccessException {
        // Continuous START may lock the old distance. Without AUTO, leave
        // the advertised template mode running with the new regions.
        boolean scan = focus && supported(cameraInfo.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))
                && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                                CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (scan) {
            handler.removeCallbacks(releaseFocus);
            client.scanning = true;
            handler.postDelayed(releaseFocus, 3000);
        }
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        session.setRepeatingRequest(preview, previewCallback, handler);
        if (scan) {
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_START);
        }
    }

    private static boolean supported(Integer count) { return count != null && count > 0; }

    private void applyMetering(Client client, CaptureRequest.Builder builder) {
        CameraCharacteristics info = cameraInfo;
        double usual = CameraTune.of(CameraTune.Item.EXPOSURE);
        if (client.bias != 0 || usual != 0) {
            Range<Integer> range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (range != null && step != null && step.floatValue() > 0)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        range.clamp((int) Math.round(((client.bias == 0 ? 0 : (client.bias - 96) / 6.0) + usual) / step.doubleValue())));
        }
        // CANCEL must still use AUTO after the point has been cleared.
        if (client.scanning) builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (!client.point.hasPoint()) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.isEmpty()) return;
        boolean swap = copyRotation == 90 || copyRotation == 270;
        // The guest's crop is in pixels of what it gets; the reader's pictures can be larger (openPreview).
        CameraMetering box = new CameraMetering(sensor.width(), sensor.height(),
                swap ? shown.getHeight() : shown.getWidth(), swap ? shown.getWidth() : shown.getHeight(),
                client.point.cropWidth, client.point.cropHeight, client.rotation, client.point.command);
        int left = box.left, top = box.top;
        if (steady != null && steady.crops()) {  // what is shown is the middle of what the camera sees
            left = (int) Math.round((sensor.width() - box.size) / 2.0 + (left - (sensor.width() - box.size) / 2.0) / steady.crop());
            top = (int) Math.round((sensor.height() - box.size) / 2.0 + (top - (sensor.height() - box.size) / 2.0) / steady.crop());
        }
        MeteringRectangle[] regions = {new MeteringRectangle(sensor.left + left, sensor.top + top,
                box.size, box.size, MeteringRectangle.METERING_WEIGHT_MAX)};
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE)))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
        }
    }

    private static boolean supportsMode(CameraCharacteristics info, CameraCharacteristics.Key<int[]> key, int wanted) {
        return info != null && CameraMetering.hasMode(info.get(key), wanted);
    }

    private static Float resolveZoom(CameraCharacteristics info, Float baseZoom, Float guestZoom) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || info == null) return baseZoom;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return baseZoom;
        if (guestZoom != null && baseZoom != null && GalleryErase.far) guestZoom = CameraSelection.shownZoom(guestZoom, baseZoom, 10);
        return CameraSelection.effectiveZoomRatio(baseZoom, guestZoom, range.getLower(), range.getUpper());
    }

    private static float sourceMaxGuestZoom(Source source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || source == null || source.info == null)
            return 1.0f;
        android.util.Range<Float> range = source.info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return 1.0f;
        return CameraSelection.maxGuestZoom(source.zoom, range.getLower(), range.getUpper());
    }

    private float rearMaxGuestZoom(Client owner) {
        if (owner != null && !owner.front && owner.maxGuestZoom > 0f) return owner.maxGuestZoom;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1.0f;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) return 1.0f;
        try {
            boolean preferWide = Device.current(activity) == Device.PHONE
                    && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
            Request req = (owner != null && !owner.front && owner.wide) ? Request.WIDE
                    : preferWide ? Request.PREFER_WIDE : Request.BACK;
            Source source = sources(activity, manager, req, owner != null ? owner.sentCameraId : null).selected();
            float max = sourceMaxGuestZoom(source);
            if (owner != null && !owner.front && owner.maxGuestZoom <= 0f) owner.maxGuestZoom = max;
            return max;
        } catch (CameraAccessException | SecurityException e) {
            return 1.0f;
        }
    }

    private void resetZoomPeers() {
        List<LocalSocket> toClose;
        synchronized (this) {
            if (zoomPeers.isEmpty()) return;
            currentZoomEpoch = ++zoomEpoch;
            toClose = new ArrayList<>(zoomPeers);
        }
        for (LocalSocket zoomPeer : toClose) disconnect(zoomPeer);
    }

    private void setZoomRatio(float targetZoom, long peerEpoch) {
        synchronized (this) {
            if (closed || peerEpoch != zoomEpoch) return;
            pendingGuestZoom = targetZoom;
            if (zooming) return;
        }
        handler.removeCallbacks(applyZoomTask);
        handler.post(applyZoomTask);
    }

    private boolean onTele() { return teleId != null && teleId.equals(lastPhysicalId); }

    private boolean lensComing() {
        return CameraSelection.lensComing(zoomRatio, teleRatio, onTele(), android.os.SystemClock.uptimeMillis() - zoomedAt);
    }

    /** Finds the longest lens of a logical camera whose main one is as the camera itself says. */
    private void findTele(CameraManager manager, CameraCharacteristics info) {
        teleId = null;
        teleRatio = 1;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        float[] focal0 = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF size0 = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal0 == null || focal0.length == 0 || size0 == null) return;
        for (String id : info.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics lens = manager.getCameraCharacteristics(id);
                float[] focal = lens.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                android.util.SizeF size = lens.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                if (focal == null || focal.length == 0 || size == null) continue;
                float ratio = CameraSelection.lensRatio(focal[0], size.getWidth(), size.getHeight(), focal0[0], size0.getWidth(), size0.getHeight());
                if (ratio > 1.2f && ratio > teleRatio) {
                    teleRatio = ratio;
                    teleId = id;
                }
            } catch (CameraAccessException | RuntimeException e) { Log.w("iDroidCamera", "lens " + id + " not read", e); }
        }
        if (teleId != null) Log.i("iDroidCamera", "longest lens " + teleId + ", " + teleRatio + "x");
    }

    private void applyPendingZoom() {
        zooming = false;
        Float requested = pendingGuestZoom;
        Client client = activeClient;
        if (requested == null || closed || paused || session == null || camera == null
                || reader == null || client == null || client != current || client.front) return;
        Float target = resolveZoom(cameraInfo, baseZoomRatio, requested);
        if (target == null) return;
        if (zoomRatio != null && Math.abs(zoomRatio - target) < 0.005f) return;
        long now = android.os.SystemClock.uptimeMillis();
        boolean steps = recordings > 0 && activeFlashCaptureMode == 0;  // the viewfinder alone is to follow the finger at once
        java.util.List<CaptureRequest> frames = new ArrayList<>();
        try {
            if (steps) {
                // Each frame has a request of its own, some of them ahead: the camera takes over a repeating one with
                // every other frame only, and films zoomed by two steps and none in turn.
                if (now - zoomedAt > 1000) zoomAhead = 0;  // some were lost
                if (zoomRatio == null) zoomRatio = baseZoomRatio == null ? 1f : baseZoomRatio;
                while (zoomAhead + frames.size() < CameraSelection.ZOOM_AHEAD && zoomRatio.floatValue() != target) {
                    zoomRatio = CameraSelection.zoomStep(zoomRatio, target);
                    CaptureRequest.Builder frame = requestBuilder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
                    frame.setTag(ZOOM_FRAME);
                    frames.add(frame.build());
                }
                zooming = zoomRatio.floatValue() != target;
                if (frames.isEmpty()) return;
            } else zoomRatio = target;
            zoomedAt = now;
            if (activeFlashCaptureMode != 0) {
                client.userGuestZoom = requested;
                return;
            }
            if (steps) {
                session.captureBurst(frames, previewCallback, handler);
                zoomAhead += frames.size();
            }
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()),
                    previewCallback, handler);
            client.userGuestZoom = requested;
        } catch (CameraAccessException | IllegalStateException e) {
            client.userGuestZoom = requested;
            Log.w("iDroidCamera", "Failed to apply zoom " + target + ", recovering", e);
            releaseCamera();
            lose();
        }
    }

    private static int advertisedMaxFrameRate(Context context, Source source) {
        if (source == null || source.info == null) return 30;
        Size preview = previewSize(context, source.sizes);
        if (preview == null) preview = source.still;
        Size still = source.still;
        boolean separateStill = still != null && !still.equals(preview);
        boolean stillIsJpeg = separateStill && supportsSize(jpegSizes(source.info), still);
        return advertisedMaxFrameRate(context, source.info, preview, separateStill ? still : null, stillIsJpeg);
    }

    private static int advertisedMaxFrameRate(Context context, CameraCharacteristics info,
                                              Size preview, Size still, boolean stillIsJpeg) {
        if (info == null || preview == null) return 30;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return 30;
        StreamConfigurationMap map =
                info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return 30;
        long minDur = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, preview);
        long pairedYuvStillDur = (still != null && !stillIsJpeg && !still.equals(preview))
                ? map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, still) : 0L;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        return CameraSelection.advertisedMaxFrameRate(
                constrainedMemory(context), lowers, uppers, minDur, pairedYuvStillDur);
    }

    private android.util.Range<Integer> resolveFpsRange(CameraCharacteristics info, Size preview,
                                                        Size still, boolean stillIsJpeg, FpsRequest req) {
        if (info == null || preview == null || req == null || req.max != 60) return null;
        // iOS takes 22 ms to accept a frame on a Xiaomi 17: 60 a second come out as an uneven 29.
        if (!activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(FAST_FILMS, false)) return null;
        if (advertisedMaxFrameRate(activity, info, preview, still, stillIsJpeg) < 60) return null;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        int idx = CameraSelection.selectFpsRangeIndex(lowers, uppers, req.min, req.max);
        return idx >= 0 ? ranges[idx] : null;
    }

    /**
     * 30 fps held, also indoors, where a camera left to itself gives the viewfinder 12 to 20: iOS's own keeps to 30. From the
     * stream's start on, as a Xiaomi 17's camera gives no picture for half a second when the range changes. Null at 60 fps.
     */
    private android.util.Range<Integer> filmFpsRange() {
        if (cameraInfo == null || targetFpsRange != null) return null;
        android.util.Range<Integer>[] ranges =
                cameraInfo.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) return null;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        int idx = CameraSelection.selectFilmRangeIndex(lowers, uppers);
        return idx >= 0 ? ranges[idx] : null;
    }

    private void applyTargetFps(Client client) {
        if (closed || current != client || activeClient != client || paused
                || session == null || camera == null || reader == null)
            return;
        Size preview = new Size(reader.getWidth(), reader.getHeight());
        Size still = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null;
        FpsRequest req = client.requestedFps;
        android.util.Range<Integer> resolved = resolveFpsRange(cameraInfo, preview, still, stillReaderIsJpeg, req);
        if (resolved == null ? targetFpsRange == null : resolved.equals(targetFpsRange)) return;
        targetFpsRange = resolved;
        if (steady != null) steady.fast(resolved != null && resolved.getUpper() > 30);
        Log.i("iDroidCamera", "Camera2 target FPS -> "
                + (resolved == null ? "default (<=30)" : resolved)
                + (req == null ? "" : " (requested " + req.min + "-" + req.max + ")"));
        // Remember the new range, but do not replace an active flash metering request.
        if (activeFlashCaptureMode != 0) return;
        try {
            repeatPreview(client, false);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w("iDroidCamera", "Failed to apply target FPS " + resolved + ", recovering", e);
            releaseCamera();
            lose();
        }
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target, CameraFlash.CMD_STILL_FLASH_OFF,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
    }

    private CaptureRequest request(int template, Surface target, int flashMode, int aePrecaptureTrigger)
            throws CameraAccessException {
        return requestBuilder(template, target, flashMode, aePrecaptureTrigger).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target, int flashMode,
                                                  int aePrecaptureTrigger) throws CameraAccessException {
        boolean still = template == CameraDevice.TEMPLATE_STILL_CAPTURE, filming = still && recordings > 0;
        CaptureRequest.Builder builder = null;
        if (filming) {
            try { builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT); }  // made not to disturb the film
            catch (IllegalArgumentException e) { Log.w("iDroidCamera", "no photo template for films", e); }
        }
        if (builder == null) builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        // A photo asks for the preview's rates as well: a Xiaomi 17's camera gives no picture for half a second when they
        // change, which was a hole in the film.
        boolean flashed = flashMode != CameraFlash.CMD_STILL_FLASH_OFF;
        boolean highFps = (template == CameraDevice.TEMPLATE_PREVIEW || still && !flashed)
                && targetFpsRange != null && targetFpsRange.getUpper() > 30;
        if (highFps) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange);
        } else if (template == CameraDevice.TEMPLATE_PREVIEW || still && !flashed) {
            android.util.Range<Integer> film = filmFpsRange();
            if (film != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, film);
        }
        if (highFps && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        else if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        boolean supportsAeOn = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON);
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        int aeMode = CameraFlash.resolveAeMode(flashMode, torchOn, cameraHasFlash,
                supportsAeOn, supportsAeAutoFlash, supportsAeAlwaysFlash);
        if (aeMode >= 0) builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
        if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AWB_MODE_AUTO))
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        if (supportsMode(cameraInfo, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
            // Not under the gyroscope's, which cannot see the lens move. A photo has it, but not in the middle of a film.
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, gyroSteady() && recordings > 0
                    ? CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF : CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        // The phone's own video stabilization, beside the lens's: of the whole stream where it has
        // that (Android 13: preview and film alike), else the older mode.
        if ((!still || filming) && cameraInfo != null) {
            int steady = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, 2) ? 2
                    : supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON : -1;
            if (gyroSteady()) builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            else if (steady >= 0) builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, steady);
        }
        if (template == CameraDevice.TEMPLATE_STILL_CAPTURE) {
            if (stillReaderIsJpeg) {
                builder.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
                builder.set(CaptureRequest.JPEG_ORIENTATION, 0);
            }
            int edge = (int) CameraTune.of(CameraTune.Item.PHOTO_SHARP), noise = (int) CameraTune.of(CameraTune.Item.PHOTO_NOISE);
            // The best of both takes the camera longer than a frame: not in the middle of a film.
            if (!filming && supportsMode(cameraInfo, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, edge))
                builder.set(CaptureRequest.EDGE_MODE, edge);
            if (!filming && supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    noise))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, noise);
            if (!filming && !flashed) keepSharp(builder);
        } else {
            int noise = (int) CameraTune.of(CameraTune.Item.FILM_NOISE);
            if (noise >= 0 && supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, noise))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, noise);
        }
        int tone = (int) CameraTune.of(CameraTune.Item.TONE);
        Integer points = tone == 0 || cameraInfo == null ? null : cameraInfo.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        if (points != null && points >= 64 && supportsMode(cameraInfo, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
            float[] curve = CameraTune.curve(Math.min(points, 128), tone);
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE);
            builder.set(CaptureRequest.TONEMAP_CURVE, new android.hardware.camera2.params.TonemapCurve(curve, curve, curve));
        }
        int flicker = (int) CameraTune.of(CameraTune.Item.FLICKER);
        if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, flicker))
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, flicker);
        int hwFlash = CameraFlash.resolveFlashMode(flashMode, template == CameraDevice.TEMPLATE_STILL_CAPTURE,
                torchOn, cameraHasFlash, supportsAeAlwaysFlash);
        builder.set(CaptureRequest.FLASH_MODE, hwFlash);
        if (aePrecaptureTrigger != CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, aePrecaptureTrigger);
        applyMetering(activeClient, builder);
        builder.addTarget(target);
        // Always, not from a film's start on: iOS begins it with pictures it already has.
        if (!still && this.film != null) builder.addTarget(this.film.surface());
        return builder;
    }

    /**
     * A photo in little light is not exposed for as long as the preview is, but at a higher sensitivity: a hand, or someone
     * who moves, blurs it, and what is blurred nothing brings back, while noise is taken away by merging.
     */
    private void keepSharp(CaptureRequest.Builder builder) {
        CameraCharacteristics info = cameraInfo;
        if (info == null || lastIso == null || lastExposure <= 0
                || !supportsMode(info, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                || !supportsMode(info, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, CaptureRequest.CONTROL_AE_MODE_OFF)) return;
        Range<Integer> isos = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE), boosts = info.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE);
        long longest = CameraTune.longest(CameraTune.of(CameraTune.Item.SHUTTER), steady == null || stillReader == null ? -1 : steady.smear(stillReader.getWidth()));
        if (isos == null || longest <= 0 || lastExposure <= longest * 5 / 4) return;
        int[] made = CameraTune.exposed(lastExposure, longest, lastIso, lastBoost == null ? 100 : lastBoost, isos.getLower(), isos.getUpper(), boosts == null ? 100 : boosts.getUpper());
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, longest);
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L);
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, made[0]);
        if (boosts != null) builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, made[1]);
        Log.i("iDroidCamera", "photo kept sharp: " + longest / 100_000 / 10.0 + " ms at ISO " + made[0] + ", boost " + made[1] + " and not " + lastExposure / 100_000 / 10.0 + " ms at ISO " + lastIso);
    }

    private void startPreview(Client client, Source source) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : source.still;
            Size preview = client.sentPreview != null ? client.sentPreview : previewSize(activity, source.sizes);
            if (preview == null) preview = still;
            previewDowngraded = false;
            stillDowngradedToYuv = false;
            openPreview(client, out, preview);
            stillReaderIsJpeg = false;
            if (!still.equals(preview)) {
                boolean wantJpeg = client.sentStillJpeg != null
                        ? client.sentStillJpeg
                        : supportsSize(jpegSizes(source.info), still);
                if (wantJpeg) {
                    stillReaderIsJpeg = true;
                    stillReader = makeJpegStillReader(client, out, still);
                } else {
                    stillReader = makeReader(client, out, still, 1);
                }
            }
            configureSessionOrRetry(client);
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    /** The preview stream's reader, larger than what the guest gets where it is steadied and the camera can. */
    private void openPreview(Client client, OutputStream out, Size preview) throws CameraAccessException {
        shown = preview;
        openedAt = android.os.SystemClock.uptimeMillis();
        AppLog.camera = true;
        tune = CameraTune.load(activity);
        if (steady != null) { steady.close(); steady = null; }
        Size source = preview;
        if (film != null) { film.close(); film = null; }
        // Films of the camera's own pictures are steadied by the camera; the gyroscope's stream beside them would be too much.
        if (!client.front && copyRotation == 0) film = CameraFilm.open(activity.getSharedPreferences("panel", Context.MODE_PRIVATE), cameraInfo, handler);
        if (film != null) film.films = recordings > 0;
        if (film == null && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(CameraSteady.ENABLED, true)) {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            if (!sourceRefused) source = steadySource(c, preview);
            steady = CameraSteady.open(activity, c, client.front, turned, zoomRatio, source, preview);
            if (steady == null) source = preview;
            else steady.calm(recordings == 0);
        }
        reader = makeReader(client, out, source, 0);
        handler.removeCallbacks(coolEncoder);
        handler.removeCallbacks(warmEncoder);
        handler.postDelayed(warmEncoder, 8000);  // iOS's Camera is busy enough while it opens: on a phone just started it took five seconds of that
    }

    /** The smallest stream of the same shape that makes up for the edges given up, as fast as the one it replaces. */
    private static Size steadySource(CameraCharacteristics c, Size preview) {
        android.hardware.camera2.params.StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null) return preview;
        // A stream that can run at 60 frames a second is not replaced by one that cannot.
        long slowest = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, preview) <= 16_700_000 ? 16_700_000 : 33_400_000;
        Size best = preview;
        for (Size s : sizes) {
            if ((long) s.getWidth() * preview.getHeight() != (long) s.getHeight() * preview.getWidth()
                    || s.getWidth() < preview.getWidth() * CameraTune.of(CameraTune.Item.FILM_STEADY) || s.getWidth() > preview.getWidth() * 1.7
                    || map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) > slowest) continue;
            if (best == preview || s.getWidth() < best.getWidth()) best = s;
        }
        return best;
    }

    private boolean gyroSteady() { return steady != null && !CameraSteady.refused; }

    /** The gyroscope steadies a recording, the lens itself everything else. */
    private void recordingChanged(boolean films) {
        handler.post(() -> {
            // Here, not on the encoder's thread: openPreview() could undo it in between. Refused, it would only cut the edges off.
            if (steady != null) steady.calm(recordings == 0 || CameraSteady.refused);
            if (film != null) film.films = recordings > 0;
            if (recordings == 0) CameraFilm.ended();
            Client client = current;
            android.util.Range<Integer> film = filmFpsRange();
            Log.i("iDroidCamera", "recording " + (films ? "starts" : "ends") + (client == null ? "" : client.front ? ", front" : client.wide ? ", ultra wide" : ", back")
                    + (targetFpsRange != null ? ", fps " + targetFpsRange : film != null ? ", fps " + film : "") + (zoomRatio == null ? "" : ", zoom " + zoomRatio) + ", exposure " + lastExposure / 1_000_000 + " ms, gyro " + gyroSteady()
                    + sent());
            // A flash being metered keeps its request; the preview's comes after it, as it is by then.
            if (client == null || session == null || reader == null || activeFlashCaptureMode != 0) return;
            try { repeatPreview(client, false); }
            catch (CameraAccessException | RuntimeException e) { Log.w("iDroidCamera", "recording's frame rate and lens stabilization not changed", e); }
        });
    }

    /** The gyroscope does not match the picture: the camera's own stabilization instead. */
    private void gyroRefused() {
        Log.w("iDroidCamera", "gyro stabilization does not match the picture; using the camera's own");
        Client client = current;
        if (client == null || session == null || reader == null || activeFlashCaptureMode != 0) return;
        try { repeatPreview(client, client.point.hasPoint()); }
        catch (CameraAccessException | RuntimeException e) { Log.w("iDroidCamera", "camera's own stabilization not set", e); }
    }

    private void configureSessionOrRetry(Client client) throws CameraAccessException, IOException {
        while (true) {
            try {
                configureSession(client);
                return;
            } catch (IllegalArgumentException e) {
                if (!stepDownConfiguration(client)) {
                    disconnect(client.socket);
                    return;
                }
            }
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        if (film != null) targets.add(film.surface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    // Consume any zoom update that arrived while the capture session was configuring.
                    if (!client.front) {
                        Float guestZoom = pendingGuestZoom != null ? pendingGuestZoom : client.userGuestZoom;
                        Float resolved = resolveZoom(cameraInfo, baseZoomRatio, guestZoom);
                        if (resolved != null) {
                            zoomRatio = resolved;
                            if (guestZoom != null) client.userGuestZoom = guestZoom;
                        }
                    }
                    // Revalidate 60 fps support against the live camera and configured preview size,
                    // and consume any frame-rate update that arrived during configuration.
                    Size previewSize = new Size(reader.getWidth(), reader.getHeight());
                    Size pairedStill = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null;
                    client.supportsHighFps = advertisedMaxFrameRate(
                            activity, cameraInfo, previewSize, pairedStill, stillReaderIsJpeg) >= 60;
                    targetFpsRange = resolveFpsRange(
                            cameraInfo, previewSize, pairedStill, stillReaderIsJpeg, client.requestedFps);
                    if (steady != null) steady.fast(targetFpsRange != null && targetFpsRange.getUpper() > 30);
                    Size still = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : shown;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (Size src : new Size[]{shown, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        // With the frames, by the one thread that writes there: not in the middle of one still on its way (#6114).
                        byte[] handshake = dimensions.array();
                        sender.post(() -> {
                            if (current != client || closed) return;
                            try { client.socket.getOutputStream().write(handshake); }
                            catch (IOException e) { disconnect(client.socket); }
                        });
                        client.sentCameraId = camera.getId();
                        client.sentPreview = shown;
                        client.sentStill = still;
                        client.sentStillJpeg = stillReader != null && stillReaderIsJpeg;
                    } else if (stillReader != null) {
                        client.sentStillJpeg = stillReaderIsJpeg;
                    }
                    torchOn = TorchLink.cameraConfigured(camera.getId(), !client.front && cameraHasFlash, torch);
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + shown + " from " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight()
                          + (stillReaderIsJpeg ? " (JPEG)" : " (YUV)") + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio)
                          + (targetFpsRange == null ? "" : " fps " + targetFpsRange) + ", tuned: " + tune
                          + (torchOn ? " torch=on" : ""));
                    repeatPreview(client, client.point.hasPoint());
                    TorchLink.cameraTorchSet(torch, torchOn);
                    if (!client.pendingStillShots.isEmpty()) {
                        drainDeferredStillShots(client);
                    }
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try {
                    if (!stepDownConfiguration(client)) {
                        disconnect(client.socket);
                        return;
                    }
                    configureSessionOrRetry(client);
                }
                catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        }, handler);
    }

    /**
     * Steps down to the next supported stream configuration before giving up high-resolution stills:
     *   1) display-bounded 1080p preview + high-res JPEG still
     *   2) display-bounded 1080p preview + high-res YUV still (original paired stream)
     *   3) preview-only
     * Step 2 is also permitted after the dimensions handshake because the still dimensions stay fixed.
     */
    private boolean stepDownConfiguration(Client client) throws IOException, CameraAccessException {
        if (film != null) {
            Log.w("iDroidCamera", "4K films: the camera does not give the pictures beside the others");
            CameraFilm.refused = true;
            ImageReader old = reader;
            openPreview(client, client.socket.getOutputStream(), shown);
            old.close();
            return true;
        }
        // First give up the larger stream taken for the gyroscope's stabilization.
        if (shown != null && reader.getWidth() > shown.getWidth()) {
            Log.w("iDroidCamera", "stream of " + reader.getWidth() + "x" + reader.getHeight() + " for stabilization refused; trying " + shown);
            sourceRefused = true;
            ImageReader old = reader;
            openPreview(client, client.socket.getOutputStream(), shown);
            old.close();
            return true;
        }
        if (client.sentPreview == null && activeSource != null) {
            OutputStream out = client.socket.getOutputStream();
            if (!previewDowngraded) {
                previewDowngraded = true;
                Size fallbackPreview = displayPreviewSize(activity, activeSource.sizes);
                if (fallbackPreview != null && !fallbackPreview.equals(shown)) {
                    reader.close();
                    openPreview(client, out, fallbackPreview);
                    return true;
                }
            }
        }
        if (stillReader != null && stillReaderIsJpeg && !stillDowngradedToYuv) {
            stillDowngradedToYuv = true;
            OutputStream out = client.socket.getOutputStream();
            Size stillSize = new Size(stillReader.getWidth(), stillReader.getHeight());
            stillReader.close();
            stillReaderIsJpeg = false;
            stillReader = makeReader(client, out, stillSize, 1);
            return true;
        }
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview)))
            return false;
        stillReader.close();
        stillReader = null;
        stillReaderIsJpeg = false;
        return true;
    }

    private ImageReader makeJpegStillReader(Client client, OutputStream out, Size size) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        boolean swap = rotation == 90 || rotation == 270;
        int wireW = swap ? height : width;
        int wireH = swap ? width : height;
        final int readerGeneration = generation;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.JPEG, Math.max(CameraNight.PHOTOS, (int) CameraTune.of(CameraTune.Item.NIGHT_PHOTOS)));
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean busy;

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || source != stillReader || readerGeneration != generation) return;
                if (night != null && singlesOut == 0) {
                    byte[] one;
                    long time;
                    try (Image image = source.acquireNextImage()) {
                        if (image == null) return;
                        retries = errors = 0;
                        time = image.getTimestamp();
                        if (burstTimes.contains(time) && !night.times.contains(time)) {  // of the burst before
                            handler.post(() -> onImageAvailable(source));
                            return;
                        }
                        ByteBuffer buf = image.getPlanes()[0].getBuffer();
                        one = new byte[buf.remaining()];
                        buf.get(one);
                    }
                    nightAdd(night, one, time);
                    onImageAvailable(source);
                    return;
                }
                if (busy) return;
                Image next = source.acquireNextImage();
                if (next == null) return;
                if (burstTimes.contains(next.getTimestamp())) {  // it was not waited for any longer
                    next.close();
                    onImageAvailable(source);
                    return;
                }
                if (singlesOut > 0) singlesOut--;
                byte[] jpeg;
                long ts;
                try (Image image = next) {
                    retries = errors = 0;
                    ts = image.getTimestamp();
                    ByteBuffer buf = image.getPlanes()[0].getBuffer();
                    jpeg = new byte[buf.remaining()];
                    buf.get(jpeg);
                }
                busy = true;
                client.inFlightJpegStills++;
                jpegDecoder.post(() -> {
                    // Once JPEG bytes are acquired, finish delivering them across pause/resume as long
                    // as this guest Client stays connected; only drop if the stream was closed or replaced.
                    if (current != client || closed) {
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(client);
                        });
                        return;
                    }
                    long began = System.nanoTime();
                    byte[] frame = CameraJpeg.decodeToNv12Frame(jpeg, wireW, wireH, rotation, ts);
                    if (frame != null) tune.apply(frame, 9, wireW, wireH);
                    long decoding = System.nanoTime() - began;
                    if (current != client || closed) {
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(client);
                        });
                        return;
                    }
                    if (frame == null) {
                        Log.w("iDroidCamera", "Failed to decode Camera2 JPEG still (" + jpeg.length + " B)");
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(client);
                            if (current == client && !closed) disconnect(client.socket);
                        });
                        return;
                    }
                    sender.post(() -> {
                        if (current == client && !closed) {
                            try {
                                long start = System.nanoTime();
                                out.write(frame);
                                CameraJpeg.reuse(frame);
                                Log.i("iDroidCamera", "photo decoded in " + decoding / 1_000_000 + " ms, sent in " + (System.nanoTime() - start) / 1_000_000
                                        + " ms; delivered Camera2 JPEG still " + wireW + "x" + wireH
                                        + " (" + (jpeg.length / 1024) + " KB)");
                            } catch (IOException e) {
                                disconnect(client.socket);
                            }
                        }
                        handler.post(() -> {
                            busy = false;
                            finishInFlightJpeg(client);
                            if (current == client && source == stillReader && readerGeneration == generation)
                                onImageAvailable(source);
                        });
                    });
                });
            }
        }, handler);
        return images;
    }

    /** One photo made of several, in the dark (CameraNight). Camera handler only, but for what is said to be the decoder's. */
    private static final class Night {
        final Client client;
        final OutputStream out;
        final int flashMode, width, height, rotation;
        final long asked = android.os.SystemClock.uptimeMillis();
        boolean dark;  // or only enlarged: then its light is left as it is
        int wanted = (int) CameraTune.of(CameraTune.Item.NIGHT_PHOTOS), got;
        final int photos = wanted;
        long time;  // the sensor's, of the first: iOS knows a photo by it
        byte[] kept;  // the first as the camera gave it, for the gallery should iOS be gone by the time the photo is ready
        int mount;
        Runnable late;
        final java.util.HashSet<Long> times = new java.util.HashSet<>();  // the sensor's, of its photos
        // The JPEG decoder's.
        CameraNight merge;
        byte[] first;
        int added;

        Night(Client client, OutputStream out, int flashMode, int width, int height, int rotation) {
            this.client = client;
            this.out = out;
            this.flashMode = flashMode;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
        }

        long age() { return android.os.SystemClock.uptimeMillis() - asked; }
    }

    private boolean nightFits(Client client, int flashMode) {
        if (hurried || flashMode != CameraFlash.CMD_STILL_FLASH_OFF || torchOn || recordings > 0 || !stillReaderIsJpeg || lastIso == null
                || !CameraNight.fits(stillReader.getWidth(), stillReader.getHeight())
                || singlesOut > 0 || client.inFlightJpegStills > 0 || !client.pendingStillShots.isEmpty()
                || !activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(CameraNight.ENABLED, true)) return false;
        android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
        activity.getSystemService(android.app.ActivityManager.class).getMemoryInfo(memory);
        return CameraNight.photos(lastIso, lastBoost == null ? 100 : lastBoost, memory.availMem,
                CameraSelection.enlarged(zoomRatio, teleRatio, onTele())) > 1;
    }

    /** False when no burst was taken: a single photo then. */
    private boolean nightTaken(Client client, int flashMode) throws CameraAccessException {
        if (!nightFits(client, flashMode)) return false;
        boolean swap = copyRotation == 90 || copyRotation == 270;
        int w = stillReader.getWidth(), h = stillReader.getHeight();
        Night made;
        try {
            made = new Night(client, client.socket.getOutputStream(), flashMode, swap ? h : w, swap ? w : h, copyRotation);
        } catch (IOException e) { return false; }
        made.dark = CameraNight.dark(lastIso, lastBoost == null ? 100 : lastBoost);
        CaptureRequest.Builder shot = requestBuilder(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface(),
                flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
        // All alike in brightness and colour. Merging takes the noise away; the camera's own way of it smears detail first.
        shot.set(CaptureRequest.CONTROL_AE_LOCK, true);
        shot.set(CaptureRequest.CONTROL_AWB_LOCK, true);
        if (supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL))
            shot.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL);
        if (supportsMode(cameraInfo, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_FAST))
            shot.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
        CameraCaptureSession activeSession = session;
        session.captureBurst(java.util.Collections.nCopies(made.wanted, shot.build()), new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long timestamp, long frameNumber) {
                if (s != session) return;
                burstTimes.add(timestamp);
                made.times.add(timestamp);
            }
            @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req, Surface lost, long frameNumber) {
                oneLess(s, frameNumber, "lost by the camera");
            }
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                oneLess(s, failure.getFrameNumber(), "failed, reason " + failure.getReason());
            }
            private final java.util.HashSet<Long> gone = new java.util.HashSet<>();
            private void oneLess(CameraCaptureSession s, long frame, String why) {
                if (night != made || s != activeSession || !gone.add(frame)) return;
                made.wanted--;
                Log.w("iDroidCamera", "night photo: one of the burst " + why);
                if (made.got >= made.wanted) nightOver(made, true);
            }
        }, handler);
        night = made;
        client.inFlightJpegStills++;
        Log.i("iDroidCamera", "night photo: ISO " + lastIso + ", boost " + lastBoost + ", " + lastExposure / 1_000_000 + " ms, zoom " + zoomRatio + " by lens " + lastPhysicalId + ", " + made.wanted + " to merge");
        // With none there by then, one more wait: a camera that slow gives a single photo late as well.
        made.late = () -> {
            if (night != made) return;
            if (made.got > 0 || made.age() > 3500) nightOver(made, true);
            else handler.postDelayed(made.late, 100);
        };
        handler.postDelayed(made.late, CameraNight.ENOUGH + CameraNight.later(made.photos));
        return true;
    }

    private void nightAdd(Night n, byte[] jpeg, long time) {
        if (n.got++ == 0) {
            n.time = time;
            Integer mount = cameraInfo == null ? null : cameraInfo.get(CameraCharacteristics.SENSOR_ORIENTATION);
            n.mount = mount == null ? 90 : mount;
            n.kept = jpeg;
        }
        jpegDecoder.post(() -> {
            if (current != n.client || closed || n.first != null && n.age() > CameraNight.ENOUGH + CameraNight.later(n.photos)) return;
            try {
                byte[] frame = CameraJpeg.decodeToNv12Frame(jpeg, n.width, n.height, n.rotation, time);
                if (frame == null) return;
                if (n.first == null) {
                    n.first = frame;
                    n.merge = CameraNight.open(n.width, n.height, n.photos);
                }
                if (n.merge != null && n.merge.add(frame, 9, time)) n.added++;
                if (frame != n.first) CameraJpeg.reuse(frame);
            } catch (RuntimeException | OutOfMemoryError e) { Log.w("iDroidCamera", "night photo: one left out", e); }
        });
        if (n.got >= n.wanted) nightOver(n, true);
    }

    /** No more photos are waited for: merges what the decoder has and sends it. `goesOn`: the camera stays open. */
    private void nightOver(Night n, boolean goesOn) {
        if (night != n) return;
        night = null;
        handler.removeCallbacks(n.late);
        jpegDecoder.post(() -> {
            byte[] frame = n.first;
            try {
                if (frame != null && n.merge != null && current == n.client && !closed) {
                    if (n.added > 1 && n.age() > CameraNight.NO_MERGE + CameraNight.later(n.photos)) Log.w("iDroidCamera", "night photo: too late to merge, a single one");
                    else {
                        byte[] made = CameraJpeg.room(frame.length);
                        // Not for a picture the user made darker themselves.
                        double target = !n.dark || n.client.bias != 0 && n.client.bias < 96 ? -1 : CameraNight.target(CameraNight.mean(frame, 9, n.width * n.height));
                        if (n.merge.merge(made, 9, target) != 0) {
                            made[0] = 1;
                            frame = made;
                        }
                    }
                }
            } catch (RuntimeException | OutOfMemoryError e) {
                Log.w("iDroidCamera", "night photo not merged, a single one", e);
            } finally {
                if (n.merge != null) n.merge.close();
            }
            byte[] ready = frame;
            if (ready != null) tune.apply(ready, 9, n.width, n.height);
            if (ready != null) ByteBuffer.wrap(ready).order(ByteOrder.LITTLE_ENDIAN).putLong(1, n.time);
            sender.post(() -> {
                boolean sent = false;
                if (ready != null && current == n.client && !closed) {
                    try {
                        n.out.write(ready);
                        sent = true;
                        CameraJpeg.reuse(ready);
                    } catch (IOException e) { disconnect(n.client.socket); }
                }
                Log.i("iDroidCamera", "night photo: " + (sent ? "delivered" : "not delivered") + " after " + n.age() + " ms, " + n.added + " photos");
                // The lens or the mode was changed before the photo was ready.
                if (!sent && n.kept != null && !n.client.front) new Thread(() -> GallerySync.rescue(activity, n.kept, n.mount), "photo-rescue").start();
                handler.post(() -> {
                    finishInFlightJpeg(n.client);
                    // As a single photo that fails: iOS opens the camera anew.
                    if (ready == null && current == n.client && !closed && !paused && !lost) disconnect(n.client.socket);
                });
            });
        });
        if (!goesOn) return;
        // Shutters pressed meanwhile.
        hurried = true;
        try { firePendingAfCaptures(); }
        finally { hurried = false; }
    }

    /** The camera is closing: the photos that came make the photo, and without any the shutter waits for the next session. */
    private void nightClosing() {
        singlesOut = 0;
        burstTimes.clear();
        lastIso = lastBoost = null;
        lastExposure = 0;
        Night n = night;
        if (n == null) return;
        if (n.got > 0) {
            nightOver(n, false);
            return;
        }
        night = null;
        handler.removeCallbacks(n.late);
        if (n.client.inFlightJpegStills > 0) n.client.inFlightJpegStills--;
        if (n.client == current && !closed) n.client.pendingStillShots.addFirst(n.flashMode);
    }

    private void finishInFlightJpeg(Client client) {
        if (client.inFlightJpegStills > 0) client.inFlightJpegStills--;
        if (client.inFlightJpegStills == 0 && client == activeClient && current == client
                && session != null && !stillReaderIsJpeg && !client.pendingStillShots.isEmpty()) {
            drainDeferredStillShots(client);
        }
    }

    private void drainDeferredStillShots(Client client) {
        if (client.pendingStillShots.isEmpty() || current != client || activeClient != client || session == null)
            return;
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) return;
        if (activeFlashCaptureMode != 0) return;
        if (afTimeoutScheduled) return;
        firePendingAfCaptures();
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        CameraSteady steadier = tag == 0 ? steady : null;
        byte[] firstFrame = new byte[payload + (steadier == null ? width * height : shown.getWidth() * shown.getHeight()) * 3 / 2];
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        firstFrame[0] = (byte) tag;
        final int readerGen = tag == 0 ? client.previewShots.readerGeneration() : 0;
        // acquireLatestImage needs two free slots in addition to the waiting preview.
        int maxImages = tag == 1 ? 2 : steadier == null ? 3 : 3 + CameraSteady.HELD;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private final Runnable drain = () -> onImageAvailable(images);
            private boolean sending;
            private long sentAt = System.nanoTime() - CATCH_UP_NS;  // the sender's thread only
            private Image pending;
            private boolean shotAtAcquisition;
            private boolean pendingIsShot;
            /** Pictures of a recording, oldest first, until the gyroscope has told what comes after them. */
            private final java.util.ArrayDeque<Image> held = new java.util.ArrayDeque<>();
            /** Drawn here next, and the one on its way to iOS. */
            private byte[] frame = firstFrame, going;
            /** When the frames on their way were begun to be drawn, and how long that takes until they are sent: the first, and lately. */
            private final java.util.ArrayDeque<Long> begun = new java.util.ArrayDeque<>();
            private long firstWork = -1, work;
            /**
             * Frames of a recording that are drawn and wait for iOS, oldest first, and those to draw into again. A busy iOS takes
             * none for up to a second; the camera has only a few pictures to give meanwhile and leaves out the rest.
             */
            private final java.util.ArrayDeque<byte[]> waiting = new java.util.ArrayDeque<>(), spare = new java.util.ArrayDeque<>();

            /** Not into the one that is still being sent. */
            private void another() {
                if (frame != going) return;
                frame = spare.pollLast();
                if (frame == null) frame = new byte[going.length];
            }

            /** The next picture whose turn it is, or null. After a recording those still held go first. */
            private Image nextHeld(ImageReader source) {
                while (held.size() < CameraSteady.HELD) {
                    Image next = source.acquireNextImage();
                    if (next == null) break;
                    held.addLast(next);
                }
                if (sending && !drawsAhead() || held.isEmpty()) return null;
                if (!steadier.looksAhead()) return held.pollFirst();
                long oldest = held.getFirst().getTimestamp(), age = android.os.SystemClock.elapsedRealtimeNanos() - oldest,
                        span = held.getLast().getTimestamp() - oldest;
                int n = held.size();
                if (CameraSteady.due(age, client.firstAge, span, n, work - firstWork)) steps.late(n);
                else if (!steps.due(n)) return null;
                else steps.room(!CameraSteady.due(age + 50_000_000, client.firstAge, span, n, work - firstWork));
                return held.pollFirst();
            }

            private final CameraSteady.Steps steps = new CameraSteady.Steps();

            private boolean drawsAhead() {
                return queues() && waiting.size() < (steadier == null ? CameraFilm.WAITING : WAITING) && pending == null && !client.previewShots.isBusyForNextFlash();
            }

            /** A film is made, of which no frame is to be left out. */
            private boolean queues() {
                return tag == 0 && (steadier != null ? steadier.looksAhead() : film != null && recordings > 0);
            }

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                if (sending && tag == 1) return;
                if (tag == 1) {
                    Image next = source.acquireNextImage();
                    if (next == null) return;
                    shotAtAcquisition = false;
                    send(source, next);
                    return;
                }
                // Drain in timestamp order while waiting for a flashed preview-only capture so a
                // later ordinary preview cannot skip over or replace the flashed frame.
                if (client.previewShots.deferUntilFlashTimestamp(drain)) return;
                boolean ordered = client.previewShots.awaitingFlash();
                for (;;) {
                    Image next = steadier != null && (steadier.looksAhead() || !held.isEmpty()) ? nextHeld(source)
                            : ordered || queues() ? source.acquireNextImage() : source.acquireLatestImage();
                    if (next == null) return;
                    if (sending && drawsAhead()) {
                        shotAtAcquisition = false;
                        draw(next);
                        waiting.addLast(frame);
                        frame = spare.pollLast();
                        if (frame == null) frame = new byte[waiting.getLast().length];
                        return;
                    }
                    int action = client.previewShots.onFrameAcquired(next.getTimestamp(), sending);
                    if (ordered && !client.previewShots.awaitingFlash()) {
                        handler.removeCallbacks(previewFlashTimeout);
                        client.retryingPreviewFlash = false;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_DROP) {
                        next.close();
                        if (!ordered) return;
                        continue;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_STORE_PREVIEW
                            || action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL) {
                        if (pending != null) pending.close();
                        pending = next;
                        pendingIsShot = action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL;
                        if (!ordered || pendingIsShot) return;
                        continue;
                    }
                    shotAtAcquisition = action == CameraFlash.PreviewShotTracker.ACTION_SEND_STILL;
                    send(source, next);
                    if (shotAtAcquisition && !client.pendingStillShots.isEmpty()
                            && !client.previewShots.isBusyForNextFlash()) {
                        drainDeferredStillShots(client);
                    }
                    return;
                }
            }

            private void draw(Image next) {
                another();
                begun.addLast(System.nanoTime());
                try (Image image = next) {
                    retries = errors = 0;
                    ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).putLong(1, image.getTimestamp());
                    if (client.firstAge < 0) client.firstAge = Math.max(0, android.os.SystemClock.elapsedRealtimeNanos() - image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    // Straight from the camera's planes where they are laid out for it: one copy of a large picture less.
                    Boolean drawn = steadier == null ? null : steadier.frame(planes, frame, payload, image.getTimestamp());
                    if (drawn == null) yuv.copy(steadier == null ? frame : steadier.scratch(), steadier == null ? payload : 0,
                            y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                            u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                            v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    if (steadier != null && !(drawn != null ? drawn : steadier.frame(frame, payload, image.getTimestamp()))) handler.post(CameraLink.this::gyroRefused);
                    if (steadier == null) tune.apply(frame, payload, width, height);
                    else tune.apply(frame, payload, shown.getWidth(), shown.getHeight());
                    if (tag == 0) {
                        frame[0] = (byte) (shotAtAcquisition ? 1 : 0);
                    }
                }
            }

            private void send(ImageReader source, Image next) {
                draw(next);
                write(source, frame);
            }

            private void write(ImageReader source, byte[] drawn) {
                sending = true;
                going = drawn;
                boolean films = queues();
                if (tag == 0 && film != null)
                    film.sent(drawn, payload, width, height, ByteBuffer.wrap(drawn).order(ByteOrder.LITTLE_ENDIAN).getLong(1));
                sender.post(() -> {
                    // Those that had to wait not all at once: iOS has buffers for six (guest/camera/provider.m).
                    long early = films ? sentAt + CATCH_UP_NS - System.nanoTime() : 0;
                    if (early > 0) java.util.concurrent.locks.LockSupport.parkNanos(Math.min(early, CATCH_UP_NS));
                    long start = sentAt = System.nanoTime();
                    try { out.write(drawn); }
                    catch (IOException e) { disconnect(client.socket); }
                    long took = System.nanoTime() - start;
                    // The viewfinder leaves out every other frame that is (guest/camera/preview-layer.m).
                    boolean lags = tag == 0 && client.firstAge >= 0 && android.os.SystemClock.elapsedRealtimeNanos()
                            - ByteBuffer.wrap(drawn).order(ByteOrder.LITTLE_ENDIAN).getLong(1) > client.firstAge + 100_000_000L;
                    handler.post(() -> {
                        sending = false;
                        going = null;
                        if (drawn != frame && queues()) spare.addLast(drawn);
                        else if (waiting.isEmpty()) spare.clear();
                        backlog = Math.max(backlog, waiting.size());
                        Long from = begun.pollFirst();
                        if (from != null && waiting.size() < 2) {  // else it is iOS that takes long, and to hold back less would not help
                            long worked = start + took - from;
                            if (firstWork < 0) firstWork = worked;
                            work = worked > work ? worked : work + (worked - work) / 10;
                        }
                        if (tag == 0) {
                            if (written == 0) firstWrite = start;
                            else if (targetFpsRange == null && Math.abs(start - lastWrite - 33_333_333L) > 16_666_666L) uneven++;
                            lastWrite = start;
                            written++;
                            if (lags) lagging++;
                            writing += took;
                            longestWrite = Math.max(longestWrite, took);
                        }
                        if (!waiting.isEmpty()) {
                            byte[] turn = waiting.pollFirst();
                            if (current != client || source != reader) waiting.clear();
                            else {
                                write(source, turn);
                                onImageAvailable(source);
                            }
                            return;
                        }
                        if (tag == 1) onImageAvailable(source);
                        else if (pending != null) {
                            Image latest = pending;
                            boolean latestShot = pendingIsShot;
                            pending = null;
                            pendingIsShot = false;
                            if (current == client && source == reader) {
                                client.previewShots.clearPending(readerGen);
                                shotAtAcquisition = latestShot;
                                send(source, latest);
                                if (latestShot && !client.pendingStillShots.isEmpty()
                                        && !client.previewShots.isBusyForNextFlash())
                                    drainDeferredStillShots(client);
                            } else latest.close();
                        } else if (current == client && source == reader && (!held.isEmpty() || client.previewShots.awaitingFlash())) {
                            onImageAvailable(source);
                        }
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client, int flashMode) {
        shotAt = android.os.SystemClock.uptimeMillis();
        if (current != client || closed) return;
        if (activeClient != client || session == null || night != null) {
            // If a shutter arrives while paused/reopening, keep it queued on the surviving Client.
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) {
            // Keep non-JPEG stills behind any in-flight JPEG from an earlier session so still
            // delivery remains strictly FIFO across a JPEG-to-YUV/preview fallback on resume.
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (activeFlashCaptureMode != 0) {
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        boolean flashNeeded = flashMode != CameraFlash.CMD_STILL_FLASH_OFF && !torchOn && cameraHasFlash;
        if (stillReader == null && client.previewShots.isBusyForNextFlash()) {
            client.pendingStillShots.addLast(flashMode);
            return;
        }
        if (stillReader == null && !flashNeeded && client.pendingStillShots.isEmpty() && !afTimeoutScheduled) {
            client.previewShots.requestPlainShot();
            return;
        }
        boolean afScanning = cameraHasAutoFocus && (lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                || lastAfState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN);
        boolean lensComing = lensComing();
        if (afTimeoutScheduled || afScanning || lensComing) {
            client.pendingStillShots.addLast(flashMode);
            if (!afTimeoutScheduled) {
                afTimeoutScheduled = true;
                if (lensComing) Log.i("iDroidCamera", "photo waits for the longer lens (zoom " + zoomRatio + ", now " + lastPhysicalId + ")");
                // The new lens may have to focus as well.
                handler.postDelayed(afCaptureTimeout, lensComing ? CameraSelection.LENS_WAIT : 350);
            }
            return;
        }
        if (!client.pendingStillShots.isEmpty()) {
            client.pendingStillShots.addLast(flashMode);
            firePendingAfCaptures();
            return;
        }
        startStillCapture(client, flashMode);
    }

    private void firePendingAfCaptures() {
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        Client client = activeClient;
        if (client == null || current != client || session == null || client.pendingStillShots.isEmpty()) return;
        if (!stillReaderIsJpeg && client.inFlightJpegStills > 0) return;
        // A synchronous capture failure can close the session and requeue the same shutter.
        while (session != null && activeClient == client && current == client
                && !client.pendingStillShots.isEmpty() && activeFlashCaptureMode == 0 && night == null) {
            if (stillReader == null && client.previewShots.isBusyForNextFlash()) break;
            int flashMode = client.pendingStillShots.removeFirst();
            startStillCapture(client, flashMode);
        }
    }

    private void startStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        // Only take the bright-scene Auto shortcut when live exposure metadata confirms bright light.
        boolean isDarkOrUnknown = lastSceneMeta == null || !lastSceneMeta.isConfirmedBright();
        if (CameraFlash.needsAePrecapture(flashMode, torchOn, cameraHasFlash,
                supportsAeAutoFlash, supportsAeAlwaysFlash, lastAeState, isDarkOrUnknown)) {
            beginAePrecapture(client, flashMode);
            return;
        }
        boolean previewStillRequest = !torchOn && cameraHasFlash
                && (flashMode == CameraFlash.CMD_STILL_FLASH_ON
                    || (flashMode == CameraFlash.CMD_STILL_FLASH_AUTO && supportsAeAutoFlash && isDarkOrUnknown));
        if (stillReader == null && !previewStillRequest) {
            client.retryingPreviewFlash = false;
            client.previewShots.requestPlainShot();
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void beginAePrecapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null || reader == null) return;
        activeFlashCaptureMode = flashMode;
        waitingForAePrecapture = true;
        precaptureTriggerFrame = -1;
        final CameraCaptureSession activeSession = session;
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), flashMode,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE),
                    previewCallback, handler);
            CaptureRequest precapture = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(),
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(precapture, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    if (s != session || s != activeSession || !waitingForAePrecapture) return;
                    precaptureTriggerFrame = result.getFrameNumber();
                    Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                    if (ae != null) {
                        lastAeState = ae;
                        if (CameraFlash.isAePrecaptureDone(ae)) finishAePrecapture();
                    }
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (s == session && s == activeSession && waitingForAePrecapture)
                        finishAePrecapture();
                }
            }, handler);
            handler.removeCallbacks(aePrecaptureTimeout);
            handler.postDelayed(aePrecaptureTimeout, AE_PRECAPTURE_TIMEOUT_MS);
        } catch (CameraAccessException | IllegalStateException e) {
            if (stillReader == null) {
                recoverPreviewFlash();
                return;
            }
            activeFlashCaptureMode = 0;
            waitingForAePrecapture = false;
            precaptureTriggerFrame = -1;
            lose();
        }
    }

    private void finishAePrecapture() {
        handler.removeCallbacks(aePrecaptureTimeout);
        if (!waitingForAePrecapture) return;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        Client client = activeClient;
        int flashMode = activeFlashCaptureMode;
        if (client == null || current != client || session == null) {
            activeFlashCaptureMode = 0;
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void fireStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        Surface target = stillReader != null ? stillReader.getSurface() : reader != null ? reader.getSurface() : null;
        if (target == null) return;
        final boolean finishFlash = activeFlashCaptureMode != 0;
        final boolean previewFlashShot = stillReader == null;
        final CameraCaptureSession activeSession = session;
        try {
            if (nightTaken(client, flashMode)) return;
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "night photo not taken, a single one", e);
        }
        if (previewFlashShot) client.previewShots.expectFlashShot(flashMode);
        try {
            if (flashMode != CameraFlash.CMD_STILL_FLASH_OFF)
                Log.i("iDroidCamera", "capturing still with flash=" + flashMode + " ae=" + lastAeState);
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, target,
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req,
                                                       long timestamp, long frameNumber) {
                    if (previewFlashShot && s == session && s == activeSession && current == client)
                        client.previewShots.setFlashTimestamp(timestamp);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    Long exposed = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    Log.i("iDroidCamera", "photo: " + (exposed == null ? "?" : exposed / 100_000 / 10.0) + " ms, ISO " + result.get(CaptureResult.SENSOR_SENSITIVITY)
                            + ", boost " + result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) + (recordings > 0 ? ", while recording" : ""));
                    if (finishFlash && s == session && s == activeSession)
                        finishFlashCapture(client);
                }
                @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req,
                                                          Surface target, long frameNumber) {
                    Log.w("iDroidCamera", "the camera lost a photo's buffer");
                    noPhoto(s);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    noPhoto(s);
                }
                private void noPhoto(CameraCaptureSession s) {
                    if (s != session || s != activeSession || current != client) return;
                    if (singlesOut > 0) singlesOut--;
                    if (previewFlashShot) {
                        handler.removeCallbacks(previewFlashTimeout);
                        client.previewShots.cancelFlashShot();
                    }
                    if (finishFlash) finishFlashCapture(client);
                    if (!paused && !lost) disconnect(client.socket);
                }
            }, handler);
            if (!previewFlashShot && stillReaderIsJpeg) singlesOut++;
            if (previewFlashShot) handler.postDelayed(previewFlashTimeout, PREVIEW_FLASH_TIMEOUT_MS);
        } catch (CameraAccessException | IllegalStateException e) {
            activeFlashCaptureMode = 0;
            if (previewFlashShot) {
                recoverPreviewFlash();
                return;
            }
            lose();
        }
    }

    private void recoverPreviewFlash() {
        Client client = activeClient;
        if (client == null || client != current
                || (!waitingForAePrecapture && !client.previewShots.awaitingFlash())) return;
        // Closing the reader restores the unmatched shutter at the front of the queue.
        // Try it once on a fresh session, even if ordinary previews reset the camera retry count.
        if (client.retryingPreviewFlash) {
            Log.w("iDroidCamera", "No matching preview still after camera restart");
            disconnect(client.socket);
            return;
        }
        client.retryingPreviewFlash = true;
        releaseCamera();
        lose();
    }

    private void finishFlashCapture(Client client) {
        activeFlashCaptureMode = 0;
        if (session == null || reader == null || current != client || activeClient != client) return;
        if (deferredFocusRelease) {
            deferredFocusRelease = false;
            releaseFocus.run();
            if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
            return;
        }
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()),
                    previewCallback, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            lose();
            return;
        }
        if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
    }

    private void maybeSendSceneMeta(TotalCaptureResult result) {
        Client client = activeClient;
        if (client == null || current != client || closed || !client.sceneMetaEnabled
                || client.sentPreview == null || activeFlashCaptureMode != 0 || torchOn) return;
        boolean aeSettled = lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED;
        if (!aeSettled) {
            // Avoid overwriting persisted dark-scene metadata with un-converged AE frames
            // right after a Video preview -> record stream reopen. Allow fallback after 10
            // frames for HALs that always report AE_STATE_INACTIVE.
            if (++unstableAeFrames < 10) return;
        } else {
            unstableAeFrames = 0;
        }
        Long expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Float aperture = result.get(CaptureResult.LENS_APERTURE);
        boolean prevDark = lastSceneMeta != null ? lastSceneMeta.isDark() : lastKnownDarkScene;
        CameraFlash.SceneMeta meta = CameraFlash.computeSceneMeta(
                expNs != null ? expNs : 0L,
                iso != null ? iso : 0,
                aperture != null ? aperture : cameraAperture,
                lastAeState,
                prevDark);
        lastSceneMeta = meta;
        lastKnownDarkScene = meta.isDark();
        framesSinceSceneMeta++;
        if (!CameraFlash.shouldSendSceneMeta(lastSentSceneMeta, meta, framesSinceSceneMeta)) return;
        lastSentSceneMeta = meta;
        framesSinceSceneMeta = 0;
        byte[] packet = CameraFlash.encodeSceneMeta(meta);
        sender.post(() -> {
            if (current != client || closed) return;
            try {
                client.socket.getOutputStream().write(packet);
            } catch (IOException e) {
                disconnect(client.socket);
            }
        });
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (activeClient == null || session == null) return;
            // The socket reader can accept a newer ON/OFF while this setter waits behind
            // onConfigured. Do not replay a request that the newer command already revoked.
            if (!TorchLink.isCurrentCameraRequest(torch, on)) return;
            if (torchOn != on) {
                torchOn = on;
                if (activeFlashCaptureMode == 0) {
                    try {
                        session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), previewCallback, handler);
                    } catch (CameraAccessException | IllegalStateException e) {
                        releaseCamera();  // or the reopening would undo a later request
                        lose();
                        return;
                    }
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private final Runnable coolEncoder = VideoEncoderLink::cool, warmEncoder = VideoEncoderLink::warm;

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        String told = sent();
        if (!told.isEmpty()) Log.i("iDroidCamera", "camera closes" + told);
        AppLog.camera = false;
        nightClosing();
        handler.removeCallbacks(warmEncoder);
        handler.removeCallbacks(coolEncoder);
        handler.postDelayed(coolEncoder, 5000);  // not when only the lens or the mode is changed
        generation++;
        handler.removeCallbacks(releaseFocus);
        deferredFocusRelease = false;
        if (activeClient != null) activeClient.scanning = false;
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
        handler.removeCallbacks(applyZoomTask);
        lastPhysicalId = null;
        handler.removeCallbacks(aePrecaptureTimeout);
        handler.removeCallbacks(previewFlashTimeout);
        if (waitingForAePrecapture && activeFlashCaptureMode != 0
                && activeClient != null && activeClient == current && !closed) {
            // Return an unsubmitted flash shutter to the surviving client in FIFO order.
            activeClient.pendingStillShots.addFirst(activeFlashCaptureMode);
        }
        activeFlashCaptureMode = 0;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
        lastSceneMeta = null;
        lastSentSceneMeta = null;
        framesSinceSceneMeta = 0;
        unstableAeFrames = 0;
        if (activeClient != null) {
            int restoredFlash = activeClient.previewShots.onReaderClosed(activeClient == current && !closed);
            if (restoredFlash != 0) activeClient.pendingStillShots.addFirst(restoredFlash);
        }
        activeClient = null;
        activeSource = null;
        baseZoomRatio = null;
        targetFpsRange = null;
        torchOn = false;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        TorchLink.cameraClosed(torch);
        cameraInfo = null;
        cameraHasAutoFocus = false;
        cameraHasFlash = false;
        stillReaderIsJpeg = false;
        previewDowngraded = false;
        stillDowngradedToYuv = false;
        if (film != null) { film.close(); film = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (steady != null) { steady.close(); steady = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    private static void shutdown(LocalSocket socket) {
        if (socket == null) return;
        FileDescriptor fd = socket.getFileDescriptor();
        if (fd != null) {
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) {}
        }
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        boolean restart = paused || lost;
        synchronized (this) {
            if (closed) return;
            if (paused) rebound = false;
            paused = false;
            recoverListener();
        }
        if (!restart) return;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            if (closed) return;
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
            for (LocalSocket zoomPeer : zoomPeers) disconnect(zoomPeer);
            shutdown(bound);  // wake accept(); the listener thread owns the descriptors
            bound = null;
            notifyAll();
        }
        if (peer != null) disconnect(peer.socket);
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
        jpegThread.quitSafely();
    }
}
