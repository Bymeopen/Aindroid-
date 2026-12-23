// SPDX-License-Identifier: GPL-3.0-or-later
// iOS's own focus and exposure controls. CMCapture turns an app's AVCaptureDevice settings into calls of its
// BWFigVideoCaptureDevice, which then writes stream properties this provider does not have, so they ended there.
// Each call is reported to the app, which has Camera2 do it, and goes on to CMCapture as before.
//
// The selectors and their argument types on 24B156 were found by the OneiOS project
// (https://github.com/akshaynexus/OneiOS, build_ikernel_guest.rs, MIT licence). A method whose types differ is left alone.
#include <CoreGraphics/CGGeometry.h>
#include <CoreMedia/CMTime.h>
#include <math.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "controls.h"

static int (*focusAuto)(id, SEL, CGRect, BOOL, BOOL, BOOL, BOOL, float, CGPoint, float, float, BOOL);
static int (*focusCustom)(id, SEL, id);
static int (*exposureBias)(id, SEL, float, int);
static int (*exposureAuto)(id, SEL, CGRect, BOOL);
static int (*exposureLocked)(id, SEL);
static int (*exposureCustom)(id, SEL, id, CGRect);

static void sendArea(uint8_t op, uint8_t flags, CGRect r) {
  struct CameraControl c = {op, flags, 0, {r.origin.x, r.origin.y, r.size.width, r.size.height}};
  cameraSendControl(&c);
}

static int onFocusAuto(id self, SEL cmd, CGRect rect, BOOL restrict_, BOOL continuous, BOOL smooth, BOOL tracking,
                       float bias, CGPoint seed, float near_, float far_, BOOL overscan) {
  sendArea(OP_FOCUS_AUTO, (continuous ? CONTROL_CONTINUOUS : 0) | (smooth ? CONTROL_SMOOTH : 0), rect);
  return focusAuto(self, cmd, rect, restrict_, continuous, smooth, tracking, bias, seed, near_, far_, overscan);
}

static int onFocusCustom(id self, SEL cmd, id configuration) {
  struct CameraControl c = {OP_FOCUS_POSITION, 0, 0, {-1}};
  SEL position = @selector(lensPosition);
  if ([configuration respondsToSelector:position])
    c.value[0] = ((float (*)(id, SEL))objc_msgSend)(configuration, position);
  cameraSendControl(&c);
  return focusCustom(self, cmd, configuration);
}

static int onExposureBias(id self, SEL cmd, float stops, int request) {
  struct CameraControl c = {OP_BIAS, 0, 0, {stops}};
  cameraSendControl(&c);
  return exposureBias(self, cmd, stops, request);
}

static int onExposureAuto(id self, SEL cmd, CGRect rect, BOOL isDefault) {
  sendArea(OP_EXPOSURE_AUTO, isDefault ? CONTROL_DEFAULT_AREA : 0, rect);
  return exposureAuto(self, cmd, rect, isDefault);
}

static int onExposureLocked(id self, SEL cmd) {
  struct CameraControl c = {.op = OP_EXPOSURE_LOCK};
  cameraSendControl(&c);
  return exposureLocked(self, cmd);
}

static int onExposureCustom(id self, SEL cmd, id configuration, CGRect rect) {
  struct CameraControl c = {.op = OP_EXPOSURE_CUSTOM};
  SEL iso = NSSelectorFromString(@"ISO"), duration = @selector(exposureDuration);
  if ([configuration respondsToSelector:iso])
    c.value[0] = ((float (*)(id, SEL))objc_msgSend)(configuration, iso);
  if ([configuration respondsToSelector:duration]) {
    CMTime time = ((CMTime (*)(id, SEL))objc_msgSend)(configuration, duration);
    if (CMTIME_IS_NUMERIC(time)) c.value[1] = (float)CMTimeGetSeconds(time);
  }
  cameraSendControl(&c);
  return exposureCustom(self, cmd, configuration, rect);
}

// CMCapture zooms by cutting the middle out of a finished frame and enlarging it. The app does it with the lens, so
// CMCapture gets the whole picture's factor. Past what a phone's lenses reach it does the rest.
static int (*zoomFactor)(id, SEL, float, BOOL);
static bool lensZoom;
static int onZoom(id self, SEL cmd, float zoom, BOOL ramp) {
  if (!lensZoom || !isfinite(zoom) || zoom <= 0) return zoomFactor(self, cmd, zoom, ramp);
  const float most = 8;
  cameraSetZoom(self, zoom < 1 ? 1 : zoom > most ? most : zoom);
  return zoomFactor(self, cmd, zoom < 1 ? zoom : zoom > most ? zoom / most : 1, ramp);
}

// The start of each argument's type after self and _cmd, separated by spaces.
static bool typesAre(Method method, const char *wanted) {
  unsigned n = method_getNumberOfArguments(method);
  for (unsigned i = 2; i < n; ++i) {
    size_t length = strcspn(wanted, " ");
    if (!length) return false;
    char *type = method_copyArgumentType(method, i);
    bool same = type && !strncmp(type, wanted, length);
    free(type);
    if (!same) return false;
    wanted += length + (wanted[length] == ' ');
  }
  return !*wanted;
}

void cameraInstallControls(void) {
  static dispatch_once_t once;
  Class device = NSClassFromString(@"BWFigVideoCaptureDevice");
  if (!device) return;  // CMCapture is not there yet: again when the camera is made
  dispatch_once(&once, ^{
    struct { NSString *name; const char *types; IMP ours; IMP *theirs; } methods[] = {
        {@"setFocusModeAutoWithRect:restrictToRect:continuous:smooth:tracking:trackingLensPositionBias:"
          "trackingSeedingPoint:rangeRestrictionNear:rangeRestrictionFar:isFocusRectInOverscanSpace:",
         "{CGRect B B B B f {CGPoint f f B", (IMP)onFocusAuto, (IMP *)&focusAuto},
        {@"setFocusModeCustomWithConfiguration:", "@", (IMP)onFocusCustom, (IMP *)&focusCustom},
        {@"setExposureTargetBias:requestID:", "f i", (IMP)onExposureBias, (IMP *)&exposureBias},
        {@"_setExposureModeAutoWithRect:isDefaultRect:", "{CGRect B", (IMP)onExposureAuto, (IMP *)&exposureAuto},
        {@"setExposureModeLocked", "", (IMP)onExposureLocked, (IMP *)&exposureLocked},
        {@"setExposureModeCustomWithConfiguration:normalizedRectOfInterest:", "@ {CGRect",
         (IMP)onExposureCustom, (IMP *)&exposureCustom},
        {@"setZoomFactor:continueExistingRamp:", "f B", (IMP)onZoom, (IMP *)&zoomFactor},
    };
    lensZoom = !access(CAMERA_LENS_ZOOM, F_OK);
    cameraNote(lensZoom ? @"zoom: by the lens" : @"zoom: by iOS");
    for (size_t i = 0; i < sizeof methods / sizeof *methods; ++i) {
      Method method = class_getInstanceMethod(device, NSSelectorFromString(methods[i].name));
      const char *types = method ? method_getTypeEncoding(method) : NULL;
      bool fits = method && typesAre(method, methods[i].types);
      if (fits) {
        // Ours can be called as soon as it is in place.
        *methods[i].theirs = method_getImplementation(method);
        method_setImplementation(method, methods[i].ours);
      }
      cameraNote([NSString stringWithFormat:@"control %@: %s (%s)", methods[i].name,
                  fits ? "taken" : method ? "other types" : "none", types ?: "-"]);
    }
    // What else there is, by name, for the ones above that this firmware has not.
    unsigned count = 0, noted = 0;
    Method *all = class_copyMethodList(device, &count);
    for (unsigned i = 0; i < count && noted < 100; ++i) {
      const char *name = sel_getName(method_getName(all[i]));
      bool zooms = strstr(name, "oom");
      if (!zooms && strncmp(name, "set", 3) && strncmp(name, "_set", 4)) continue;
      if (!zooms && !strstr(name, "xposure") && !strstr(name, "WhiteBalance") && !strstr(name, "lash")) continue;
      ++noted;
      cameraNote([NSString stringWithFormat:@"device has %s (%s)", name, method_getTypeEncoding(all[i])]);
    }
    free(all);
  });
}

__attribute__((constructor)) static void installControls(void) { cameraInstallControls(); }
