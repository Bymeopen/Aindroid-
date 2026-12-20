#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Lingkungan build pendamping (com.byme.aindroid) dan, sekaligus, iDroid asli.
# Pakai: . companion/env.sh
export ANDROID_HOME=/opt/android-sdk
export ANDROID_NDK="$ANDROID_HOME/ndk/29.0.14206865"
export PATH="/opt/gradle/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/37.0.0:$PATH"
echo "sdk.dir=$ANDROID_HOME" > "$(dirname "$0")/local.properties"
