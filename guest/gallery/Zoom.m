// SPDX-License-Identifier: GPL-3.0-or-later
// In iOS's Camera: how far its zoom goes. An iPhone 14's stops at 5x, where a phone's camera may go on (Camera2 on a Xiaomi 17:
// to 10x). What sets the limit is not documented: zoomNames() tells what there is that has to do with it, for the log, and
// raiseZoom() raises what CameraUI's CAM classes answer as a greatest zoom.
#import <AVFoundation/AVFoundation.h>
#import <Foundation/Foundation.h>
#include <objc/runtime.h>

static BOOL inCamera(void) { return [NSBundle.mainBundle.bundleIdentifier isEqualToString:@"com.apple.camera"]; }

// Calls `each` for the methods of the CAM classes whose name has both words, also those of the classes themselves.
static void visit(void (^each)(Class of, Method m, BOOL shared, NSString *name)) {
  unsigned many = 0;
  Class *all = objc_copyClassList(&many);
  for (unsigned i = 0; i < many; i++) {
    if (strncmp(class_getName(all[i]), "CAM", 3) && strncmp(class_getName(all[i]), "CUCapture", 9)) continue;
    for (int shared = 0; shared < 2; shared++) {
      unsigned n = 0;
      Class of = shared ? object_getClass(all[i]) : all[i];
      Method *methods = class_copyMethodList(of, &n);
      for (unsigned k = 0; k < n; k++) {
        NSString *name = NSStringFromSelector(method_getName(methods[k]));
        if ([name rangeOfString:@"zoom" options:NSCaseInsensitiveSearch].length &&
            [name rangeOfString:@"max" options:NSCaseInsensitiveSearch].length) each(all[i], methods[k], shared, name);
      }
      free(methods);
    }
  }
  free(all);
}

NSString *zoomNames(void) {
  if (!inCamera()) return @"";
  NSMutableString *text = [NSMutableString string];
  Class devices = NSClassFromString(@"AVCaptureDevice"), found = NSClassFromString(@"AVCaptureDeviceDiscoverySession");
  if (devices && found) {
    NSArray *kinds = @[@"AVCaptureDeviceTypeBuiltInWideAngleCamera", @"AVCaptureDeviceTypeBuiltInUltraWideCamera", @"AVCaptureDeviceTypeBuiltInDualWideCamera"];
    AVCaptureDeviceDiscoverySession *s = [found discoverySessionWithDeviceTypes:kinds mediaType:@"vide" position:AVCaptureDevicePositionUnspecified];
    for (AVCaptureDevice *d in s.devices)
      [text appendFormat:@"%@: now %.2f, at most %.2f, the format %.2f\n", d.localizedName, d.videoZoomFactor, d.maxAvailableVideoZoomFactor, d.activeFormat.videoMaxZoomFactor];
  }
  visit(^(Class of, Method m, BOOL shared, NSString *name) {
    if (text.length < 50000) [text appendFormat:@"%c[%s %@] %s\n", shared ? '+' : '-', class_getName(of), name, method_getTypeEncoding(m)];
  });
  return text;
}

// The arguments of a method, all in the registers for whole numbers and passed on as they come.
typedef double (*Limit)(id, SEL, long, long, long, long, long, long);

// Whether it returns a double, and takes at most six whole numbers or objects.
static BOOL plain(Method m) {
  char *back = method_copyReturnType(m);
  BOOL fits = back && !strcmp(back, "d") && method_getNumberOfArguments(m) <= 8;
  free(back);
  for (unsigned i = 2; fits && i < method_getNumberOfArguments(m); i++) {
    char *kind = method_copyArgumentType(m, i);
    fits = kind && strchr("qQiIsSlLcCB@#", kind[0]) && !kind[1];
    free(kind);
  }
  return fits;
}

NSString *raiseZoom(double most) {
  static BOOL raised;
  if (!inCamera() || raised || !(most > 5)) return @"";
  raised = YES;
  NSMutableString *text = [NSMutableString string];
  visit(^(Class of, Method m, BOOL shared, NSString *name) {
    if (![name hasPrefix:@"max"] || !plain(m)) return;
    SEL selector = method_getName(m);
    __block Limit before = NULL;
    IMP after = imp_implementationWithBlock(^double(id self, long a, long b, long c, long d, long e, long f) {
      double was = before ? before(self, selector, a, b, c, d, e, f) : 1;
      // 1 is a camera that does not zoom; what is beyond already stays.
      return was >= 2.5 && was < most ? most : was;
    });
    before = (Limit)method_getImplementation(m);
    before = (Limit)method_setImplementation(m, after);
    [text appendFormat:@"%c[%s %@] ", shared ? '+' : '-', class_getName(of), name];
  });
  return text.length ? text : @"nothing to raise";
}
