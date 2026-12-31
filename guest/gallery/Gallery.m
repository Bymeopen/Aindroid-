// SPDX-License-Identifier: GPL-3.0-or-later
// In iOS's Camera and Photos: moves a photo or video that Android's gallery has a whole copy of to Recently Deleted. The app
// names them, one at a time, over /dev/idroid-gallery (GalleryErase.java), and is told what became of each.
//   app:  0, to see whether anyone is there, or 1, the length (u16) and the path in the Media folder
//   here: what became of it, the length (u16) and a word on it
//   app:  2, to be told what limits Camera's zoom, or 3, to have it raised to 10x; answered like a photo (Zoom.m)
#import <Foundation/Foundation.h>
#import <Photos/Photos.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <unistd.h>

extern NSString *zoomNames(void);
extern NSString *raiseZoom(double most);

enum { KEPT = 0, DELETED = 1, REFUSED = 2 };

// PHAsset has them; the SDK does not tell.
@interface PHAsset (Place)
@property(readonly) NSString *filename, *directory;
@end

static BOOL readAll(int fd, void *to, size_t n) {
  for (uint8_t *p = to; n;) {
    ssize_t got = read(fd, p, n);
    if (got < 0 && errno == EINTR) continue;
    if (got <= 0) return NO;
    p += got;
    n -= (size_t)got;
  }
  return YES;
}

static BOOL answer(int fd, uint8_t what, NSString *why) {
  NSData *text = [why dataUsingEncoding:NSUTF8StringEncoding];
  uint16_t n = (uint16_t)MIN(text.length, 60000u);
  NSMutableData *all = [NSMutableData dataWithBytes:&what length:1];
  [all appendBytes:&n length:2];
  [all appendBytes:text.bytes length:n];
  const uint8_t *p = all.bytes;
  for (size_t left = all.length; left;) {
    ssize_t put = write(fd, p, left);
    if (put < 0 && errno == EINTR) continue;
    if (put <= 0) return NO;
    p += put;
    left -= (size_t)put;
  }
  return YES;
}

static uint8_t erase(NSString *path, NSString **why) {
  // Not linked: Camera would load it, and wait for it, as it starts.
  static void *photos;
  if (!photos) photos = dlopen("/System/Library/Frameworks/Photos.framework/Photos", RTLD_LAZY);
  Class assets = NSClassFromString(@"PHAsset"), changes = NSClassFromString(@"PHAssetChangeRequest");
  Class libraries = NSClassFromString(@"PHPhotoLibrary"), resources = NSClassFromString(@"PHAssetResource");
  Class options = NSClassFromString(@"PHFetchOptions");
  if (!assets || !changes || !libraries || !resources || !options) {
    *why = @"no Photos framework";
    return KEPT;
  }
  if (![assets instancesRespondToSelector:@selector(filename)] || ![assets instancesRespondToSelector:@selector(directory)]) {
    *why = @"photos do not tell their place";
    return KEPT;
  }
  PHAuthorizationStatus allowed = [libraries authorizationStatusForAccessLevel:PHAccessLevelReadWrite];
  if (allowed != PHAuthorizationStatusAuthorized) {
    *why = [NSString stringWithFormat:@"no access to the library (%ld)", (long)allowed];
    return REFUSED;
  }
  PHFetchOptions *how = [[options alloc] init];
  how.sortDescriptors = @[[NSSortDescriptor sortDescriptorWithKey:@"creationDate" ascending:NO]];
  __block PHAsset *found = nil;
  [[assets fetchAssetsWithOptions:how] enumerateObjectsUsingBlock:^(PHAsset *a, NSUInteger i, BOOL *stop) {
    if (a.filename && a.directory && [[a.directory stringByAppendingPathComponent:a.filename] isEqualToString:path]) {
      found = a;
      *stop = YES;
    }
  }];
  if (!found) {
    *why = @"not in the library";
    return KEPT;
  }
  // Android has the one file only: not what was edited, nor the film of a Live Photo.
  if (found.mediaSubtypes & PHAssetMediaSubtypePhotoLive) {
    *why = @"a Live Photo";
    return KEPT;
  }
  for (PHAssetResource *r in [resources assetResourcesForAsset:found])
    if (r.type != PHAssetResourceTypePhoto && r.type != PHAssetResourceTypeVideo) {
      *why = [NSString stringWithFormat:@"edited, or of several files (%ld)", (long)r.type];
      return KEPT;
    }
  if (![found canPerformEditOperation:PHAssetEditOperationDelete]) {
    *why = @"iOS does not let it be deleted";
    return KEPT;
  }
  NSError *error = nil;
  if ([[libraries sharedPhotoLibrary] performChangesAndWait:^{ [changes deleteAssets:@[found]]; } error:&error]) {
    *why = @"moved to Recently Deleted";
    return DELETED;
  }
  *why = [NSString stringWithFormat:@"%@ %ld", error.domain, (long)error.code];
  return REFUSED;
}

static void serve(int fd) {
  for (uint8_t what; readAll(fd, &what, 1);) @autoreleasepool {
    if (!what) continue;
    if (what == 2 || what == 3) {
      NSString *told = @"";
      @try { told = what == 2 ? zoomNames() : raiseZoom(10); }
      @catch (NSException *e) { told = [NSString stringWithFormat:@"%@: %@", e.name, e.reason]; }
      if (!answer(fd, KEPT, told)) return;
      continue;
    }
    uint16_t n;
    char path[1024];
    if (what != 1 || !readAll(fd, &n, 2) || n >= sizeof path || !readAll(fd, path, n)) return;
    path[n] = 0;
    NSString *name = [NSString stringWithUTF8String:path], *why = @"";
    uint8_t made = KEPT;
    @try {
      if ([name hasPrefix:@"DCIM/"]) made = erase(name, &why);
      else why = @"not a photo's path";
    } @catch (NSException *e) {
      why = [NSString stringWithFormat:@"%@: %@", e.name, e.reason];
      made = REFUSED;
    }
    if (!answer(fd, made, why)) return;
  }
}

static void *run(void *unused) {
  (void)unused;
  pthread_setname_np("dev.idroid.gallery");
  for (;; sleep(20)) {
    int fd = open("/dev/idroid-gallery", O_RDWR | O_CLOEXEC);
    if (fd < 0) continue;
    serve(fd);
    close(fd);
  }
}

__attribute__((constructor)) static void start(void) {
  pthread_attr_t how;
  pthread_t thread;
  pthread_attr_init(&how);
  pthread_attr_setdetachstate(&how, PTHREAD_CREATE_DETACHED);
  pthread_attr_setstacksize(&how, 512 * 1024);
  pthread_attr_set_qos_class_np(&how, QOS_CLASS_UTILITY, 0);
  pthread_create(&thread, &how, run, NULL);
  pthread_attr_destroy(&how);
}
