// SPDX-License-Identifier: GPL-3.0-or-later
#include "half.h"
#include "nv12.h"
#import <CoreMedia/CMSync.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#import <objc/runtime.h>

// The D27 camera graph uses this helper to copy timing and sample metadata when
// a node replaces an image. It also updates the caller's cached format description.
extern OSStatus BWCMSampleBufferCreateCopyWithNewPixelBuffer(
    CMSampleBufferRef sample, CVPixelBufferRef image, CMVideoFormatDescriptionRef *format,
    CMSampleBufferRef *copy);

extern bool cameraEncoderActive(void);

@interface IDroidPreviewConverter : NSObject {
  VTPixelTransferSessionRef _transfer;
  CVPixelBufferPoolRef _pool;
  CMVideoFormatDescriptionRef _format;
  size_t _width, _height;
  uint8_t *_half;  // room for a picture of _width by _height, while a film is recorded
  double _lastPreview;
  double _lastPts;
  double _frameInterval;
}
- (BOOL)shouldSkipPreview:(CMSampleBufferRef)sample;
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source;
@end

// A synchronous VideoToolbox transfer can wait on the same GPU that is
// processing the capture graph. Convert only the preview copy on the CPU.
static bool convertPreview(CVPixelBufferRef source, CVPixelBufferRef image, uint8_t *room) {
  CFTypeRef matrix = CVBufferCopyAttachment(source, kCVImageBufferYCbCrMatrixKey, NULL);
  const vImage_YpCbCrToARGBMatrix *coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_601_4;
  if (matrix) {
    if (CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2))
      coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_709_2;
    else if (!CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4))
      coefficients = NULL;
    CFRelease(matrix);
  }
  if (!coefficients) return false;
  bool full = CVPixelBufferGetPixelFormatType(source) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;
  if (CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)) return false;
  if (CVPixelBufferLockBaseAddress(image, 0)) {
    CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
    return false;
  }
  vImage_Buffer planes[2];
  for (size_t i = 0; i < 2; i++)
    planes[i] = (vImage_Buffer){CVPixelBufferGetBaseAddressOfPlane(source, i),
                               CVPixelBufferGetHeightOfPlane(source, i),
                               CVPixelBufferGetWidthOfPlane(source, i),
                               CVPixelBufferGetBytesPerRowOfPlane(source, i)};
  if (room) {
    size_t w = planes[0].width, h = planes[0].height;
    half(planes[0].data, planes[0].rowBytes, planes[1].data, planes[1].rowBytes, w, h, room);
    planes[0] = (vImage_Buffer){room, h / 2, w / 2, w / 2};
    planes[1] = (vImage_Buffer){room + w / 2 * (h / 2), h / 4, w / 4, w / 2};
  }
  bool converted = nv12_to_bgra(planes, image, coefficients, full);
  CVPixelBufferUnlockBaseAddress(image, 0);
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return converted;
}

@implementation IDroidPreviewConverter
- (BOOL)shouldSkipPreview:(CMSampleBufferRef)sample {
  // The provider timestamps frames against the host clock. If the queue is
  // several frames behind, keep updating the viewfinder as it catches up.
  double now = CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock()));
  double pts = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sample));
  if (_lastPts > 0.0 && pts > _lastPts && pts - _lastPts < 0.2) {
    double dt = pts - _lastPts;
    _frameInterval = _frameInterval > 0.0 ? (_frameInterval * 0.75 + dt * 0.25) : dt;
  }
  _lastPts = pts;
  double cadence = (_frameInterval > 0.010 && _frameInterval < 0.025) ? 0.030 : 0.060;
  if (now - pts > 0.100 && now - _lastPreview < cadence) return YES;
  _lastPreview = now;
  return NO;
}

- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source {
  size_t width = CVPixelBufferGetWidth(source), height = CVPixelBufferGetHeight(source);
  // Beside a film a viewfinder of a quarter of the pixels: the phone has the film to steady and to record, and as BGRA each
  // frame is 11 MB for the GPU. The film itself is not made of this copy.
  bool smaller = cameraEncoderActive() && width >= 1440 && height >= 1000 && !(width % 4) && !(height % 4);
  if (smaller) {
    width /= 2;
    height /= 2;
  }
  if (!_pool || width != _width || height != _height || smaller != (_half != NULL)) {
    NSDictionary *attributes = @{(id)kCVPixelBufferWidthKey: @(width),
                                 (id)kCVPixelBufferHeightKey: @(height),
                                 (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
                                 (id)kCVPixelBufferIOSurfacePropertiesKey: [NSDictionary dictionary]};
    CVPixelBufferPoolRef pool = NULL;
    if (CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attributes, &pool)) return NULL;
    if (_pool) CVPixelBufferPoolRelease(_pool);
    _pool = pool;
    _width = width;
    _height = height;
    free(_half);
    _half = smaller ? malloc(half_size(width * 2, height * 2)) : NULL;
  }

  CVPixelBufferRef image = NULL;
  if (CVPixelBufferPoolCreatePixelBuffer(NULL, _pool, &image)) return NULL;
  CMSampleBufferRef copy = NULL;
  bool converted = (!smaller || _half) && convertPreview(source, image, smaller ? _half : NULL);
  if (!converted && (_transfer || !VTPixelTransferSessionCreate(NULL, &_transfer)))
    converted = !VTPixelTransferSessionTransferImage(_transfer, source, image);
  if (converted)
    BWCMSampleBufferCreateCopyWithNewPixelBuffer(sample, image, &_format, &copy);
  CVPixelBufferRelease(image);
  return copy;
}

- (void)dealloc {
  if (_format) CFRelease(_format);
  if (_pool) CVPixelBufferPoolRelease(_pool);
  free(_half);
  if (_transfer) {
    VTPixelTransferSessionInvalidate(_transfer);
    CFRelease(_transfer);
  }
  [super dealloc];
}
@end

static void (*renderSample)(id, SEL, CMSampleBufferRef, id);
static char converterKey;

static void renderPreview(id sink, SEL selector, CMSampleBufferRef sample, id input) {
  CMSampleBufferRef copy = NULL;
  if (sample) {
    CVPixelBufferRef source = CMSampleBufferGetImageBuffer(sample);
    OSType format = source ? CVPixelBufferGetPixelFormatType(source) : 0;
    if (format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
        format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) {
      IDroidPreviewConverter *converter = objc_getAssociatedObject(sink, &converterKey);
      if (!converter) {
        converter = [[IDroidPreviewConverter alloc] init];
        objc_setAssociatedObject(sink, &converterKey, converter, OBJC_ASSOCIATION_RETAIN);
        [converter release];
      }
      if ([converter shouldSkipPreview:sample]) return;
      copy = [converter copyPreview:sample image:source];
    }
  }
  renderSample(sink, selector, copy ?: sample, input);
  if (copy) CFRelease(copy);
}

// Primary preview, thumbnails and capture outputs share upstream buffers. Convert
// at the image queue boundary so the compositor can keep its normal wallpaper path.
// Every image queue sink is converted, not only the stock Camera's preview layer
// (AVSpatialOverCaptureVideoPreviewLayer): another app's preview layer (Magnifier, the
// document scanner) is a sink with another ID, and drew the NV12 buffer black.
__attribute__((constructor)) static void installPreviewConversion(void) {
  Class sink = NSClassFromString(@"BWImageQueueSinkNode");
  Method render = class_getInstanceMethod(sink, NSSelectorFromString(@"renderSampleBuffer:forInput:"));
  if (render)
    renderSample = (void *)method_setImplementation(render, (IMP)renderPreview);
}
