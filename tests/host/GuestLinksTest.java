// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A symbolic link iOS made is stored as it is, so its target is a path of this phone. What copies iOS's files to
 * the shared storage (GalleryScan, IosLogMirror) must not follow one out to the app's own files.
 */
public final class GuestLinksTest {
    private static final String SECRET = "the app's own file";

    private static void check(String what, boolean good) {
        if (!good) throw new AssertionError(what);
    }

    private static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
    }

    /** What the gallery would copy: the names handed to the sink. */
    private static List<String> gallery(File home, Runnable change) throws Exception {
        GalleryScan scan = new GalleryScan(home);
        scan.look(0, f -> true);
        change.run();
        List<String> copied = new ArrayList<>();
        for (int i = 1; i < 4; i++) scan.look(i, f -> copied.add(f.getName()));
        return copied;
    }

    private interface Change { void run() throws Exception; }

    private static Runnable of(Change c) {
        return () -> {
            try { c.run(); } catch (Exception e) { throw new AssertionError(e); }
        };
    }

    public static void main(String[] args) throws Exception {
        Path app = Files.createTempDirectory("guest-links");
        try {
            Path secret = app.resolve("shared_prefs/secret.log"), home = app.resolve("files");
            write(secret, SECRET + "\n");
            write(app.resolve("shared_prefs/100ABCDE/own.jpg"), SECRET);
            Path roll = home.resolve(GalleryScan.DCIM + "/100APPLE");
            Files.createDirectories(roll);
            check("a photo is copied and a link is not", gallery(home.toFile(), of(() -> {
                write(roll.resolve("IMG_0001.JPG"), "photo");
                Files.createSymbolicLink(roll.resolve("IMG_0002.JPG"), secret);
            })).equals(Arrays.asList("IMG_0001.JPG")));
            check("nor what a linked folder holds", gallery(home.toFile(), of(() ->
                    Files.createSymbolicLink(home.resolve(GalleryScan.DCIM + "/100ABCDE"),
                            app.resolve("shared_prefs/100ABCDE")))).isEmpty());

            Path logs = home.resolve("root/private/var/mobile/Library/Logs");
            write(logs.resolve("real.log"), "a line of iOS's\n");
            Files.createSymbolicLink(logs.resolve("link.log"), secret);
            Files.createSymbolicLink(logs.resolve("folder"), app.resolve("shared_prefs"));
            Files.createSymbolicLink(home.resolve("root/private/var/log"), app.resolve("shared_prefs"));
            StringWriter out = new StringWriter();
            IosLogMirror mirror = new IosLogMirror(home.toFile(), out);
            mirror.pass(true);
            check("iOS's log is mirrored", out.toString().contains("a line of iOS's"));
            check("no link is followed", !out.toString().contains(SECRET));
            // A log known by now, replaced by a link.
            Files.delete(logs.resolve("real.log"));
            write(secret, "0123456789 0123456789 " + SECRET + "\n");
            Files.createSymbolicLink(logs.resolve("real.log"), secret);
            mirror.pass(false);
            check("nor one that took a log's place", !out.toString().contains(SECRET));
        } finally {
            try (java.util.stream.Stream<Path> all = Files.walk(app)) {
                all.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println("GuestLinksTest passed");
    }
}
