// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Finds the photos and videos that are new in iOS's library (Media/DCIM/100APPLE and on) and hands each to
 * a sink once, when it is whole. What was there at the first look is left alone. No Android classes, for tests.
 */
final class GalleryScan {
    /** Copies one file; false: not copied, to be tried again later. */
    interface Sink { boolean copy(File f); }

    static final String DCIM = "root/private/var/mobile/Media/DCIM";
    /** In the system's folder: the names dealt with, one a line. */
    static final String STATE = "gallery-copied";
    /** A video whose parts do not add up is taken as it is once nothing has written to it for so long. */
    static final long QUIET_MS = 5 * 60_000L;
    static final long RETRY_MS = 60_000L;
    private static final Set<String> MOVIES = new HashSet<>(Arrays.asList("mov", "mp4", "m4v"));
    private static final Set<String> BOXED = new HashSet<>(Arrays.asList("mov", "mp4", "m4v", "heic", "heif"));
    private static final Set<String> PICTURES = new HashSet<>(Arrays.asList("jpg", "jpeg", "heic", "heif", "png", "gif", "webp", "dng"));

    private final File root, dcim, state;
    private final Map<String, String> versions = new HashMap<>();  // name: "size time" at the last look
    private final Map<String, Long> retry = new HashMap<>();
    private Set<String> done;  // null: no look yet
    private String rested;  // the folders' times at a look that left nothing to wait for

    GalleryScan(File home) {
        root = new File(home, "root");
        dcim = new File(home, DCIM);
        state = new File(home, STATE);
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static boolean movie(String name) { return MOVIES.contains(extension(name)); }

    static boolean wanted(String name) {
        return !name.startsWith(".") && (movie(name) || PICTURES.contains(extension(name)));
    }

    /** The copying is off: once on again, it starts with what is new then. */
    void forget() {
        done = null;
        rested = null;
        versions.clear();
        retry.clear();
        state.delete();
    }

    /** One look; returns how many were copied. */
    int look(long now, Sink sink) throws IOException {
        String folders = folders(now);
        if (folders != null && folders.equals(rested)) return 0;  // thousands of names need no listing every few seconds
        rested = null;
        List<String> names = list();
        if (names == null) return 0;
        if (done == null) {
            if (state.isFile()) {
                done = new HashSet<>(Files.readAllLines(state.toPath(), StandardCharsets.UTF_8));
            } else {
                Set<String> first = new HashSet<>(names);
                save(first);
                done = first;
                return 0;
            }
        }
        int copied = 0;
        for (String name : names) {
            if (done.contains(name)) continue;
            File f = new File(dcim, name);
            if (!GuestFile.plain(root, f)) continue;
            String is = f.length() + " " + f.lastModified();
            if (!is.equals(versions.put(name, is)) || f.length() == 0) continue;  // may still be written
            Long at = retry.get(name);
            if (at != null && now < at && at - now <= RETRY_MS) continue;  // further ahead: the clock was set back
            if (BOXED.contains(extension(name)) && !whole(f) && now - f.lastModified() < QUIET_MS) continue;
            if (!sink.copy(f)) {
                retry.put(name, now + RETRY_MS);
                continue;
            }
            retry.remove(name);
            versions.remove(name);
            done.add(name);
            save(done);
            copied++;
        }
        // Names that are gone from iOS may come again for another photo.
        Set<String> here = new HashSet<>(names);
        versions.keySet().retainAll(here);
        retry.keySet().retainAll(here);
        if (done.retainAll(here)) save(done);
        if (versions.isEmpty() && retry.isEmpty()) rested = folders;
        return copied;
    }

    /** The folders with the time each last got or lost a file; null: one did just now, which may hide the next. */
    private String folders(long now) {
        String[] folders = dcim.list();
        if (folders == null) return null;
        Arrays.sort(folders);
        StringBuilder b = new StringBuilder();
        for (String folder : folders) {
            if (!numbered(folder)) continue;
            long time = new File(dcim, folder).lastModified();
            if (Math.abs(now - time) < 2000) return null;
            b.append(folder).append(' ').append(time).append('\n');
        }
        return b.toString();
    }

    private static boolean numbered(String folder) { return folder.matches("\\d{3}[A-Z0-9_]{5}"); }

    /** "100APPLE/IMG_0001.JPG", in order; null: cannot be told now. No DCIM yet is an empty library. */
    private List<String> list() {
        if (!dcim.exists()) return dcim.getParentFile().isDirectory() ? new ArrayList<>() : null;
        String[] folders = dcim.list();
        if (folders == null) return null;
        List<String> names = new ArrayList<>();
        for (String folder : folders) {
            if (!numbered(folder)) continue;
            String[] files = new File(dcim, folder).list();
            if (files == null) return null;
            for (String f : files) if (wanted(f) && f.indexOf('\n') < 0) names.add(folder + "/" + f);
        }
        Collections.sort(names);
        return names;
    }

    private void save(Set<String> names) throws IOException {
        File next = new File(state.getPath() + ".new");
        try (FileOutputStream out = new FileOutputStream(next)) {
            out.write((String.join("\n", new TreeSet<>(names)) + (names.isEmpty() ? "" : "\n")).getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();  // a list that a power cut left empty would have every photo copied again
        }
        Files.move(next.toPath(), state.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Whether a QuickTime, MP4 or HEIF file has all its parts: its boxes (ISO/IEC 14496-12: a size and a type each)
     * end where the file ends, and its index is among them. A video being recorded has no index yet.
     */
    static boolean whole(File f) {
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            long end = in.length(), at = 0;
            boolean index = false;
            while (at + 8 <= end) {
                in.seek(at);
                long size = in.readInt() & 0xffffffffL;
                int type = in.readInt();
                if (type == 0x6d6f6f76 /* moov */ || type == 0x6d657461 /* meta */) index = true;
                if (size == 1) {
                    if (at + 16 > end) return false;
                    size = in.readLong();
                    if (size < 16) return false;
                } else if (size == 0) {
                    return index;  // to the end of the file
                } else if (size < 8) {
                    return false;
                }
                if (size > end - at) return false;
                at += size;
            }
            return index && at == end;
        } catch (IOException e) {
            return false;
        }
    }
}
