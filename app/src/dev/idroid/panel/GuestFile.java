// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/**
 * iOS's files, for what copies them to where other apps read them. A symbolic link made in iOS is stored as it is,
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
}
