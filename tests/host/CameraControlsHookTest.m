// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraControlsHookTest.m guest/camera/controls.m -framework Foundation
//   -framework CoreMedia -framework CoreGraphics -o /tmp/camera-hooks && /tmp/camera-hooks
#import "../../guest/camera/controls.h"
#include <CoreGraphics/CGGeometry.h>
#include <CoreMedia/CMTime.h>
#include <assert.h>
#include <unistd.h>

static struct CameraControl last;
static int sent, taken, passed;
void cameraSendControl(const struct CameraControl *control) { last = *control; sent++; }
void cameraNote(NSString *text) {
  puts(text.UTF8String);
  if ([text containsString:@": taken"]) taken++;
}

static float zoomed;
void cameraSetZoom(id device, float zoom) { assert(device); zoomed = zoom; }

@interface Configuration : NSObject
@end
@implementation Configuration
- (float)lensPosition { return 0.25f; }
- (float)ISO { return 400; }
- (CMTime)exposureDuration { return CMTimeMake(1, 50); }
@end

// Stands in for CMCapture's class, with the methods' argument types on 24B156 but for the lock's.
@interface BWFigVideoCaptureDevice : NSObject
@end
static float cut;
@implementation BWFigVideoCaptureDevice
- (int)setZoomFactor:(float)zoom continueExistingRamp:(BOOL)ramp { assert(ramp); cut = zoom; return 12; }
- (int)setFocusModeAutoWithRect:(CGRect)rect restrictToRect:(BOOL)restrict_ continuous:(BOOL)continuous
                         smooth:(BOOL)smooth tracking:(BOOL)tracking trackingLensPositionBias:(float)bias
           trackingSeedingPoint:(CGPoint)seed rangeRestrictionNear:(float)near_ rangeRestrictionFar:(float)far_
    isFocusRectInOverscanSpace:(BOOL)overscan {
  assert(rect.size.height == 0.5 && !restrict_ && continuous && !smooth && tracking && bias == 1 && seed.y == 3 &&
         near_ == 4 && far_ == 5 && overscan);
  passed++;
  return 7;
}
- (int)setFocusModeCustomWithConfiguration:(id)configuration { passed++; return 8; }
- (int)setExposureTargetBias:(float)bias requestID:(int)request { assert(bias == -1 && request == 6); passed++; return 9; }
- (int)_setExposureModeAutoWithRect:(CGRect)rect isDefaultRect:(BOOL)isDefault { assert(isDefault); passed++; return 10; }
- (int)setExposureModeLocked:(int)other { return 0; }
- (int)setExposureModeCustomWithConfiguration:(id)configuration normalizedRectOfInterest:(double)other { passed++; return 11; }
@end

int main(void) {
  @autoreleasepool {
    cameraInstallControls();  // the constructor did it already
    assert(taken == 5);       // not the missing one, nor the one whose rectangle is a number
    BWFigVideoCaptureDevice *device = [[BWFigVideoCaptureDevice alloc] init];
    Configuration *configuration = [[Configuration alloc] init];
    assert([device setFocusModeAutoWithRect:CGRectMake(0.1, 0.2, 0.25, 0.5) restrictToRect:NO continuous:YES smooth:NO
                                   tracking:YES trackingLensPositionBias:1 trackingSeedingPoint:CGPointMake(2, 3)
                       rangeRestrictionNear:4 rangeRestrictionFar:5 isFocusRectInOverscanSpace:YES] == 7);
    assert(last.op == OP_FOCUS_AUTO && last.flags == CONTROL_CONTINUOUS && last.value[0] == 0.1f && last.value[3] == 0.5f);
    assert([device setFocusModeCustomWithConfiguration:configuration] == 8);
    assert(last.op == OP_FOCUS_POSITION && last.value[0] == 0.25f);
    assert([device setExposureTargetBias:-1 requestID:6] == 9 && last.op == OP_BIAS && last.value[0] == -1);
    assert([device _setExposureModeAutoWithRect:CGRectMake(0, 0, 1, 1) isDefaultRect:YES] == 10);
    assert(last.op == OP_EXPOSURE_AUTO && last.flags == CONTROL_DEFAULT_AREA);
    assert([device setExposureModeCustomWithConfiguration:configuration normalizedRectOfInterest:0] == 11);
    assert(sent == 4 && passed == 5 && sizeof(struct CameraControl) == 20);
    // Without the app's file iOS zooms as ever.
    bool lens = !access(CAMERA_LENS_ZOOM, F_OK);
    assert([device setZoomFactor:2.5f continueExistingRamp:YES] == 12);
    assert(lens ? zoomed == 2.5f && cut == 1 : zoomed == 0 && cut == 2.5f);
    assert([device setZoomFactor:16 continueExistingRamp:YES] == 12);
    assert(lens ? zoomed == 8 && cut == 2 : cut == 16);
    puts("camera controls: taken, passed on, others left alone: OK");
  }
  return 0;
}
