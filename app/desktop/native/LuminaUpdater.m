#import <Cocoa/Cocoa.h>
#import <Sparkle/Sparkle.h>
#include <stdatomic.h>

// These callbacks atomically reserve the application against new viewer/host
// sessions for the complete Sparkle check/install cycle. Keep them alive in JNA.
typedef int (*LuminaBeginUpdate)(void);
typedef void (*LuminaEndUpdate)(void);
static LuminaBeginUpdate beginUpdate;
static LuminaEndUpdate endUpdate;
static SPUStandardUpdaterController *controller;
static atomic_int ready = 0;
static atomic_int automaticChecks = 0;
static BOOL reserved = NO;
static NSString *installedVersion;

@interface LuminaUpdaterDelegate : NSObject <SPUUpdaterDelegate>
@end

@implementation LuminaUpdaterDelegate
- (BOOL)updater:(SPUUpdater *)updater mayPerformUpdateCheck:(SPUUpdateCheck)check error:(NSError **)error {
    if (!beginUpdate || !beginUpdate()) {
        if (error) *error = [NSError errorWithDomain:@"LuminaUpdates" code:1
            userInfo:@{NSLocalizedDescriptionKey: @"Updates will wait until your connections and screen sharing have ended."}];
        return NO;
    }
    reserved = YES;
    return YES;
}
- (void)updater:(SPUUpdater *)updater didFinishUpdateCycleForUpdateCheck:(SPUUpdateCheck)check error:(NSError *)error {
    if (reserved && endUpdate) endUpdate();
    reserved = NO;
}
- (BOOL)updater:(SPUUpdater *)updater shouldPostponeRelaunchForUpdate:(SUAppcastItem *)item untilInvokingBlock:(void (^)(void))installHandler {
    // Normally the check already owns the reservation. Reserve again defensively
    // for Sparkle's resumed update path; never terminate a connected application.
    if (reserved || (beginUpdate && beginUpdate())) {
        reserved = YES;
        return NO;
    }
    __block dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC), NSEC_PER_SEC, NSEC_PER_SEC / 10);
    dispatch_source_set_event_handler(timer, ^{
        if (beginUpdate && beginUpdate()) {
            reserved = YES;
            dispatch_source_cancel(timer);
            timer = nil;
            installHandler();
        }
    });
    dispatch_resume(timer);
    return YES;
}
@end

static LuminaUpdaterDelegate *updaterDelegate;

void lumina_updater_start(LuminaBeginUpdate begin, LuminaEndUpdate end) {
    beginUpdate = begin;
    endUpdate = end;
    dispatch_async(dispatch_get_main_queue(), ^{
        if (controller) return;
        NSBundle *bundle = NSBundle.mainBundle;
        if (![bundle.bundleIdentifier isEqualToString:@"com.lumina.desktop"] ||
            ![bundle objectForInfoDictionaryKey:@"SUPublicEDKey"] ||
            ![bundle objectForInfoDictionaryKey:@"SUFeedURL"]) return;
        updaterDelegate = [LuminaUpdaterDelegate new];
        installedVersion = [bundle objectForInfoDictionaryKey:@"CFBundleShortVersionString"];
        controller = [[SPUStandardUpdaterController alloc] initWithStartingUpdater:NO
            updaterDelegate:updaterDelegate userDriverDelegate:nil];
        // Installation remains explicit. Sparkle still checks periodically and
        // presents signed updates; Linux automatic installs are a separate opt-in.
        controller.updater.automaticallyDownloadsUpdates = NO;
        NSError *startupError = nil;
        if (![controller.updater startUpdater:&startupError]) return;
        atomic_store(&automaticChecks, controller.updater.automaticallyChecksForUpdates);
        atomic_store(&ready, 1);
    });
}

int lumina_updater_ready(void) { return atomic_load(&ready); }
int lumina_updater_automatic(void) { return atomic_load(&automaticChecks); }
const char *lumina_updater_version(void) { return installedVersion.UTF8String ?: ""; }

void lumina_updater_set_automatic(int enabled) {
    dispatch_async(dispatch_get_main_queue(), ^{
        controller.updater.automaticallyChecksForUpdates = enabled != 0;
        atomic_store(&automaticChecks, enabled != 0);
    });
}

void lumina_updater_check(void) {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (controller.updater.canCheckForUpdates) [controller checkForUpdates:nil];
    });
}
