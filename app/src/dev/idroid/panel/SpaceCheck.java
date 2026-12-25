// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Free-space arithmetic for the firmware backup. */
final class SpaceCheck {
    private SpaceCheck() {}

    /** Whether a file of `fileBytes` may be copied: the free space after it must still cover the installation. */
    static boolean fits(long freeBytes, long fileBytes, long installNeeded) {
        return freeBytes - fileBytes >= installNeeded;
    }
}
