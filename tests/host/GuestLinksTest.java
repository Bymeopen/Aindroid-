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
        writes();
        System.out.println("GuestLinksTest passed");
    }

    private interface Write { void run() throws Exception; }

    private static boolean refused(Write w) throws Exception {
        try { w.run(); } catch (java.io.IOException e) { return true; }
        return false;
    }

    /** What the app writes into iOS's folders must not go through a link iOS left there either. */
    private static void writes() throws Exception {
        Path app = Files.createTempDirectory("guest-writes");
        try {
            Path storage = app.resolve("files/root/storage"), dir = storage.resolve("Android"), planted = app.resolve("files/planted");
            Path own = app.resolve("files/own.txt");
            Files.createDirectories(dir);
            write(own, SECRET);
            java.util.function.Supplier<java.io.InputStream> in = () -> new java.io.ByteArrayInputStream("shared".getBytes(StandardCharsets.UTF_8));
            // A link whose target is not there yet: exists() says no to it, and writing would make the target.
            Files.createSymbolicLink(dir.resolve("a.txt"), planted);
            File saved = GuestFile.save(in.get(), storage.toFile(), dir.toFile(), "a.txt", 0);
            check("a shared file does not go through a link", !Files.exists(planted));
            check("it takes the next name", saved.getName().equals("a (2).txt")
                    && new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8).equals("shared"));
            check("a second one the one after", GuestFile.save(in.get(), storage.toFile(), dir.toFile(), "a.txt", 0).getName().equals("a (3).txt"));
            Path outside = app.resolve("shared_prefs");
            Files.createDirectories(outside);
            Files.createSymbolicLink(storage.resolve("linked"), outside);
            check("nor into a linked folder", refused(() ->
                    GuestFile.save(in.get(), storage.toFile(), storage.resolve("linked").toFile(), "b.txt", 0)) && !Files.exists(outside.resolve("b.txt")));
            check("nor when the storage would be full", refused(() ->
                    GuestFile.save(in.get(), storage.toFile(), dir.toFile(), "c.txt", Long.MAX_VALUE)) && !Files.exists(dir.resolve("c.txt")));
            check("a copy that breaks off is not kept", refused(() -> GuestFile.save(new java.io.InputStream() {
                @Override public int read() throws java.io.IOException { throw new java.io.IOException("gone"); }
            }, storage.toFile(), dir.toFile(), "d.txt", 0)) && !Files.exists(dir.resolve("d.txt")));

            Files.createSymbolicLink(dir.resolve("x.plist.new"), own);
            try (java.io.OutputStream out = GuestFile.fresh(dir.resolve("x.plist.new").toFile())) { out.write('x'); }
            check("a staging file replaces a link", new String(Files.readAllBytes(own), StandardCharsets.UTF_8).equals(SECRET)
                    && Files.isRegularFile(dir.resolve("x.plist.new"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        } finally {
            try (java.util.stream.Stream<Path> all = Files.walk(app)) {
                all.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
