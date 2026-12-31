#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds what iOS's Camera and Photos delete photos with that Android's gallery has a copy of (guest/gallery, iOS SDK) into
# build/guest-gallery/idroid-gallery.dylib.
set -eu
cd "$(dirname "$0")/.."
out=build/guest-gallery/idroid-gallery.dylib
mkdir -p build/guest-gallery
# Photos is loaded when first needed (Gallery.m) and AVFoundation is there in Camera, so they are not linked.
xcrun --sdk iphoneos clang -arch arm64e -miphoneos-version-min=16.0 -Os -Wall -Werror -fobjc-arc -fno-autolink \
    -dynamiclib -fno-objc-msgsend-selector-stubs -framework Foundation \
    -install_name /usr/libexec/idroid-gallery.dylib guest/gallery/Gallery.m guest/gallery/Zoom.m -o "$out"
codesign -fs - "$out"
