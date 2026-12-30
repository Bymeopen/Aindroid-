#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Gives a prebuilt idroid-camera-zoom.dylib the fix guest/camera/CameraZoom.m has for a ramp at rate 0.

For builds without a Mac, which take that library from an upstream APK. Changes one branch of
hookedRampToVideoZoomFactor, to the call of the original method, and the ad hoc signature's hash of the page
it is on. Only the one build it was made for is changed; a library with the fix is left alone.
Usage: patch-camera-zoom.py LIBRARY
"""
import hashlib
import struct
import sys

UUID = "90462ec01d823ad685a83e89e0dda0e1"
AT = 0x498C  # b.ls after `fcmp s8, #0.0`, s8 being the rate
OLD, NEW = 0x540001E9, 0x54000009 | (0x4A20 - AT) // 4 << 5


def command(d, wanted):
    at = 32
    for _ in range(struct.unpack_from("<I", d, 16)[0]):
        kind, size = struct.unpack_from("<2I", d, at)
        if kind == wanted:
            return at
        at += size
    raise SystemExit("patch-camera-zoom.py: load command %#x missing" % wanted)


def pages(d):
    """Of each code directory: where each page's hash is, and the hash it should have."""
    start = struct.unpack_from("<I", d, command(d, 0x1D) + 8)[0]  # LC_CODE_SIGNATURE
    for i in range(struct.unpack_from(">I", d, start + 8)[0]):
        blob = start + struct.unpack_from(">I", d, start + 16 + 8 * i)[0]
        if struct.unpack_from(">I", d, blob)[0] != 0xFADE0C02:
            continue
        hashes, _, _, slots, limit = struct.unpack_from(">5I", d, blob + 16)
        size, kind, _, shift = struct.unpack_from("4B", d, blob + 36)
        name = {1: "sha1", 2: "sha256"}[kind]
        for n in range(slots):
            page = bytes(d[n << shift:min((n + 1) << shift, limit)])
            yield blob + hashes + n * size, hashlib.new(name, page).digest()[:size]


def patch(d):
    if d[:4] != b"\xcf\xfa\xed\xfe" or d[command(d, 0x1B) + 8:][:16].hex() != UUID:
        return None
    if any(d[at:at + len(h)] != h for at, h in pages(d)):
        raise SystemExit("patch-camera-zoom.py: the signature does not match the library")
    now = struct.unpack_from("<I", d, AT)[0]
    if now == NEW:
        return False
    if now != OLD:
        raise SystemExit("patch-camera-zoom.py: unexpected code")
    struct.pack_into("<I", d, AT, NEW)
    for at, h in list(pages(d)):
        d[at:at + len(h)] = h
    return True


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as f:
        data = bytearray(f.read())
    done = patch(data)
    if done:
        with open(sys.argv[1], "wb") as f:
            f.write(data)
    print("patch-camera-zoom.py:", {None: "another build, left alone", False: "already fixed", True: "fixed"}[done])
