//
//  CDVPurchaselyLifecycleTests.m
//  Regression cover for the nil-collections bug (support conversation ad73ac28, PR #66).
//
//  CDVPurchasely used to allocate its mutable collections in an -init override. A
//  subclass -init override runs only if the host calls [self init]:
//
//    | Host                       | -initWithWebViewEngine: | -init override runs |
//    |----------------------------|-------------------------|---------------------|
//    | cordova-ios 5.1.1 - 6.3.0  | [super init]            | No                  |
//    | cordova-ios 7.0.0+         | [self init]             | Yes                 |
//    | Capacitor 6, 7, 8, main    | [super init]            | No                  |
//
//  [super init] from inside CDVPlugin dispatches to NSObject, which never reaches the
//  subclass. On those hosts the collections stayed nil, and a write into a nil
//  NSMutableDictionary/NSMutableArray is a silent no-op: no crash, no warning, no log.
//  Every interceptor callbackId and every preloaded presentation was dropped.
//
//  These tests instantiate the plugin through the exact Capacitor path and assert the
//  state both exists and retains a write. They are offline: no network, no store, no
//  SDK start, no simulator UI.
//

#import <XCTest/XCTest.h>
#import <WebKit/WebKit.h>
#import <objc/runtime.h>
#import "../../../../src/ios/CDVPurchasely.h"

/// Records what the bridge hands to Cordova.
///
/// The SDK's own behaviour is out of scope for these tests; the bridge boundary is not.
/// Only -sendPluginResult:callbackId: does anything, the rest satisfies the protocol.
@interface CDVFakeCommandDelegate : NSObject <CDVCommandDelegate>
@property (nonatomic, strong) NSMutableArray<CDVPluginResult *> *results;
@property (nonatomic, strong) NSMutableArray<NSString *> *callbackIds;
@property (nonatomic, strong) XCTestExpectation *nextSendExpectation;
@end

@interface CDVFakePresentation : NSObject <PLYPresentation>
@end

@implementation CDVFakePresentation
@dynamic screenId, language, placementId, audienceId, abTestId, abTestVariantId;
@dynamic campaignId, flowId, type, controller, plans, metadata, backgroundColor, height;
@dynamic transition, connections, isFlow, onPresented, onCloseRequested, onDismissed;

- (void)displayFrom:(UIViewController *)sourceViewController {}
- (void)displayFrom:(UIViewController *)sourceViewController transitionType:(PLYTransition *)transitionType {}
- (void)close {}
- (void)back {}
- (void)exposed {}
- (void)executeConnection:(PLYConnection *)connection {}
- (void)preloadWithCompletion:(void (^)(id<PLYPresentation> presentation, NSError *error))completion {
    completion(self, nil);
}
@end

/// A presentation with a screen: a controller, settable callbacks and a display count.
@interface CDVFakeScreenPresentation : CDVFakePresentation
@property (nonatomic, assign) NSUInteger displayCount;
@end

@implementation CDVFakeScreenPresentation
@synthesize controller = _controller, onPresented = _onPresented;
@synthesize onCloseRequested = _onCloseRequested, onDismissed = _onDismissed;

- (PLYPresentationViewController *)controller {
    if (!_controller) { _controller = [PLYPresentationViewController new]; }
    return _controller;
}
- (PLYPresentationType)type { return PLYPresentationTypeNormal; }
- (void)displayFrom:(UIViewController *)sourceViewController transitionType:(PLYTransition *)transitionType {
    self.displayCount += 1;
}
@end

@implementation CDVFakeCommandDelegate
@synthesize urlTransformer;

- (instancetype)init {
    self = [super init];
    if (self) {
        _results = [NSMutableArray new];
        _callbackIds = [NSMutableArray new];
    }
    return self;
}

- (void)sendPluginResult:(CDVPluginResult *)result callbackId:(NSString *)callbackId {
    [self.results addObject:result];
    [self.callbackIds addObject:callbackId ?: @""];
    XCTestExpectation *expectation = self.nextSendExpectation;
    self.nextSendExpectation = nil;
    [expectation fulfill];
}

- (NSDictionary *)settings { return @{}; }
- (NSString *)pathForResource:(NSString *)resourcepath { return nil; }
- (id)getCommandInstance:(NSString *)pluginName { return nil; }
- (void)evalJs:(NSString *)js {}
- (void)evalJs:(NSString *)js scheduledOnRunLoop:(BOOL)scheduledOnRunLoop {}
- (void)evalJsHelper2:(NSString *)js {}
- (void)runInBackground:(void (^)(void))block { if (block) block(); }
@end

/// What the stub saw, and what the bridge answered.
@interface CDVEmitRun : NSObject
@property (nonatomic, assign) NSUInteger nativeCalls;
@property (nonatomic, copy) NSString *nameSeenByNative;
@property (nonatomic, copy) NSDictionary *propertiesSeenByNative;
@property (nonatomic, strong) CDVFakeCommandDelegate *delegate;
@end
@implementation CDVEmitRun
@end

@interface CDVConsentRun : NSObject
@property (nonatomic, assign) NSUInteger nativeCalls;
@property (nonatomic, strong) NSSet<PLYDataProcessingPurpose *> *purposes;
@property (nonatomic, strong) CDVFakeCommandDelegate *delegate;
@end
@implementation CDVConsentRun
@end

// Declared in CDVPurchasely.m only.
@interface CDVPurchasely (FetchIdLookup)
- (id<PLYPresentation>)findPresentationLoadedFor:(NSString *)fetchId;
@end

@interface CDVPurchasely (WebRedemptionDelivery)
- (void)deliverWebRedemption:(NSDictionary * (^)(void))makeBody;
@end

@interface CDVPurchasely (PresentationCallback)
- (void)presentationDidPresent:(id<PLYPresentation>)presentation error:(NSError *)error callbackId:(NSString *)callbackId;
@end

@interface CDVPurchasely (UserAttributeCallback)
- (void)onUserAttributeSetWithKey:(NSString *)key type:(PLYUserAttributeType)type value:(id)value source:(PLYUserAttributeSource)source;
@end

@interface CDVPurchasely (FormCallback)
- (void)onFormSubmittedWithFormId:(NSString *)formId values:(NSDictionary<NSString *, id> *)values presentation:(id<PLYPresentation>)presentation;
@end

@interface CDVPurchaselyLifecycleTests : XCTestCase
@end

@implementation CDVPurchaselyLifecycleTests

// Build the plugin the way Capacitor's CDVPluginManager does: alloc +
// initWithWebViewEngine: (whose [super init] skips any subclass -init), then
// pluginInitialize once the host has assigned viewController/webView/commandDelegate.
// See ios/CapacitorCordova/CapacitorCordova/Classes/Public/CDVPluginManager.m:58-65.
- (CDVPurchasely *)pluginBuiltTheCapacitorWay {
    WKWebView *webView = [[WKWebView alloc] initWithFrame:CGRectZero];
    CDVPurchasely *plugin = [[CDVPurchasely alloc] initWithWebViewEngine:webView];
    [plugin pluginInitialize];
    return plugin;
}

- (id)runtimePluginBuiltTheCapacitorWay {
    Class pluginClass = NSClassFromString(@"CDVPurchasely");
    XCTAssertNotNil(pluginClass, @"Cordova must be able to discover CDVPurchasely by runtime name.");
    if (pluginClass == Nil) { return nil; }

    WKWebView *webView = [[WKWebView alloc] initWithFrame:CGRectZero];
    id plugin = [[pluginClass alloc] initWithWebViewEngine:webView];
    [plugin performSelector:@selector(pluginInitialize)];
    return plugin;
}

- (CDVInvokedUrlCommand *)runtimeCommand:(NSString *)action callbackId:(NSString *)callbackId arguments:(NSArray *)arguments {
    return [[CDVInvokedUrlCommand alloc] initWithArguments:arguments
                                               callbackId:callbackId
                                                className:@"CDVPurchasely"
                                               methodName:action];
}

- (BOOL)invokeRuntimeAction:(NSString *)action plugin:(id)plugin callbackId:(NSString *)callbackId arguments:(NSArray *)arguments {
    SEL selector = NSSelectorFromString([action stringByAppendingString:@":"]);
    NSMethodSignature *signature = [plugin methodSignatureForSelector:selector];
    if (signature == nil) { return NO; }

    NSInvocation *invocation = [NSInvocation invocationWithMethodSignature:signature];
    invocation.target = plugin;
    invocation.selector = selector;
    CDVInvokedUrlCommand *command = [self runtimeCommand:action callbackId:callbackId arguments:arguments];
    __unsafe_unretained CDVInvokedUrlCommand *argument = command;
    [invocation setArgument:&argument atIndex:2];
    [invocation invoke];
    return YES;
}

- (void)invokeAppConfiguredEventOnPlugin:(id)plugin {
    SEL selector = NSSelectorFromString(@"eventTriggered:properties:");
    NSMethodSignature *signature = [plugin methodSignatureForSelector:selector];
    XCTAssertNotNil(signature);
    if (signature == nil) { return; }

    NSInvocation *invocation = [NSInvocation invocationWithMethodSignature:signature];
    invocation.target = plugin;
    invocation.selector = selector;
    NSInteger event = PLYEventAppConfigured;
    NSDictionary *properties = @{@"contract_probe": @YES};
    __unsafe_unretained NSDictionary *propertyArgument = properties;
    [invocation setArgument:&event atIndex:2];
    [invocation setArgument:&propertyArgument atIndex:3];
    [invocation invoke];
}

- (void)assertOneTerminalErrorFrom:(CDVFakeCommandDelegate *)delegate callbackId:(NSString *)callbackId {
    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, callbackId);
    XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_ERROR));
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @NO,
                          @"Every one-shot JS action must free its callback after the terminal error.");
}

- (void)testRuntimeMigrationContract {
    id plugin = [self runtimePluginBuiltTheCapacitorWay];
    XCTAssertNotNil(plugin);
    if (plugin == nil) { return; }

    // These names are the distinct `cordova.exec` actions in Purchasely.js. The last three
    // are passed through presentationHandleCall(), whose action is selected by the public
    // exposed()/clientPresentation*() callers.
    NSArray<NSString *> *jsActions = @[
        @"addEventsListener", @"addFormListener", @"removeFormListener", @"addUserAttributeListener", @"addUserSubscriptionStatusListener",
        @"addWebRedemptionListener", @"allProducts", @"allowCampaigns", @"allowDeeplink",
        @"backPresentation", @"clearBuiltInAttributes", @"clearDynamicOfferings", @"clearUserAttribute",
        @"clearUserAttributes", @"closeAllScreens", @"completeActionInterceptor", @"decrementUserAttribute",
        @"emit", @"fetchPresentation", @"getAnonymousUserId", @"getBuiltInAttribute", @"getBuiltInAttributes",
        @"getDynamicOfferings", @"handleDeeplink", @"incrementUserAttribute", @"isAnonymous",
        @"isEligibleForIntroOffer", @"planWithIdentifier", @"presentPresentation", @"presentPresentationForDefault",
        @"presentPresentationForPlacement", @"presentPresentationWithIdentifier", @"productWithIdentifier",
        @"purchaseWithPlanVendorId", @"purchasedSubscription", @"registerActionInterceptor",
        @"removeDefaultPresentationDismissHandler", @"removeDynamicOffering", @"removeEventsListener",
        @"removeUserAttributeListener", @"removeUserSubscriptionStatusListener", @"removeWebRedemptionListener",
        @"restoreAllProducts", @"revokeDataProcessingConsent", @"setAttribute", @"setDebugMode",
        @"setDefaultPresentationDismissHandler", @"setDynamicOffering", @"setLanguage", @"setLogLevel",
        @"setThemeMode", @"setUserAttributeWithBoolean", @"setUserAttributeWithBooleanArray",
        @"setUserAttributeWithDate", @"setUserAttributeWithDouble", @"setUserAttributeWithDoubleArray",
        @"setUserAttributeWithInt", @"setUserAttributeWithIntArray", @"setUserAttributeWithString",
        @"setUserAttributeWithStringArray", @"signPromotionalOffer", @"signPromotionalOfferWithToken",
        @"silentRestoreAllProducts", @"start", @"synchronize", @"unregisterActionInterceptor",
        @"userAttribute", @"userAttributes", @"userDidConsumeSubscriptionContent", @"userLogin",
        @"userLogout", @"userSubscriptions", @"userSubscriptionsHistory", @"exposed",
        @"clientPresentationDisplayed", @"clientPresentationClosed"
    ];
    for (NSString *action in jsActions) {
        XCTAssertTrue([plugin respondsToSelector:NSSelectorFromString([action stringByAppendingString:@":"])],
                      @"The native plugin is missing the selector for JavaScript action %@:", action);
    }

    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    [plugin setValue:delegate forKey:@"commandDelegate"];

    XCTAssertTrue([self invokeRuntimeAction:@"start" plugin:plugin callbackId:@"malformed-start" arguments:@[]]);
    [self assertOneTerminalErrorFrom:delegate callbackId:@"malformed-start"];

    [delegate.results removeAllObjects];
    [delegate.callbackIds removeAllObjects];
    // The native action intentionally resolves on the main queue. Observe the delegate's
    // actual send instead of polling its result array while the hosted sample is starting.
    XCTestExpectation *exposedErrorArrived = [self expectationWithDescription:@"missing exposed result sent"];
    delegate.nextSendExpectation = exposedErrorArrived;
    XCTAssertTrue([self invokeRuntimeAction:@"exposed" plugin:plugin callbackId:@"missing-exposed" arguments:@[[NSNull null]]]);
    [self waitForExpectations:@[exposedErrorArrived] timeout:5];
    [self assertOneTerminalErrorFrom:delegate callbackId:@"missing-exposed"];

    [delegate.results removeAllObjects];
    [delegate.callbackIds removeAllObjects];
    XCTAssertTrue([self invokeRuntimeAction:@"addEventsListener" plugin:plugin callbackId:@"events" arguments:@[]]);
    [self invokeAppConfiguredEventOnPlugin:plugin];
    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"events");
    XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_OK));
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @YES,
                          @"An event listener remains open after each event.");

    [self invokeRuntimeAction:@"addWebRedemptionListener" plugin:plugin callbackId:@"replaced-redemption" arguments:@[]];
    [self invokeRuntimeAction:@"addWebRedemptionListener" plugin:plugin callbackId:@"current-redemption" arguments:@[]];
    XCTAssertEqual(delegate.results.count, (NSUInteger)2);
    XCTAssertEqualObjects(delegate.callbackIds[1], @"replaced-redemption");
    XCTAssertEqualObjects(delegate.results[1].status, @(CDVCommandStatus_NO_RESULT));
    XCTAssertEqualObjects(delegate.results[1].keepCallback, @NO,
                          @"Replacing a listener must terminate its old Cordova callback.");

    [plugin performSelector:@selector(onReset)];
    XCTAssertNil([plugin valueForKey:@"webRedemptionCommand"],
                 @"WebView reset invalidates the listener callbackId from the old page.");
    XCTAssertEqual(delegate.results.count, (NSUInteger)2,
                   @"After reset, subsequent native callbacks must not target a stale JS callbackId.");
}

- (void)testMalformedRuntimeArgumentsReceiveTerminalCallbacks {
    id plugin = [self runtimePluginBuiltTheCapacitorWay];
    XCTAssertNotNil(plugin);
    if (plugin == nil) { return; }

    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    [plugin setValue:delegate forKey:@"commandDelegate"];

    NSArray<NSDictionary *> *cases = @[
        @{ @"action": @"productWithIdentifier", @"arguments": @[], @"status": @(CDVCommandStatus_ERROR), @"message": @"productVendorId is required" },
        @{ @"action": @"productWithIdentifier", @"arguments": @[[NSNull null]], @"status": @(CDVCommandStatus_ERROR), @"message": @"productVendorId is required" },
        @{ @"action": @"productWithIdentifier", @"arguments": @[@42], @"status": @(CDVCommandStatus_ERROR), @"message": @"productVendorId is required" },
        @{ @"action": @"planWithIdentifier", @"arguments": @[], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"planWithIdentifier", @"arguments": @[[NSNull null]], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"planWithIdentifier", @"arguments": @[@42], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"purchaseWithPlanVendorId", @"arguments": @[], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"purchaseWithPlanVendorId", @"arguments": @[[NSNull null]], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"purchaseWithPlanVendorId", @"arguments": @[@42], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"isEligibleForIntroOffer", @"arguments": @[], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"isEligibleForIntroOffer", @"arguments": @[[NSNull null]], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"isEligibleForIntroOffer", @"arguments": @[@42], @"status": @(CDVCommandStatus_ERROR), @"message": @"planVendorId is required" },
        @{ @"action": @"signPromotionalOffer", @"arguments": @[], @"status": @(CDVCommandStatus_ERROR), @"message": @"storeProductId and storeOfferId are required" },
        @{ @"action": @"signPromotionalOffer", @"arguments": @[[NSNull null], @"offer"], @"status": @(CDVCommandStatus_ERROR), @"message": @"storeProductId and storeOfferId are required" },
        @{ @"action": @"signPromotionalOffer", @"arguments": @[@42, @"offer"], @"status": @(CDVCommandStatus_ERROR), @"message": @"storeProductId and storeOfferId are required" },
        @{ @"action": @"signPromotionalOffer", @"arguments": @[@"product", [NSNull null]], @"status": @(CDVCommandStatus_ERROR), @"message": @"storeProductId and storeOfferId are required" },
        @{ @"action": @"signPromotionalOffer", @"arguments": @[@"product", @42], @"status": @(CDVCommandStatus_ERROR), @"message": @"storeProductId and storeOfferId are required" },
        @{ @"action": @"getBuiltInAttribute", @"arguments": @[], @"status": @(CDVCommandStatus_OK), @"message": [NSNull null] },
        @{ @"action": @"getBuiltInAttribute", @"arguments": @[[NSNull null]], @"status": @(CDVCommandStatus_OK), @"message": [NSNull null] },
        @{ @"action": @"getBuiltInAttribute", @"arguments": @[@42], @"status": @(CDVCommandStatus_OK), @"message": [NSNull null] },
        @{ @"action": @"setDynamicOffering", @"arguments": @[], @"status": @(CDVCommandStatus_OK), @"message": @NO },
        @{ @"action": @"setDynamicOffering", @"arguments": @[@"ref"], @"status": @(CDVCommandStatus_OK), @"message": @NO },
        @{ @"action": @"setDynamicOffering", @"arguments": @[[NSNull null], @"plan"], @"status": @(CDVCommandStatus_OK), @"message": @NO },
        @{ @"action": @"setDynamicOffering", @"arguments": @[@42, @"plan"], @"status": @(CDVCommandStatus_OK), @"message": @NO },
        @{ @"action": @"setDynamicOffering", @"arguments": @[@"ref", [NSNull null]], @"status": @(CDVCommandStatus_OK), @"message": @NO },
        @{ @"action": @"setDynamicOffering", @"arguments": @[@"ref", @42], @"status": @(CDVCommandStatus_OK), @"message": @NO },
    ];

    NSUInteger index = 0;
    for (NSDictionary *testCase in cases) {
        [delegate.results removeAllObjects];
        [delegate.callbackIds removeAllObjects];
        NSString *callbackId = [NSString stringWithFormat:@"malformed-%lu", (unsigned long)index++];
        NSString *action = testCase[@"action"];
        XCTAssertTrue([self invokeRuntimeAction:action plugin:plugin callbackId:callbackId arguments:testCase[@"arguments"]]);
        XCTAssertEqual(delegate.results.count, (NSUInteger)1, @"%@ must resolve exactly once", action);
        XCTAssertEqualObjects(delegate.callbackIds.firstObject, callbackId);
        XCTAssertEqualObjects(delegate.results.firstObject.status, testCase[@"status"]);
        XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @NO);

        id expectedMessage = testCase[@"message"];
        if (expectedMessage == [NSNull null]) {
            XCTAssertNil(delegate.results.firstObject.message, @"%@ resolves with no value", action);
        } else {
            XCTAssertEqualObjects(delegate.results.firstObject.message, expectedMessage);
        }
    }
}

- (void)testCollectionsAreAllocatedOnTheCapacitorInitPath {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];

    XCTAssertNotNil(plugin.presentationsLoaded,
                    @"presentationsLoaded is nil: preload() drops the presentation and "
                    @"display() then fails with \"Presentation not loaded\".");
    XCTAssertNotNil(plugin.actionInterceptorCallbackIds,
                    @"actionInterceptorCallbackIds is nil: registerActionInterceptor "
                    @"drops its callbackId and every intercepted action completes "
                    @".notHandled without reaching JS.");
    XCTAssertNotNil(plugin.pendingInterceptCompletions,
                    @"pendingInterceptCompletions is nil: completeActionInterceptor can "
                    @"never resolve an intercepted action.");
}

// The assertion above is necessary but not sufficient on its own: the failure mode here
// is a silent no-op write, so assert the collections actually retain what is put in
// them. This is the mechanism the bug exploited, stated directly.
- (void)testInterceptorCallbackIdSurvivesAWrite {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];

    plugin.actionInterceptorCallbackIds[@"purchase"] = @"callback-1";

    XCTAssertEqualObjects(plugin.actionInterceptorCallbackIds[@"purchase"], @"callback-1",
                          @"The interceptor callbackId did not survive the write. A "
                          @"subscript write into a nil dictionary is discarded silently.");
}

- (void)testPreloadedPresentationSurvivesAWrite {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];

    // Any object stands in for a presentation here: the bug is in the container, not in
    // what it holds, and building a real PLYPresentation would need a started SDK.
    plugin.presentationsLoaded[@"fetch-1"] = [CDVFakePresentation new];

    XCTAssertEqual(plugin.presentationsLoaded.count, (NSUInteger)1,
                   @"The preloaded presentation did not survive the write. A subscript "
                   @"write into a nil dictionary is discarded silently.");
}

// Two preloads of the same screen (or two deactivated presentations, which have no
// screenId) must each be found by their own fetchId, never by a shared screenId.
- (void)testLoadedPresentationsAreFoundByFetchIdNotByScreen {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    id<PLYPresentation> first = [CDVFakePresentation new];
    id<PLYPresentation> second = [CDVFakePresentation new];
    plugin.presentationsLoaded[@"fetch-1"] = first;
    plugin.presentationsLoaded[@"fetch-2"] = second;

    XCTAssertIdentical([plugin findPresentationLoadedFor:@"fetch-1"], first);
    XCTAssertIdentical([plugin findPresentationLoadedFor:@"fetch-2"], second);
    XCTAssertNil([plugin findPresentationLoadedFor:@"fetch-3"]);
    XCTAssertNil([plugin findPresentationLoadedFor:nil]);
}

- (void)display:(CDVPurchasely *)plugin callbackId:(NSString *)callbackId {
    XCTAssertTrue([self invokeRuntimeAction:@"presentPresentation" plugin:plugin callbackId:callbackId
                                  arguments:@[@{@"fetchId": @"fetch-1"}]]);
    XCTestExpectation *mainQueueDrained = [self expectationWithDescription:callbackId];
    dispatch_async(dispatch_get_main_queue(), ^{ [mainQueueDrained fulfill]; });
    [self waitForExpectations:@[mainQueueDrained] timeout:5];
}

// preload(), display(), dismissal, display() of the same object again. A display() while the
// screen is still up fails, and does not take over the callbacks of the first one.
- (void)testPreloadedPresentationDisplaysAgainAfterItsDismissal {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    CDVFakeScreenPresentation *presentation = [CDVFakeScreenPresentation new];
    plugin.presentationsLoaded[@"fetch-1"] = presentation;

    [self display:plugin callbackId:@"display-1"];
    [self display:plugin callbackId:@"overlap"];

    XCTAssertEqual(presentation.displayCount, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds, (@[@"overlap"]));
    XCTAssertEqualObjects(delegate.results.lastObject.status, @(CDVCommandStatus_ERROR));

    presentation.onDismissed([PLYPresentationOutcome new]);
    [self display:plugin callbackId:@"display-2"];
    XCTAssertEqual(presentation.displayCount, (NSUInteger)2);
    presentation.onDismissed([PLYPresentationOutcome new]);

    XCTAssertEqualObjects(delegate.callbackIds, (@[@"overlap", @"display-1", @"display-2"]));
    XCTAssertEqualObjects(delegate.results.lastObject.status, @(CDVCommandStatus_OK));
}

// A display that cannot load gives no onDismissed: the native completion ends the command.
- (void)testFailedDisplayEndsTheCommandWithTheError {
    id plugin = [self runtimePluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    [plugin setValue:delegate forKey:@"commandDelegate"];

    // The native SDK refuses a blank placement without a network call.
    XCTAssertTrue([self invokeRuntimeAction:@"presentPresentationForPlacement" plugin:plugin
                                 callbackId:@"display-1" arguments:@[@" "]]);
    NSPredicate *ended = [NSPredicate predicateWithBlock:^BOOL(id object, NSDictionary *bindings) {
        return delegate.results.count >= 2;
    }];
    [self waitForExpectations:@[[[XCTNSPredicateExpectation alloc] initWithPredicate:ended object:nil]] timeout:5];

    XCTAssertEqualObjects(delegate.callbackIds, (@[@"display-1", @"display-1"]));
    XCTAssertEqualObjects(delegate.results.firstObject.message[@"event"], @"presented");
    XCTAssertEqualObjects(delegate.results.lastObject.status, @(CDVCommandStatus_ERROR));
    XCTAssertEqualObjects(delegate.results.lastObject.message, delegate.results.firstObject.message[@"error"]);
    XCTAssertEqualObjects(delegate.results.lastObject.keepCallback, @NO);
}

// The plugin is gone when the screen closes: the dismissal still breaks the cycle between the
// presentation and its closure.
- (void)testDismissalAfterThePluginIsGoneReleasesThePresentation {
    __weak CDVPurchasely *gonePlugin = nil;
    __weak CDVFakeScreenPresentation *gonePresentation = nil;
    @autoreleasepool {
        CDVFakeScreenPresentation *presentation = [CDVFakeScreenPresentation new];
        gonePresentation = presentation;
        @autoreleasepool {
            CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
            gonePlugin = plugin;
            plugin.presentationsLoaded[@"fetch-1"] = presentation;
            [self display:plugin callbackId:@"display-1"];
        }
        XCTAssertNil(gonePlugin, @"The plugin is still held: this test does not reach the case.");
        presentation.onDismissed([PLYPresentationOutcome new]);
    }
    XCTAssertNil(gonePresentation);
}

#pragma mark - Web2App redemption (6.1.0)

// `start:` registers the plugin as the PLYWebRedemptionDelegate on the builder chain
// (`webRedemptionDelegate:appHandlesRedemptionAlert:`), so it must conform. The conformance
// is declared on the (Events) category, which is easy to lose in a header edit and which
// the compiler does not catch: passing a non-conforming object there is a warning, not an
// error, and the redemption outcome then reaches nobody.
- (void)testPluginConformsToWebRedemptionDelegate {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];

    XCTAssertTrue([plugin conformsToProtocol:@protocol(PLYWebRedemptionDelegate)],
                  @"CDVPurchasely should conform to PLYWebRedemptionDelegate.");
    // Swift `webRedemptionCompleted(result:)` bridges to this selector.
    XCTAssertTrue([plugin respondsToSelector:@selector(webRedemptionCompletedWithResult:)],
                  @"The web redemption delegate callback should be implemented.");
}

// The two JS actions are dispatched by selector name, so a rename breaks the bridge with
// no compile error: Cordova answers "Invalid action" at runtime instead.
- (void)testWebRedemptionListenerActionsAreBridged {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];

    XCTAssertTrue([plugin respondsToSelector:@selector(addWebRedemptionListener:)],
                  @"addWebRedemptionListener: should be reachable from the bridge.");
    XCTAssertTrue([plugin respondsToSelector:@selector(removeWebRedemptionListener:)],
                  @"removeWebRedemptionListener: should be reachable from the bridge.");
}

// The delegate is registered unconditionally at start(), so the outcome callback runs even
// when JS added no listener. It must return early rather than send a plugin result on a nil
// callbackId.
- (void)testRedemptionOutcomeIsANoOpWithNoListener {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    XCTAssertNil(plugin.webRedemptionCommand,
                 @"No listener is recorded before addWebRedemptionListener runs.");
    __block BOOL bodyBuilt = NO;
    [plugin deliverWebRedemption:^NSDictionary *{
        bodyBuilt = YES;
        return @{@"success": @YES};
    }];
    XCTAssertFalse(bodyBuilt, @"No listener should avoid building the payload.");
    XCTAssertEqual(delegate.results.count, (NSUInteger)0,
                   @"There is no callbackId capable of receiving a redemption result.");
}

- (void)testRedemptionDeliveryKeepsTheCurrentCallbackOpen {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    [plugin addWebRedemptionListener:[self commandWithId:@"active-redemption"]];

    [plugin deliverWebRedemption:^{ return @{@"success": @YES}; }];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"active-redemption");
    XCTAssertEqualObjects(delegate.results.firstObject.message, @{@"success": @YES});
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @YES);
}

#pragma mark - proxy: the three states (6.1.0)

// Both natives treat null as "clear the proxy and return to api.purchasely.io", which is
// a supported operation and not an error. The bridge therefore has to keep three states
// apart, plus a fourth case for a value NSURL cannot convert.
//
// These drive +proxyOptionFor:url:, the same resolver -start: switches on, so they cover
// the shipped logic rather than a copy of it.

- (void)testProxyAbsentKeyMakesNoNativeCall {
    NSURL *url = [NSURL URLWithString:@"https://sentinel.example"];

    // A missing key reads as nil out of an NSDictionary.
    CDVPurchaselyProxyOption option = [CDVPurchasely proxyOptionFor:nil url:&url];

    XCTAssertEqual(option, CDVPurchaselyProxyOptionAbsent,
                   @"An absent key must leave the current setting untouched. Resolving it "
                   @"as Clear would turn every start into an implicit clear.");
    XCTAssertNil(url, @"The resolver must clear outUrl before it returns.");
}

- (void)testProxyExplicitNullClears {
    // A JS null crosses JSON as NSNull, never as nil.
    CDVPurchaselyProxyOption option = [CDVPurchasely proxyOptionFor:[NSNull null] url:NULL];

    XCTAssertEqual(option, CDVPurchaselyProxyOptionClear,
                   @"An explicit null must resolve as Clear. Resolving it as Absent makes "
                   @"a requested clear silently do nothing.");
}

- (void)testProxyUrlStringResolvesToSet {
    NSURL *url = nil;

    CDVPurchaselyProxyOption option = [CDVPurchasely proxyOptionFor:@"https://svc.purchasely.io"
                                                                url:&url];

    XCTAssertEqual(option, CDVPurchaselyProxyOptionSet);
    XCTAssertEqualObjects(url.absoluteString, @"https://svc.purchasely.io");
}

// The distinction the whole change exists for, asserted against itself rather than as two
// separate expectations that could both drift the same way.
- (void)testProxyAbsentAndClearAreDifferentOutcomes {
    CDVPurchaselyProxyOption absent = [CDVPurchasely proxyOptionFor:nil url:NULL];
    CDVPurchaselyProxyOption clear = [CDVPurchasely proxyOptionFor:[NSNull null] url:NULL];

    XCTAssertNotEqual(absent, clear,
                      @"Absent and Clear must not collapse into one outcome.");
}

// THE TRAP. proxyWithApi: takes an NSURL *_Nullable where nil means CLEAR, not "ignore
// this value". So an unconvertible string must skip the modifier: passing nil would
// silently disable a proxy the app explicitly asked for, because of a typo.
- (void)testProxyUnconvertibleStringIsInvalidAndNotAClear {
    NSURL *url = [NSURL URLWithString:@"https://sentinel.example"];

    // A bare space is not a legal URL character, so NSURL returns nil for this string.
    CDVPurchaselyProxyOption option = [CDVPurchasely proxyOptionFor:@"ht tp://nope" url:&url];

    XCTAssertEqual(option, CDVPurchaselyProxyOptionInvalid,
                   @"A string NSURL cannot convert must resolve as Invalid, so -start: "
                   @"skips the modifier.");
    XCTAssertNotEqual(option, CDVPurchaselyProxyOptionClear,
                      @"Invalid must never resolve as Clear: a typo would then disable a "
                      @"proxy the app asked for.");
    XCTAssertNil(url, @"Invalid must not hand back a URL.");
}

- (void)testProxyNonStringIsInvalid {
    XCTAssertEqual([CDVPurchasely proxyOptionFor:@42 url:NULL], CDVPurchaselyProxyOptionInvalid);
    XCTAssertEqual([CDVPurchasely proxyOptionFor:@[@"x"] url:NULL], CDVPurchaselyProxyOptionInvalid);
}

// The bridge deliberately does NOT check the scheme, the host, a query, a fragment or
// credentials. Each native SDK refuses those with an error log and keeps the production
// host, and it drops a trailing slash. Re-checking here would diverge from that contract.
- (void)testProxyDoesNotValidateTheSchemeOrHost {
    NSURL *url = nil;

    XCTAssertEqual([CDVPurchasely proxyOptionFor:@"http://insecure.example" url:&url],
                   CDVPurchaselyProxyOptionSet,
                   @"An http value converts, so the bridge forwards it and the SDK refuses it.");

    XCTAssertEqual([CDVPurchasely proxyOptionFor:@"https://svc.purchasely.io/?a=b#c" url:&url],
                   CDVPurchaselyProxyOptionSet,
                   @"A query and a fragment convert, so the SDK is the one that refuses them.");
}

#pragma mark - anonymous user id (6.1.0)

- (void)testCanonicalUUIDAcceptsACanonicalString {
    NSUUID *parsed = [CDVPurchasely canonicalUUIDFromString:@"3f2504e0-4f89-11d3-9a0c-0305e82c3301"];

    XCTAssertNotNil(parsed);
    XCTAssertEqualObjects(parsed.UUIDString.lowercaseString,
                          @"3f2504e0-4f89-11d3-9a0c-0305e82c3301");
}

- (void)testCanonicalUUIDAcceptsAnUppercaseString {
    XCTAssertNotNil([CDVPurchasely canonicalUUIDFromString:@"3F2504E0-4F89-11D3-9A0C-0305E82C3301"]);
}

// This is the case that forces the Android bridge to add a round-trip check:
// UUID.fromString accepts this short form, NSUUID does not. Pinning the iOS side here is
// what makes "canonical" mean the same thing on both platforms.
- (void)testCanonicalUUIDRefusesTheLenientShortForm {
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:@"1-2-3-4-5"],
                 @"NSUUID refuses the short form, so Android must refuse it too.");
}

- (void)testCanonicalUUIDRefusesANonUuid {
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:@"not-a-uuid"]);
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:@""]);
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:@"3f2504e0-4f89-11d3-9a0c"]);
}

- (void)testCanonicalUUIDRefusesANonString {
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:nil]);
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:[NSNull null]]);
    XCTAssertNil([CDVPurchasely canonicalUUIDFromString:@42]);
}
#pragma mark - teardown: no stale callback commands

// Cordova calls -onReset when the WebView navigates, which invalidates every callbackId
// the previous page handed over. Without clearing them the stored commands stay live and
// every listener callback afterwards is sent to a dead callbackId.
//
// The redemption case is the one that matters most. `webRedemptionDelegate:` is fixed on
// the builder at -start: and -start: cannot run twice, so the SDK keeps calling this
// object for the whole process lifetime. -webRedemptionCompletedWithResult: reads
// webRedemptionCommand at fire time, which is what lets a reloaded page re-register and
// keep working; clearing is what makes the window in between a clean no-op.
- (void)testOnResetClearsEveryStoredCommand {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    plugin.eventCommand = [self runtimeCommand:@"event" callbackId:@"event" arguments:@[]];
    plugin.attributeCommand = [self runtimeCommand:@"attribute" callbackId:@"attribute" arguments:@[]];
    plugin.webRedemptionCommand = [self runtimeCommand:@"redemption" callbackId:@"redemption" arguments:@[]];
    plugin.purchasedCommand = [self runtimeCommand:@"purchase" callbackId:@"purchase" arguments:@[]];

    [plugin onReset];

    XCTAssertNil(plugin.eventCommand);
    XCTAssertNil(plugin.attributeCommand);
    XCTAssertNil(plugin.webRedemptionCommand,
                 @"a surviving handle sends the next redemption outcome to a dead callbackId");
    XCTAssertNil(plugin.purchasedCommand);
}

// The delegate stays registered for the process lifetime, so the callback runs after a
// reload too. With the command cleared it must be a no-op rather than a send on a dead id.
- (void)testRedemptionOutcomeIsANoOpAfterAReset {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    plugin.webRedemptionCommand = [self runtimeCommand:@"redemption" callbackId:@"redemption" arguments:@[]];

    [plugin onReset];

    __block BOOL bodyBuilt = NO;
    [plugin deliverWebRedemption:^NSDictionary *{
        bodyBuilt = YES;
        return @{@"success": @YES};
    }];
    XCTAssertFalse(bodyBuilt, @"Reset must prevent stale callback payload construction.");
    XCTAssertEqual(delegate.results.count, (NSUInteger)0,
                   @"Reset clears the old callbackId before a redemption result can be sent.");
}
#pragma mark - the redemption body's five-key contract (6.1.0)

// Every key is present on both branches, so one JS listener reads one shape whether the
// redemption was granted or refused. Absence is NSNull, never a missing key: a missing key
// reaches JS as `undefined` instead of `null`, which silently changes what the listener can
// rely on.
//
// These drive +webRedemptionBodyWithSuccess:..., the same builder the delegate uses.
// PLYWebRedemptionResult declares `init` unavailable, so a test cannot construct one, which
// is why the builder takes primitives.
- (void)assertWebRedemptionShape:(NSDictionary *)body {
    XCTAssertEqual(body.count, (NSUInteger)5, @"the body must always carry exactly five keys");
    for (NSString *key in @[@"isSuccess", @"context", @"replay", @"errorCode", @"errorMessage"]) {
        XCTAssertNotNil(body[key], @"%@ must be present", key);
    }
}

- (void)testRedemptionBodySuccessWithNoContext {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:YES
                                                          hasContext:NO
                                                        subscription:nil
                                                              replay:NO
                                                           errorCode:nil
                                                        errorMessage:nil];

    [self assertWebRedemptionShape:body];
    XCTAssertEqualObjects(body[@"isSuccess"], @YES);
    XCTAssertEqualObjects(body[@"context"], [NSNull null],
                          @"no context at all must be NSNull, not an empty dictionary");
    XCTAssertEqualObjects(body[@"replay"], @NO);
    XCTAssertEqualObjects(body[@"errorCode"], [NSNull null]);
    XCTAssertEqualObjects(body[@"errorMessage"], [NSNull null]);
}

// A present context holding no subscription is NOT the same as no context. Both levels stay
// separately nullable, matching the Android bridge.
- (void)testRedemptionBodyKeepsAPresentContextWithNoSubscription {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:YES
                                                          hasContext:YES
                                                        subscription:nil
                                                              replay:NO
                                                           errorCode:nil
                                                        errorMessage:nil];

    [self assertWebRedemptionShape:body];
    NSDictionary *context = body[@"context"];
    XCTAssertTrue([context isKindOfClass:[NSDictionary class]],
                  @"a present context must be a dictionary, not NSNull");
    XCTAssertNotNil(context[@"subscription"], @"the subscription key must be present");
    XCTAssertEqualObjects(context[@"subscription"], [NSNull null],
                          @"and hold NSNull, not be missing");
}

- (void)testRedemptionBodyCarriesAPresentSubscription {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:YES
                                                          hasContext:YES
                                                        subscription:@{ @"plan": @{ @"vendorId": @"monthly" } }
                                                              replay:NO
                                                           errorCode:nil
                                                        errorMessage:nil];

    [self assertWebRedemptionShape:body];
    XCTAssertEqualObjects(body[@"context"][@"subscription"][@"plan"][@"vendorId"], @"monthly");
}

- (void)testRedemptionBodyReportsAReplayedToken {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:YES
                                                          hasContext:NO
                                                        subscription:nil
                                                              replay:YES
                                                           errorCode:nil
                                                        errorMessage:nil];

    XCTAssertEqualObjects(body[@"replay"], @YES);
}

// A failure still reports replay and context, so the shape never changes between branches.
- (void)testRedemptionBodyFailureKeepsTheShapeStable {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:NO
                                                          hasContext:NO
                                                        subscription:nil
                                                              replay:NO
                                                           errorCode:@"EXPIRED_REDEMPTION_TOKEN"
                                                        errorMessage:@"Redemption link has expired."];

    [self assertWebRedemptionShape:body];
    XCTAssertEqualObjects(body[@"isSuccess"], @NO);
    XCTAssertEqualObjects(body[@"context"], [NSNull null]);
    XCTAssertEqualObjects(body[@"replay"], @NO);
    XCTAssertEqualObjects(body[@"errorCode"], @"EXPIRED_REDEMPTION_TOKEN");
    XCTAssertEqualObjects(body[@"errorMessage"], @"Redemption link has expired.");
}

// A transport or parsing failure never reached the server, so it carries no code.
- (void)testRedemptionBodyFailureWithNoErrorCode {
    NSDictionary *body = [CDVPurchasely webRedemptionBodyWithSuccess:NO
                                                          hasContext:NO
                                                        subscription:nil
                                                              replay:NO
                                                           errorCode:nil
                                                        errorMessage:@"Network error"];

    [self assertWebRedemptionShape:body];
    XCTAssertEqualObjects(body[@"errorCode"], [NSNull null]);
    XCTAssertEqualObjects(body[@"errorMessage"], @"Network error");
}
#pragma mark - callback streams (6.1.0)

// Everything below drives the real bridge with a FAKE command delegate. The SDK's own
// behaviour is out of scope; what matters is what the bridge hands to Cordova.
//
// `commandDelegate` is a weak property, so the test holds the fake itself.

- (CDVInvokedUrlCommand *)commandWithId:(NSString *)callbackId {
    return [[CDVInvokedUrlCommand alloc] initWithArguments:@[]
                                               callbackId:callbackId
                                                className:@"CDVPurchasely"
                                               methodName:@"test"];
}

// A listener's stream must be CLOSED when it is replaced or removed, or its JavaScript
// closure stays in cordova.callbacks until the WebView reloads. NO_RESULT with
// keepCallback NO is cordova.js's documented way to free it without invoking the callbacks.
- (void)testReleaseCallbackStreamSendsATerminalNoResult {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    [plugin releaseCallbackStream:[self commandWithId:@"cb-1"]];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"cb-1");
    XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_NO_RESULT),
                          @"NO_RESULT frees the entry without invoking success or error");
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @NO,
                          @"keepCallback must be NO, or the entry is never deleted");
}

- (void)testReleaseCallbackStreamIgnoresNil {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    [plugin releaseCallbackStream:nil];

    XCTAssertEqual(delegate.results.count, (NSUInteger)0);
}

- (void)testRegisteringTwiceClosesTheStreamItReplaces {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    [plugin addWebRedemptionListener:[self commandWithId:@"first"]];
    [plugin addWebRedemptionListener:[self commandWithId:@"second"]];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1,
                   @"exactly the replaced listener is closed");
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"first");
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @NO);
    XCTAssertEqualObjects(plugin.webRedemptionCommand.callbackId, @"second",
                          @"the replacement is the live one");
}

- (void)testRemovingClosesTheStreamAndAcknowledgesTheCommand {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    [plugin addWebRedemptionListener:[self commandWithId:@"listener"]];
    [plugin removeWebRedemptionListener:[self commandWithId:@"remove"]];

    XCTAssertNil(plugin.webRedemptionCommand);
    XCTAssertEqual(delegate.results.count, (NSUInteger)2);
    // The listener's stream is closed...
    XCTAssertEqualObjects(delegate.callbackIds[0], @"listener");
    XCTAssertEqualObjects(delegate.results[0].status, @(CDVCommandStatus_NO_RESULT));
    // ...and the remove answers, so ITS OWN callbackId is freed too.
    XCTAssertEqualObjects(delegate.callbackIds[1], @"remove");
    XCTAssertEqualObjects(delegate.results[1].status, @(CDVCommandStatus_OK));
    XCTAssertEqualObjects(delegate.results[1].keepCallback, @NO);
}

- (void)testRemovingWithNoListenerStillAcknowledges {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;

    [plugin removeWebRedemptionListener:[self commandWithId:@"remove"]];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"remove");
    XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_OK));
}

#pragma mark - revokeDataProcessingConsent: the set handed to native

// Native replaces the stored set on every call, so a purpose lost on the way is a refusal
// that never reaches the backend. The Swift bridge's native adapter is the owning
// boundary, so the test captures the exact argument it sends.

- (CDVConsentRun *)runConsentWithCommandArguments:(NSArray *)arguments {
    Method method = class_getInstanceMethod([CDVPurchasely class], NSSelectorFromString(@"revokeConsentNative:"));
    IMP original = method_getImplementation(method);
    CDVConsentRun *run = [CDVConsentRun new];
    run.delegate = [CDVFakeCommandDelegate new];
    method_setImplementation(method, imp_implementationWithBlock(^(CDVPurchasely *plugin, NSSet *set) {
        run.nativeCalls += 1;
        run.purposes = set;
    }));
    @try {
        CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
        plugin.commandDelegate = run.delegate;
        CDVInvokedUrlCommand *command = [[CDVInvokedUrlCommand alloc] initWithArguments:arguments
                                                                             callbackId:@"consent"
                                                                              className:@"CDVPurchasely"
                                                                             methodName:@"revokeDataProcessingConsent"];
        [plugin revokeDataProcessingConsent:command];
    } @finally {
        method_setImplementation(method, original);
    }
    return run;
}

- (NSSet<PLYDataProcessingPurpose *> *)setHandedToNativeFor:(NSArray *)purposes {
    return [self runConsentWithCommandArguments:@[purposes]].purposes;
}

- (void)testConsentAllNonEssentialsBeforeRefundHandlingKeepsBoth {
    NSSet *expected = [NSSet setWithArray:@[[PLYDataProcessingPurpose allNonEssentials],
                                            [PLYDataProcessingPurpose refundHandling]]];

    NSArray *input = @[@"ALL_NON_ESSENTIALS", @"REFUND_HANDLING"];

    XCTAssertEqualObjects([self setHandedToNativeFor:input], expected);
}

- (void)testConsentRefundHandlingBeforeAllNonEssentialsKeepsBoth {
    NSSet *expected = [NSSet setWithArray:@[[PLYDataProcessingPurpose allNonEssentials],
                                            [PLYDataProcessingPurpose refundHandling]]];

    NSArray *input = @[@"REFUND_HANDLING", @"ALL_NON_ESSENTIALS"];

    XCTAssertEqualObjects([self setHandedToNativeFor:input], expected);
}

- (void)testConsentAllNonEssentialsKeepsIdentifiedAnalytics {
    NSSet *expected = [NSSet setWithArray:@[[PLYDataProcessingPurpose allNonEssentials],
                                            [PLYDataProcessingPurpose identifiedAnalytics]]];

    NSArray *input = @[@"ALL_NON_ESSENTIALS", @"IDENTIFIED_ANALYTICS"];

    XCTAssertEqualObjects([self setHandedToNativeFor:input], expected);
}

- (void)testConsentMixedArrayKeepsRecognizedPurpose {
    NSSet *expected = [NSSet setWithObject:[PLYDataProcessingPurpose analytics]];

    CDVConsentRun *run = [self runConsentWithCommandArguments:@[@[@"ANALYTICS", @42]]];
    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.purposes, expected);
}

- (void)testConsentRejectsNonArrayWithoutCallingNative {
    NSArray *invalidArguments = @[@[], @[[NSNull null]], @[@42]];
    for (NSArray *arguments in invalidArguments) {
        CDVConsentRun *run = [self runConsentWithCommandArguments:arguments];
        XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
        XCTAssertEqual(run.delegate.results.count, (NSUInteger)1);
        XCTAssertEqualObjects(run.delegate.callbackIds.firstObject, @"consent");
        XCTAssertEqualObjects(run.delegate.results.firstObject.status, @(CDVCommandStatus_ERROR));
        XCTAssertEqualObjects(run.delegate.results.firstObject.keepCallback, @NO);
        XCTAssertEqualObjects(run.delegate.results.firstObject.message,
                              @"purposes must be an array containing at least one recognized purpose");
    }
}

- (void)testConsentRejectsNonemptyInputWithoutRecognizedPurpose {
    NSArray *invalidInputs = @[@[@"UNKNOWN"], @[@42]];
    for (NSArray *input in invalidInputs) {
        CDVConsentRun *run = [self runConsentWithCommandArguments:@[input]];
        XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
        XCTAssertEqual(run.delegate.results.count, (NSUInteger)1);
        XCTAssertEqualObjects(run.delegate.callbackIds.firstObject, @"consent");
        XCTAssertEqualObjects(run.delegate.results.firstObject.status, @(CDVCommandStatus_ERROR));
        XCTAssertEqualObjects(run.delegate.results.firstObject.keepCallback, @NO);
        XCTAssertEqualObjects(run.delegate.results.firstObject.message,
                              @"purposes must be an array containing at least one recognized purpose");
    }
}

- (void)testConsentEmptyListReachesNativeToGrantEverythingBack {
    NSSet *empty = [NSSet set];

    CDVConsentRun *run = [self runConsentWithCommandArguments:@[@[]]];
    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.purposes, empty);
}

#pragma mark - emit

// The Swift bridge's native adapter is the owning boundary, so the test captures the exact
// values it sends. The bridge also owns the callback: one terminal result, or the JS closure
// stays in cordova.callbacks until the WebView reloads.

- (CDVInvokedUrlCommand *)commandWithId:(NSString *)callbackId arguments:(NSArray *)arguments {
    return [[CDVInvokedUrlCommand alloc] initWithArguments:arguments
                                                callbackId:callbackId
                                                 className:@"CDVPurchasely"
                                                methodName:@"test"];
}

- (CDVEmitRun *)emitWithArguments:(NSArray *)arguments {
    Method method = class_getInstanceMethod([CDVPurchasely class], NSSelectorFromString(@"emitNativeWithName:properties:"));
    IMP original = method_getImplementation(method);
    CDVEmitRun *run = [CDVEmitRun new];
    run.delegate = [CDVFakeCommandDelegate new];
    method_setImplementation(method, imp_implementationWithBlock(^(CDVPurchasely *plugin, NSString *name, NSDictionary *properties) {
        run.nativeCalls += 1;
        run.nameSeenByNative = name;
        run.propertiesSeenByNative = properties;
    }));
    @try {
        CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
        plugin.commandDelegate = run.delegate;
        [plugin emit:[self commandWithId:@"emit" arguments:arguments]];
    } @finally {
        method_setImplementation(method, original);
    }
    return run;
}

- (void)assertSingleTerminalSuccess:(CDVEmitRun *)run {
    CDVFakeCommandDelegate *delegate = run.delegate;
    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"emit");
    XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_OK));
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @NO,
                          @"keepCallback must be NO, or the JS callback is never freed");
}

- (void)testEmitHandsTheNameAndPropertiesToNativeAndAnswersOnce {
    NSDictionary *properties = @{@"level": @3, @"vip": @YES};
    NSArray *arguments = @[@"level_up", properties];

    CDVEmitRun *run = [self emitWithArguments:arguments];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.nameSeenByNative, @"level_up");
    XCTAssertEqualObjects(run.propertiesSeenByNative, properties);
    [self assertSingleTerminalSuccess:run];
}

- (void)testEmitWithoutPropertiesSendsAnEmptyDictionary {
    CDVEmitRun *run = [self emitWithArguments:@[@"opened"]];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.nameSeenByNative, @"opened");
    XCTAssertEqualObjects(run.propertiesSeenByNative, @{});
    [self assertSingleTerminalSuccess:run];
}

- (void)testEmitWithoutANameFailsAndMakesNoNativeCall {
    CDVEmitRun *run = [self emitWithArguments:@[]];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
    XCTAssertEqual(run.delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(run.delegate.results.firstObject.status, @(CDVCommandStatus_ERROR));
}

- (void)testEmitWithAnEmptyNameFailsAndMakesNoNativeCall {
    CDVEmitRun *run = [self emitWithArguments:@[@"", @{}]];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
    XCTAssertEqualObjects(run.delegate.results.firstObject.status, @(CDVCommandStatus_ERROR));
}

- (void)testAttributeReadsKeepScalarArrayAndDictionaryWireTypes {
    NSArray *values = @[@"string-value", @42, @4294967297LL, @YES, @[@1, @"two"], @{ @"nested": @YES }];
    Method userValueMethod = class_getInstanceMethod([CDVPurchasely class], NSSelectorFromString(@"userAttributeValueForKey:"));
    IMP originalUserValue = method_getImplementation(userValueMethod);
    Method builtInMethod = class_getInstanceMethod([CDVPurchasely class], NSSelectorFromString(@"builtInAttributeValueForKey:"));
    IMP originalBuiltIn = method_getImplementation(builtInMethod);
    @try {
        for (id value in values) {
            method_setImplementation(userValueMethod, imp_implementationWithBlock(^id(CDVPurchasely *plugin, NSString *key) {
                return value;
            }));
            CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
            CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
            plugin.commandDelegate = delegate;
            [plugin userAttribute:[self commandWithId:@"attribute-read" arguments:@[@"key"]]];
            XCTAssertEqual(delegate.results.count, (NSUInteger)1);
            XCTAssertEqualObjects(delegate.results.firstObject.status, @(CDVCommandStatus_OK));
            XCTAssertEqualObjects(delegate.results.firstObject.message, value);
        }

        method_setImplementation(builtInMethod, imp_implementationWithBlock(^id(CDVPurchasely *plugin, NSString *key) {
            return @YES;
        }));
        CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
        CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
        plugin.commandDelegate = delegate;
        [plugin getBuiltInAttribute:[self commandWithId:@"built-in-read" arguments:@[@"enabled"]]];
        XCTAssertEqual(delegate.results.count, (NSUInteger)1);
        XCTAssertEqualObjects(delegate.results.firstObject.message, @YES);
        XCTAssertTrue([delegate.results.firstObject.message isKindOfClass:[NSNumber class]]);
    } @finally {
        method_setImplementation(userValueMethod, originalUserValue);
        method_setImplementation(builtInMethod, originalBuiltIn);
    }
}

- (void)testFailedPresentationCallbackClearsTheBackTarget {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    plugin.currentPresentation = [CDVFakePresentation new];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    NSError *error = [NSError errorWithDomain:@"presentation" code:1
                                     userInfo:@{NSLocalizedDescriptionKey: @"display failed"}];

    // Exercise the same callback boundary registered with PLYPresentationBuilder. A
    // failed or empty presentation must replace the previous target before back() runs.
    [plugin presentationDidPresent:nil error:error callbackId:@"presentation"];

    XCTAssertNil(plugin.currentPresentation);
    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"presentation");
    XCTAssertEqualObjects(delegate.results.firstObject.message,
                          (@{ @"event": @"presented", @"error": @"display failed" }));
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @YES);
}

- (void)testFormListenerDeliversTheValuesUntilRemoved {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    [plugin addFormListener:[self runtimeCommand:@"addFormListener" callbackId:@"form-stream" arguments:@[]]];

    NSDictionary *values = @{ @"email": @"a@b.co", @"newsletter": @YES, @"goals": @[@"run", @"swim"] };
    [plugin onFormSubmittedWithFormId:@"form_1" values:values presentation:nil];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"form-stream");
    XCTAssertEqualObjects(delegate.results.firstObject.message,
                          (@{ @"formId": @"form_1", @"values": values, @"presentation": [NSNull null] }));
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @YES);

    [plugin removeFormListener:[self runtimeCommand:@"removeFormListener" callbackId:@"remove" arguments:@[]]];
    NSUInteger sent = delegate.results.count;
    [plugin onFormSubmittedWithFormId:@"form_1" values:values presentation:nil];
    XCTAssertEqual(delegate.results.count, sent);
}

// The SDK holds the form delegate strongly, so a plugin that it still holds stays alive.
- (void)testResetAndDisposeReleaseTheFormDelegate {
    for (NSString *teardown in @[@"onReset", @"dispose"]) {
        __weak CDVPurchasely *released;
        @autoreleasepool {
            CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
            plugin.commandDelegate = [CDVFakeCommandDelegate new];
            released = plugin;
            [plugin addFormListener:[self runtimeCommand:@"addFormListener" callbackId:@"form-stream" arguments:@[]]];
            if ([teardown isEqualToString:@"onReset"]) { [plugin onReset]; } else { [plugin dispose]; }
        }
        XCTAssertNil(released, @"%@", teardown);
    }
}

- (void)testUserAttributeListenerPreservesLegacyIntWidth {
    CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    plugin.commandDelegate = delegate;
    [plugin addUserAttributeListener:[self runtimeCommand:@"addUserAttributeListener"
                                                callbackId:@"attribute-stream"
                                                 arguments:@[]]];

    [plugin onUserAttributeSetWithKey:@"count"
                                 type:PLYUserAttributeTypeInt
                                value:@4294967297LL
                               source:PLYUserAttributeSourceClient];

    XCTAssertEqual(delegate.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(delegate.callbackIds.firstObject, @"attribute-stream");
    XCTAssertEqualObjects(delegate.results.firstObject.message[@"value"], @1);
    XCTAssertEqualObjects(delegate.results.firstObject.keepCallback, @YES);
}

@end

#pragma mark - signPromotionalOfferWithToken

// `+signPromotionalOfferWithStoreProductId:storeOfferId:purchaseContextToken:success:failure:`
// is a class method on the SDK, so the test swaps its implementation for a stub that records
// the token it receives and then answers with `signature` or `error`, and restores it.

typedef void (^CDVSignSuccess)(PLYOfferSignature *, NSUUID *);
typedef void (^CDVSignFailure)(NSError *);

/// What the stub saw, and what the bridge answered.
@interface CDVSignRun : NSObject
@property (nonatomic, assign) NSUInteger nativeCalls;
@property (nonatomic, strong) NSUUID *tokenSeenByNative;
@property (nonatomic, strong) NSArray<CDVPluginResult *> *results;
@end
@implementation CDVSignRun
@end

@interface CDVPurchaselyLifecycleTests (Signing)
@end

@implementation CDVPurchaselyLifecycleTests (Signing)

- (PLYOfferSignature *)offerSignature {
    // The class has no public initializer; the bridge only reads these six properties.
    PLYOfferSignature *signature = [PLYOfferSignature alloc];
    [signature setValue:@"monthly" forKey:@"planVendorId"];
    [signature setValue:@"offer-1" forKey:@"identifier"];
    [signature setValue:@"c2lnbmF0dXJl" forKey:@"signature"];
    [signature setValue:@"KEY1" forKey:@"keyIdentifier"];
    [signature setValue:[[NSUUID alloc] initWithUUIDString:@"3F2504E0-4F89-11D3-9A0C-0305E82C3301"] forKey:@"nonce"];
    [signature setValue:@(1700000000.0) forKey:@"timestamp"];
    return signature;
}

- (CDVSignRun *)signWithArguments:(NSArray *)arguments
                      nativeToken:(NSUUID *)nativeToken
                      nativeError:(NSError *)nativeError {
    SEL selector = @selector(signPromotionalOfferWithStoreProductId:storeOfferId:purchaseContextToken:success:failure:);
    Method method = class_getClassMethod([Purchasely class], selector);
    IMP original = method_getImplementation(method);
    CDVSignRun *run = [CDVSignRun new];
    PLYOfferSignature *signature = [self offerSignature];
    method_setImplementation(method, imp_implementationWithBlock(
        ^(id _self, NSString *product, NSString *offer, NSUUID *token, CDVSignSuccess success, CDVSignFailure failure) {
            run.nativeCalls += 1;
            run.tokenSeenByNative = token;
            if (nativeError) { failure(nativeError); } else { success(signature, nativeToken); }
        }));
    CDVFakeCommandDelegate *delegate = [CDVFakeCommandDelegate new];
    @try {
        CDVPurchasely *plugin = [self pluginBuiltTheCapacitorWay];
        plugin.commandDelegate = delegate;
        [plugin signPromotionalOfferWithToken:[self commandWithId:@"sign" arguments:arguments]];
        XCTNSPredicateExpectation *answered = [[XCTNSPredicateExpectation alloc]
            initWithPredicate:[NSPredicate predicateWithFormat:@"results.@count > 0" ] object:delegate];
        [self waitForExpectations:@[answered] timeout:5];
    } @finally {
        method_setImplementation(method, original);
    }
    run.results = [delegate.results copy];
    return run;
}

- (void)testSignWithTokenHandsTheParsedTokenToNativeAndReturnsItLowercase {
    NSUUID *returned = [[NSUUID alloc] initWithUUIDString:@"3F2504E0-4F89-11D3-9A0C-0305E82C3301"];
    NSArray *arguments = @[@"product", @"offer", @"3F2504E0-4F89-11D3-9A0C-0305E82C3301"];

    CDVSignRun *run = [self signWithArguments:arguments nativeToken:returned nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.tokenSeenByNative, returned);
    XCTAssertEqual(run.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_OK));
    NSDictionary *message = run.results.firstObject.message;
    XCTAssertEqualObjects(message[@"purchaseContextToken"], @"3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                          @"StoreKit 1 needs the lowercase form");
    XCTAssertEqualObjects(message[@"planVendorId"], @"monthly");
    XCTAssertEqualObjects(message[@"identifier"], @"offer-1");
    XCTAssertEqualObjects(message[@"signature"], @"c2lnbmF0dXJl");
    XCTAssertEqualObjects(message[@"keyIdentifier"], @"KEY1");
    XCTAssertEqualObjects(message[@"nonce"], @"3F2504E0-4F89-11D3-9A0C-0305E82C3301");
}

- (void)testSignWithANullTokenLetsNativeMakeOne {
    NSUUID *made = [NSUUID UUID];
    NSArray *arguments = @[@"product", @"offer", [NSNull null]];

    CDVSignRun *run = [self signWithArguments:arguments nativeToken:made nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertNil(run.tokenSeenByNative);
    XCTAssertEqualObjects(run.results.firstObject.message[@"purchaseContextToken"],
                          made.UUIDString.lowercaseString);
}

- (void)testSignWithAnAbsentTokenLetsNativeMakeOne {
    CDVSignRun *run = [self signWithArguments:@[@"product", @"offer"] nativeToken:[NSUUID UUID] nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertNil(run.tokenSeenByNative);
}

- (void)testSignWithAnEmptyTokenFailsAndMakesNoNativeCall {
    CDVSignRun *run = [self signWithArguments:@[@"product", @"offer", @""] nativeToken:[NSUUID UUID] nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)0, @"an empty token must not become a new token");
    XCTAssertEqual(run.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_ERROR));
}

- (void)testSignWithAMalformedTokenFailsAndMakesNoNativeCall {
    CDVSignRun *run = [self signWithArguments:@[@"product", @"offer", @"not-a-uuid"] nativeToken:[NSUUID UUID] nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
    XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_ERROR));
}

- (void)testMalformedTokenIsRejectedBeforeMissingProductArguments {
    CDVSignRun *run = [self signWithArguments:@[[NSNull null], @42, @"not-a-uuid"]
                                   nativeToken:[NSUUID UUID]
                                   nativeError:nil];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
    XCTAssertEqual(run.results.count, (NSUInteger)1);
    XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_ERROR));
    XCTAssertEqualObjects(run.results.firstObject.message, @"purchaseContextToken must be a UUID string or null");
}

- (void)testMissingProductOrOfferReturnsOneTerminalError {
    NSArray<NSArray *> *invalidArguments = @[
        @[[NSNull null], @"offer", [NSNull null]],
        @[@"product", @42, [NSNull null]]
    ];
    for (NSArray *arguments in invalidArguments) {
        CDVSignRun *run = [self signWithArguments:arguments nativeToken:[NSUUID UUID] nativeError:nil];
        XCTAssertEqual(run.nativeCalls, (NSUInteger)0);
        XCTAssertEqual(run.results.count, (NSUInteger)1);
        XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_ERROR));
        XCTAssertEqualObjects(run.results.firstObject.message, @"storeProductId and storeOfferId are required");
    }
}

- (void)testSignWithATokenForwardsANativeError {
    NSError *error = [NSError errorWithDomain:@"purchasely" code:7
                                     userInfo:@{NSLocalizedDescriptionKey: @"signature failed"}];
    NSArray *arguments = @[@"product", @"offer", @"3f2504e0-4f89-11d3-9a0c-0305e82c3301"];

    CDVSignRun *run = [self signWithArguments:arguments nativeToken:[NSUUID UUID] nativeError:error];

    XCTAssertEqual(run.nativeCalls, (NSUInteger)1);
    XCTAssertEqualObjects(run.results.firstObject.status, @(CDVCommandStatus_ERROR));
    XCTAssertEqualObjects(run.results.firstObject.message, @"signature failed");
}

// 6.3.0 user subscription status body: three keys always present, NSNull for a status call.
- (void)testUserSubscriptionStatusBody {
    NSDictionary *purchased = [CDVPurchasely userSubscriptionStatusBodyWithIsActive:YES
                                                                             reason:PLYUserSubscriptionStatusReasonPurchased
                                                                       subscription:@{ @"plan": @{ @"vendorId": @"monthly" } }];
    XCTAssertEqual(purchased.count, (NSUInteger)3);
    XCTAssertEqualObjects(purchased[@"isActive"], @YES);
    XCTAssertEqualObjects(purchased[@"reason"], @"PURCHASED");
    XCTAssertEqualObjects(purchased[@"subscription"][@"plan"][@"vendorId"], @"monthly");

    NSDictionary *status = [CDVPurchasely userSubscriptionStatusBodyWithIsActive:NO
                                                                          reason:PLYUserSubscriptionStatusReasonNone
                                                                    subscription:nil];
    XCTAssertEqualObjects(status[@"reason"], [NSNull null]);
    XCTAssertEqualObjects(status[@"subscription"], [NSNull null]);

    XCTAssertEqualObjects([CDVPurchasely userSubscriptionStatusBodyWithIsActive:YES reason:PLYUserSubscriptionStatusReasonWebRedeemed subscription:nil][@"reason"], @"WEB_REDEEMED");
    XCTAssertEqualObjects([CDVPurchasely userSubscriptionStatusBodyWithIsActive:NO reason:PLYUserSubscriptionStatusReasonExpired subscription:nil][@"reason"], @"EXPIRED");
    XCTAssertEqualObjects([CDVPurchasely userSubscriptionStatusBodyWithIsActive:YES reason:PLYUserSubscriptionStatusReasonRestored subscription:nil][@"reason"], @"RESTORED");
}

#pragma mark - Interceptor parameters

- (void)testCloseInterceptorParametersSayButtonWithoutNativeParameters {
    // The native SDK gives no parameters for close and closeAll.
    for (NSNumber *action in @[ @(PLYPresentationActionClose), @(PLYPresentationActionCloseAll) ]) {
        NSDictionary *body = [CDVPurchasely interceptorParametersForAction:action.integerValue parameters:nil];
        XCTAssertEqualObjects(body, (@{ @"closeReason": @"button" }), @"parameters sent to JS: %@", body);
    }
}

- (void)testInterceptorParametersStayAbsentForOtherActionsWithoutNativeParameters {
    XCTAssertNil([CDVPurchasely interceptorParametersForAction:PLYPresentationActionLogin parameters:nil]);
}

- (void)testOpenPresentationInterceptorParametersGivePresentationIdNextToPresentation {
    PLYPresentationActionParameters *parameters = [PLYPresentationActionParameters new];
    parameters.presentation = @"screen-1";
    NSDictionary *body = [CDVPurchasely interceptorParametersForAction:PLYPresentationActionOpenPresentation
                                                            parameters:parameters];
    XCTAssertEqualObjects(body[@"presentation"], @"screen-1", @"parameters sent to JS: %@", body);
    XCTAssertEqualObjects(body[@"presentationId"], @"screen-1", @"parameters sent to JS: %@", body);
}

@end
