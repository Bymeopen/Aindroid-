// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#import <Foundation/Foundation.h>
#include <stdint.h>

// What iOS asks of the lens and the sensor, for the app (CameraProtocol.CONTROL): code 2, then this, little endian.
struct __attribute__((packed)) CameraControl {
  uint8_t op;     // enum CameraOp
  uint8_t flags;  // CONTROL_*
  uint16_t reserved;
  float value[4];
};
enum CameraOp {
  OP_FOCUS_AUTO = 1,      // value: x, y, width, height of the area, 0..1 of the picture
  OP_FOCUS_POSITION = 2,  // value[0]: 0 near .. 1 far; anything else holds the lens where it is
  OP_BIAS = 3,            // value[0]: stops
  OP_EXPOSURE_AUTO = 4,   // value: as OP_FOCUS_AUTO
  OP_EXPOSURE_LOCK = 5,
  OP_EXPOSURE_CUSTOM = 6, // value[0]: ISO, value[1]: seconds; 0 leaves it
  OP_ZOOM = 7,            // value[0]: 1 for the whole picture
};
enum { CONTROL_CONTINUOUS = 1, CONTROL_SMOOTH = 2, CONTROL_DEFAULT_AREA = 4 };

// provider.m
void cameraSendControl(const struct CameraControl *control);  // to the stream that is running, if any
extern _Atomic uint64_t cameraPreviewNs;                      // spent on the viewfinder's pictures since last told
extern _Atomic int cameraPreviews;                            // and how many they were
void cameraNote(NSString *text);                              // a line for the app's log
#ifndef CAMERA_LENS_ZOOM
#define CAMERA_LENS_ZOOM "/usr/libexec/idroid-camera-lens-zoom"  // there when the app zooms (GuestFiles.java)
#endif
// controls.m
void cameraInstallControls(void);
