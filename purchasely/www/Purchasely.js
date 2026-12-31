var exec = require('cordova/exec');

var defaultError = (e) => { console.log(e); }

// Normalize a presentation transition. Accepts, for source compatibility:
//   - a display-mode string ('fullScreen'|'modal'|'drawer'|'popin'|'push'|'inlinePaywall')
//   - a legacy boolean (true -> fullScreen, false -> modal)
//   - a full transition object { type, dismissible?, width?, height?, backgroundColor? }
//     where width/height are { type: 'pixel'|'percentage', value: Number } (width is
//     popin-only, height drives drawer+popin) and backgroundColor is a hex string.
// CDV-W-12: when no displayMode is given, sends undefined (not a forced fullScreen
// default) so both natives' nil/null handling honors the backend-configured transition
// for that placement/screen, as documented in their own displayModeFromTransition /
// transitionFromMap helpers.
function normalizeTransition(mode) {
    if (mode === true) return { type: 'fullScreen' };
    if (mode === false) return { type: 'modal' };
    if (typeof mode === 'string') return { type: mode };
    if (mode && typeof mode === 'object' && mode.type) return mode;
    return undefined;
}

// Wire a present* command's callback stream -- used identically for the direct present*
// actions and for the preload() -> display() re-display path (native `presentPresentation`),
// so both surface the same lifecycle regardless of how display() was reached. Purchasely 6.0
// emits presentation lifecycle events during display: the native side sends keep-alive
// envelopes { event: 'presented', presentation } and { event: 'closeRequested' }, then the
// dismiss OUTCOME (which has no `event` key) as the final, non-kept callback.
// `callbacks` may carry onPresented(presentation, error) and onCloseRequested(). The
// 'presented' envelope's presentation is screenId-normalized like everywhere else (preload(),
// outcome.presentation) -- never the raw native payload.
function presentationDispatcher(success, callbacks) {
    callbacks = callbacks || {};
    return function (payload) {
        if (payload && payload.event === 'presented') {
            if (callbacks.onPresented) callbacks.onPresented(normalizePresentation(payload.presentation), payload.error || null);
            return;
        }
        if (payload && payload.event === 'closeRequested') {
            if (callbacks.onCloseRequested) callbacks.onCloseRequested();
            return;
        }
        if (success) success(payload);
    };
}

// Purchasely 6.0: `start` now takes a single options object instead of a
// positional argument list. Existing positional calls are no longer supported
// (see MIGRATION-v6.md).
//
// options:
//   apiKey          (string, required)
//   appUserId       (string, optional)
//   logLevel        (int, optional — see Purchasely.LogLevel)
//   runningMode     (string, optional — see Purchasely.RunningMode; defaults to observer)
//   stores          (string[], optional — see Purchasely.Store)
//   storeKit1       (bool, optional — iOS; true forces StoreKit 1)
//   storekitVersion (string, optional — iOS; see Purchasely.StorekitVersion)
//   allowDeeplink   (bool, optional)
//   allowCampaigns  (bool, optional)
//   deeplink        (string, optional — cold-start deeplink URL)
//
// Purchasely 6.1.0 adds four options:
//   anonymousUserId         (string, optional — a canonical UUID string; a bad value is
//                            logged and skipped, start() still succeeds)
//   anonymousUserIdOverride (bool, optional — false; true SPLITS the user history)
//   proxy                   (string|null, optional — Android+iOS. THREE STATES:
//                              'https://…'  routes the API host
//                              null         CLEARS it, back to api.purchasely.io
//                              key absent   leaves the current setting untouched
//                            A clear is a supported native operation, not an error.)
//   appHandlesRedemptionAlert (bool, optional — false keeps the SDK popin, true hands the
//                            result screen to the app. See addWebRedemptionListener.)
//
// README.md "What is new in 6.1.0" is the reference for all four.
exports.start = function (options, success, error) {
    var opts = options || {};
    var cordovaSdkVersion = cordova.define.moduleMap['cordova/plugin_list'].exports['metadata']['cordova-plugin-purchasely']
    if(!cordovaSdkVersion) {
        cordovaSdkVersion = "6.4.1";
    }
    opts.sdkVersion = cordovaSdkVersion;
    exec(success, error, 'Purchasely', 'start', [opts]);
};

// Purchasely 6.0: fluent alias of exports.start(options, ...) (parity with the
// RN/Flutter Purchasely.builder(apiKey)). Accumulates options via the chain
// below, then delegates to the very same exports.start -- no new native action.
// .start(success, error) supports both idioms: pass callbacks for the Cordova
// (success, error) style, or omit them for a Promise resolving the
// isConfigured boolean (rejecting on native failure).
function PLYStartBuilder(apiKey) {
    this._options = { apiKey: apiKey };
}

PLYStartBuilder.prototype.appUserId = function (value) { this._options.appUserId = value; return this; };
PLYStartBuilder.prototype.runningMode = function (value) { this._options.runningMode = value; return this; };
PLYStartBuilder.prototype.logLevel = function (value) { this._options.logLevel = value; return this; };
PLYStartBuilder.prototype.allowDeeplink = function (value) { this._options.allowDeeplink = value; return this; };
PLYStartBuilder.prototype.allowCampaigns = function (value) { this._options.allowCampaigns = value; return this; };
PLYStartBuilder.prototype.stores = function (value) { this._options.stores = value; return this; };
PLYStartBuilder.prototype.storekitVersion = function (value) { this._options.storekitVersion = value; return this; };
PLYStartBuilder.prototype.storeKit1 = function (value) { this._options.storeKit1 = value; return this; };
PLYStartBuilder.prototype.deeplink = function (value) { this._options.deeplink = value; return this; };

// Purchasely 6.1.0. `id` must be a canonical UUID string; `override` defaults to false.
// See the exports.start option block for the full contract.
PLYStartBuilder.prototype.anonymousUserId = function (id, override) {
    this._options.anonymousUserId = id;
    this._options.anonymousUserIdOverride = override === undefined ? false : override;
    return this;
};

// Purchasely 6.1.0. Pass an https base URL to route the API host, or null to CLEAR a
// proxy and return to api.purchasely.io. Both differ from never calling the modifier,
// which leaves the current setting untouched. See the exports.start option block.
//
// An argument is required. `proxy()` with none is refused, because the no-argument native
// modifiers disagree across platforms: iOS `proxy()` routes through Purchasely's own
// proxy at svc.purchasely.io, while Android `proxy()` clears. A Cordova shorthand would
// therefore mean two different things on the two platforms.
//
// `undefined` is never stored: JSON.stringify drops an undefined-valued key, which would
// make an explicit clear indistinguishable from an absent option on both natives.
PLYStartBuilder.prototype.proxy = function (api) {
    // An explicit `undefined` is treated exactly like no argument at all, and NOT as null.
    // The two public entry points have to agree on the same input: JSON.stringify drops an
    // undefined-valued key, so `start({ proxy: undefined })` reaches native as Absent.
    // Mapping it to null here would make `builder(k).proxy(config.proxy)` CLEAR the proxy
    // whenever config.proxy has not loaded yet, which is the opposite of leaving it alone.
    if (arguments.length === 0 || api === undefined) {
        defaultError('[Purchasely] proxy() requires an argument: an https base URL, or ' +
            'null to clear the proxy. The proxy option is not applied.');
        return this;
    }
    this._options.proxy = api;
    return this;
};

// Purchasely 6.1.0. false (the default) keeps the SDK's own redemption popin.
PLYStartBuilder.prototype.appHandlesRedemptionAlert = function (handles) {
    this._options.appHandlesRedemptionAlert = handles;
    return this;
};

// Purchasely 6.1.0: the PRIMARY way to receive Web2App redemption outcomes.
//
//   Purchasely.builder(apiKey).webRedemptionListener(onRedemption, true).start()
//
// The callback never crosses the bridge: each native registers ITSELF as the delegate at
// start() and forwards outcomes as a Cordova callback stream, so this is a JS concern only.
//
// STORED HERE, SUBSCRIBED IN start(), just before the native call. Do not move it back:
// subscribing at chain time leaks a live callback from a builder that is never started. A
// redemption can only settle once the SDK runs, so subscribing here still covers one that
// settles DURING start(), which is the case the feature exists for.
//
// 2nd argument = appHandlesRedemptionAlert; omitting it keeps the native default. Callback
// first, matching iOS -- the natives disagree on order (Android takes the flag first).
PLYStartBuilder.prototype.webRedemptionListener = function (callback, appHandlesRedemptionAlert) {
    // Kept off _options on purpose: that object is the exec payload, and a callback has no
    // business being serialized into it.
    this._webRedemptionCallback = callback;
    if (appHandlesRedemptionAlert !== undefined) {
        this._options.appHandlesRedemptionAlert = appHandlesRedemptionAlert;
    }
    return this;
};

PLYStartBuilder.prototype.start = function (success, error) {
    // Subscribe immediately before the native start call, never earlier. See
    // webRedemptionListener above for why this is deferred to here.
    if (this._webRedemptionCallback) {
        exports.addWebRedemptionListener(this._webRedemptionCallback);
    }
    if (success) {
        exports.start(this._options, success, error);
        return undefined;
    }
    var options = this._options;
    return new Promise(function (resolve, reject) {
        exports.start(options, resolve, function (nativeError) {
            reject(normalizeError(nativeError));
        });
    });
};

exports.builder = function (apiKey) {
    return new PLYStartBuilder(apiKey);
};

// REC-18 / PAR-18: addEventListener is the canonical name (matches RN's naming).
// addEventsListener (plural "Events", the original Cordova-only spelling) is kept as a
// deprecated alias.
exports.addEventListener = function (success, error) {
    exec(success, error, 'Purchasely', 'addEventsListener', []);
};

// @deprecated use addEventListener instead.
exports.addEventsListener = function (success, error) {
    exec(success, error, 'Purchasely', 'addEventsListener', []);
};

// Purchasely 6.1.0: the outcome of a Web2App redemption ({scheme}://ply/redeem/{token}).
//
// SECONDARY PATH, for replacing the listener while the SDK already runs. Prefer
// builder(apiKey).webRedemptionListener(cb). Both share ONE native slot: last caller wins.
//
// success receives { isSuccess, context, replay, errorCode, errorMessage }:
//   isSuccess     Bool.
//   context       { subscription } or null, and `subscription` is separately nullable.
//                 Same shape as userSubscriptions(), so purchaseToken, nextRenewalDate and
//                 cancelledDate may be absent -- Android sends an explicit null, iOS omits
//                 the key. A truthiness check covers both; `!== undefined` does not.
//   replay        Bool. The SERVER says the token was redeemed before. False on failure.
//   errorCode     'EXPIRED_REDEMPTION_TOKEN' | 'INVALID_REDEMPTION_TOKEN' | null.
//   errorMessage  Human-readable, English, or null. Never contains the token.
//
// Called on the main thread, exactly once per settled redemption.
//
// PRIVACY, BOTH PLATFORMS: errorMessage for an expired link can carry a MASKED EMAIL
// ADDRESS. Show it to the user; never log it or send it to analytics or a crash reporter.
// The rule is unconditional -- do NOT gate it on a platform check. The REDEMPTION_FAILED
// event drops the hint, so that channel is safe.
exports.addWebRedemptionListener = function (success, error) {
    exec(success, error, 'Purchasely', 'addWebRedemptionListener', []);
};

// Purchasely 6.1.0: stop receiving redemption outcomes. The native delegate stays
// registered (it is fixed at start()); clearing the callback makes it a no-op.
exports.removeWebRedemptionListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeWebRedemptionListener', []);
};

// Purchasely 6.3.0: the user subscription status. success receives, once with the current
// status when the SDK knows it, then at each change:
//   { isActive, reason, subscription }
//   isActive      Bool. The user has one or more active subscriptions (non-consumables excluded).
//   reason        'PURCHASED' | 'RESTORED' | 'EXPIRED' | 'WEB_REDEEMED', or null for the
//                 status call.
//   subscription  The subscription of the call, same object as userSubscriptions(), or null
//                 (only in a status call for a user with no subscription).
// A second call replaces the callback. Replaces purchasedSubscription().
exports.addUserSubscriptionStatusListener = function (success, error) {
    exec(success, error, 'Purchasely', 'addUserSubscriptionStatusListener', []);
};

// Purchasely 6.3.0: stop receiving the user subscription status.
exports.removeUserSubscriptionStatusListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeUserSubscriptionStatusListener', []);
};

// Purchasely 6.4.0: the forms of your screens. success receives, once for each valid submit
// (a quiz that the user validates is a form too):
//   { formId, values, presentation }
//   values        The answers, by field name. A text field gives a String. A selected option
//                 gives its value: a Bool when the value is true or false (a switch or a radio
//                 button), else a String. A question with several answers gives an Array of
//                 String. A field that is empty, hidden or has no selection has no key.
//   presentation  The screen that sent the form, or null.
// The next actions of the button (for example, close) do not wait for the callback.
// A second call replaces the callback.
exports.addFormListener = function (success, error) {
    exec(function (form) {
        success({
            formId: form.formId,
            values: form.values,
            presentation: normalizePresentation(form.presentation)
        });
    }, error, 'Purchasely', 'addFormListener', []);
};

// Purchasely 6.4.0: stop receiving the forms.
exports.removeFormListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeFormListener', []);
};

exports.addUserAttributeListener = function(success, error) {
    exec(success, error, 'Purchasely', 'addUserAttributeListener', []);
};

exports.removeUserAttributeListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeUserAttributeListener', []);
};

// REC-18 / PAR-18: canonical name, paired with addEventListener.
exports.removeEventListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeEventsListener', []);
};

// @deprecated use removeEventListener instead.
exports.removeEventsListener = function () {
    exec(() => {}, defaultError, 'Purchasely', 'removeEventsListener', []);
};

exports.getAnonymousUserId = function (success, error) {
    exec(success, error, 'Purchasely', 'getAnonymousUserId', []);
};

exports.userLogin = function (userId, success) {
    exec(success, defaultError, 'Purchasely', 'userLogin', [userId]);
};

// PAR-30: clearUserAttributes controls whether logout also clears locally cached user
// attributes (native default true on both platforms).
exports.userLogout = function (clearUserAttributes) {
    var clear = clearUserAttributes === undefined ? true : clearUserAttributes;
    exec(() => {}, defaultError, 'Purchasely', 'userLogout', [clear]);
};

exports.setLogLevel = function (logLevel) {
    exec(() => {}, defaultError, 'Purchasely', 'setLogLevel', [logLevel]);
};

exports.setAttribute = function (attribute, value) {
    exec(() => {}, defaultError, 'Purchasely', 'setAttribute', [attribute, value]);
};

// Purchasely 6.0: allow (or defer) the SDK from opening deeplinks.
exports.allowDeeplink = function (allow) {
    exec(() => {}, defaultError, 'Purchasely', 'allowDeeplink', [allow]);
};

// Purchasely 6.0: allow (or defer) the SDK from displaying campaign deeplinks.
exports.allowCampaigns = function (allow) {
    exec(() => {}, defaultError, 'Purchasely', 'allowCampaigns', [allow]);
};

// Called natively for the screens the SDK opens (campaign, deeplink, Promoted In-App Purchase),
// and by display() when the request has no onDismissed (parity with Flutter and React Native).
var defaultDismissHandler = null;

exports.setDefaultPresentationDismissHandler = function (success, error) {
    defaultDismissHandler = success;
    exec(success, error, 'Purchasely', 'setDefaultPresentationDismissHandler', []);
};

// Purchasely 6.0: stop receiving default presentation dismiss outcomes.
exports.removeDefaultPresentationDismissHandler = function () {
    defaultDismissHandler = null;
    exec(() => {}, defaultError, 'Purchasely', 'removeDefaultPresentationDismissHandler', []);
};

// Purchasely 6.0: synchronize now reports completion. success receives true on
// success; error is invoked on failure (previously fire-and-forget).
exports.synchronize = function (success, error) {
    exec(success || (() => {}), error || defaultError, 'Purchasely', 'synchronize', []);
};

// Purchasely 6.0: the v5 presentation surface (fetchPresentation*, present-
// Presentation*, presentPresentation, backPresentation) is REMOVED, not
// deprecated -- replaced by the v6 builder below (parity with the React
// Native/Flutter SDKs; see MIGRATION-v6.md). It re-wraps the very same native
// exec actions used by v5 (fetchPresentation, presentPresentation,
// presentPresentationWithIdentifier/ForPlacement/ForDefault, backPresentation,
// closeAllScreens): no new native action is introduced.
//
//   Purchasely.presentation.placement(id) | .screen(id) | .defaultSource()  // alias: .default()
//     .contentId(id)
//     .backgroundColor(hex)
//     .onLoaded(cb) / .onPresented(cb) / .onCloseRequested(cb) / .onDismissed(cb)
//     .build()
//       .preload()             -> Promise<loadedPresentation>      (screenId is authoritative;
//                                  the resolved object also exposes display()/close()/back())
//       .display(transition?)  -> Promise<outcome>                 ({ presentation, purchaseResult, plan, closeReason, error })
//       .close()               -> closeAllScreens()
//       .back()                -> navigate back within the displayed presentation
//
// screenId is authoritative: normalizePresentation always resolves it (tolerating
// a raw `id` fallback) and only exposes the documented presentation fields. Any
// native re-display handle (Android's synthetic fetchId; iOS's internal `id`,
// which already equals screenId there) never leaves the private `_raw` field
// kept on the request -- it is not part of the presentation object handed back
// to callers.
//
// Modifier parity note: .backgroundColor(hex) is the ONLY presentation-style
// modifier the Cordova native layer actually supports -- it is wired to
// presentPresentation's native backgroundColor argument (preload -> display
// re-display path) and merged into the transition object for the direct present*
// paths (iOS reads transition.backgroundColor). It sets the loading/background
// color and takes effect on iOS; on Android it only applies through drawer/popin
// transitions (native limitation). The RN/Flutter builder's progressColor,
// displayCloseButton and displayBackButton are intentionally NOT exposed here: no
// Cordova native present action accepts them.

function normalizeError(error) {
    if (error === undefined || error === null) return null;
    if (typeof error === 'object' && error.message) return error;
    return { message: String(error) };
}

function normalizePresentation(raw) {
    if (!raw || typeof raw !== 'object') return null;
    var screenId = raw.screenId != null ? raw.screenId : raw.id;
    if (screenId == null) return null;
    return {
        screenId: screenId,
        placementId: raw.placementId != null ? raw.placementId : null,
        contentId: raw.contentId != null ? raw.contentId : null,
        audienceId: raw.audienceId != null ? raw.audienceId : null,
        abTestId: raw.abTestId != null ? raw.abTestId : null,
        abTestVariantId: raw.abTestVariantId != null ? raw.abTestVariantId : null,
        campaignId: raw.campaignId != null ? raw.campaignId : null,
        flowId: raw.flowId != null ? raw.flowId : null,
        language: raw.language != null ? raw.language : null,
        type: raw.type != null ? raw.type : null,
        plans: raw.plans != null ? raw.plans : null,
        metadata: raw.metadata != null ? raw.metadata : null,
        height: raw.height != null ? raw.height : null
    };
}

function normalizeOutcome(raw) {
    raw = raw || {};
    return {
        presentation: normalizePresentation(raw.presentation),
        purchaseResult: raw.purchaseResult != null ? raw.purchaseResult : null,
        plan: raw.plan != null ? raw.plan : null,
        closeReason: raw.closeReason != null ? raw.closeReason : null,
        error: raw.error != null ? raw.error : null
    };
}

// A single presentation request: preload it (fetch without display), display it
// (resolves at dismiss with a 5-field outcome), close it, or navigate back. Calling
// `display()` after `preload()` re-displays the exact presentation that was fetched
// (via the native presentPresentation action, carrying its private re-display
// handle); `display()` alone (no prior preload) fetches and displays directly
// through the present* action matching this request's source.
function PLYPresentationRequest(config) {
    this._config = config; // { placementId?, screenId?, contentId?, callbacks }
    this._raw = null; // private: native fetch payload (carries the re-display handle)
}

// The native handle of each presentation preload() resolved. Kept out of the object the
// app sees (see the screenId note above); exposed() and clientPresentation*() read it.
var nativeHandles = new WeakMap();

PLYPresentationRequest.prototype.preload = function () {
    var self = this;
    var callbacks = this._config.callbacks;
    return new Promise(function (resolve, reject) {
        exec(function (raw) {
            self._raw = raw;
            var presentation = normalizePresentation(raw);
            // Purchasely 6.0: onLoaded fires once the presentation has loaded
            // (parity with RN/Flutter's onLoaded, which only fires on a
            // successful load -- a failed preload() rejects below instead).
            if (callbacks.onLoaded) callbacks.onLoaded(presentation, null);
            // Resolve a "loaded presentation": the screenId-normalized data plus
            // display()/close()/back() delegating to this request (parity with RN's
            // PLYLoadedPresentation and the native preload()->display() flow).
            var loaded = Object.assign({}, presentation, {
                display: function (transition) { return self.display(transition); },
                close: function () { return self.close(); },
                back: function () { return self.back(); }
            });
            nativeHandles.set(loaded, raw);
            resolve(loaded);
        }, function (error) {
            reject(normalizeError(error));
        }, 'Purchasely', 'fetchPresentation', [
            self._config.placementId || null,
            self._config.screenId || null,
            self._config.contentId || null
        ]);
    });
};

PLYPresentationRequest.prototype.display = function (transition) {
    var self = this;
    var callbacks = this._config.callbacks;
    var normalizedTransition = normalizeTransition(transition);
    // .backgroundColor() sugar: merge into the transition object so the direct
    // present* paths (iOS reads transition.backgroundColor) pick it up. The
    // transition's own backgroundColor, if any, still wins. Keeping no `type`
    // when none was given preserves CDV-W-12 (backend default honored).
    if (self._config.backgroundColor != null) {
        normalizedTransition = Object.assign({ backgroundColor: self._config.backgroundColor }, normalizedTransition || {});
    }
    var backgroundColor = self._config.backgroundColor != null ? self._config.backgroundColor : null;

    return new Promise(function (resolve) {
        function settle(rawOutcome) {
            var outcome = normalizeOutcome(rawOutcome);
            // First, so that a handler of the app that throws cannot keep the promise pending.
            resolve(outcome);
            if (callbacks.onDismissed) callbacks.onDismissed(outcome);
            // The raw outcome: the shape this handler already gets from the native side.
            else if (defaultDismissHandler) defaultDismissHandler(rawOutcome);
        }
        var dispatch = presentationDispatcher(settle, {
            onPresented: callbacks.onPresented,
            onCloseRequested: callbacks.onCloseRequested
        });
        function onNativeError(error) {
            var normalized = normalizeError(error);
            settle({ error: normalized ? normalized.message : 'Unable to display presentation' });
        }

        if (self._raw) {
            // Re-display the presentation preloaded by preload() -- same native
            // 'presentPresentation' action v5 used, carrying its private handle.
            exec(dispatch, onNativeError, 'Purchasely', 'presentPresentation', [self._raw, normalizedTransition, backgroundColor]);
        } else if (self._config.screenId) {
            exec(dispatch, onNativeError, 'Purchasely', 'presentPresentationWithIdentifier',
                [self._config.screenId, self._config.contentId || null, normalizedTransition]);
        } else if (self._config.placementId) {
            exec(dispatch, onNativeError, 'Purchasely', 'presentPresentationForPlacement',
                [self._config.placementId, self._config.contentId || null, normalizedTransition]);
        } else {
            exec(dispatch, onNativeError, 'Purchasely', 'presentPresentationForDefault',
                [self._config.contentId || null, normalizedTransition]);
        }
    });
};

// Purchasely 6.0: dismisses via the same native action as the top-level
// Purchasely.closeAllScreens() / closePresentation() (current bridge semantics:
// closes every displayed screen, not just this request's).
PLYPresentationRequest.prototype.close = function () {
    exports.closeAllScreens();
};

// Purchasely 6.0: navigate back within the displayed presentation (was the
// standalone Purchasely.backPresentation(), now request-scoped).
PLYPresentationRequest.prototype.back = function () {
    exec(() => {}, defaultError, 'Purchasely', 'backPresentation', []);
};

function presentationHandleCall(action, presentation, success, error) {
    // A presentation that preload() did not return has no handle: the native side answers ARG_INVALID.
    exec(success || (() => {}), error || defaultError, 'Purchasely', action, [nativeHandles.get(presentation) || null]);
}

// Purchasely 6.3.0: tells Purchasely the app reached the moment it would have shown this
// presentation. Sends EXPERIMENT_EXPOSED for the experiment it serves, at each call, and
// nothing when it serves none. Call it for a presentation of type PresentationType.deactivated
// (a campaign NONE arm) that the app handles itself without calling display(). The native SDKs
// ignore it for any other type. `presentation` is the object preload() resolved; any other
// value fails with ARG_INVALID.
exports.exposed = function (presentation, success, error) {
    presentationHandleCall('exposed', presentation, success, error);
};

// Purchasely 6.3.0: the app displays its own screen for a presentation of type
// PresentationType.client. Report it with clientPresentationDisplayed() when the screen
// appears and clientPresentationClosed() when it goes away. `presentation` is the object
// preload() resolved; any other value fails with ARG_INVALID.
exports.clientPresentationDisplayed = function (presentation, success, error) {
    presentationHandleCall('clientPresentationDisplayed', presentation, success, error);
};

exports.clientPresentationClosed = function (presentation, success, error) {
    presentationHandleCall('clientPresentationClosed', presentation, success, error);
};

function PLYPresentationBuilder(config) {
    this._config = config; // { placementId?, screenId?, contentId?, callbacks }
}

PLYPresentationBuilder.prototype.contentId = function (id) {
    this._config.contentId = id;
    return this;
};

// Loading/background color (hex). See the modifier parity note above: this is the
// only style modifier the Cordova native layer supports; progressColor /
// displayCloseButton / displayBackButton are intentionally not exposed.
PLYPresentationBuilder.prototype.backgroundColor = function (hex) {
    this._config.backgroundColor = hex;
    return this;
};

// Purchasely 6.0: fires (presentation, error) once preload() loads the
// presentation. Only fires on a successful load; preload() still rejects on
// failure (parity with RN/Flutter's onLoaded).
PLYPresentationBuilder.prototype.onLoaded = function (handler) {
    this._config.callbacks.onLoaded = handler;
    return this;
};

PLYPresentationBuilder.prototype.onPresented = function (handler) {
    this._config.callbacks.onPresented = handler;
    return this;
};

PLYPresentationBuilder.prototype.onCloseRequested = function (handler) {
    this._config.callbacks.onCloseRequested = handler;
    return this;
};

PLYPresentationBuilder.prototype.onDismissed = function (handler) {
    this._config.callbacks.onDismissed = handler;
    return this;
};

PLYPresentationBuilder.prototype.build = function () {
    return new PLYPresentationRequest(this._config);
};

// Purchasely 6.0: the v6 presentation builder (parity with the React Native /
// Flutter Purchasely.presentation). Pick exactly one source, chain
// .contentId() / .onPresented() / .onCloseRequested() / .onDismissed(), then
// .build().
exports.presentation = {
    placement: function (placementId) {
        return new PLYPresentationBuilder({ placementId: placementId, callbacks: {} });
    },
    screen: function (screenId) {
        return new PLYPresentationBuilder({ screenId: screenId, callbacks: {} });
    },
    defaultSource: function () {
        return new PLYPresentationBuilder({ callbacks: {} });
    },
    // Alias of defaultSource(), kept for parity with the iOS native API name.
    default: function () {
        return exports.presentation.defaultSource();
    }
};

exports.purchaseWithPlanVendorId = function (planId, offerId, contentId, success, error) {
    exec( success, error, 'Purchasely', 'purchaseWithPlanVendorId', [planId, offerId, contentId]);
};

exports.restoreAllProducts = function (success, error) {
    exec(success, error, 'Purchasely', 'restoreAllProducts', []);
};

exports.silentRestoreAllProducts = function (success, error) {
    exec(success, error, 'Purchasely', 'silentRestoreAllProducts', []);
};

var purchasedSubscriptionWarned = false;

/**
 * @deprecated Since 6.3.0, use addUserSubscriptionStatusListener(). It reports the status and
 * the reason, not only a purchase or a restore.
 */
exports.purchasedSubscription = function (success, error) {
    if (!purchasedSubscriptionWarned) {
        purchasedSubscriptionWarned = true;
        console.warn('Purchasely.purchasedSubscription() is deprecated since 6.3.0, use addUserSubscriptionStatusListener().');
    }
    exec(success, error, 'Purchasely', 'purchasedSubscription', []);
};

// Purchasely 6.0: returns whether the deeplink was handled by Purchasely.
exports.handleDeeplink = function (deepLink, success, error) {
    exec(success, error, 'Purchasely', 'handleDeeplink', [deepLink]);
};

exports.allProducts = function (success, error) {
    exec(success, error || defaultError, 'Purchasely', 'allProducts', []);
};

exports.planWithIdentifier = function (planId, success, error) {
    exec(success, error || defaultError, 'Purchasely', 'planWithIdentifier', [planId]);
};

exports.productWithIdentifier = function (productId, success, error) {
    exec(success, error || defaultError, 'Purchasely', 'productWithIdentifier', [productId]);
};

// Purchasely 6.0: per-action interceptor. Registers a handler for a single
// action kind (see Purchasely.PresentationAction). The handler receives
// (info, parameters) and returns — or resolves to — a Purchasely.InterceptResult
// ('success' | 'failed' | 'notHandled'). Registering a kind again replaces its
// handler. This maps 1:1 onto the native v6 SDK, which intercepts per action.
var _actionInterceptors = {}; // kind -> true (registered)

function normalizeInterceptResult(result) {
    if (result === 'success' || result === 'failed' || result === 'notHandled') return result;
    return 'notHandled';
}

exports.interceptAction = function (kind, handler) {
    exports.removeActionInterceptor(kind);
    _actionInterceptors[kind] = true;
    exec(function (event) {
        // Native registers one interceptor per kind, so events only arrive for
        // this kind; guard anyway. `callbackId` ties the async reply back to the
        // exact intercepted invocation, so concurrent intercepts never clobber.
        if (!event || event.action !== kind) return;
        Promise.resolve()
            .then(function () { return handler(event.info || null, event.parameters || null); })
            .then(function (result) {
                exec(function () {}, defaultError, 'Purchasely', 'completeActionInterceptor',
                    [event.callbackId, normalizeInterceptResult(result)]);
            })
            .catch(function () {
                exec(function () {}, defaultError, 'Purchasely', 'completeActionInterceptor',
                    [event.callbackId, 'failed']);
            });
    }, defaultError, 'Purchasely', 'registerActionInterceptor', [kind]);
};

// Purchasely 6.0: stop intercepting a single action kind.
exports.removeActionInterceptor = function (kind, success, error) {
    delete _actionInterceptors[kind];
    exec(function () {}, defaultError, 'Purchasely', 'unregisterActionInterceptor', [kind]);
    if (success) setTimeout(success, 0);
};

// Purchasely 6.0: stop intercepting every registered action kind.
exports.removeAllActionInterceptors = function (success, error) {
    Object.keys(_actionInterceptors).forEach(function (kind) {
        delete _actionInterceptors[kind];
        exec(function () {}, defaultError, 'Purchasely', 'unregisterActionInterceptor', [kind]);
    });
    if (success) setTimeout(success, 0);
};

exports.userDidConsumeSubscriptionContent = function () {
    exec(() => {}, defaultError, 'Purchasely', 'userDidConsumeSubscriptionContent', []);
};

// PAR-29: invalidateCache forces a fresh fetch instead of returning the cached list
// (native default false on both platforms).
// A subscription's purchaseToken, nextRenewalDate and cancelledDate can all be ABSENT, and
// the two platforms report absence differently: Android sends the key with an explicit
// null, iOS omits it entirely (and never emits purchaseToken at all, because the native
// PLYSubscription has no such property). Handle both -- a truthiness check covers them,
// `!== undefined` does not. Same shape as the web redemption context's `subscription`.
exports.userSubscriptions = function (success, error, invalidateCache) {
    exec(success, error || defaultError, 'Purchasely', 'userSubscriptions', [!!invalidateCache]);
};

exports.userSubscriptionsHistory = function (success, error, invalidateCache) {
    exec(success, error || defaultError, 'Purchasely', 'userSubscriptionsHistory', [!!invalidateCache]);
};

exports.setLanguage = function (language) {
    exec(() => {}, defaultError, 'Purchasely', 'setLanguage', [language]);
};

// PAR-19: closeAllScreens is the canonical name (matches the iOS/Android Purchasely-level
// API). success/error are optional.
exports.closeAllScreens = function (success, error) {
    exec(success || (() => {}), error || defaultError, 'Purchasely', 'closeAllScreens', []);
};

// @deprecated use closeAllScreens instead; kept as an alias (same native action both
// platforms already call: Purchasely.closeAllScreens()).
exports.closePresentation = function (success, error) {
    exports.closeAllScreens(success, error);
};

exports.setUserAttributeWithString = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithString', [key, value, processLegalBasis]);
};

exports.setUserAttributeWithBoolean = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithBoolean', [key, value, processLegalBasis]);
};

exports.setUserAttributeWithInt = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithInt', [key, value, processLegalBasis]);
};

exports.setUserAttributeWithDouble = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithDouble', [key, value, processLegalBasis]);
};

exports.setUserAttributeWithDate = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithDate', [key, value, processLegalBasis]);
};

exports.setUserAttributeWithStringArray = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithStringArray', [key, value, processLegalBasis]);
}

exports.setUserAttributeWithIntArray = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithIntArray', [key, value, processLegalBasis]);
}

exports.setUserAttributeWithDoubleArray = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithDoubleArray', [key, value, processLegalBasis]);
}

exports.setUserAttributeWithBooleanArray = function (key, value, processLegalBasis) {
    exec(() => {}, defaultError, 'Purchasely', 'setUserAttributeWithBooleanArray', [key, value, processLegalBasis]);
}

exports.userAttribute = function (key, success, error) {
    exec(success, error, 'Purchasely', 'userAttribute', [key]);
};

// REC-12 / PAR-03: bulk read of every user attribute currently stored, with the same
// per-value type conversions as the single-key userAttribute(key) read.
exports.userAttributes = function (success, error) {
    exec(success, error || defaultError, 'Purchasely', 'userAttributes', []);
};

// REC-12 / PAR-02: increment/decrement a numerical user attribute. value defaults to 1
// natively when omitted.
exports.incrementUserAttribute = function (key, value) {
    exec(() => {}, defaultError, 'Purchasely', 'incrementUserAttribute', [key, value]);
};

exports.decrementUserAttribute = function (key, value) {
    exec(() => {}, defaultError, 'Purchasely', 'decrementUserAttribute', [key, value]);
};

exports.clearUserAttribute = function (key) {
    exec(() => {}, defaultError, 'Purchasely', 'clearUserAttribute', [key]);
};

exports.clearUserAttributes = function () {
    exec(() => {}, defaultError, 'Purchasely', 'clearUserAttributes', []);
};

exports.clearBuiltInAttributes = function () {
    exec(() => {}, defaultError, 'Purchasely', 'clearBuiltInAttributes', []);
}

// PAR-07: read-only accessors for the built-in (SDK-collected) attributes.
exports.getBuiltInAttributes = function (success, error) {
    exec(success, error || defaultError, 'Purchasely', 'getBuiltInAttributes', []);
};

exports.getBuiltInAttribute = function (key, success, error) {
    exec(success, error || defaultError, 'Purchasely', 'getBuiltInAttribute', [key]);
};

// REC-12 / PAR-04: whether the current user is anonymous (no userLogin call yet).
exports.isAnonymous = function (success, error) {
    exec(success, error || defaultError, 'Purchasely', 'isAnonymous', []);
};

// PAR-05: Dynamic Offerings -- force a specific plan (and optionally offer) to be shown
// in a specific context, keyed by an app-chosen reference.
// Purchasely 6.0 (iOS 26.4+, Apple only): billing plan type of a subscription with a
// multi-period commitment (e.g. "monthly subscription with 12-month commitment"). Passed to
// setDynamicOffering and surfaced on the commitment fields below. Android always reports
// `unspecified`.
exports.BillingPlanType = { unspecified: 0, upFront: 1, monthly: 2 };

// Purchasely 6.0 commitment fields (iOS 26.4+ only; absent on Android and on plans without a
// commitment):
//  - A plan object (from allProducts()/planWithIdentifier(), a presentation outcome's `plan`,
//    and the interceptAction('purchase') `parameters.plan`) may carry `commitmentInfo`: an
//    array of { billingPlanType (Number, see Purchasely.BillingPlanType), billingPrice
//    (Number), billingPeriod (ISO 8601 duration string, e.g. "P1M"), totalPrice (Number),
//    totalPeriod (ISO 8601 duration string, e.g. "P1Y"), totalDuration (Number of billing
//    cycles) }.
//  - A subscription object (from userSubscriptions()/userSubscriptionsHistory()) may carry
//    `commitmentProgress`: { billingPeriodNumber (Number), totalBillingPeriods (Number),
//    commitmentExpiresDate (ISO 8601 date string), commitmentPrice (Number) }.
exports.setDynamicOffering = function (reference, planVendorId, offerVendorId, billingPlanType, success, error) {
    exec(success || (() => {}), error || defaultError, 'Purchasely', 'setDynamicOffering',
        [reference, planVendorId, offerVendorId != null ? offerVendorId : null,
         billingPlanType != null ? billingPlanType : 0]);
};

// Returns a list of { reference, planVendorId, offerVendorId }.
exports.getDynamicOfferings = function (success, error) {
    exec(success, error || defaultError, 'Purchasely', 'getDynamicOfferings', []);
};

exports.removeDynamicOffering = function (reference) {
    exec(() => {}, defaultError, 'Purchasely', 'removeDynamicOffering', [reference]);
};

// Custom event. The SDK validates no type: the backend casts each property against the
// data_type declared in the Console. Pass dates as ISO strings.
exports.emit = function (name, properties, success, error) {
    exec(success || (() => {}), error || defaultError, 'Purchasely', 'emit', [name, properties || {}]);
};

exports.clearDynamicOfferings = function () {
    exec(() => {}, defaultError, 'Purchasely', 'clearDynamicOfferings', []);
};

exports.isEligibleForIntroOffer = function (planId, success, error) {
    exec(success, error, 'Purchasely', 'isEligibleForIntroOffer', [planId]);
};

// REC-04: iOS-only (StoreKit promotional offer signing). On Android this is a no-op that
// resolves success (no signing is required there); no error is raised.
// @deprecated use signPromotionalOfferWithToken instead; this one signs over the anonymous
// user id, not over a purchase context token.
exports.signPromotionalOffer = function (storeProductId, storeOfferId, success, error) {
    exec(success, error, 'Purchasely', 'signPromotionalOffer', [storeProductId, storeOfferId]);
};

// iOS-only, like signPromotionalOffer (a no-op success on Android). The signature covers a
// purchase context token: pass null to let native make one. The result is the signature plus
// the lowercase `purchaseContextToken` that the purchase must carry. An empty or malformed
// token string is rejected by native, with no signing.
exports.signPromotionalOfferWithToken = function (storeProductId, storeOfferId, purchaseContextToken, success, error) {
    exec(success, error, 'Purchasely', 'signPromotionalOfferWithToken',
        [storeProductId, storeOfferId, purchaseContextToken == null ? null : purchaseContextToken]);
};

exports.setThemeMode = function (mode) {
    exec(() => {}, defaultError, 'Purchasely', 'setThemeMode', [mode]);
};

// Replaces the stored set of revoked purposes; it does not merge with a previous call.
// Pass the complete list of purposes the user refuses every time, and [] to grant them
// all back. ALL_NON_ESSENTIALS expands to a fixed bundle. On iOS it does not include
// IDENTIFIED_ANALYTICS or REFUND_HANDLING; list those explicitly when needed. On Android
// it includes IDENTIFIED_ANALYTICS, and REFUND_HANDLING is ignored.
exports.revokeDataProcessingConsent = function (purposes) {
    exec(() => {}, defaultError, 'Purchasely', 'revokeDataProcessingConsent', [purposes]);
}

exports.setDebugMode = function (enabled) {
    exec(() => {}, defaultError, 'Purchasely', 'setDebugMode', [enabled]);
}

exports.LogLevel = {
	DEBUG: 0,
	INFO: 1,
	WARN: 2,
	ERROR: 3,
}

// WARNING: these Cordova IDs must stay aligned with the iOS and Android bridge mappings.
// The bridge maps by ordinal/symbol position, not by the native SDK enum raw value, which
// can change independently. Appending an attribute here requires matching mappings on both natives.
exports.Attribute = {
  FIREBASE_APP_INSTANCE_ID: 0,
  AIRSHIP_CHANNEL_ID: 1,
  AIRSHIP_USER_ID: 2,
  BATCH_INSTALLATION_ID: 3,
  ADJUST_ID: 4,
  APPSFLYER_ID: 5,
  MIXPANEL_DISTINCT_ID: 6,
  CLEVER_TAP_ID: 7,
  SENDINBLUE_USER_EMAIL: 8,
  ITERABLE_USER_EMAIL: 9,
  ITERABLE_USER_ID: 10,
  AT_INTERNET_ID_CLIENT: 11, // deprecated, use PIANO_VISITOR_ID
  MPARTICLE_USER_ID: 12,
  CUSTOMERIO_USER_ID: 13,
  CUSTOMERIO_USER_EMAIL: 14,
  BRANCH_USER_DEVELOPER_IDENTITY: 15,
  AMPLITUDE_USER_ID: 16,
  AMPLITUDE_DEVICE_ID: 17,
  MOENGAGE_UNIQUE_ID: 18,
  ONESIGNAL_EXTERNAL_ID: 19,
  BATCH_CUSTOM_USER_ID: 20,
  ONESIGNAL_USER_ID: 21, // ENM-02 / REC-11
  PIANO_VISITOR_ID: 22,
}

exports.DataProcessingLegalBasis = {
    essential:  'ESSENTIAL',
    optional:   'OPTIONAL'
}

exports.DataProcessingPurpose = {
    allNonEssentials:       'ALL_NON_ESSENTIALS',
    analytics:              'ANALYTICS',
    identifiedAnalytics:    'IDENTIFIED_ANALYTICS',
    campaigns:              'CAMPAIGNS',
    personalization:        'PERSONALIZATION',
    thirdPartyIntegrations: 'THIRD_PARTY_INTEGRATIONS',
    // iOS only (SDK 6.2.0+): the user refuses processing of the consumption data attached
    // to a refund request. Carries a flag to the backend; gates nothing in the SDK.
    refundHandling:         'REFUND_HANDLING',
    // SDK 6.3.0+: processing of the data Purchasely support uses to investigate an issue
    // reported by the user. Part of allNonEssentials.
    supportInvestigation:   'SUPPORT_INVESTIGATION'
}

exports.PurchaseResult = {
	PURCHASED: 0,
	CANCELLED: 1,
	RESTORED: 2
}

// Values are the NATIVE raw values, verified against the shipped 6.1.0 artifacts:
// iOS PLYSubscriptionSource (stripe = 4, none = 5) and Android StoreType ordinals
// (WEB_CHECKOUT_STRIPE = 4, NONE = 5). Both platforms agree, so there is no
// per-platform mapping here and no renumbering hazard.
//
// `webCheckoutStripe` was missing and `none` was 4, which was correct before the native
// SDKs inserted the Stripe case at 4 (Android ~5.5.0) and pushed NONE to 5. A Web2App
// subscription therefore reported `none`, and a genuinely sourceless one reported a value
// this object had no name for. A Web2App redemption grants a subscription from exactly
// that source, so `context.subscription` is the payload most likely to carry it.
exports.SubscriptionSource = {
    appleAppStore: 0,
    googlePlayStore: 1,
    amazonAppstore: 2,
    huaweiAppGallery: 3,
    webCheckoutStripe: 4,
    none: 5
}

exports.PlanType = {
    consumable: 0,
    nonConsumable: 1,
    autoRenewingSubscription: 2,
    nonRenewingSubscription: 3,
    unknown: 4
}

// Purchasely 6.0: running mode is passed by name (the native iOS and Android
// enums use different raw values). Native 6.0 exposes only observer and full.
exports.RunningMode = {
    observer: 'observer',
    full: 'full'
}

// Purchasely 6.0: the paywall action kinds handled by interceptAction.
// Keys are camelCase (RN/Flutter parity); values are the wire-format
// snake_case strings the native bridges map/emit -- unchanged.
exports.PresentationAction = {
    close: 'close',
    closeAll: 'close_all',
    login: 'login',
    navigate: 'navigate',
    purchase: 'purchase',
    restore: 'restore',
    openPresentation: 'open_presentation',
    openPlacement: 'open_placement',
    promoCode: 'promo_code',
    webCheckout: 'web_checkout'
}

// Purchasely 6.0: result returned by an interceptAction handler after handling
// an intercepted paywall action.
exports.InterceptResult = {
    success: 'success',
    failed: 'failed',
    notHandled: 'notHandled'
}

// Purchasely 6.0: the type of a fetched presentation.
exports.PresentationType = {
    normal: 0,
    fallback: 1,
    deactivated: 2,
    client: 3
}

// Purchasely 6.0: why a presentation closed (delivered in the dismiss outcome).
// Matches the native PLYCloseReason wire contract (identical to the Flutter
// PLYCloseReason enum): `button`, `back_system`, `programmatic`. Android emits
// these directly; on iOS a swipe/interactive dismiss maps to `back_system`, and
// a close with no dismiss reason (e.g. after a purchase) omits the key.
exports.CloseReason = {
    button: 'button',
    backSystem: 'back_system',
    programmatic: 'programmatic'
}

// Purchasely 6.0: presentation display mode, passed in place of the former
// `isFullscreen` boolean to the present* methods.
exports.TransitionType = {
    fullScreen: 'fullScreen',
    modal: 'modal',
    drawer: 'drawer',
    popin: 'popin',
    push: 'push',
    inlinePaywall: 'inlinePaywall'
}

// Purchasely 6.0: sizing unit for drawer/popin display modes.
exports.DimensionType = {
    pixel: 'pixel',
    percentage: 'percentage'
}

// Purchasely 6.0: stores that can be enabled at start.
exports.Store = {
    google: 'Google',
    huawei: 'Huawei',
    amazon: 'Amazon'
}

// Purchasely 6.0: StoreKit version selection (iOS).
exports.StorekitVersion = {
    storeKit1: 'storeKit1',
    storeKit2: 'storeKit2'
}

exports.ThemeMode = {
	light: 0,
	dark: 1,
	system: 2
}

exports.UserAttributeAction = {
    ADD: 'add',
    REMOVE: 'remove'
}
