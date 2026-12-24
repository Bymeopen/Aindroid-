// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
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
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
    /** Settings switch, on by default: aiDroid's iOS camera component (assets/camera-x): right sample range, reports iOS properties. */
    static final String IOS_X = "camera_ios_x";
    /** Settings switch, on by default: iOS's zoom moves the camera's lenses instead of enlarging the picture (guest/camera/controls.m). */
    static final String LENS_ZOOM = "camera_lens_zoom";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler handler;
    /** Capture results: apart from the frames, which wait for theirs while zooming. */
    private final HandlerThread resultThread = new HandlerThread("camera-results", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler results;
    private final HandlerThread socketThread = new HandlerThread("camera-socket", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        /** What iOS set on this connection, kept while Android has the camera elsewhere. */
        final CameraControls controls = new CameraControls(iosTaps);
        Client(LocalSocket socket, boolean front, boolean wide) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private volatile boolean recording;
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
    private ImageReader reader;
    private ImageReader stillReader;
    /** Single photos, where the camera takes this stream too; `stillReader` is then left for merging, or null. */
    private ImageReader jpegReader;
    /** Decodes and merges photos, one after another. */
    private final java.util.concurrent.Executor photos = new java.util.concurrent.ThreadPoolExecutor(0, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(), work -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND);  // the merge's own threads inherit it
        work.run();
    }, "camera-photo"));
    /** The photo streams to ask for: JPEG and YUV, JPEG alone, YUV alone. One that is refused is not asked for again. */
    private static volatile int photoStreams;

    private boolean photoReader(ImageReader r) { return r != null && (r == stillReader || r == jpegReader); }

    /** What several photos to merge come from, and single ones. */
    private ImageReader mergeReader() { return stillReader != null ? stillReader : jpegReader; }
    private ImageReader singleReader() { return jpegReader != null && (photoStreams < 2 || stillReader == null) ? jpegReader : stillReader; }

    private void openStills(Client client, OutputStream out, Size still) throws CameraAccessException {
        ImageReader yuv = stillReader, jpeg = jpegReader;
        stillReader = jpegReader = null;
        if (yuv != null) yuv.close();
        if (jpeg != null) jpeg.close();
        int streams = jpegStills(still) ? photoStreams : 2;
        if (streams < 2) jpegReader = makeReader(client, out, still, 1, true);
        if (streams != 1) stillReader = makeReader(client, out, still, 1, false);
    }

    private boolean jpegStills(Size still) throws CameraAccessException {
        if (!maxQuality(activity) || !DisplayLink.LOADED || (cameraRotation != null && cameraRotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)) return false;
        StreamConfigurationMap map = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId())
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
        return sizes != null && java.util.Arrays.asList(sizes).contains(still);
    }
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;
    /** Degrees the picture is turned, by the camera or by us. */
    private int turned;
    /** Steadies the preview stream, or null. Then `reader` is larger than `shown`, what the guest gets. */
    private volatile CameraSteady steady;
    private Size shown;

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        resultThread.start();
        results = new Handler(resultThread.getLooper());
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == 8) {
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                    recording = true;
                    handler.post(this::recordingStarts);
                }
                try { VideoEncoderLink.serve(socket); }
                finally {
                    synchronized (this) {
                        encoders.remove(socket);
                        recording = !encoders.isEmpty();
                    }
                    handler.post(this::applyNow);
                }
                return;
            }
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, mode == 7, mode == 6);
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            for (int code; (code = in.read()) >= 0; ) {
                if (code == CameraProtocol.STILL) handler.post(() -> captureStill(active));
                else if (code == CameraProtocol.CONTROL) {
                    CameraControls.Message m = CameraControls.Message.read(in);
                    handler.post(() -> control(active, m));
                } else if (code == CameraProtocol.PROPERTY)
                    Log.i("iDroidCamera", "guest property: " + CameraProtocol.readProperty(in));
                else break;
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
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
        stops = client.controls.lastingStops;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                    && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
            Request request = client.front ? Request.FRONT : client.wide ? Request.WIDE
                    : preferWide ? Request.PREFER_WIDE : Request.BACK;
            Log.i("iDroidCamera", "lens request: front=" + client.front + " iOSAskedWide=" + client.wide
                    + " settingPreferWide=" + preferWide + " -> " + request);
            Source source = sources(activity, manager, request, client.sentCameraId).selected();
            if (source != null) {
                CameraCharacteristics info = source.info;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                manager.openCamera(source.id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        cameraRotation = rotation;
                        zoomRatio = source.zoom;
                        copyRotation = softwareRotation;
                        turned = degrees;
                        startPreview(client, source);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (opened != generation) { device.close(); return; }
                        if (camera == device) releaseCamera();
                        else device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device) releaseCamera();
                        else device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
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

    private static Size previewSize(Context context, Size[] sizes) {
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
        return previewSize(sizes, w, h, maxQuality(context) && !largeRefused);
    }

    /**
     * Without maximum quality bounded by the display and 1080p. A display whose short side is under 1440 then gets 1440x1080,
     * of which a 1920x1080 video is an upscaled 1440x810 crop. Maximum quality drops the display bound for up to
     * 1440p (1920x1440), so the video is cropped from full 1920x1080 pixels.
     */
    static Size previewSize(Size[] sizes, int displayW, int displayH, boolean maxQuality) {
        if (maxQuality) return selectSize(sizes, 2560, 1440);
        return selectSize(sizes, Math.min(1920, Math.max(displayW, displayH)),
                          Math.min(1080, Math.min(displayW, displayH)));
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
        if (maxQuality(context)) {
            // Up to 12 MP whether or not the camera reports BURST_CAPTURE (phones above 9 GB only).
            Size big = selectSize(sizes, 4096, 3072);
            if (big != null) return big;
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

    /** Role of each physical lens id ("ultrawide", "main", "tele"), filled by classifyLenses. */
    private static final java.util.Map<String, String> LENS_ROLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 35 mm equivalent focal length of a lens, or -1 when the camera does not say. */
    static float equiv35(CameraCharacteristics c) {
        float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal == null || focal.length == 0 || sensor == null) return -1;
        return focal[0] * 43.27f / (float) Math.hypot(sensor.getWidth(), sensor.getHeight());
    }

    /** Below 18 mm equivalent is the ultrawide, above 40 mm a tele lens, the one nearest 24 mm the main. */
    static String role(float equiv, float nearest24) {
        if (equiv < 0) return "?";
        if (equiv < 18) return "ultrawide";
        if (equiv > 40) return "tele";
        return equiv == nearest24 ? "main" : "main-like";
    }

    private static void classifyLenses(CameraManager manager, java.util.Set<String> physical) {
        java.util.Map<String, Float> eq = new java.util.LinkedHashMap<>();
        for (String pid : physical) {
            try {
                eq.put(pid, equiv35(manager.getCameraCharacteristics(pid)));
            } catch (RuntimeException | CameraAccessException e) {
                eq.put(pid, -1f);
            }
        }
        float nearest = -1;
        for (float f : eq.values())
            if (f >= 18 && f <= 40 && (nearest < 0 || Math.abs(f - 24) < Math.abs(nearest - 24))) nearest = f;
        StringBuilder b = new StringBuilder("camera lenses:");
        for (java.util.Map.Entry<String, Float> e : eq.entrySet()) {
            String r = role(e.getValue(), nearest);
            LENS_ROLE.put(e.getKey(), r);
            b.append(' ').append(e.getKey()).append('=').append(r).append('(')
                    .append(e.getValue() < 0 ? "?" : String.format(java.util.Locale.ROOT, "%.0f", e.getValue())).append("mm)");
        }
        android.util.Log.i("iDroid", b.toString());
    }

    /** One line for a physical lens of a logical camera: focal length, sensor size, aperture. */
    private static void logPhysical(CameraManager manager, String pid) {
        try {
            CameraCharacteristics c = manager.getCameraCharacteristics(pid);
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            Float f35 = null;
            if (focal != null && focal.length > 0 && sensor != null)
                f35 = focal[0] * 43.27f / (float) Math.hypot(sensor.getWidth(), sensor.getHeight());
            android.util.Log.i("iDroid", "camera physical " + pid + " focal=" + java.util.Arrays.toString(focal)
                    + " equiv35mm=" + (f35 == null ? "?" : String.format(java.util.Locale.ROOT, "%.0f", f35))
                    + " aperture=" + java.util.Arrays.toString(aperture) + " sensor=" + sensor + " pixels=" + pixels);
        } catch (RuntimeException | CameraAccessException e) {
            android.util.Log.i("iDroid", "camera physical " + pid + " unreadable: " + e);
        }
    }

    /** Logs which physical lens the logical camera uses, when it changes (a lens switch shows up here). */
    private final class ActiveLensLog extends CameraCaptureSession.CaptureCallback {
        private String last;
        private Integer lastAf;
        private boolean steadyLogged;
        private int afLogs;

        @Override
        public void onCaptureProgressed(CameraCaptureSession s, CaptureRequest req, CaptureResult partial) { zoomed(partial); }

        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            zoomed(result);
            handler.post(() -> completed(s, result));
        }

        private void zoomed(CaptureResult result) {
            CameraSteady to = steady;
            if (to != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                to.zoomed(result.get(CaptureResult.SENSOR_TIMESTAMP), result.get(CaptureResult.CONTROL_ZOOM_RATIO));
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Float ratio = result.get(CaptureResult.CONTROL_ZOOM_RATIO), base = zoomRatio;
                if (ratio != null) resultZoom = Math.max(1, ratio / (base == null ? 1 : base));
            }
        }

        private void completed(CameraCaptureSession s, TotalCaptureResult result) {
            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (s == session) {
                afState = af;
                aeState = result.get(CaptureResult.CONTROL_AE_STATE);
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
                if (++metadata % 8 == 0) handler.post(() -> { if (s == session) shutter(); });
                if (steady != null) steady.timing(result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW));
            }
            if ((af == null ? lastAf != null : !af.equals(lastAf)) && afLogs++ < 400) {
                lastAf = af;
                android.util.Log.i("iDroid", "camera focus " + CameraRank.afStateName(af) + " mode="
                        + result.get(CaptureResult.CONTROL_AF_MODE) + " focusDistance="
                        + result.get(CaptureResult.LENS_FOCUS_DISTANCE));
            }
            if (!steadyLogged) {
                steadyLogged = true;
                android.util.Log.i("iDroid", "camera stabilization: electronic="
                        + result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) + " (2 = whole stream) optical="
                        + result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) + " crop="
                        + result.get(CaptureResult.SCALER_CROP_REGION) + " noise reduction="
                        + result.get(CaptureResult.NOISE_REDUCTION_MODE) + " edges=" + result.get(CaptureResult.EDGE_MODE)
                        + " gyro=" + (steady != null && !CameraSteady.refused));
            }
            String id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if (id != null && !id.equals(last)) {
                last = id;
                android.util.Log.i("iDroid", "camera active lens " + id + " (" + LENS_ROLE.getOrDefault(id, "?") + ") zoom="
                        + result.get(CaptureResult.CONTROL_ZOOM_RATIO));
            }
        }
    }

    /** One line per camera in the app log: what Camera2 offers and what the guest is given. */
    private static volatile boolean maxQualityLogged;

    private static void logInventory(CameraManager manager, String id, CameraCharacteristics info, Size[] sizes, Size still) {
        try {
            StringBuilder b = new StringBuilder("camera ").append(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            b.append(facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? " front" : " back");
            int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            b.append(" caps=").append(caps == null ? "[]" : java.util.Arrays.toString(caps));
            java.util.Set<String> physical = info.getPhysicalCameraIds();
            if (!physical.isEmpty()) b.append(" physical=").append(physical);
            android.util.Range<Float> zr = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zr != null) b.append(" zoom=").append(zr);
            Size[] top = sizes.clone();
            java.util.Arrays.sort(top, (x, y) -> Long.compare((long) y.getWidth() * y.getHeight(), (long) x.getWidth() * x.getHeight()));
            b.append(" afModes=").append(java.util.Arrays.toString(info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)))
                    .append(" minFocusDiopters=").append(info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE));
            b.append(" yuvMax=").append(top.length > 0 ? top[0] : "none");
            b.append(" still=").append(still);
            b.append(" maxQuality=").append(maxQualityLogged);
            android.util.Log.i("iDroid", b.toString());
            for (String pid : physical) logPhysical(manager, pid);
            if (!physical.isEmpty()) classifyLenses(manager, physical);
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "camera inventory failed", e);
        }
    }

    /** Settings switch (Camera: maximum quality); read when iOS starts. On by default. */
    static final String MAX_QUALITY = "camera_max_quality";

    /** With the switch off the camera behaves as upstream iDroid does. */
    static boolean maxQualityDefault(Context c) {
        // The smaller preview is what iOS records video from: 1440x1080 cropped to 16:9 has to be enlarged to 1080p.
        return true;
    }

    static boolean maxQuality(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(MAX_QUALITY, maxQualityDefault(c));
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
        maxQualityLogged = maxQuality(context);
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
            logInventory(manager, id, info, sizes, still);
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
        if (cameras.front != null) lenses.put("Front Camera", lens(cameras.front));
        if (cameras.back != null) lenses.put("Back Camera", lens(cameras.back));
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
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                    wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        }
        return lenses;
    }

    private static JSONObject lens(Source source) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (physical != null && pixels != null && pixels.getWidth() > 0)
            lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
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

    private final CameraTap tap = new CameraTap();  // UI thread only
    /** Camera handler only: where a tap asked for focus and exposure, or null for the camera's own choice. */
    private MeteringRectangle[] metered;
    /** Camera handler only: a setting of iOS's is on its way to the camera; a run of them goes as one. */
    private boolean applying;
    private final Runnable unmeter = this::endMetering;
    private static final long METER_MS = 5000;

    /** UI thread: every touch of the panel; iOS gets it all the same. A tap on the open back camera's preview focuses there. */
    void touched(android.view.MotionEvent e, android.view.View screen) {
        Client client = current;
        if (client == null || client.front) return;
        int action = e.getActionMasked();
        int kind = action == android.view.MotionEvent.ACTION_DOWN ? 0 : action == android.view.MotionEvent.ACTION_UP ? 1
                : action == android.view.MotionEvent.ACTION_MOVE ? 2 : 3;
        float w = screen.getWidth(), h = screen.getHeight(), x = e.getX(), y = e.getY();
        if (kind == 0) {
            dragX = x;
            dragY = y;
            dragBase = stops;
            boolean video;
            synchronized (this) { video = !encoders.isEmpty(); }
            dragging = adjustable && !client.controls.brightness && CameraTap.point(x, y, w, h, 90, video) != null;
        } else if (kind == 3) dragging = false;
        if (kind == 2 && dragging && !client.controls.brightness && CameraTap.vertical(x - dragX, y - dragY, w)) {
            stops = CameraTap.stops(dragBase, dragY, y, h);
            handler.removeCallbacks(brightness);
            handler.postDelayed(brightness, 40);  // the last of a run of moves
        }
        if (tap.follow(kind, x, y, w, e.getEventTime())) handler.post(() -> {
            // Taps in quick succession would each start the scan again and none would end: the last one counts.
            handler.removeCallbacks(nextTap);
            if (client.controls.taps) {  // iOS sends its own
                if (client.controls.zoom != 1 && touchLogs++ < 40) Log.i("iDroidCamera", String.format(java.util.Locale.ROOT, "touch at %.3f %.3f, zoom %.2f", x / w, y / h, client.controls.zoom));
                return;
            }
            nextTap = () -> meter(client, x, y, w, h);
            handler.postDelayed(nextTap, CameraRank.tapWait(android.os.SystemClock.uptimeMillis(), lastMeter, TAP_GAP_MS));
        });
    }

    // UI thread only: a finger moved up or down after a tap changes the brightness, as beside an iPhone's focus frame.
    private float dragX, dragY, dragBase;
    private boolean dragging;
    /** Stops brighter or darker than the camera's own choice, until the next tap. */
    private volatile float stops;
    /** A tap was taken as a focus point and its area still holds. */
    private volatile boolean adjustable;

    private void applyBrightness() {
        if (session == null) return;
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
            Log.i("iDroidCamera", "brightness " + stops + " stops");
            if (metered == null) return;
            handler.removeCallbacks(unmeter);
            if (!activeClient.controls.stays()) handler.postDelayed(unmeter, 3 * METER_MS);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "brightness not set", e);
        }
    }

    private int compensation() {
        if (stops == 0) return 0;
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            android.util.Range<Integer> range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            android.util.Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            return range == null || step == null ? 0
                    : CameraTap.compensation(stops, step.floatValue(), range.getLower(), range.getUpper());
        } catch (CameraAccessException | RuntimeException e) {
            return 0;
        }
    }

    // Camera handler only, all of these.
    private static final long TAP_GAP_MS = 700;
    private Runnable nextTap = () -> { };
    private ActiveLensLog lensLog;
    private final Runnable brightness = this::applyBrightness;
    private long lastMeter;
    private Integer afState, aeState;
    /** Photos asked for and not yet taken, and whether focus is held for them. */
    private int shots;
    /** Photos of one frame asked for whose frame has not gone to the guest yet. */
    private int plainOut;
    private Integer iso, boost;
    private Long exposure;
    /** The preview's brightness, 0..255, or 0 when unknown. */
    private double mean;
    /** Time and ISO for the photos of the burst being asked for, or null. */
    private long[] manual;
    /** The request being built is one of several for a merged photo. */
    private boolean inBurst;
    private Night night;
    /** Photos of a burst that came too late to be part of it: up to this time. */
    private long ignoreUntil;
    private java.util.function.Consumer<Night> nightReady;

    /** Several photos on their way to become one. Camera handler only, but for the merging. */
    private static final class Night {
        final CameraNight merge;
        final Client client;
        final long asked = android.os.SystemClock.uptimeMillis();
        float zoom = 1;
        double target;
        int expected, got, waiting;  // waiting: photos asked for meanwhile
        boolean merging;
        Runnable late;
        Night(CameraNight merge, Client client, int expected) {
            this.merge = merge;
            this.client = client;
            this.expected = expected;
        }
    }

    /** Takes several photos to merge into this one where it is dark. False: take a plain one. */
    private boolean nightPhoto(Client client) {
        if (night != null) {
            if (night.client != client) return false;
            night.waiting++;
            return true;
        }
        // Exposure that was set by hand, or made darker on purpose, stays.
        int n = CameraRank.photos(iso, boost);
        double share = n < 2 || stops < 0 || torchOn ? 1 : CameraRank.dimmed(white);
        if (n < 2 || client.controls.manual() || plainOut > 0 || nightReady == null || current != client || activeClient != client || session == null || mergeReader() == null
                || !activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(CameraNight.ENABLED, true)) return false;
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ActivityManager am = activity.getSystemService(ActivityManager.class);
        if (am != null) am.getMemoryInfo(memory);
        if (memory.availMem < 1L << 30) {
            Log.i("iDroidCamera", "night photo: too little memory, a single one");
            return false;
        }
        boolean swap = copyRotation == 90 || copyRotation == 270;
        int w = mergeReader().getWidth(), h = mergeReader().getHeight();
        try {
            // The clocks have to agree to tell a late frame of the burst from a later photo.
            Integer clock = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId())
                    .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            if (clock == null || clock != CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) return false;
            CameraNight merge = CameraNight.open(swap ? h : w, swap ? w : h, n);
            if (merge == null) return false;
            Night made = new Night(merge, client, n);
            List<CaptureRequest> burst = new ArrayList<>();
            CaptureRequest shot;
            inBurst = true;
            manual = nightExposure();
            made.target = stops < 0 ? -1 : darker(share);  // darker on purpose stays so
            try { shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, mergeReader().getSurface()); }
            catch (CameraAccessException | RuntimeException e) { merge.close(); throw e; }
            finally { inBurst = false; }
            made.zoom = stillZoom;
            Log.i("iDroidCamera", "night photo: preview " + (exposure == null ? "?" : exposure / 1e6) + " ms, ISO " + iso + ", brightness "
                    + Math.round(mean) + "; hand " + (steady == null ? "?" : Math.round(steady.smear(w))) + " px/s; asking for " + (manual == null ? "the same" : manual[0] / 1e6 + " ms, ISO " + manual[1] + " boost " + manual[2]));
            for (int i = 0; i < n; i++) burst.add(shot);
            night = made;
            made.late = () -> nightOver(made, "late");
            handler.postDelayed(made.late, 1500 + (stillReader == null ? 400L : 150L) * n);
            session.captureBurst(burst, new CameraCaptureSession.CaptureCallback() {
                private boolean logged;
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult r) {
                    if (logged) return;
                    logged = true;
                    logPhoto(r);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    if (night != made || made.merging) return;
                    made.expected--;
                    if (made.got >= made.expected) nightOver(made, "failed, reason " + failure.getReason());
                }
            }, handler);
            return true;
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "night photo not taken; a single one", e);
            nightDrop();
            return false;
        }
    }

    private long[] nightExposure() throws CameraAccessException {
        CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
        android.util.Range<Integer> isos = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        android.util.Range<Long> times = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        android.util.Range<Integer> boosts = c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE);
        if (torchOn || isos == null || times == null
                || !offers(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                || !offers(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, CaptureRequest.CONTROL_AE_MODE_OFF)) return null;
        // In good light the camera's own exposure is right, and its short times are too.
        if (CameraRank.photos(iso, boost) < 2)
            return iso == null || exposure == null ? null : new long[] {exposure, iso, boost == null || boost <= 0 ? 100 : boost};
        return CameraRank.nightExposure(iso, boost, exposure, stops < 0 ? 0 : mean, isos.getLower(), isos.getUpper(), times.getLower(), times.getUpper(),
                CameraRank.still(steady == null || mergeReader() == null ? 0 : steady.smear(mergeReader().getWidth())),
                boosts == null || boost == null ? 100 : Math.min(300, boosts.getUpper()));
    }

    /** Takes the burst with that share of the light; the brightness it has to be given back, or 0 for none. */
    private double darker(double share) throws CameraAccessException {
        if (share >= 1 || manual == null || iso == null || exposure == null || exposure <= 0 || mean <= 0) return 0;
        CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
        android.util.Range<Integer> isos = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        android.util.Range<Long> times = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        double seen = (double) exposure * iso * (boost == null || boost <= 0 ? 100 : boost);
        double target = CameraRank.brightness(mean, (double) manual[0] * manual[1] * manual[2] / seen);
        manual = CameraRank.dim(manual, share, isos.getLower(), times.getLower());
        Log.i("iDroidCamera", String.format(java.util.Locale.ROOT, "photo with range: %.1f%% white, %.2f of the light, to be %.0f bright", white * 100, share, target));
        return target;
    }

    /** All frames of the burst are in, or no more will come. */
    private void nightOver(Night n, String trouble) {
        if (night != n || n.merging) return;
        handler.removeCallbacks(n.late);
        if (trouble != null) {
            Log.w("iDroidCamera", "night photo: " + n.got + " frames only, " + trouble);
            ignoreUntil = android.os.SystemClock.elapsedRealtimeNanos();
        }
        if (n.got > 0) {
            n.merging = true;
            nightReady.accept(n);
            return;
        }
        n.merge.close();
        night = null;
        for (int i = 0; i <= n.waiting; i++) captureStill(n.client, 2);
    }

    private void nightDrop() {
        Night n = night;
        night = null;
        if (n == null) return;
        handler.removeCallbacks(n.late);
        if (!n.merging) n.merge.close();  // or the thread that merges does
    }

    private static void logPhoto(TotalCaptureResult r) {
        Long exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Log.i("iDroidCamera", "photo taken: exposure " + (exposure == null ? "?" : exposure / 100000 / 10.0) + " ms, ISO "
                + r.get(CaptureResult.SENSOR_SENSITIVITY) + " boost " + r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
                + ", focus " + CameraRank.afStateName(r.get(CaptureResult.CONTROL_AF_STATE)) + " at "
                + r.get(CaptureResult.LENS_FOCUS_DISTANCE) + ", noise reduction " + r.get(CaptureResult.NOISE_REDUCTION_MODE)
                + " edges " + r.get(CaptureResult.EDGE_MODE));
    }
    private boolean focusLocked;
    private int touchLogs;

    private int metadata;
    /** The stream's exposure while the phone moves, in ns, or 0 for the camera's own; and since when it could end. */
    private long shutter, calm;
    private int shutterLogs;

    private long zoomedAt;

    /** Settles the stream's exposure before the first frames, as changing the way of it later costs the video some. */
    private void recordingStarts() {
        if (shutter == 0 && session != null && steady != null && !torchOn && activeClient != null && !activeClient.controls.manual() && !activeClient.controls.locked && shutterFirst()) {
            shutter = CameraRank.recordShutter(iso, boost, exposure);
            if (shutter != 0) Log.i("iDroidCamera", "recording: stream exposure " + shutter / 1e6 + " ms, was " + exposure / 1e6 + " ms, ISO " + iso + " boost " + boost);
        }
        applyNow();
    }

    /** Shorter exposures for the stream while the phone moves, the camera making up for it with sensitivity. */
    private void shutter() {
        if (session == null || steady == null || reader == null || !shutterFirst()) return;
        long time = night != null || shots > 0 ? shutter : torchOn || activeClient == null || activeClient.controls.manual() || activeClient.controls.locked ? 0
                : CameraRank.shutter(iso, boost, exposure, steady.smear(1920), shutter);
        long now = android.os.SystemClock.uptimeMillis();
        // Taking over from the camera, or giving back, makes it pause for some frames: not back in a recording, nor over in a zoom.
        if (recording && (time == 0 || shutter == 0 && now - zoomedAt < 1000)) return;
        if (time != 0 || shutter == 0) calm = now;
        if (time == shutter || time == 0 && now - calm < 1500) return;
        shutter = time;
        if (shutterLogs++ < 100) Log.i("iDroidCamera", "stream exposure " + (time == 0 ? "left to the camera" : time / 1e6 + " ms: the phone moves")
                + ", was " + (exposure == null ? "?" : exposure / 1e6) + " ms, ISO " + iso + " boost " + boost);
        applyNow();
    }

    private boolean shutterFirst() {
        return Build.VERSION.SDK_INT >= 36 && maxQuality(activity) && offers(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES,
                CaptureRequest.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY);
    }

    private void meter(Client client, float x, float y, float w, float h) {
        if (current != client || activeClient != client || session == null || !maxQuality(activity)) return;
        boolean video;
        synchronized (this) { video = !encoders.isEmpty(); }
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            Integer mount = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
            float[] point = CameraTap.point(x, y, w, h, mount == null ? -1 : mount, video);
            if (point == null) return;
            // What is shown is the middle of what the camera sees.
            if (steady != null) for (int i = 0; i < 2; i++) point[i] = (float) (0.5 + (point[i] - 0.5) / CameraSteady.crop(client.controls.zoom));
            stops = 0;
            adjustable = true;
            focusAt(point, video ? "tap to focus, recording" : "tap to focus");
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "tap to focus failed", e);
        }
    }

    /** The area around a point of the sensor, 0..1, or null where the camera does not tell its size. */
    private MeteringRectangle[] area(float[] point) throws CameraAccessException {
        android.graphics.Rect sensor = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId())
                .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (point == null || sensor == null) return null;
        int[] a = CameraTap.area(point, sensor.left, sensor.top, sensor.width(), sensor.height());
        return new MeteringRectangle[] {new MeteringRectangle(a[0], a[1], a[2], a[3], MeteringRectangle.METERING_WEIGHT_MAX - 1)};
    }

    /** No scan takes this long: the camera lost it. */
    private static final long SCAN_MS = 2000;
    private final Runnable stuck = () -> {
        if (session == null || metered == null || afState == null || afState != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) return;
        Log.w("iDroidCamera", "focus scan without an end: started again");
        if (trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)) trigger(CaptureRequest.CONTROL_AF_TRIGGER_START);
        restarted = android.os.SystemClock.uptimeMillis();
    };
    /** When a scan was last started again: results of before it may still say focused. */
    private long restarted;

    private void focusAt(float[] point, String why) {
        try {
            MeteringRectangle[] at = area(point);
            if (at == null) return;
            metered = at;
            // A scan that still runs has to be ended first, or the camera may go on with it for ever and never focus here.
            if (afState != null && afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)
                session.capture(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), CaptureRequest.CONTROL_AF_TRIGGER_CANCEL), null, handler);
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
            session.capture(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), CaptureRequest.CONTROL_AF_TRIGGER_START),
                    null, handler);
            lastMeter = android.os.SystemClock.uptimeMillis();
            Log.i("iDroidCamera", why + ": area " + at[0].getRect());
            handler.removeCallbacks(stuck);
            handler.postDelayed(stuck, SCAN_MS);
            handler.removeCallbacks(unmeter);
            if (activeClient == null || !activeClient.controls.stays()) handler.postDelayed(unmeter, METER_MS);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", why + " failed", e);
            handler.removeCallbacks(unmeter);
            endMetering();
        }
    }

    /** A focus or exposure setting iOS made itself. */
    private void control(Client client, CameraControls.Message m) {
        if (current != client) return;
        CameraControls c = client.controls;
        CameraControls.Todo todo = c.take(m, metered != null);
        boolean step = m.op != CameraControls.ZOOM || Math.abs(c.zoom / loggedZoom - 1) > 0.15 || c.zoom == 1 && loggedZoom != 1;
        if (step && m.op == CameraControls.ZOOM) loggedZoom = c.zoom;
        if (step && controlLogs++ < 400) Log.i("iDroidCamera", "iOS sets " + m + " -> " + todo);
        if (m.op == CameraControls.BIAS && c.brightness) stops = m.value[0];
        if (activeClient != client || session == null) return;  // kept for when it opens
        switch (todo) {
            case FOCUS:
                iosTaps = true;
                if (!c.brightness) stops = 0;
                adjustable = !client.front;
                handler.removeCallbacks(nextTap);
                float[] at = c.focus;
                nextTap = () -> {
                    if (activeClient == client && session != null) focusAt(sensorPoint(at), "iOS focuses");
                };
                handler.postDelayed(nextTap, CameraRank.tapWait(android.os.SystemClock.uptimeMillis(), lastMeter, TAP_GAP_MS));
                break;
            case ZOOM:
                if (steady != null) steady.want(c.zoom);
                zoomedAt = android.os.SystemClock.uptimeMillis();
                if (applying) break;
                applying = true;
                // Meanwhile the picture is drawn enlarged; a new request for every step would cost the camera frames.
                handler.postDelayed(applySettings, steady == null ? 30 : recording ? 130 : 66);
                break;
            case RELEASE:
                handler.removeCallbacks(unmeter);
                endMetering();
                break;
            case APPLY:
                if (c.stays()) handler.removeCallbacks(unmeter);
                else if (metered != null) {
                    handler.removeCallbacks(unmeter);
                    handler.postDelayed(unmeter, m.op == CameraControls.BIAS ? 3 * METER_MS : METER_MS);
                }
                if (applying) break;
                applying = true;
                handler.postDelayed(applySettings, 30);
                break;
            default:
        }
    }
    private int controlLogs;
    private float loggedZoom = 1;
    /** iOS sent a tap of its own since the app started: touches need no guessing any more. */
    private static volatile boolean iosTaps;

    private final Runnable applySettings = this::applyNow;

    private void applyNow() {
        applying = false;
        if (session == null) return;
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "iOS's setting not made", e);
        }
    }

    /** Where on the sensor a point of the picture iOS gets is, or null when unknown. */
    private float[] sensorPoint(float[] point) {
        if (cameraRotation != null && cameraRotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) return null;
        boolean video;
        synchronized (this) { video = !encoders.isEmpty(); }
        return CameraControls.onSensor(point, turned, video, steady != null ? CameraSteady.crop(activeClient == null ? 1 : activeClient.controls.zoom) : 1);
    }

    /** iOS's focus and exposure settings, over the camera's own. */
    private void apply(CameraControls c, CaptureRequest.Builder builder) throws CameraAccessException {
        CameraCharacteristics info = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
        Float nearest = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (c.lens != null && nearest != null && nearest > 0
                && offers(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CaptureRequest.CONTROL_AF_MODE_OFF)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, CameraControls.dioptres(c.lens, nearest));
        } else if (c.holds() && offers(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CaptureRequest.CONTROL_AF_MODE_AUTO))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);  // moves on a trigger only
        if (c.exposure != null && regions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0) {
            MeteringRectangle[] at = area(sensorPoint(c.exposure));
            if (at != null) builder.set(CaptureRequest.CONTROL_AE_REGIONS, at);
        }
        android.util.Range<Integer> isos = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        android.util.Range<Long> times = info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        if (c.manual() && isos != null && times != null
                && offers(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, CaptureRequest.CONTROL_AE_MODE_OFF)) {
            long time = times.clamp((long) (c.seconds * 1e9));
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time);
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, isos.clamp(Math.round(c.iso)));
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(33_333_333L, time));
        } else if (c.locked) builder.set(CaptureRequest.CONTROL_AE_LOCK, true);
    }

    /** Back to continuous focus and the camera's own exposure. */
    private void endMetering() {
        adjustable = false;
        // Or a brightness set long ago would darken every photo after it; iOS's exposure dial stays as set.
        stops = activeClient == null ? 0 : activeClient.controls.lastingStops;
        if (activeClient != null) activeClient.controls.exposure = null;
        if (metered == null) return;
        metered = null;
        if (session == null) return;
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "continuous focus not restored", e);
        }
    }

    private int regions(CameraCharacteristics.Key<Integer> key) {
        try {
            Integer n = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId()).get(key);
            return n == null ? 0 : n;
        } catch (CameraAccessException | RuntimeException e) {
            return 0;
        }
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return request(template, target, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
    }

    private CaptureRequest request(int template, Surface target, int trigger) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        float relative = 1;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Float ratio = lensZoom(template != CameraDevice.TEMPLATE_STILL_CAPTURE);
            if (ratio != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio);
                if (steady != null && template == CameraDevice.TEMPLATE_PREVIEW) steady.asked(ratio);
                relative = Math.max(1, ratio / (zoomRatio == null ? 1 : zoomRatio));
            }
        }
        if (template == CameraDevice.TEMPLATE_STILL_CAPTURE) stillZoom = relative;
        else streamZoom = relative;
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        if (maxQuality(activity)) {  // otherwise the camera's template decides, as upstream
            int af = autoFocusMode();
            boolean video;
            synchronized (this) { video = !encoders.isEmpty(); }
            // While recording the lens moves gently instead of hunting.
            if (video && offers(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                af = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
            if (af >= 0) builder.set(CaptureRequest.CONTROL_AF_MODE, af);
        }
        if (metered != null) {
            if (regions(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, metered);
            }
            if (regions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, metered);
        }
        if (activeClient != null) apply(activeClient.controls, builder);
        int brighter = compensation();
        if (brighter != 0) builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, brighter);
        if (trigger != CaptureRequest.CONTROL_AF_TRIGGER_IDLE) builder.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger);
        // For a photo too: no exposure longer than a 30th of a second, or a moving hand blurs it in the dark.
        if (maxQuality(activity)) {
            android.util.Range<Integer> fps = steadyFps();
            if (fps != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
        }
        // Electronic stabilization of the stream iOS shows and records. Photos (TEMPLATE_STILL_CAPTURE) stay uncropped.
        if (template == CameraDevice.TEMPLATE_PREVIEW) {
            if (shutter > 0 && Build.VERSION.SDK_INT >= 36) {
                builder.set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, CaptureRequest.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY);
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter);
            }
            int steady = videoStabilization();
            if (steady >= 0) builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, steady);
        }
        // Steadier video where the lens has it; unlike electronic stabilization it crops nothing.
        // Not under the gyroscope's, which cannot see the lens move. A photo has it either way.
        if (template == CameraDevice.TEMPLATE_PREVIEW && gyroSteady() && recording) {
            if (opticalStabilization()) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        } else if (opticalStabilization())
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        if (template == CameraDevice.TEMPLATE_STILL_CAPTURE && maxQuality(activity)) {
            // Merging removes the noise itself (night.c): the camera's, before it, washes a colour over the edge of what is
            // as bright as its surroundings, and smears fine detail.
            int noise = inBurst ? CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL : CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            int edges = inBurst ? CaptureRequest.EDGE_MODE_OFF : CaptureRequest.EDGE_MODE_HIGH_QUALITY;
            if (offers(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, noise))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, noise);
            if (offers(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, edges)) builder.set(CaptureRequest.EDGE_MODE, edges);
            finest(builder);
            if (jpegReader != null && target == jpegReader.getSurface()) {
                builder.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
                builder.set(CaptureRequest.JPEG_ORIENTATION, 0);  // iOS turns the photo itself
            }
            if (inBurst) {  // all alike in brightness and colour
                if (manual != null) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manual[0]);
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, (int) manual[1]);
                    builder.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(33_333_333L, manual[0]));
                    if (boost != null) builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, (int) manual[2]);
                } else builder.set(CaptureRequest.CONTROL_AE_LOCK, true);
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true);
            }
        }
        builder.addTarget(target);
        return builder.build();
    }

    /**
     * The camera's best processing for a photo where its template asks for less. A curve or a distortion correction that
     * is off stays off, as either would change the picture against the viewfinder (after OneiOS's quality.rs, MIT licence).
     */
    private void finest(CaptureRequest.Builder b) {
        finest(b, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, false);
        finest(b, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE, false);
        finest(b, CameraCharacteristics.SHADING_AVAILABLE_MODES, CaptureRequest.SHADING_MODE, false);
        finest(b, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            finest(b, CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES, CaptureRequest.DISTORTION_CORRECTION_MODE, true);
    }

    private void finest(CaptureRequest.Builder b, CameraCharacteristics.Key<int[]> modes, CaptureRequest.Key<Integer> key, boolean onlyFromFast) {
        // FAST is 1 and HIGH_QUALITY 2 for each of these.
        Integer is = b.get(key);
        if (is != null && is == 2 || onlyFromFast && (is == null || is != 1) || !offers(modes, 2)) return;
        b.set(key, 2);
    }

    /** What the latest requests zoom to, against iOS's whole picture. */
    private float stillZoom = 1, streamZoom = 1;
    /** The zoom of the photos under way, by the camera's time for them: it can change before their pictures come. */
    private final java.util.LinkedHashMap<Long, Float> stillZooms = new java.util.LinkedHashMap<Long, Float>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, Float> e) { return size() > 16; }
    };
    /** From the latest result: what the stream that is not steadied shows. */
    private volatile float resultZoom;

    private float zoomOf(Image still) {
        Float zoom = stillZooms.remove(still.getTimestamp());
        return zoom == null ? stillZoom : zoom;
    }

    /** The camera's zoom ratio for iOS's zoom, or null to leave it alone. The steadied stream is drawn enlarged for the rest. */
    private Float lensZoom(boolean stream) throws CameraAccessException {
        double zoom = activeClient == null ? 1 : activeClient.controls.zoom;
        if (zoom == 1 && zoomRatio != null) return zoomRatio;
        android.util.Range<Float> range = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId())
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return zoomRatio;
        if (stream && steady != null) zoom /= CameraControls.spare(zoom);
        return range.clamp((float) (zoom * (zoomRatio == null ? 1 : zoomRatio)));
    }

    private void startPreview(Client client, Source source) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : source.still;
            Size preview = client.sentPreview != null ? client.sentPreview : previewSize(activity, source.sizes);
            if (preview == null) preview = still;
            openPreview(client, out, preview);
            if (!still.equals(preview))
                openStills(client, out, still);
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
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
        if (steady != null) { steady.close(); steady = null; }
        android.content.SharedPreferences prefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
        Size source = preview;
        if (maxQuality(activity) && prefs.getBoolean(STABILIZE, true) && prefs.getBoolean(CameraSteady.ENABLED, true)) {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            if (!sourceRefused) source = steadySource(c, preview);
            steady = CameraSteady.open(activity, c, client.front, turned, zoomRatio, source, preview);
            if (steady == null) source = preview;
            else steady.want(client.controls.zoom);
        }
        reader = makeReader(client, out, source, 0, false);
    }

    /** The smallest stream of the same shape that makes up for the edges given up, at 30 frames a second. */
    private static Size steadySource(CameraCharacteristics c, Size preview) {
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        Size best = preview;
        if (sizes != null) for (Size s : sizes) {
            if ((long) s.getWidth() * preview.getHeight() != (long) s.getHeight() * preview.getWidth()
                    || s.getWidth() < preview.getWidth() * CameraSteady.CROP || s.getWidth() > preview.getWidth() * 1.7
                    || map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) > 33_400_000) continue;
            if (best == preview || s.getWidth() < best.getWidth()) best = s;
        }
        return best;
    }

    private boolean gyroSteady() { return steady != null && !CameraSteady.refused; }

    private boolean offers(CameraCharacteristics.Key<int[]> key, int mode) {
        try {
            int[] all = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId()).get(key);
            if (all != null) for (int m : all) if (m == mode) return true;
        } catch (CameraAccessException | RuntimeException e) {
            // leave the template's
        }
        return false;
    }

    /** The gyroscope does not match the picture: the camera's own stabilization instead, from the next frame on. */
    private void gyroRefused() {
        Log.w("iDroidCamera", "gyro stabilization does not match the picture; using the camera's own");
        if (session == null) return;
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "camera's own stabilization not set", e);
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (jpegReader != null) targets.add(jpegReader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        final int opened = generation;
        CameraCaptureSession.StateCallback stateCallback = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                lensLog = new ActiveLensLog();
                try {
                    Size still = singleReader() != null ? new Size(singleReader().getWidth(), singleReader().getHeight()) : shown;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (Size src : new Size[]{shown, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        client.socket.getOutputStream().write(dimensions.array());
                        client.sentCameraId = camera.getId();
                        client.sentPreview = shown;
                        client.sentStill = still;
                    }
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + shown + " from " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight()
                          + (jpegReader == null ? " YUV" : stillReader == null ? " JPEG" : " JPEG and YUV") + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio));
                    configured.setRepeatingRequest(preview, lensLog, results);
                    TorchLink.cameraStreaming(camera.getId(), torch);
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        };
        // With maximum quality the 12 MP stream is declared a still capture and the other a preview, which
        // lets the camera HAL choose its high-quality pipeline for photos. The plain session stays the fallback.
        usedUseCases = false;
        if (singleReader() != null && !useCasesRefused && maxQuality(activity) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && supportsUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW)
                && supportsUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE)) {
            try {
                OutputConfiguration p = new OutputConfiguration(reader.getSurface());
                p.setStreamUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW);
                List<OutputConfiguration> outputs = new ArrayList<>();
                outputs.add(p);
                for (Surface still : targets.subList(1, targets.size())) {
                    OutputConfiguration st = new OutputConfiguration(still);
                    st.setStreamUseCase(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE);
                    outputs.add(st);
                }
                SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        outputs, handler::post, stateCallback);
                config.setSessionParameters(preview);  // stabilization and frame rate from the first frame on
                camera.createCaptureSession(config);
                usedUseCases = true;
                Log.i("iDroidCamera", "stream use cases: preview + still capture");
                return;
            } catch (RuntimeException e) {
                Log.w("iDroidCamera", "stream use cases refused; plain session", e);
            }
        }
        camera.createCaptureSession(targets, stateCallback, handler);
    }

    private boolean supportsUseCase(long useCase) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            long[] all = c.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES);
            if (all != null) for (long x : all) if (x == useCase) return true;
        } catch (CameraAccessException | RuntimeException e) {
            // not supported as far as we can tell
        }
        return false;
    }


    /** A fixed 30 fps AE range when the camera offers one (video ran at about 15 fps on the ultrawide lens). */
    private android.util.Range<Integer> steadyFps() {
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            android.util.Range<Integer>[] all = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (all == null) return null;
            int[][] ranges = new int[all.length][];
            for (int i = 0; i < all.length; i++) ranges[i] = new int[] {all[i].getLower(), all[i].getUpper()};
            int[] best = CameraRank.bestFps(ranges, 30);
            return best == null ? null : new android.util.Range<>(best[0], best[1]);
        } catch (CameraAccessException | RuntimeException e) {
            return null;
        }
    }


    /** Continuous autofocus where the camera has it. The template default was left to the camera's HAL. */
    private int autoFocusMode() {
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            return CameraRank.bestAfMode(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
        } catch (CameraAccessException | RuntimeException e) {
            return -1;
        }
    }

    /** Settings switch: electronic video stabilization, at the cost of the picture's edges. On by default. */
    static final String STABILIZE = "camera_stabilize";

    /** The stabilization mode to ask for, or -1 to leave the camera's own. */
    private int videoStabilization() {
        if (gyroSteady()) return CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF;
        if (steadyRefused || !activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(STABILIZE, true)) return -1;
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            return CameraRank.bestStabilization(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));
        } catch (CameraAccessException | RuntimeException e) {
            return -1;
        }
    }

    private boolean opticalStabilization() {
        try {
            CameraCharacteristics c = activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId());
            int[] modes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            if (modes != null) for (int m : modes)
                if (m == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) return true;
        } catch (CameraAccessException | RuntimeException e) {
            // leave the camera's own default
        }
        return false;
    }

    /** This camera refused the session with stabilization, stream use cases or the larger preview: not asked for again. */
    private static volatile boolean steadyRefused, useCasesRefused, largeRefused, sourceRefused;
    private boolean usedUseCases;

    /** One step back from maximum quality towards the plain session, tried before stills are given up. */
    private boolean stepDown(Client client) throws CameraAccessException {
        if (jpegReader != null) {  // the newest wish goes first: without it the rest is known to work
            photoStreams = stillReader != null ? 1 : 2;
            Log.w("iDroidCamera", "photo streams refused; trying " + (photoStreams == 1 ? "JPEG alone" : "YUV alone"));
            try { openStills(client, client.socket.getOutputStream(), new Size(jpegReader.getWidth(), jpegReader.getHeight())); }
            catch (IOException e) { return false; }
            configureSession(client);
            return true;
        }
        if (shown != null && reader.getWidth() > shown.getWidth()) {
            Log.w("iDroidCamera", "stream of " + reader.getWidth() + "x" + reader.getHeight() + " for stabilization refused; trying " + shown);
            sourceRefused = true;
            ImageReader old = reader;
            try { openPreview(client, client.socket.getOutputStream(), shown); }
            catch (IOException e) { return false; }
            old.close();
            configureSession(client);
            return true;
        }
        if (videoStabilization() > 0) {
            Log.w("iDroidCamera", "session with electronic stabilization refused; trying without");
            steadyRefused = true;
            configureSession(client);
            return true;
        }
        if (usedUseCases) {
            Log.w("iDroidCamera", "session with stream use cases refused; trying without");
            useCasesRefused = true;
            configureSession(client);
            return true;
        }
        // Only while the guest has no frame size yet: it cannot change under it.
        if (client.sentPreview != null || largeRefused || !maxQuality(activity)) return false;
        Size[] sizes = yuvSizes(activity.getSystemService(CameraManager.class).getCameraCharacteristics(camera.getId()));
        if (sizes == null) return false;
        largeRefused = true;
        Size smaller = previewSize(activity, sizes);
        if (smaller == null || (smaller.getWidth() == reader.getWidth() && smaller.getHeight() == reader.getHeight()))
            return false;
        Log.w("iDroidCamera", "preview " + reader.getWidth() + "x" + reader.getHeight() + " refused; trying " + smaller);
        ImageReader old = reader;
        try {
            openPreview(client, client.socket.getOutputStream(), smaller);
        } catch (IOException e) {
            return false;
        }
        old.close();
        configureSession(client);
        return true;
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        if (stepDown(client)) return;
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client.socket);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    /** The share of the stream that is as good as white. */
    private double white;

    /** Average brightness and that share, from some thousand points. */
    private void measure(Image.Plane y, int width, int height) {
        ByteBuffer b = y.getBuffer();
        int base = b.position(), row = y.getRowStride(), pixel = y.getPixelStride(), n = 0, full = 0;
        long sum = 0;
        for (int j = height / 160; j < height; j += height / 80)
            for (int i = width / 160; i < width; i += width / 80, n++) {
                int v = b.get(base + j * row + i * pixel) & 255;
                sum += v;
                if (v >= 245) full++;
            }
        mean = n == 0 ? 0 : (double) sum / n;
        white = n == 0 ? 0 : (double) full / n;
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag, boolean jpeg) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        // Before each frame, once iOS zooms by the lens: 2 and the zoom it shows.
        int start = 1 + Float.BYTES, payload = start + 1 + Long.BYTES;
        CameraSteady steadier = tag == 0 ? steady : null;
        // The stream has two: the next frame is drawn while the last one is still on its way.
        byte[] frame = new byte[payload + (steadier == null ? width * height : shown.getWidth() * shown.getHeight()) * 3 / 2];
        CameraYuv yuv = jpeg ? null : new CameraYuv(width, height, rotation);
        frame[0] = 2;
        frame[start] = (byte) tag;
        byte[] other = tag == 0 ? frame.clone() : null;
        // acquireLatestImage needs two free slots in addition to the waiting preview.
        int maxImages = tag == 0 ? 5 : 3;
        ImageReader images = ImageReader.newInstance(width, height, jpeg ? ImageFormat.JPEG : ImageFormat.YUV_420_888, maxImages);
        ImageReader.OnImageAvailableListener listener = new ImageReader.OnImageAvailableListener() {
            private boolean sending;
            /** Where the next frame goes; the stream's two take turns. */
            private byte[] into = frame;
            private ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            private ByteBuffer spare = other == null ? null : ByteBuffer.wrap(other).order(ByteOrder.LITTLE_ENDIAN);
            /** `into` is drawn and waits for the other one to be sent. */
            private boolean ready;
            private int sent, stale;
            private long sendTime;
            private Image pending;
            private boolean shotAtAcquisition;
            private int counted;
            private int unread;  // JPEGs
            { if (tag == 1) nightReady = this::merge; }  // of the two, the YUV one is made last

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && !photoReader(source))) return;
                if (sending && tag == 1) return;
                Image next = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage();
                if (next == null) return;
                if (tag == 1 && (night != null || next.getTimestamp() <= ignoreUntil)) {
                    if (jpeg) collectJpeg(next);
                    else collect(next);
                    return;
                }
                if (jpeg) {
                    single(source, next);
                    return;
                }
                // A preview waiting on the socket cannot satisfy a later shutter request.
                shotAtAcquisition = client.pendingPreviewShots > 0;
                if (tag == 1 ? sending : ready) {
                    // A short socket stall shouldn't cost the recorder a frame. On
                    // longer stalls keep draining Camera2 and replace stale previews.
                    if (pending != null) { pending.close(); stale++; }
                    pending = next;
                    return;
                }
                send(source, next);
            }

            private void copy(Image image, byte[] into, int at) {
                Image.Plane[] planes = image.getPlanes();
                Image.Plane y = planes[0], u = planes[1], v = planes[2];
                yuv.copy(into, at,
                        y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                        u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                        v.getBuffer(), v.getRowStride(), v.getPixelStride());
            }

            private byte[] bytes(Image image) {
                ByteBuffer from = image.getPlanes()[0].getBuffer();
                byte[] all = new byte[from.remaining()];
                from.get(all);
                return all;
            }

            /** The camera's own JPEG as the photo. */
            private void single(ImageReader source, Image next) {
                long ts;
                float zoom;
                byte[] taken;
                try (Image image = next) {
                    retries = errors = 0;
                    ts = image.getTimestamp();
                    zoom = zoomOf(image);
                    taken = bytes(image);
                }
                sending = true;  // `frame` is taken until the photo is on its way
                photos.execute(() -> {
                    boolean good = CameraJpeg.decode(taken, width, height, rotation, frame, payload);
                    handler.post(() -> {
                        if (good) {
                            header.putLong(start + 1, ts);
                            header.putFloat(1, zoom);
                            transmit(source);
                            return;
                        }
                        sending = false;
                        if (current != client || !photoReader(source)) return;
                        if (plainOut > 0) plainOut--;
                        photoStreams = 2;  // the other stream from here on; without one, from the next opening
                        if (stillReader != null || ++unread < 3) captureStill(client, 2);
                        else disconnect(client.socket);
                        onImageAvailable(source);
                    });
                });
            }

            /** As below, from a JPEG. */
            private void collectJpeg(Image next) {
                Night n = night;
                long ts;
                byte[] taken;
                try (Image image = next) {
                    ts = image.getTimestamp();
                    if (n == null || n.merging || ts <= ignoreUntil) return;
                    retries = errors = 0;
                    taken = bytes(image);
                }
                // No photo is on its way, so `frame` belongs to what `photos` does, one after another.
                photos.execute(() -> {
                    boolean good = CameraJpeg.decode(taken, width, height, rotation, frame, payload) && n.merge.add(frame, payload, ts);
                    handler.post(() -> {
                        if (night != n || n.merging) return;
                        if (good) n.got++;
                        else n.expected--;
                        if (n.got >= n.expected) nightOver(n, null);
                    });
                });
            }

            /** One frame of a night photo, or a leftover of one. `frame` is free: no plain photo is on its way. */
            private void collect(Image next) {
                Night n = night;
                try (Image image = next) {
                    if (n == null || n.merging || image.getTimestamp() <= ignoreUntil) return;
                    retries = errors = 0;
                    copy(image, frame, payload);
                    if (n.merge.add(frame, payload, image.getTimestamp())) n.got++;
                    else n.expected--;
                }
                if (n.got >= n.expected) nightOver(n, null);
            }

            private void merge(Night n) {
                ImageReader source = mergeReader();
                photos.execute(() -> {
                    long ts = 0;
                    try { ts = n.merge.merge(frame, payload, n.target); }
                    finally {
                        n.merge.close();
                        long at = ts;
                        handler.post(() -> {
                            if (night != n) return;  // the camera was closed meanwhile
                            night = null;
                            if (current != client || source != mergeReader()) return;
                            if (at == 0) captureStill(client, 2);
                            else {
                                Log.i("iDroidCamera", "night photo: " + (android.os.SystemClock.uptimeMillis() - n.asked) + " ms in all");
                                header.putLong(start + 1, at);
                                header.putFloat(1, n.zoom);
                                plainOut++;
                                transmit(source);
                                shotDone();
                            }
                            for (int i = 0; i < n.waiting; i++) captureStill(client, 2);
                        });
                    }
                });
            }

            private void send(ImageReader source, Image next) {
                try (Image image = next) {
                    retries = errors = 0;
                    header.putLong(start + 1, image.getTimestamp());
                    if (tag == 0 && ++counted % 8 == 0) measure(image.getPlanes()[0], width, height);
                    if (steadier != null) steadier.calm(!recording);
                    Boolean drawn = steadier == null ? null : steadier.frame(image.getPlanes(), into, payload, image.getTimestamp());
                    if (drawn == null) {
                        copy(image, steadier == null ? into : steadier.scratch(), steadier == null ? payload : 0);
                        drawn = steadier == null || steadier.frame(into, payload, image.getTimestamp());
                    }
                    if (!drawn) handler.post(CameraLink.this::gyroRefused);
                    header.putFloat(1, tag == 1 ? zoomOf(image) : steadier != null ? steadier.shown() : resultZoom > 0 ? resultZoom : streamZoom);
                    if (tag == 0) {
                        into[start] = 0;
                        if (shotAtAcquisition) {
                            into[start] = 1;
                            client.pendingPreviewShots--;
                        }
                    }
                }
                if (sending) ready = true;
                else transmit(source);
            }

            private void transmit(ImageReader source) {
                sending = true;
                int from = client.controls.zooms ? 0 : start;
                byte[] full = into;
                if (spare != null) {
                    ByteBuffer next = spare;
                    spare = header;
                    header = next;
                    into = next.array();
                }
                sender.post(() -> {
                    long began = System.nanoTime();
                    try { out.write(full, from, full.length - from); }
                    catch (IOException e) { disconnect(client.socket); }
                    long took = System.nanoTime() - began;
                    handler.post(() -> {
                        sending = false;
                        sendTime += took;
                        if (tag == 0 && ++sent % 300 == 0) {
                            Log.i("iDroidCamera", String.format(java.util.Locale.ROOT, "stream: %d frames sent, %.1f ms each lately, %d left out as iOS was behind", sent, sendTime / 300e6, stale));
                            sendTime = 0;
                        }
                        if (tag == 1) {
                            if (photoReader(source) && plainOut > 0) plainOut--;
                            onImageAvailable(source);
                        }
                        else if (ready) {
                            ready = false;
                            if (current == client && source == reader) transmit(source);
                        }
                        if (tag == 0 && pending != null) {
                            Image latest = pending;
                            pending = null;
                            if (current == client && source == reader) send(source, latest);
                            else latest.close();
                        }
                    });
                });
            }
        };
        images.setOnImageAvailableListener(listener, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client || activeClient != client || session == null) return;
        if (singleReader() == null || !maxQuality(activity)) { captureStill(client, 2); return; }
        shots++;
        long now = android.os.SystemClock.uptimeMillis();
        // Continuous focus stays where it is for the photo, after finishing what it is at: it starts anew at any moment, and
        // did so in the middle of a night photo's frames.
        if (afState != null && afState != CaptureResult.CONTROL_AF_STATE_INACTIVE && metered == null && !focusLocked && !client.controls.stays() && trigger(CaptureRequest.CONTROL_AF_TRIGGER_START))
            focusLocked = true;
        whenFocused(client, generation, now, metered != null);
    }

    private void whenFocused(Client client, int opened, long asked, boolean tapped) {
        if (opened != generation || current != client) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - restarted < 500 || CameraRank.holdPhoto(afState, client.controls.manual() || client.controls.locked ? null : aeState, tapped, now - asked)) {
            handler.postDelayed(() -> whenFocused(client, opened, asked, tapped), 15);
            return;
        }
        Log.i("iDroidCamera", "photo: focus " + CameraRank.afStateName(afState) + ", exposure state " + aeState + " after " + (now - asked) + " ms");
        if (!nightPhoto(client)) captureStill(client, 2);
    }

    /** Lets continuous focus go on once the last photo asked for is taken. */
    private void shotDone() {
        if (shots > 0) shots--;
        if (shots > 0 || !focusLocked) return;
        focusLocked = false;
        trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
    }

    private boolean trigger(int what) {
        try {
            session.capture(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), what), null, handler);
            return true;
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "focus trigger " + what + " failed", e);
            return false;
        }
    }

    /** A photo that fails is taken again: cutting the connection freezes the iOS camera until it is reopened. */
    private void captureStill(Client client, int more) {
        if (current != client || activeClient != client || session == null) return;
        if (singleReader() == null) { client.pendingPreviewShots++; return; }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, singleReader().getSurface());
            plainOut++;
            float zoom = stillZoom;
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long timestamp, long frame) {
                    stillZooms.put(timestamp, zoom);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult r) {
                    if (s != session) return;
                    logPhoto(r);
                    shotDone();
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    again(s, "failed, reason " + failure.getReason());
                }
                // Taken, but its picture will never come: iOS would wait for it forever.
                @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req, Surface target, long frame) {
                    again(s, "lost");
                }
                private void again(CameraCaptureSession s, String why) {
                    if (paused || lost || s != session) return;
                    if (plainOut > 0) plainOut--;
                    Log.w("iDroidCamera", "photo " + why + ", tries left " + more);
                    if (more > 0) { captureStill(client, more - 1); return; }
                    shotDone();
                    disconnect(client.socket);
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) { lose(); }
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (session == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), lensLog, results);
                } catch (CameraAccessException | IllegalStateException e) {
                    releaseCamera();  // or the reopening would undo a later request
                    lose();
                    return;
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

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        activeClient = null;
        shutter = 0;
        stillZoom = streamZoom = 1;
        resultZoom = 0;
        stillZooms.clear();
        metered = null;
        afState = aeState = null;
        stops = 0;
        applying = false;
        handler.removeCallbacks(applySettings);
        adjustable = false;
        handler.removeCallbacks(brightness);
        shots = 0;
        plainOut = 0;
        iso = boost = null;
        exposure = null;
        mean = 0;
        nightDrop();
        focusLocked = false;
        lastMeter = 0;
        handler.removeCallbacks(unmeter);
        handler.removeCallbacks(nextTap);
        torchOn = false;
        TorchLink.cameraClosed(torch);
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (steady != null) { steady.close(); steady = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
        if (jpegReader != null) { jpegReader.close(); jpegReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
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
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        resultThread.quitSafely();
        socketThread.quitSafely();
    }
}
