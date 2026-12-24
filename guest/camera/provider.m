// SPDX-License-Identifier: GPL-3.0-or-later
// Private class layouts, stream properties and callback signatures were
// observed at the provider boundary on the iPhone14,7 guest.
#include <Accelerate/Accelerate.h>
#include <CoreFoundation/CoreFoundation.h>
#include <CoreMedia/CMFormatDescription.h>
#include <CoreMedia/CMSync.h>
#include <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <objc/runtime.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "base.h"
#include "controls.h"
#include "nv12.h"

extern bool cameraEncoderStarting(void);

#define TORCH_DEVICE "/dev/idroid-torch"
#define TORCH_REQUEST_MAGIC 0x52544449u /* 'IDTR' */
#define TORCH_STATUS_MAGIC 0x53544449u  /* 'IDTS' */
#define TORCH_REQUEST_OFF 0u
#define TORCH_REQUEST_ON 1u
#define TORCH_FLAG_AVAILABLE (1u << 0)
#define TORCH_FLAG_ON (1u << 1)
#define TORCH_FLAG_HAS_FLASH (1u << 2)
#define TORCH_FLAG_KNOWN (1u << 3)
#define TORCH_FLAG_BRIDGE_ENABLED (1u << 4)

struct __attribute__((packed)) TorchRequest {
  uint32_t magic;
  uint32_t on;
  float level;
};

struct __attribute__((packed)) TorchStatus {
  uint32_t magic;
  uint32_t flags;
  uint32_t max_strength;
  float level;
};

extern const void *FigCaptureDeviceGetClassID(void),
    *FigCaptureStreamGetClassID(void);

struct StreamState {
  pthread_mutex_t lock;
  pthread_cond_t done;
  bool lockInit;
  NSMutableDictionary *properties;
  bool hasStillOutput;
  bool outputsChanged;
  int width, height;
  bool front;
  /* The kernel device the stream opens (its byte to the app: 5 back, 6 ultra wide, 7 front),
     the Fig port type and the profile's uniqueName (fwprep's iDroidStream, iDroidPortType). */
  const char *device;
  CFStringRef port;
  CFStringRef unique;
  int control; /* fd + 1 while active, zero-initialized by Core Media */
  int torchFd; /* /dev/idroid-torch fd + 1 while active */
  float torchLevel;
  bool torchConfirmedOn;
  uint64_t torchOnDeadlineNs;
  bool torchStatusValid;
  struct TorchStatus torchStatus;
  uint64_t torchGen;
  uint64_t session;
  bool pumping;
  pthread_t pumpThread;
  bool hasPumpThread;
  float sentZoom; /* what the app last heard of ZoomFactor */
};

static void report_asked(struct StreamState *state, const char *kind,
                         CFStringRef k);

static uint64_t torch_now_ns(void) {
  struct timespec ts;
  if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
  return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static bool torch_read_status(int fd, struct TorchStatus *out) {
  bool got = false;
  for (;;) {
    struct TorchStatus st;
    ssize_t n;
    do {
      n = read(fd, &st, sizeof(st));
    } while (n < 0 && errno == EINTR);
    if (n != (ssize_t)sizeof(st)) break;
    if (st.magic == TORCH_STATUS_MAGIC) {
      if (out) *out = st;
      got = true;
    }
  }
  return got;
}

static void torch_reconcile_status_locked(struct StreamState *state,
                                          const struct TorchStatus *st,
                                          uint64_t now) {
  state->torchStatus = *st;
  state->torchStatusValid = true;
  const bool usable = (st->flags & TORCH_FLAG_HAS_FLASH) &&
                      (st->flags & TORCH_FLAG_AVAILABLE);
  if (!usable) {
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    return;
  }
  if (st->flags & TORCH_FLAG_ON) {
    if (state->torchLevel > 0.0f) state->torchConfirmedOn = true;
    return;
  }
  if (state->torchLevel > 0.0f &&
      (state->torchConfirmedOn || now >= state->torchOnDeadlineNs)) {
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
  }
}

static void torch_drain_locked(struct StreamState *state, int fd) {
  const uint64_t now = torch_now_ns();
  for (;;) {
    struct TorchStatus st;
    ssize_t n;
    do {
      n = read(fd, &st, sizeof(st));
    } while (n < 0 && errno == EINTR);
    if (n == 0) {
      state->torchLevel = 0.0f;
      state->torchConfirmedOn = false;
      state->torchOnDeadlineNs = 0;
      break;
    }
    if (n != (ssize_t)sizeof(st)) break;
    if (st.magic == TORCH_STATUS_MAGIC)
      torch_reconcile_status_locked(state, &st, now);
  }
  if (state->torchLevel > 0.0f && !state->torchConfirmedOn &&
      state->torchStatusValid && !(state->torchStatus.flags & TORCH_FLAG_ON) &&
      now >= state->torchOnDeadlineNs) {
    state->torchLevel = 0.0f;
    state->torchOnDeadlineNs = 0;
  }
}

static bool torch_status_supports_flash(const struct TorchStatus *st) {
  // Once the host has reported hardware capability, follow TORCH_FLAG_HAS_FLASH.
  // Before the first Android report arrives, advertise TorchLevel only when the
  // host torch listener (--torch-socket) is actually active; suppress it when disabled.
  if (st->flags & TORCH_FLAG_KNOWN)
    return (st->flags & TORCH_FLAG_HAS_FLASH) != 0;
  return (st->flags & TORCH_FLAG_BRIDGE_ENABLED) != 0;
}

static bool torch_host_has_flash(struct StreamState *state) {
  if (state->front || !state->lockInit) return false;
  pthread_mutex_lock(&state->lock);
  if (state->torchFd) {
    torch_drain_locked(state, state->torchFd - 1);
    if (state->torchStatusValid) {
      bool has = torch_status_supports_flash(&state->torchStatus);
      pthread_mutex_unlock(&state->lock);
      return has;
    }
  }
  pthread_mutex_unlock(&state->lock);

  int fd = open(TORCH_DEVICE, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return false;
  struct pollfd pfd = {fd, POLLIN, 0};
  int pr;
  do {
    pr = poll(&pfd, 1, 20);
  } while (pr < 0 && errno == EINTR);
  struct TorchStatus st;
  bool ok = torch_read_status(fd, &st);
  close(fd);
  return ok && torch_status_supports_flash(&st);
}

static bool torch_send_request(int fd, uint32_t on, float level) {
  struct TorchRequest req = {TORCH_REQUEST_MAGIC, on, level};
  ssize_t n;
  do {
    n = send(fd, &req, sizeof(req), MSG_DONTWAIT);
  } while (n < 0 && errno == EINTR);
  return n == (ssize_t)sizeof(req);
}

static int torch_set_level(struct StreamState *state, CFTypeRef v) {
  if (state->front) return -12784;
  if (!state->lockInit) return -12780;
  if (!v || ![(id)v isKindOfClass:[NSNumber class]]) return -12780;
  float level = [(NSNumber *)v floatValue];
  if (isnan(level) || isinf(level) || level < 0.0f || level > 1.0f) return -12780;

  if (level <= 0.0f) {
    int fd = -1;
    pthread_mutex_lock(&state->lock);
    state->torchGen++;
    if (state->torchFd) {
      fd = state->torchFd - 1;
      torch_drain_locked(state, fd);
      (void)torch_send_request(fd, TORCH_REQUEST_OFF, 0.0f);
      state->torchFd = 0;
    }
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    if (fd >= 0) {
      close(fd);
      return 0;
    }
    return torch_host_has_flash(state) ? 0 : -12784;
  }

  pthread_mutex_lock(&state->lock);
  int fd = state->torchFd ? state->torchFd - 1 : -1;
  uint64_t gen = state->torchGen;
  int closeFd = -1;
  if (fd < 0) {
    pthread_mutex_unlock(&state->lock);
    int openedFd = open(TORCH_DEVICE, O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (openedFd < 0) return -12780;
    struct pollfd pfd = {openedFd, POLLIN, 0};
    int pr;
    do {
      pr = poll(&pfd, 1, 20);
    } while (pr < 0 && errno == EINTR);
    struct TorchStatus openedStatus;
    bool openedStatusValid = torch_read_status(openedFd, &openedStatus);

    pthread_mutex_lock(&state->lock);
    if (state->torchGen != gen) {
      // A concurrent OFF or stream stop superseded this ON while opening.
      pthread_mutex_unlock(&state->lock);
      close(openedFd);
      return -12780;
    }
    if (state->torchFd) {
      fd = state->torchFd - 1;
      closeFd = openedFd;
    } else {
      fd = openedFd;
      state->torchFd = fd + 1;
      state->torchStatusValid = openedStatusValid;
      if (openedStatusValid) state->torchStatus = openedStatus;
    }
  }

  torch_drain_locked(state, fd);
  if (state->torchStatusValid &&
      (!(state->torchStatus.flags & TORCH_FLAG_HAS_FLASH) ||
       !(state->torchStatus.flags & TORCH_FLAG_AVAILABLE))) {
    int err = torch_status_supports_flash(&state->torchStatus) ? -12780 : -12784;
    state->torchFd = 0;
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    close(fd);
    if (closeFd >= 0) close(closeFd);
    return err;
  }
  bool ok = torch_send_request(fd, TORCH_REQUEST_ON, level);
  if (!ok) {
    state->torchFd = 0;
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    close(fd);
    if (closeFd >= 0) close(closeFd);
    return -12780;
  }
  state->torchLevel = level;
  state->torchConfirmedOn =
      state->torchStatusValid && (state->torchStatus.flags & TORCH_FLAG_ON) != 0;
  state->torchOnDeadlineNs = torch_now_ns() + 500000000ULL;
  pthread_mutex_unlock(&state->lock);
  if (closeFd >= 0) close(closeFd);
  return 0;
}

/* iOS's own way to zoom with the lens. For each frame it writes the stream property ZoomFactor, up to MaxZoomFactor, if
   the stream says it has them; then it reads from the frame's metadata how far the lens really was, and enlarges the
   finished picture only by what is missing. Without the properties it does all of the zoom that way. */
#define MOST_ZOOM 8.0f
static bool lens_zoom(void) {
  static dispatch_once_t once;
  static bool on;
  dispatch_once(&once, ^{
    on = !access(CAMERA_LENS_ZOOM, F_OK);
    cameraNote(on ? @"zoom: by the lens" : @"zoom: by iOS");
  });
  return on;
}
static float zoom_value(id v) {
  float zoom = [v isKindOfClass:[NSNumber class]] ? [v floatValue] : 1;
  return zoom >= 1 ? fminf(zoom, MOST_ZOOM) : 1; /* also for NaN */
}
static int stream_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  enum { minFrameRate = 15, maxFrameRate = 30 };
  NSDictionary *empty = [NSDictionary dictionary];
  NSDictionary *configuration =
      @{@"Width" : @(state->width),
        @"Height" : @(state->height),
        @"PixelFormat" : @0x34323076};
  NSDictionary *values = @{
    @"VideoOutputsColorInfo" :
        @{@"PrimaryScaler" : empty, @"StillImage" : empty},
    @"MultipleOutputSupportEnabled" : @YES,
    @"VideoOutputConfigurations" :
        @{@"PrimaryScaler" : configuration, @"StillImage" : configuration},
    @"VideoOutputHandlers" : [NSDictionary dictionary],
    @"VideoOutputsEnabled" : [NSDictionary dictionary],
    @"MinimumFrameRate" : @(minFrameRate),
    @"MaximumFrameRate" : @(maxFrameRate),

    @"SupportedColorSpaces" : @[ @0 ],
    @"FormatIndex" : @0,
    @"PortType" : (NSString *)state->port,
    @"UniqueID" : (NSString *)state->unique
  };
  if (CFEqual(k, CFSTR("TorchLevel"))) {
    if (!torch_host_has_flash(state)) return -12784;
    pthread_mutex_lock(&state->lock);
    if (state->torchFd) torch_drain_locked(state, state->torchFd - 1);
    float level = state->torchLevel;
    pthread_mutex_unlock(&state->lock);
    *out = CFRetain((CFTypeRef) @(level));
    return 0;
  }
  pthread_mutex_lock(&state->lock);
  id v = state->properties[(NSString *)k];
  if (v) {
    *out = CFRetain((CFTypeRef)v);
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary"))) {
    NSMutableDictionary *props = [NSMutableDictionary dictionary];
    for (NSString *name in values)
      props[name] = [NSDictionary dictionary];
    for (NSString *name in @[@"PixelSize", @"FocalLength", @"LensFNumber"])
      if (state->properties[name]) props[name] = empty;
    pthread_mutex_unlock(&state->lock);
    if (torch_host_has_flash(state))
      props[@"TorchLevel"] = [NSDictionary dictionary];
    props[@"StillImageCaptureNow"] = [NSDictionary dictionary];
    if (lens_zoom()) props[@"ZoomFactor"] = props[@"MaxZoomFactor"] = [NSDictionary dictionary];
    props[@"SupportedFormatsArray"] = [NSDictionary dictionary];
    *out = CFRetain((CFTypeRef)props);
    return 0;
  }
  pthread_mutex_unlock(&state->lock);
  v = values[(NSString *)k];
  if (!v && lens_zoom()) {
    if (CFEqual(k, CFSTR("MaxZoomFactor"))) v = @(MOST_ZOOM);
    if (CFEqual(k, CFSTR("ZoomFactor"))) v = @1.0f;
  }
  if (v) {
    *out = CFRetain((CFTypeRef)v);
    return 0;
  }
  if (CFEqual(k, CFSTR("SupportedFormatsArray"))) {
    CMFormatDescriptionRef fmt = NULL;
    CMVideoFormatDescriptionCreate(NULL, 0x34323076, state->width, state->height, NULL, &fmt);
    NSDictionary *output = @{
      @"NativeWidth" : @(state->width),
      @"NativeHeight" : @(state->height),
      @"SupportedPixelFormats" : @[ @0x34323076, @0x34323066 ]
    };
    if (fmt) {
      // Keep NV12 first and leave the JPEG/still branch's formats alone.
      NSMutableDictionary *video = [output mutableCopy];
      video[@"SupportedPixelFormats"] = [output[@"SupportedPixelFormats"]
          arrayByAddingObject:@(kCVPixelFormatType_32BGRA)];
      *out = CFRetain((CFTypeRef) @[ @{
        @"SupportedOutputs" :
            @{@"PrimaryScaler" : video, @"StillImage" : output},
        @"SensorWidth" : @(state->width),
        @"SensorHeight" : @(state->height),
        @"FormatDescription" : (id)fmt,
        @"VideoMaxFrameRate" : @(maxFrameRate),
        @"VideoMinFrameRate" : @(minFrameRate),
        // Without this, AVCaptureDeviceFormat.maxExposureDuration is zero.
        // Round up to whole microseconds; Fig caps it at exactly 1/minFrameRate.
        @"VideoMaxIntegrationTime" : @((1000000 + minFrameRate - 1) / minFrameRate)
      } ]);
      [video release];
      CFRelease(fmt);
    }
  }
  if (!*out) report_asked(state, "stream", k);
  return *out ? 0 : -12784;
}
/* Debug channel to the app (message code 9): a line of text for the app's log. It reports what iOS sets on a
   stream or the device and which properties it asks for that this provider does not have, so that tap to focus and
   exposure can be mapped to Camera2. A message is 9, a 16-bit length, then UTF-8 text (at most 500 bytes). At most
   400 a session. What comes before a stream has its socket is kept and sent when it does. */
enum { kMaxReports = 400, kMaxPending = 200 };
static pthread_mutex_t g_reportLock = PTHREAD_MUTEX_INITIALIZER; /* taken after a stream's lock */
static NSMutableArray *g_pendingReports;
static uint32_t g_reports;
/* With the stream's lock held. A message once begun is finished, or the app would take the next one's bytes for its
   rest. False when it did not go: the socket is full or gone. */
static bool send_message(int fd, const uint8_t *msg, size_t length) {
  size_t done = 0;
  while (done < length) {
    ssize_t w = send(fd, msg + done, length - done, MSG_DONTWAIT);
    if (w > 0) {
      done += (size_t)w;
    } else if (w < 0 && errno == EINTR) {
      continue;
    } else if (w < 0 && errno == EAGAIN && done) {
      struct pollfd ready = {.fd = fd, .events = POLLOUT};
      if (poll(&ready, 1, 100) <= 0) break;
    } else {
      break;
    }
  }
  return done == length;
}
/* With g_reportLock held too. */
static void send_report(int fd, NSString *text) {
  if (g_reports >= kMaxReports) return;
  NSData *bytes = [text dataUsingEncoding:NSUTF8StringEncoding];
  size_t n = bytes.length > 500 ? 500 : bytes.length;
  uint8_t msg[3 + 500];
  msg[0] = 9;
  msg[1] = (uint8_t)(n & 0xff);
  msg[2] = (uint8_t)((n >> 8) & 0xff);
  memcpy(msg + 3, bytes.bytes, n);
  g_reports++;
  if (!send_message(fd, msg, 3 + n)) g_reports = kMaxReports; /* the socket is full or gone: no more this session */
}
static void report_text(struct StreamState *state, NSString *text) {
  if (!state->lockInit) return;
  text = [text stringByReplacingOccurrencesOfString:@"\n" withString:@" "];
  /* The stream's lock is held while sending: stop_stream closes the descriptor after clearing it there. */
  pthread_mutex_lock(&state->lock);
  pthread_mutex_lock(&g_reportLock);
  if (state->control) {
    send_report(state->control - 1, text);
  } else {
    if (!g_pendingReports) g_pendingReports = [[NSMutableArray alloc] init];
    if (g_pendingReports.count < kMaxPending) [g_pendingReports addObject:text];
  }
  pthread_mutex_unlock(&g_reportLock);
  pthread_mutex_unlock(&state->lock);
}
_Atomic uint64_t cameraPreviewNs;
_Atomic int cameraPreviews;
void cameraNote(NSString *text) {
  pthread_mutex_lock(&g_reportLock);
  if (!g_pendingReports) g_pendingReports = [[NSMutableArray alloc] init];
  if (g_pendingReports.count < kMaxPending) [g_pendingReports addObject:text];
  pthread_mutex_unlock(&g_reportLock);
}
/* The stream that runs: set and cleared with its lock held, while its pump holds a reference. */
static pthread_mutex_t g_activeLock = PTHREAD_MUTEX_INITIALIZER; /* taken after a stream's lock */
static CFTypeRef g_active;
static struct StreamState *g_activeState;
void cameraSendControl(const struct CameraControl *control) {
  pthread_mutex_lock(&g_activeLock);
  CFTypeRef stream = g_active ? CFRetain(g_active) : NULL;
  struct StreamState *state = g_activeState;
  pthread_mutex_unlock(&g_activeLock);
  if (!stream) return;
  uint8_t msg[1 + sizeof(*control)] = {2};
  memcpy(msg + 1, control, sizeof(*control));
  pthread_mutex_lock(&state->lock);
  if (state->control) (void)send_message(state->control - 1, msg, sizeof(msg));
  pthread_mutex_unlock(&state->lock);
  CFRelease(stream);
}
/* Tells the app of a zoom it does not have yet. With the stream's lock held; tried again with each frame until it is sent. */
static void sync_zoom(struct StreamState *state) {
  float zoom = zoom_value(state->properties[@"ZoomFactor"]);
  if (!state->control || zoom == state->sentZoom) return;
  struct CameraControl control = {.op = OP_ZOOM, .value = {zoom}};
  uint8_t msg[1 + sizeof(control)] = {2};
  memcpy(msg + 1, &control, sizeof(control));
  if (send_message(state->control - 1, msg, sizeof(msg))) state->sentZoom = zoom;
}
/* A frame's metadata, with the zoom the lens took it at. For a photo iOS does not read ZoomFactor, but the zoom of the
   stream's format, which counts for every output. */
static NSDictionary *zoomed_metadata(NSDictionary *metadata, float zoom, bool still) {
  if (!(zoom > 1.0001f)) return metadata;
  NSMutableDictionary *with = [[metadata mutableCopy] autorelease];
  for (NSString *key in still ? @[@"NondisruptiveSwitchingFormatZoomFactor"]
                              : @[@"ZoomFactor", @"SecondaryScalerZoomFactor", @"IntermediateTapZoomFactor"])
    with[key] = @(zoom);
  return with;
}
static NSString *describe_value(CFTypeRef v) {
  CFStringRef d = v ? CFCopyDescription(v) : NULL;
  NSString *text = d ? [NSString stringWithString:(NSString *)d] : @"(null)";
  if (d) CFRelease(d);
  return text;
}
static void report_property(struct StreamState *state, const char *kind,
                            CFStringRef k, CFTypeRef v) {
  report_text(state, [NSString stringWithFormat:@"%s %@ = %@", kind,
                                                (NSString *)k, describe_value(v)]);
}
/* Each key iOS asks for that is not available is reported once. */
static void report_asked(struct StreamState *state, const char *kind,
                         CFStringRef k) {
  static NSMutableSet *seen;
  @synchronized([NSProcessInfo class]) {
    if (!seen) seen = [[NSMutableSet alloc] init];
    if ([seen containsObject:(NSString *)k] || seen.count >= 200) return;
    [seen addObject:(NSString *)k];
  }
  report_text(state, [NSString stringWithFormat:@"%s asked %@", kind, (NSString *)k]);
}

static int set(CFTypeRef o, CFStringRef k, CFTypeRef v) {
  if (CFEqual(k, CFSTR("FormatIndex")))
    return [(NSNumber *)v intValue] == 0 ? 0 : -12784;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  if (CFEqual(k, CFSTR("TorchLevel")))
    return torch_set_level(state, v);
  if (CFEqual(k, CFSTR("StillImageCaptureNow"))) {
    int err = -12780;
    if (v) report_property(state, "photo", k, v);
    pthread_mutex_lock(&state->lock);
    if (state->control && state->hasStillOutput) {
      const uint8_t shutter = 1;
      ssize_t n;
      do {
        n = send(state->control - 1, &shutter, 1, MSG_DONTWAIT);
      } while (n < 0 && errno == EINTR);
      if (n == 1) err = 0;
    }
    pthread_mutex_unlock(&state->lock);
    return err;
  }
  const bool zoom = CFEqual(k, CFSTR("ZoomFactor"));
  if (zoom && !lens_zoom()) return -12784;
  if (!zoom && !CFEqual(k, CFSTR("VideoOutputsEnabled")) &&
      !CFEqual(k, CFSTR("VideoOutputHandlers")) &&
      !CFEqual(k, CFSTR("VideoOutputConfigurations")))
    report_property(state, "set", k, v);
  id old = nil;
  pthread_mutex_lock(&state->lock);
  if (!state->properties)
    state->properties = [[NSMutableDictionary alloc] init];
  if (CFEqual(k, CFSTR("VideoOutputsEnabled")) ||
      CFEqual(k, CFSTR("VideoOutputHandlers")) ||
      CFEqual(k, CFSTR("VideoOutputConfigurations")))
    state->outputsChanged = true;
  old = [state->properties[(NSString *)k] retain];
  if (v)
    state->properties[(NSString *)k] = (id)v;
  else
    [state->properties removeObjectForKey:(NSString *)k];
  if (zoom) sync_zoom(state);
  pthread_mutex_unlock(&state->lock);
  [old release];
  return 0;
}
typedef void (^FrameHandler)(CVPixelBufferRef, CMTime);
static int stop_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  if (!state->lockInit) return 0;
  pthread_mutex_lock(&state->lock);
  state->session++;
  state->torchGen++;
  int fd = state->control ? state->control - 1 : -1;
  state->control = 0;
  // iOS says again where it wants the lens. Kept, it would zoom a camera that iOS takes for one at 1.
  [state->properties removeObjectForKey:@"ZoomFactor"];
  pthread_mutex_lock(&g_activeLock);
  if (g_activeState == state) {
    g_active = NULL;
    g_activeState = NULL;
  }
  pthread_mutex_unlock(&g_activeLock);
  // Close the torch descriptor without sending an explicit OFF so ikernel emits
  // ownership-aware RELEASE (preserving a flashlight turned back on from Android).
  int tfd = state->torchFd ? state->torchFd - 1 : -1;
  state->torchFd = 0;
  state->torchLevel = 0.0f;
  state->torchConfirmedOn = false;
  state->torchOnDeadlineNs = 0;
  state->torchStatusValid = false;
  state->hasStillOutput = false;
  pthread_mutex_unlock(&state->lock);
  if (tfd >= 0) close(tfd);
  if (fd >= 0) {
    shutdown(fd, SHUT_RDWR);
    close(fd);
  }
  pthread_mutex_lock(&state->lock);
  while (state->pumping &&
         !(state->hasPumpThread && pthread_equal(pthread_self(), state->pumpThread))) {
    pthread_cond_wait(&state->done, &state->lock);
  }
  pthread_mutex_unlock(&state->lock);
  return 0;
}
/* Camera2's YUV_420_888 is full range (JFIF). A video range (420v) buffer must hold 16..235 luma and 16..240
   chroma: left as it is, the encoder and the display stretch it again and clip the highlights. */
static vImage_Error to_video_range(const vImage_Buffer *from, const vImage_Buffer *to, bool chroma) {
  static Pixel_8 luma[256], colour[256];
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    for (int i = 0; i < 256; ++i) {
      luma[i] = (Pixel_8)(16 + (i * 219 + 127) / 255);
      int c = (i - 128) * 224;
      colour[i] = (Pixel_8)(128 + (c >= 0 ? c + 127 : c - 127) / 255);
    }
  });
  /* The CbCr plane is two interleaved bytes a pixel. */
  vImage_Buffer src = *from, dst = *to;
  if (chroma) src.width *= 2, dst.width *= 2;
  return vImageTableLookUp_Planar8(&src, &dst, chroma ? colour : luma, kvImageNoFlags);
}
static bool scale_nv12(vImage_Buffer planes[2], uint8_t *bytes, size_t width, size_t height, bool video) {
  const size_t dstWidth = planes[0].width, dstHeight = planes[0].height;
  size_t cropWidth = width, cropHeight = height;
  if (width * dstHeight > height * dstWidth)
    cropWidth = (height * dstWidth / dstHeight) & ~(size_t)1;
  else if (width * dstHeight < height * dstWidth)
    cropHeight = (width * dstHeight / dstWidth) & ~(size_t)1;
  // NV12 shares one CbCr pair among four luma samples. Use the same even origin for both planes.
  const size_t left = ((width - cropWidth) / 2) & ~(size_t)1;
  const size_t top = ((height - cropHeight) / 2) & ~(size_t)1;
  if (!cropWidth || !cropHeight) return false;
  vImage_Error err = kvImageNoError;
  for (size_t p = 0; p < 2 && !err; ++p) {
    size_t subsample = p ? 2 : 1;
    uint8_t *plane = p ? bytes + width * height : bytes;
    uint8_t *start = plane + (top / subsample) * width + left;
    vImage_Buffer src = {start, cropHeight / subsample, cropWidth / subsample, width};
    vImage_Buffer dst = planes[p];
    if (src.width == dst.width && src.height == dst.height && video) {
      err = to_video_range(&src, &dst, p == 1);  // the copy and the range in one pass
    } else if (src.width == dst.width && src.height == dst.height) {
      for (size_t y = 0; y < src.height; ++y)
        memcpy((uint8_t *)dst.data + y * dst.rowBytes, start + y * width, cropWidth);
    } else {
      err = p ? vImageScale_CbCr8(&src, &dst, NULL, kvImageNoFlags)
              : vImageScale_Planar8(&src, &dst, NULL, kvImageNoFlags);
      if (video && !err) err = to_video_range(&dst, &dst, p == 1);
    }
  }
  return err == kvImageNoError;
}

static bool fill_nv12(CVPixelBufferRef pixel, uint8_t *bytes, size_t width, size_t height) {
  if (CVPixelBufferGetPlaneCount(pixel) != 2 || CVPixelBufferLockBaseAddress(pixel, 0))
    return false;
  vImage_Buffer planes[2];
  for (size_t p = 0; p < 2; ++p)
    planes[p] = (vImage_Buffer){CVPixelBufferGetBaseAddressOfPlane(pixel, p),
                                 CVPixelBufferGetHeightOfPlane(pixel, p),
                                 CVPixelBufferGetWidthOfPlane(pixel, p),
                                 CVPixelBufferGetBytesPerRowOfPlane(pixel, p)};
  bool ok = scale_nv12(planes, bytes, width, height,
                       CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
  CVPixelBufferUnlockBaseAddress(pixel, 0);
  return ok;
}

static bool read_all(int fd, void *out, size_t length) {
  uint8_t *p = out;
  while (length) {
    ssize_t n = read(fd, p, length);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    length -= n;
  }
  return true;
}

struct FrameSize { uint32_t width, height; };

static bool supported_size(struct FrameSize size) {
  return size.width >= 2 && size.height >= 2 && !((size.width | size.height) & 1) &&
         (uint64_t)size.width * size.height <= 4096 * 3072;
}

// A video-data output may request packed BGRA independently of the viewfinder.
// Convert the wire planes directly at native size. Reuse one pump-local scratch
// buffer for resized outputs so they use the same crop as the NV12 path.
struct NV12Scratch { uint8_t *bytes; size_t capacity; };

static bool fill_bgra(CVPixelBufferRef pixel, uint8_t *bytes, size_t width, size_t height,
                      struct NV12Scratch *scratch) {
  size_t w = CVPixelBufferGetWidth(pixel), h = CVPixelBufferGetHeight(pixel);
  vImage_Buffer planes[2] = {{bytes, height, width, width},
                             {bytes + width * height, height / 2, width / 2, width}};
  if (w != width || h != height) {
    if (w > UINT32_MAX || h > UINT32_MAX || !supported_size((struct FrameSize){w, h}))
      return false;
    size_t length = w * h * 3 / 2;
    if (length > scratch->capacity) {
      uint8_t *grown = realloc(scratch->bytes, length);
      if (!grown) return false;
      scratch->bytes = grown;
      scratch->capacity = length;
    }
    uint8_t *data = scratch->bytes;
    planes[0] = (vImage_Buffer){data, h, w, w};
    planes[1] = (vImage_Buffer){data + w * h, h / 2, w / 2, w};
    if (!scale_nv12(planes, bytes, width, height, false)) return false;
  }
  if (CVPixelBufferLockBaseAddress(pixel, 0)) return false;
  // What the app sends is full range (to_video_range).
  bool ok = nv12_to_bgra(planes, pixel, kvImage_YpCbCrToARGBMatrix_ITU_R_601_4, true);
  CVPixelBufferUnlockBaseAddress(pixel, 0);
  return ok;
}

// Fig supplies a handler and pool per enabled output. A video-data consumer
// can have a different pool from the preview. Only StillImage takes tag 1.
// Called with the stream lock held. The pump owns the snapshot during callbacks.
static NSArray *stream_outputs(NSDictionary *props, bool *hasStill, bool starting) {
  NSDictionary *enabled = props[@"VideoOutputsEnabled"];
  NSMutableArray *outputs = [NSMutableArray array];
  *hasStill = false;
  for (NSString *name in enabled) {
    if (![name isKindOfClass:[NSString class]] ||
        ![enabled[name] respondsToSelector:@selector(boolValue)] || ![enabled[name] boolValue])
      continue;
    BOOL still = [name isEqualToString:@"StillImage"];
    BOOL preview = [name isEqualToString:@"PrimaryScaler"];
    id handler = props[@"VideoOutputHandlers"][name];
    id config = props[@"VideoOutputConfigurations"][name];
    id block = [handler isKindOfClass:[NSDictionary class]] ? handler[@"PixelBufferHandler"] : nil;
    id pool = [config isKindOfClass:[NSDictionary class]] ? config[@"BufferPool"] : nil;
    if (!block || block == [NSNull null] || !pool || pool == [NSNull null]) {
      // Preserve the startup contract for the two advertised outputs. Fig may
      // set the three dictionaries separately while preview is running.
      if (starting && (preview || still)) return nil;
      continue;
    }
    *hasStill |= still;
    NSDictionary *output = @{@"BufferPool" : pool, @"PixelBufferHandler" : block,
                             @"StillImage" : @(still)};
    if (preview)
      [outputs insertObject:output atIndex:0];
    else
      [outputs addObject:output];
  }
  return outputs;
}

static void pump(CFTypeRef stream, int fd, uint64_t session, CFStringRef port) {
  NSArray *outputs = nil;
  struct NV12Scratch scratch = {0};
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  uint8_t *buf = NULL;
  int count = 0;
  bool active;
  pthread_mutex_lock(&state->lock);
  state->pumpThread = pthread_self();
  state->hasPumpThread = true;
  active = (state->session == session && state->control != 0);
  // Every frame's: which lens took it, in the names CMCapture reads for a photo's details.
  NSMutableDictionary *metadata = [@{@"PortType" : (NSString *)port} mutableCopy];
  id aperture = state->properties[@"LensFNumber"], focal = state->properties[@"FocalLength"];
  if ([aperture isKindOfClass:[NSNumber class]]) metadata[@"Fnumber"] = aperture;
  if ([focal isKindOfClass:[NSNumber class]]) metadata[@"FocalLength"] = focal;
  pthread_mutex_unlock(&state->lock);

  struct FrameSize sizes[2];
  if (active && read_all(fd, sizes, sizeof(sizes)) &&
      supported_size(sizes[0]) && supported_size(sizes[1])) {
    size_t capacity = MAX((size_t)sizes[0].width * sizes[0].height,
                          (size_t)sizes[1].width * sizes[1].height);
    buf = malloc(8 + capacity * 3 / 2);
    int64_t first = 0;
    CMTime base = kCMTimeInvalid;
    // The viewfinder and recorder both retain buffers from this continuous output.
    // Bound the backlog without limiting individual still requests.
    NSDictionary *captureLimits = @{(id)kCVPixelBufferPoolAllocationThresholdKey : @6};
    // VT holds source buffers while MediaCodec starts and returns its parameter sets.
    // Allow up to 400 ms more at 30 fps, including the first replies after setup.
    NSDictionary *startupLimits = @{(id)kCVPixelBufferPoolAllocationThresholdKey : @18};
    int drainFrames = 0;
    float taken = 1;  // the lens's zoom for the next frame
    uint64_t filling = 0, handing = 0;  // ns, over the last frames
    int measured = 0;
    size_t outWidth = 0, outHeight = 0;
    while (buf && active) {
      uint8_t tag = 0;
      if (!read_all(fd, &tag, 1) || tag > 2) break;
      if (tag == 2) {
        if (!read_all(fd, &taken, sizeof(taken))) break;
        continue;
      }
      int frameWidth = sizes[tag].width, frameHeight = sizes[tag].height;
      if (!read_all(fd, buf, 8 + (size_t)frameWidth * frameHeight * 3 / 2)) break;
      @autoreleasepool {
        NSArray *previous = nil;
        pthread_mutex_lock(&state->lock);
        active = (state->session == session && state->control != 0);
        if (active) sync_zoom(state);
        if (active && (!outputs || state->outputsChanged)) {
          previous = outputs;
          outputs = [stream_outputs(state->properties, &state->hasStillOutput, false) retain];
          state->outputsChanged = false;
        }
        pthread_mutex_unlock(&state->lock);
        [previous release];
        if (!active) break;
        int64_t ts;
        memcpy(&ts, buf, sizeof(ts));
        if (!first) {
          first = ts;
          base = CMClockGetTime(CMClockGetHostTimeClock());
        }
        CMTime pts = CMTimeAdd(base, CMTimeMake(ts - first, 1000000000));
        NSDictionary *limits = captureLimits;
        if (tag == 0) {
          if (cameraEncoderStarting()) {
            drainFrames = 3;
            limits = startupLimits;
          } else if (drainFrames) {
            --drainFrames;
            limits = startupLimits;
          }
        }
        NSDictionary *about = zoomed_metadata(metadata, taken, tag == 1);
        taken = 1;
        for (NSDictionary *output in outputs) {
          BOOL still = [output[@"StillImage"] boolValue];
          if (still != (tag == 1))
            continue;
          CVPixelBufferPoolRef pool = (CVPixelBufferPoolRef)output[@"BufferPool"];
          FrameHandler emit = output[@"PixelBufferHandler"];
          CVPixelBufferRef pixel = NULL;
          if (CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(
                  NULL, pool, still ? NULL : (CFDictionaryRef)limits, &pixel))
            continue;  // a busy pool must not starve the other consumers
          OSType format = CVPixelBufferGetPixelFormatType(pixel);
          bool nv12 = format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange ||
                      format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;
          uint64_t began = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
          bool filled = nv12 ? fill_nv12(pixel, buf + 8, frameWidth, frameHeight)
                             : !still && format == kCVPixelFormatType_32BGRA &&
                                   fill_bgra(pixel, buf + 8, frameWidth, frameHeight, &scratch);
          if (!filled) {
            CVPixelBufferRelease(pixel);
            continue;
          }
          if (nv12)
            CVBufferSetAttachment(pixel, kCVImageBufferYCbCrMatrixKey,
                                  kCVImageBufferYCbCrMatrix_ITU_R_601_4,
                                  kCVAttachmentMode_ShouldPropagate);
          CVBufferSetAttachment(pixel, CFSTR("MetadataDictionary"),
                                (CFTypeRef)about,
                                kCVAttachmentMode_ShouldPropagate);
          uint64_t full = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
          emit(pixel, pts);
          if (tag == 0) {
            filling += full - began;
            handing += clock_gettime_nsec_np(CLOCK_UPTIME_RAW) - full;
            outWidth = CVPixelBufferGetWidth(pixel);
            outHeight = CVPixelBufferGetHeight(pixel);
            if (++measured % 300 == 0) {
              char name[] = {(char)(format >> 24), (char)(format >> 16), (char)(format >> 8), (char)format, 0};
              int drawn = atomic_exchange(&cameraPreviews, 0);
              double drawing = atomic_exchange(&cameraPreviewNs, 0) / 1e6;
              report_text(state, [NSString stringWithFormat:@"stream: %dx%d to %zux%zu %s, %.1f ms to fill, %.1f ms to hand on, "
                          @"%d outputs; viewfinder: %d pictures, %.1f ms each", frameWidth, frameHeight, outWidth, outHeight, name,
                          filling / 300e6, handing / 300e6, (int)outputs.count, drawn, drawn ? drawing / drawn : 0]);
              filling = handing = 0;
            }
          }
          if (output == outputs.firstObject)
            count++;
          CVPixelBufferRelease(pixel);
          // A handler can stop its own stream without waiting for the pump.
          if (output != outputs.lastObject) {
            pthread_mutex_lock(&state->lock);
            active = state->session == session && state->control != 0;
            pthread_mutex_unlock(&state->lock);
            if (!active) break;
          }
        }
      }
    }
  }
  [outputs release];
  [metadata release];
  free(scratch.bytes);
  free(buf);
  close(fd);
  int staleControl = -1;
  pthread_mutex_lock(&state->lock);
  if (state->session == session) {
    if (state->control) {
      staleControl = state->control - 1;
      state->control = 0;
    }
    state->hasStillOutput = false;
  }
  state->hasPumpThread = false;
  state->pumping = false;
  pthread_cond_broadcast(&state->done);
  pthread_mutex_unlock(&state->lock);
  if (staleControl >= 0) close(staleControl);
  fprintf(stderr, "camera-provider stopped after %d frames\n", count);
  CFRelease(stream);
}
static int start_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  pthread_mutex_lock(&state->lock);
  if (state->control) {
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  if (state->pumping && state->hasPumpThread &&
      pthread_equal(pthread_self(), state->pumpThread)) {
    pthread_mutex_unlock(&state->lock);
    return -12780;
  }
  while (state->pumping)
    pthread_cond_wait(&state->done, &state->lock);
  if (state->control) {
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  bool hasStillOutput;
  if (!stream_outputs(state->properties, &hasStillOutput, true).count) {
    pthread_mutex_unlock(&state->lock);
    return -12780;
  }
  CFStringRef port = state->port;
  const char *device = state->device;
  uint64_t expectedSession = state->session;
  pthread_mutex_unlock(&state->lock);

  int fd = open(device, O_RDWR | O_CLOEXEC);
  if (fd < 0) {
    perror("camera-provider open");
    return -12780;
  }
  int control = fcntl(fd, F_DUPFD_CLOEXEC, 0);
  if (control < 0) {
    close(fd);
    return -12780;
  }

  pthread_mutex_lock(&state->lock);
  if (state->control || state->session != expectedSession) {
    int alreadyRunning = state->control != 0;
    pthread_mutex_unlock(&state->lock);
    close(control);
    close(fd);
    return alreadyRunning ? 0 : -12780;
  }
  while (state->pumping)
    pthread_cond_wait(&state->done, &state->lock);
  if (state->control || state->session != expectedSession) {
    int alreadyRunning = state->control != 0;
    pthread_mutex_unlock(&state->lock);
    close(control);
    close(fd);
    return alreadyRunning ? 0 : -12780;
  }
  uint64_t session = ++state->session;
  state->hasStillOutput = hasStillOutput;
  state->control = control + 1;
  state->sentZoom = 1;
  state->pumping = true;
  state->hasPumpThread = false;
  CFRetain(stream);
  pthread_mutex_lock(&g_activeLock);
  g_active = stream;
  g_activeState = state;
  pthread_mutex_unlock(&g_activeLock);
  pthread_mutex_lock(&g_reportLock);
  g_reports = 0;
  NSArray *early = g_pendingReports;
  g_pendingReports = nil;
  pthread_mutex_unlock(&g_reportLock);
  pthread_mutex_unlock(&state->lock);
  // What iOS set or asked for before the control socket existed.
  for (NSString *text in early) report_text(state, text);
  [early release];
  pthread_mutex_lock(&state->lock);
  if (state->session == session) sync_zoom(state);
  pthread_mutex_unlock(&state->lock);
  dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0),
                 ^{
                   pump(stream, fd, session, port);
                 });
  return 0;
}

static void stream_dispose(CFTypeRef o) {
  stop_stream(o);
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  [state->properties release];
  state->properties = nil;
  if (state->port) CFRelease(state->port);
  if (state->unique) CFRelease(state->unique);
  state->port = state->unique = NULL;
  if (state->lockInit) {
    pthread_cond_destroy(&state->done);
    pthread_mutex_destroy(&state->lock);
    state->lockInit = false;
  }
}
static int stop(CFTypeRef o) {
  (void)o;
  return 0;
}
struct StreamMethods {
  uintptr_t version;
  int (*start)(CFTypeRef);
  int (*stop)(CFTypeRef);
  void *reserved[21];
};
static const struct StreamMethods stream_methods = {
    1, start_stream, stop_stream, {0}};
static const uintptr_t device_methods[24] = {1};
static const struct Base stream_base = {.version = 1,
                                        .storage = sizeof(struct StreamState),
                                        .copy = stream_copy,
                                        .finalize = stream_dispose,
                                        .set = set,
                                        .invalidate = stop_stream};
static const struct Table stream_table = {NULL, &stream_base, &stream_methods};
static struct StreamState *first_stream_state(CFTypeRef dev) {
  CFArrayRef arr = *(CFArrayRef *)CMBaseObjectGetDerivedStorage(dev);
  if (!arr || CFArrayGetCount(arr) < 1) return NULL;
  return CMBaseObjectGetDerivedStorage(CFArrayGetValueAtIndex(arr, 0));
}
/* The device takes no property writes, as before; they are reported for the app's log. */
static int device_set(CFTypeRef o, CFStringRef k, CFTypeRef v) {
  struct StreamState *state = first_stream_state(o);
  if (state) report_property(state, "device set", k, v);
  return -12784;
}
static int device_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary")))
    *out = CFRetain((CFTypeRef) @{
      @"StreamArray" : [NSDictionary dictionary],
      @"Clock" : [NSDictionary dictionary]
    });
  else if (CFEqual(k, CFSTR("Clock")))
    *out = CFRetain(CMClockGetHostTimeClock());
  else if (CFEqual(k, CFSTR("StreamArray")))
    *out = CFRetain(*(CFArrayRef *)CMBaseObjectGetDerivedStorage(o));
  if (!*out) {
    struct StreamState *state = first_stream_state(o);
    if (state) report_asked(state, "device", k);
  }
  return *out ? 0 : -12784;
}
static void dispose(CFTypeRef dev) {
  CFArrayRef arr = *(CFArrayRef *)CMBaseObjectGetDerivedStorage(dev);
  if (arr)
    CFRelease(arr);
}
static const struct Base dev_base = {.version = 1,
                                     .storage = sizeof(CFArrayRef),
                                     .copy = device_copy,
                                     .set = device_set,
                                     .invalidate = stop,
                                     .finalize = dispose};
static const struct Table dev_table = {NULL, &dev_base, device_methods};
int ISPCaptureDeviceCreate(CFAllocatorRef alloc, CFTypeRef deviceID,
                           CFTypeRef *out) {
  (void)deviceID;
  cameraInstallControls();
  NSDictionary *profile = [NSDictionary dictionaryWithContentsOfFile:
      @"/System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist"];
  NSMutableArray *streams = [NSMutableArray array];
  NSArray *devices = profile[@"AVCaptureDevices"];
  for (NSDictionary *device in devices) {
    NSString *name = device[@"uniqueName"];
    if (![name isKindOfClass:[NSString class]]) continue;
    // fwprep names each prepared device's stream; a profile prepared before it did, by name.
    int kind = [device[@"iDroidStream"] intValue];
    if (!kind && [name isEqualToString:@"Front Camera"]) kind = 7;
    if (!kind && [name isEqualToString:@"Back Camera"]) kind = 5;
    const char *path = kind == 5 ? "/dev/idroid-camera-stream"
                     : kind == 6 ? "/dev/idroid-camera-ultrawide-stream"
                     : kind == 7 ? "/dev/idroid-camera-front-stream" : NULL;
    if (!path) continue;
    BOOL front = kind == 7;
    NSString *port = device[@"iDroidPortType"];
    if (![port isKindOfClass:[NSString class]])
      port = front ? @"PortTypeFront" : kind == 6 ? @"PortTypeBackSuperWide" : @"PortTypeBack";
    NSDictionary *formats = device[@"MultiStream"][@"FigCaptureStreamFormats"];
    // Prepared profiles have one physical stream format per wide-angle lens.
    NSDictionary *format = formats.count == 1 ? [formats allValues].firstObject : nil;
    if (!format) continue;
    CFTypeRef stream = NULL;
    int err = CMDerivedObjectCreate(alloc, &stream_table, FigCaptureStreamGetClassID(), &stream);
    if (err) return err;
    struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
    pthread_mutex_init(&state->lock, NULL);
    pthread_cond_init(&state->done, NULL);
    state->lockInit = true;
    state->width = [format[@"SensorWidth"] intValue];
    state->height = [format[@"SensorHeight"] intValue];
    state->front = front;
    state->device = path;
    state->port = CFRetain((CFStringRef)port);
    state->unique = CFRetain((CFStringRef)name);
    state->properties = [device[@"iDroidLensProperties"] mutableCopy];
    [streams addObject:(id)stream];
    CFRelease(stream);
  }
  if (!streams.count) return -12780;
  int err = CMDerivedObjectCreate(alloc, &dev_table, FigCaptureDeviceGetClassID(), out);
  if (!err)
    *(CFArrayRef *)CMBaseObjectGetDerivedStorage(*out) = CFArrayCreateCopy(alloc, (CFArrayRef)streams);
  fprintf(stderr, "camera-provider create %d\n", err);
  return err;
}
