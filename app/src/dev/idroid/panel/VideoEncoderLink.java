// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Semaphore;

/**
 * Camera socket modes 8 (AVC, camera recordings), 9 (HEVC, AirPlay mirroring),
 * and 11 (AVC, real-time low-latency CarPlay / AirPlay screen display).
 * One NV12 frame in, one access unit out, all integers big-endian.
 */
final class VideoEncoderLink {
    static final int MODE_CAMERA_AVC = 8;
    static final int MODE_SCREEN_HEVC = 9;
    static final int MODE_CARPLAY_AVC = 11;
    private static final String TAG = "iDroidEncoder";
    private static final int NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    private static final int FLEXIBLE = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
    private final boolean flexible;
    private static final int CARPLAY_FPS = 30;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int width, height, stride, slice;
    private final byte[] pixels;
    private byte[] encoded = new byte[65536];
    private final Semaphore queued = new Semaphore(0);
    private final ArrayDeque<Long> submittedPts = new ArrayDeque<>();
    private final boolean screen;
    private final boolean carplay;
    private final boolean cbr;
    private final boolean films;
    // A camera's frame has up to 12.6 million pixels, and iOS waits two seconds for its reply.
    private final long waitUs;
    private static final long START_US = 4_000_000;  // with AvcProtocol.EarlyLength
    private final int rate;
    private final int targetBits;
    private final int minBits, maxBits;

    /**
     * An encoder for the next film, begun and past its first frame, while iOS has the camera open. To begin one takes up to 0.8 s,
     * iOS keeps no more than 0.6 s of frames meanwhile, and a film had a hole at its start. Guarded by READY, as what is below.
     */
    private static VideoEncoderLink ready;
    private static final Object READY = new Object();
    private static boolean wanted, making;
    /** Size, rate and data of iOS's films: what it asks for at 1080p until one was made. */
    private static int[] usual = {1920, 1080, 30, 7_651_584};
    private static volatile Boolean hevc;  // whether the phone has an encoder for it; to look takes 0.1 s

    /** The camera is open. */
    static void warm() {
        if (Build.VERSION.SDK_INT < 29) return;
        int[] as;
        synchronized (READY) {
            wanted = true;
            if (ready != null || making) return;
            making = true;
            as = usual;
        }
        Thread t = new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            android.os.Process.setThreadPriority(5);
            VideoEncoderLink made = null;
            try {
                made = open(as[0], as[1], as[2], filmBits(as[3]), true, false, true);
                if (made != null) made.prime();
                Log.i(TAG, "encoder made ready ahead in " + (SystemClock.elapsedRealtime() - start) + " ms");
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "encoder not made ready ahead", e);
                if (made != null) made.release();
                made = null;
            }
            synchronized (READY) {
                making = false;
                if (wanted) ready = made;
                else if (made != null) made.release();
                READY.notifyAll();
            }
        }, "encoder-warm");
        t.start();
    }

    /** The camera is closed: an encoder kept takes memory, and one of the few there are from other apps. */
    static void cool() {
        VideoEncoderLink left;
        synchronized (READY) {
            wanted = false;
            left = ready;
            ready = null;
        }
        if (left != null) left.release();
    }

    /** The one made ready, if it fits; else it gives way to the one that will be opened. */
    private static VideoEncoderLink taken(int w, int h, int rate, int bits) {
        VideoEncoderLink r;
        synchronized (READY) {
            long until = SystemClock.elapsedRealtime() + 1500;
            try {
                for (long left; making && (left = until - SystemClock.elapsedRealtime()) > 0; ) READY.wait(left);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            r = ready;
            ready = null;
        }
        if (r == null) return null;
        try {
            if (r.width == w && r.height == h && r.rate == rate && (r.surface != null) == direct(w, h, rate)) {
                Bundle change = new Bundle();
                change.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, AvcProtocol.clampBitrate(r.surface != null ? bits * more(w) : bits, r.minBits, r.maxBits));
                r.codec.setParameters(change);  // throws where the phone has taken it back meanwhile
                return r;
            }
        } catch (RuntimeException e) { Log.w(TAG, "the encoder made ready is gone", e); }
        r.release();
        return null;
    }

    static void serve(LocalSocket socket, boolean screen) throws IOException {
        serve(socket, screen ? MODE_SCREEN_HEVC : MODE_CAMERA_AVC, 30);
    }

    static void serve(LocalSocket socket, int mode) throws IOException {
        serve(socket, mode, 30);
    }

    static void serve(LocalSocket socket, int mode, int cameraRate) throws IOException {
        serve(socket, mode, cameraRate, false);
    }

    /** films: the frames are the camera's, in BT.601, also when they come as HEVC. */
    static void serve(LocalSocket socket, int mode, int cameraRate, boolean films) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return;
        boolean screen = (mode == MODE_SCREEN_HEVC);
        boolean carplay = (mode == MODE_CARPLAY_AVC);
        DataInputStream in = new DataInputStream(new LocalSocketInput(socket.getInputStream()));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        if (screen) {
            // iOS opens its encoder before it has settled the rates, and sends them with the first
            // frame, if that session gets one. Without an encoder here it is told so at once.
            if (hevc == null) hevc = hasHardware(MediaFormat.MIMETYPE_VIDEO_HEVC);
            if (!hevc) return;
            out.writeInt(1);
            socket.setSoTimeout(0);
        }
        int w;
        try { w = in.readInt(); }
        catch (EOFException e) { return; }  // a session that had no frame
        int h = in.readInt();
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || ((w | h) & 1) != 0) {
            Log.w(TAG, "Size " + w + "x" + h + " refused");
            return;
        }
        int defaultRate = (cameraRate > 30 && cameraRate <= 240) ? cameraRate : 30;
        int rate = screen ? in.readInt() : (carplay ? CARPLAY_FPS : defaultRate);
        int bits = screen ? in.readInt()
                : (carplay ? AvcProtocol.carPlayBitrate(w, h)
                           : (int) Math.min(Integer.MAX_VALUE, (long) w * h * (rate > 30 ? 14L : 9L)));
        if (films && screen && rate > 0 && bits > 0) synchronized (READY) { usual = new int[] {w, h, rate, bits}; }
        if (films) bits = filmBits(bits);
        if (rate <= 0 || rate > 240 || bits <= 0) return;
        try (AvcProtocol.EarlyLength early = films ? new AvcProtocol.EarlyLength(out, 1400) : null) {
            if (films) android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);  // iOS waits for each frame to be taken
            encode(socket, in, out, w, h, rate, bits, screen, carplay, films, early);
        }
    }

    private static void encode(LocalSocket socket, DataInputStream in, DataOutputStream out, int w, int h, int rate, int bits,
                               boolean screen, boolean carplay, boolean films, AvcProtocol.EarlyLength early) throws IOException {
        VideoEncoderLink link = films && screen ? taken(w, h, rate, bits) : null;
        try {
            if (link == null) link = open(w, h, rate, bits, screen, carplay, films);
        } catch (RuntimeException e) { Log.w(TAG, "Hardware encoder unavailable", e); }
        if (link == null) return;
        try {
            link.record(socket, in, out, early);
        } catch (RuntimeException e) {
            Log.w(TAG, "Hardware encoder failed", e);
        } finally {
            link.release();
            boolean more;
            synchronized (READY) { more = films && screen && wanted; }
            if (more) warm();  // for the next film
        }
    }

    /** Whether a film of this size is made of the camera's 4K pictures instead of what iOS gives. */
    private static boolean direct(int w, int h, int rate) { return CameraFilm.current != null && (w == 1920 && h == 1080 && rate <= 30 || w == CameraFilm.WIDTH && h == CameraFilm.HEIGHT && rate <= 60); }

    /** An encoder that takes CameraFilm's pictures, or null when the phone has none. */
    private static VideoEncoderLink openDirect(int w, int h, int rate, int bits) {
        String mime = MediaFormat.MIMETYPE_VIDEO_HEVC;
        int many = (int) Math.min(120_000_000L, bits * (long) more(w));
        for (MediaCodecInfo entry : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            MediaCodec codec = null;
            android.view.Surface surface = null;
            try {
                if (!isHardware(entry, mime, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) continue;
                android.util.Range<Integer> can = entry.getCapabilitiesForType(mime).getVideoCapabilities().getBitrateRange();
                MediaFormat format = makeFormat(mime, CameraFilm.WIDTH, CameraFilm.HEIGHT, rate, AvcProtocol.clampBitrate(many, can.getLower(), can.getUpper()), true, false, false);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                codec = MediaCodec.createByCodecName(entry.getName());
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                surface = codec.createInputSurface();
                codec.start();
                return new VideoEncoderLink(codec, w, h, rate, many, can.getLower(), can.getUpper(), surface);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "4K films: " + entry.getName() + " unavailable", e);
                if (codec != null) codec.release();
                if (surface != null) surface.release();
            }
        }
        return null;
    }

    /** Times the data of a film of 1080p. */
    private static final int DIRECT_BITS = 3;
    /** For a film of 4K iOS asks for enough itself. */
    private static int more(int w) { return w == CameraFilm.WIDTH ? 1 : DIRECT_BITS; }
    /** Added to the frames' times, in us: a picture's time cannot be 0. */
    private static final long LATER_US = 1_000_000;
    private final android.view.Surface surface;  // where CameraFilm's pictures go, or null for a film of what iOS gives
    private final android.media.ImageWriter writer;

    private VideoEncoderLink(MediaCodec codec, int w, int h, int rate, int bits, int minBits, int maxBits, android.view.Surface surface) {
        flexible = carplay = cbr = false;
        screen = films = true;
        this.codec = codec;
        this.rate = rate;
        targetBits = bits;
        waitUs = 1_800_000;
        this.minBits = minBits;
        this.maxBits = maxBits;
        width = stride = w;
        height = slice = h;
        this.surface = surface;
        writer = android.media.ImageWriter.newInstance(surface, 3, android.graphics.ImageFormat.PRIVATE);
        pixels = new byte[w * h * 3 / 2];
    }

    private void release() {
        if (writer != null) {
            try { writer.close(); } catch (RuntimeException e) { Log.w(TAG, "4K films: not closed cleanly", e); }
        }
        codec.release();
        if (surface != null) surface.release();
    }

    /** Null when the phone has none for it. */
    private static VideoEncoderLink open(int w, int h, int rate, int bits, boolean screen, boolean carplay, boolean films) throws IOException {
        if (screen && films && direct(w, h, rate)) {
            VideoEncoderLink made = openDirect(w, h, rate, bits);
            if (made != null) return made;
        }
        String mime = screen ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaCodecInfo[] infos;
        try {
            infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        } catch (RuntimeException e) {
            Log.w(TAG, "Hardware " + mime + " unavailable", e);
            return null;
        }
        MediaCodec codec = null;
        int minBits = 0, maxBits = 0, chosenBits = bits;
        boolean chosenCbr = false;
        // Prefer encoders that support the originally requested bitrate in their existing order,
        // then retry candidates that require clamping into their advertised bitrate range.
        // Keep all existing NV12 choices ahead of the flexible Camera AVC fallback.
        boolean usePlanes = false;
        for (int pass = 0; pass < (screen || carplay ? 2 : 4); pass++) {
            boolean allowClamp = (pass & 1) != 0;
            int color = pass < 2 ? NV12 : FLEXIBLE;
            if (codec != null) break;
            for (MediaCodecInfo entry : infos) {
                try {
                    if (!isHardware(entry, mime, color)) continue;
                    MediaCodecInfo.CodecCapabilities caps = entry.getCapabilitiesForType(mime);
                    MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                    MediaCodecInfo.EncoderCapabilities enc = caps.getEncoderCapabilities();
                    int cMin = 0, cMax = 0;
                    if (video != null && video.getBitrateRange() != null) {
                        android.util.Range<Integer> range = video.getBitrateRange();
                        cMin = range.getLower();
                        cMax = range.getUpper();
                    }
                    int candidateBits = AvcProtocol.clampBitrate(bits, cMin, cMax);
                    if (!allowClamp && candidateBits != bits) continue;
                    if (allowClamp && candidateBits == bits) continue;
                    MediaFormat format = makeFormat(mime, w, h, rate, candidateBits, screen, carplay, films);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
                    if (!caps.isFormatSupported(format)) continue;
                    // Real-time screen streams (AirPlay HEVC and CarPlay AVC) use CBR when supported
                    // so rapid map pans or UI animations do not burst past the wireless link budget.
                    boolean useCbr = (screen || carplay) && enc != null && enc.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    if (useCbr)
                        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    if (carplay) format.setInteger(MediaFormat.KEY_OPERATING_RATE, rate);
                    codec = MediaCodec.createByCodecName(entry.getName());
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    codec.start();
                    minBits = cMin;
                    maxBits = cMax;
                    chosenBits = candidateBits;
                    chosenCbr = useCbr;
                    usePlanes = color == FLEXIBLE;
                    break;
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Hardware " + entry.getName() + " unavailable", e);
                    if (codec != null) {
                        codec.release();
                        codec = null;
                    }
                }
            }
        }
        if (codec == null) {
            Log.w(TAG, "No hardware " + mime + " for " + w + "x" + h + " @" + rate + "fps " + (bits / 1000) + "kbps");
            return null;
        }
        try {
            return new VideoEncoderLink(codec, w, h, rate, chosenBits, screen, carplay, chosenCbr, minBits, maxBits, films, usePlanes);
        } catch (IOException | RuntimeException e) {
            codec.release();
            throw e;
        }
    }

    /** A film gets more data than iOS asks for: its own encoder does more with little than a phone's. */
    static int filmBits(int asked) {
        return asked <= 0 ? asked : (int) Math.min(120_000_000L, Math.max(asked, Math.round(asked * CameraTune.of(CameraTune.Item.FILM_DATA))));
    }

    private static MediaFormat makeFormat(String mime, int w, int h, int rate, int bits,
                                          boolean screen, boolean carplay, boolean films) {
        MediaFormat format = MediaFormat.createVideoFormat(mime, w, h);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, rate);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bits);
        // Screen mirroring requests keyframes explicitly; CarPlay uses a 5 s fallback cadence
        // (eliminating 1 s IDR bandwidth spikes while still self-healing after packet loss).
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, screen ? -1 : (carplay ? 5 : 1));
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, 0);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, (screen || carplay) && !films
                ? MediaFormat.COLOR_STANDARD_BT709 : MediaFormat.COLOR_STANDARD_BT601_NTSC);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        return format;
    }

    // A hardware encoder of mime that takes the requested input format; the size and the rates are checked on the
    // first frame, which brings them.
    private static boolean isHardware(MediaCodecInfo entry, String mime, int color) {
        if (!entry.isEncoder() || entry.isAlias() || !entry.isHardwareAccelerated() || entry.isSoftwareOnly()
                || !Arrays.asList(entry.getSupportedTypes()).contains(mime))
            return false;
        int[] formats = entry.getCapabilitiesForType(mime).colorFormats;
        return Arrays.stream(formats).anyMatch(c -> c == color);
    }

    private static boolean hasHardware(String mime) {
        try {
            for (MediaCodecInfo entry : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                try {
                    if (isHardware(entry, mime, NV12)) return true;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Hardware " + entry.getName() + " unavailable", e);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Hardware " + mime + " unavailable", e);
        }
        return false;
    }

    private VideoEncoderLink(MediaCodec codec, int w, int h, int rate, int targetBits,
                             boolean screen, boolean carplay, boolean cbr, int minBits, int maxBits, boolean films,
                             boolean flexible) throws IOException {
        surface = null;
        writer = null;
        this.flexible = flexible;
        this.codec = codec;
        this.rate = rate;
        this.targetBits = targetBits;
        this.screen = screen;
        this.carplay = carplay;
        this.cbr = cbr;
        this.films = films;
        waitUs = films ? 1_800_000 : 500_000;
        this.minBits = minBits;
        this.maxBits = maxBits;
        width = w;
        height = h;
        MediaFormat layout = codec.getInputFormat();
        stride = layout.getInteger(MediaFormat.KEY_STRIDE, width);
        int rows = layout.getInteger(MediaFormat.KEY_SLICE_HEIGHT, height);
        slice = rows == 0 ? height : rows;
        if (!flexible && (stride < width || slice < height)) throw new IOException("Invalid NV12 layout");
        pixels = new byte[w * h * 3 / 2];
    }

    // For the log: when iOS gave a frame over 60 ms after the one before, the longest such wait, and the codec's for a frame, in ms.
    private volatile int holes;
    private volatile long longest, slowest;

    /** The first frame's parameter sets, once it is encoded. */
    private byte[][] sets;

    private void prime() throws IOException {
        // Admit only a codec that actually returns a frame without looking ahead.
        // The guest can still select its software encoder until it receives SPS/PPS.
        Arrays.fill(pixels, 0, width * height, (byte) 16);
        Arrays.fill(pixels, width * height, pixels.length, (byte) 128);
        submit(0, films ? START_US : waitUs);
        receive(0, films ? START_US : waitUs);
        MediaFormat output = codec.getOutputFormat();
        sets = screen ? parameterSets(output.getByteBuffer("csd-0"), 32, 33, 34)
                : AvcProtocol.encoderParameterSets(output.getByteBuffer("csd-0"), output.getByteBuffer("csd-1"));
    }

    private void record(LocalSocket socket, DataInputStream in, DataOutputStream out,
                        AvcProtocol.EarlyLength early) throws IOException {
        long startMs = SystemClock.elapsedRealtime();
        boolean ahead = sets != null;
        if (!ahead) prime();
        for (int i = 0; i < sets.length; i++) {
            if (i == 0 && early != null) early.write(sets[i].length);
            else out.writeInt(sets[i].length);
        }
        for (byte[] set : sets) out.write(set);
        // CameraLink bounds the handshake. A paused session can be idle for longer.
        socket.setSoTimeout(0);
        if (carplay) {
            Log.i(TAG, codec.getName() + " ready " + width + "x" + height
                    + " @" + rate + "fps " + (targetBits / 1000) + "kbps "
                    + (cbr ? "CBR" : "default") + " BT709");
        } else {
            Log.i(TAG, codec.getName() + " ready " + (surface == null ? width + "x" + height : "from the camera " + CameraFilm.WIDTH + "x" + CameraFilm.HEIGHT) + " @" + rate + "fps " + targetBits / 1000 + " kbit/s in "
                    + (SystemClock.elapsedRealtime() - startMs) + " ms" + (ahead ? ", made ready ahead" : ""));
        }
        // Let the next input reach MediaCodec while the previous frame is encoding.
        Thread writer = new Thread(() -> drain(socket, out, startMs), "video-encoder");
        writer.start();
        try {
            int frames = 0;
            long lastPtsUs = 0;
            long lastFrameNs = 0;
            int request;
            long came = 0;
            while ((request = in.read()) >= 0) {
                int bits = screen ? in.readInt() : 0;  // a new rate, or 0 for the one it has
                Bundle change = new Bundle();
                if (frames == 0 || request != 0) change.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                if (films) bits = filmBits(bits);
                if (surface != null) bits = (int) Math.min(120_000_000L, bits * (long) more(width));
                if (bits > 0)
                    change.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,
                            AvcProtocol.clampBitrate(bits, minBits, maxBits));
                if (!change.isEmpty()) codec.setParameters(change);
                in.readFully(pixels);
                long now = SystemClock.elapsedRealtime();
                if (came != 0 && now - came > 60) { holes++; longest = Math.max(longest, now - came); }
                came = now;
                long ptsUs;
                if (carplay) {
                    long nowNs = System.nanoTime();
                    long elapsedUs = (frames == 0) ? (1_000_000L / rate) : (nowNs - lastFrameNs) / 1000L;
                    ptsUs = AvcProtocol.nextCarPlayPtsUs(lastPtsUs, elapsedUs);
                    lastPtsUs = ptsUs;
                    lastFrameNs = nowNs;
                    ++frames;
                } else {
                    ptsUs = ++frames * 1000000L / rate;  // the codec shares its bits out by these
                }
                synchronized (submittedPts) {
                    submittedPts.addLast(ptsUs);
                }
                submit(ptsUs, waitUs);
                slowest = Math.max(slowest, SystemClock.elapsedRealtime() - now);
                queued.release();
            }
        } finally {
            // The guest waits for every reply before closing the stream.
            writer.interrupt();
            try { writer.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void drain(LocalSocket socket, DataOutputStream out, long startMs) {
        int frames = 0;
        int idrFrames = 0;
        long totalBytes = 0;
        try {
            while (true) {
                queued.acquire();
                long ptsUs;
                synchronized (submittedPts) {
                    Long next = submittedPts.pollFirst();
                    if (next == null) throw new IOException("Missing encoder timestamp");
                    ptsUs = next;
                }
                receive(ptsUs, waitUs);
                ++frames;
                totalBytes += info.size;
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (key) ++idrFrames;
                if (frames == 1 && !key) throw new IOException("The stream needs an IDR");
                out.writeInt(key ? info.size : -info.size);
                out.write(encoded, 0, info.size);
            }
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Output failed", e);
            try { socket.shutdownInput(); } catch (IOException ignored) {}
        } finally {
            if (carplay) {
                long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
                String avgFps = String.format(Locale.US, "%.1f", frames * 1000.0 / elapsedMs);
                long avgKbps = (totalBytes * 8L) / elapsedMs;
                Log.i(TAG, codec.getName() + " encoded " + frames + " frames ("
                        + (elapsedMs / 1000L) + "s avgFps=" + avgFps
                        + " avgKbps=" + avgKbps + " idr=" + idrFrames + ")");
            } else {
                Log.i(TAG, codec.getName() + " encoded " + frames + " frames, " + holes
                        + " came late (up to " + longest + " ms), taken in " + slowest + " ms at most" + (surface == null || CameraFilm.current == null ? "" : "; 4K: " + CameraFilm.current.told()));
            }
        }
    }

    private void submit(long pts, long waitUs) throws IOException {
        if (surface != null) {
            CameraFilm film = CameraFilm.current;
            Image image = film == null ? null : film.take(pts == 0 ? null : pixels, width, height, waitUs / 1000);
            if (image == null) throw new IOException("4K films: the camera gives no pictures");
            image.setTimestamp((pts + LATER_US) * 1000);
            writer.queueInputImage(image);  // its to close
            return;
        }
        int index = codec.dequeueInputBuffer(waitUs);
        if (index < 0) throw new IOException("Input stalled");
        if (flexible) {
            // getInputImage invalidates this buffer view. Save the full writable range
            // first, including any padding between the luma and chroma planes.
            ByteBuffer input = codec.getInputBuffer(index);
            int size = AvcProtocol.flexibleInputSize(input, pixels.length);
            int offset = input.position();
            Image image = codec.getInputImage(index);
            if (image == null) throw new IOException("Missing flexible YUV input image");
            Image.Plane[] planes = image.getPlanes();
            if (planes.length != 3) throw new IOException("Expected Y, U and V input planes");
            for (int i = 0; i < planes.length; i++) {
                Image.Plane plane = planes[i];
                AvcProtocol.copyPlane(pixels, width, height, i, plane.getBuffer(),
                        plane.getRowStride(), plane.getPixelStride());
            }
            codec.queueInputBuffer(index, offset, size, pts, 0);
            return;
        }
        ByteBuffer buffer = codec.getInputBuffer(index);
        if (stride == width && slice == height) {
            buffer.put(pixels);
        } else {
            for (int y = 0; y < height * 3 / 2; y++) {
                buffer.position((y < height ? y : slice + y - height) * stride);
                buffer.put(pixels, y * width, width);
            }
        }
        codec.queueInputBuffer(index, 0, buffer.position(), pts, 0);
    }

    private void receive(long pts, long waitUs) throws IOException {
        for (;;) {
            int index = codec.dequeueOutputBuffer(info, waitUs);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) throw new IOException("Output stalled");
            if (index < 0) continue;
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                if (info.size <= 0 || info.presentationTimeUs != (surface == null ? pts : pts + LATER_US)) throw new IOException("Delayed output");
                if (info.size > encoded.length) encoded = new byte[info.size];
                codec.getOutputBuffer(index).get(encoded, 0, info.size);
                return;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
    }

    /** HEVC's VPS, SPS and PPS, which MediaCodec gives as one Annex B buffer. */
    private static byte[][] parameterSets(ByteBuffer data, int... types) throws IOException {
        if (data == null) throw new IOException("No HEVC parameter sets");
        byte[] all = new byte[data.remaining()];
        data.get(all);
        byte[][] sets = new byte[types.length][];
        for (int at = startCode(all, 0); at < all.length; ) {
            int begin = at + 3, end = startCode(all, begin);
            at = end;
            // A four-byte start code's first zero is not the previous unit's.
            while (end > begin && all[end - 1] == 0) --end;
            if (end == begin) continue;
            int type = all[begin] >> 1 & 63;
            for (int i = 0; i < types.length; i++)
                if (type == types[i] && sets[i] == null) sets[i] = Arrays.copyOfRange(all, begin, end);
        }
        for (byte[] set : sets) if (set == null) throw new IOException("Incomplete HEVC parameter sets");
        return sets;
    }

    private static int startCode(byte[] bytes, int from) {
        for (int i = from; i + 3 <= bytes.length; i++)
            if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1) return i;
        return bytes.length;
    }
}
