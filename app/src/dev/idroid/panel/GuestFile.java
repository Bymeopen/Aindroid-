// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;

/**
 * iOS's files, for what copies them to where other apps read them, or writes into iOS's folders. A symbolic link made in iOS is stored as it is,
 * so here its target is a path of this phone, the app's own files among them: none is followed.
 */
final class GuestFile {
    private GuestFile() {}

    /** Whether f is a regular file under base, with no symbolic link on the way from base to it. */
    static boolean plain(File base, File f) {
        if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
        for (File p = f.getParentFile(); !base.equals(p); p = p.getParentFile())
            if (p == null || Files.isSymbolicLink(p.toPath())) return false;
        return true;
    }

    /** Opens f; throws where it is not plain, or not any more once it is open. */
    static InputStream open(File base, File f) throws IOException {
        if (!plain(base, f)) throw new IOException("not a file of iOS's own: " + f);
        InputStream in = Files.newInputStream(f.toPath(), LinkOption.NOFOLLOW_LINKS);
        if (plain(base, f)) return in;
        in.close();
        throw new IOException("replaced while opened: " + f);
    }

    /**
     * Copies in to a new file of dir, a folder of iOS's under base, named name or, where that is taken, "name (2)" and
     * so on; returns the file. Throws, and keeps nothing, where dir is behind a link, in fails or less than spare
     * bytes would stay free.
     */
    static File save(InputStream in, File base, File dir, String name, long spare) throws IOException {
        if (!folder(base, dir)) throw new IOException("not a folder of iOS's own: " + dir);
        File f = new File(dir, name);
        // A link counts as taken also where its target is missing, which exists() does not say.
        for (int k = 2; Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS); k++) {
            int dot = name.lastIndexOf('.');
            f = new File(dir, (dot > 0 ? name.substring(0, dot) : name) + " (" + k + ")" + (dot > 0 ? name.substring(dot) : ""));
        }
        OutputStream made = Files.newOutputStream(f.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        boolean whole = false;
        try (OutputStream out = made) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                if (dir.getUsableSpace() - n < spare) throw new IOException("the storage is full");
                out.write(buf, 0, n);
            }
            whole = true;
        } finally {
            if (!whole) f.delete();
        }
        return f;
    }

    /** Whether dir is a folder, base itself or under it with no symbolic link on the way. */
    private static boolean folder(File base, File dir) {
        for (File p = dir; ; p = p.getParentFile()) {
            if (p == null || !Files.isDirectory(p.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
            if (base.equals(p)) return true;
        }
    }

    /** Opens f, a staging file in a folder iOS can write to, as a new file: not through a link that is there. */
    static OutputStream fresh(File f) throws IOException {
        Files.deleteIfExists(f.toPath());
        return Files.newOutputStream(f.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
}
