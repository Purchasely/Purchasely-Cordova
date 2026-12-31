# Cordova plugin Purchasely

Purchasely is a solution to ease the integration and boost your In-App Purchase & Subscriptions on the App Store, Google Play Store and Huawei App Gallery.

## Installation

```sh
cordova plugin add @purchasely/cordova-plugin-purchasely
```

**iOS:** from 6.4.0, the plugin needs Swift Package Manager: `cordova-ios` 8 or later, or Capacitor in SPM mode.
The Purchasely pod stops at 6.3.0 on CocoaPods. An app that must stay on CocoaPods stays on the plugin 6.3.0.

With Xcode 27.3 or later, the plugin needs its install hook (Cordova) or its `cap sync` hook (Capacitor). Both run by
default. Do not use `--nohooks` with Cordova. Capacitor does not run the hooks of a plugin in an Nx workspace: add this
script to the root `package.json`, with the path to the `node_modules` folder of your workspace:

```json
"capacitor:update:after": "node \"$CAPACITOR_ROOT_DIR/../../node_modules/@purchasely/cordova-plugin-purchasely/hooks/swift-package-product.js\""
```

### To use Google Play In-App Purchases on Android devices
```sh
cordova plugin add @purchasely/cordova-plugin-purchasely-google
```

## Usage

More details in our [documentation](https://docs.purchasely.com/quick-start/sdk-implementation).

> **Upgrading from 5.x?** See [MIGRATION-v6.md](MIGRATION-v6.md) — `start()` now takes an
> options object, `RunningMode` defaults to `observer`, the presentation API is now a
> builder (`Purchasely.presentation`), and a few methods were renamed.

```js
Purchasely.start(
    {
        apiKey: 'API_KEY',                  // set your own api key
        stores: [Purchasely.Store.google],  // Android stores: Store.google, Store.huawei, Store.amazon
        storeKit1: false,                   // iOS: false to use StoreKit2, true for StoreKit1
        appUserId: null,                    // set your user id
        logLevel: Purchasely.LogLevel.DEBUG, // should be warning or error in production
        runningMode: Purchasely.RunningMode.full // observer or full (defaults to observer)
    },
    (isConfigured) => {
        if(isConfigured) {
            // Purchasely is ready, you can display paywalls, set user attributes, start a purchase flow etc.
        }
    },
    (error) => {
        console.log(error);
    }
);

// display a paywall from a placement — Purchasely.presentation is the v6 builder:
// pick a source (.placement/.screen/.defaultSource), .build(), then .display(transition?).
// display() resolves at dismiss with a 5-field outcome.
Purchasely.presentation
    .placement('placementId')
    .contentId('my_content_id') // optional, may be omitted
    .build()
    .display(Purchasely.TransitionType.fullScreen) // display mode
    .then((outcome) => {
        console.log(outcome);
        if (outcome.error) {
            console.log("Error with purchase : " + outcome.error);
        } else if (outcome.purchaseResult === 'purchased' || outcome.purchaseResult === 'restored') {
            console.log("User purchased " + outcome.plan.name);
        } else {
            console.log("User cancelled purchased");
        }
    });
```

## What is new in 6.1.0

### Anonymous user id

Set the anonymous user id the SDK reports for this device.

```js
Purchasely.start({
    apiKey: 'API_KEY',
    anonymousUserId: '3f2504e0-4f89-11d3-9a0c-0305e82c3301'
}, onConfigured, onError);
```

`anonymousUserId` must be a canonical UUID string. JavaScript has no UUID type, so the
native bridge parses the string. The bridge logs an error and skips the option when the
string is not a canonical UUID. The SDK still starts.

The SDK stores the id in uppercase, and applies it only when the device holds no anonymous
id yet. Add `anonymousUserIdOverride: true` to replace an existing id.

**An override splits the user history.** The backend keeps every event and every purchase
under the previous id. Use it only when your app owns the anonymous identity, for example
after a cross-device restore.

### API proxy

Route the Purchasely API traffic through a proxy instead of `api.purchasely.io`, for a
region where that host is unreachable, such as mainland China.

```js
Purchasely.start({ apiKey: 'API_KEY', proxy: 'https://svc.purchasely.io' }, onConfigured, onError);
```

Purchasely operates a proxy at `https://svc.purchasely.io`. You can also host your own.

The SDK overrides the API host only: the paywall host and the tracking host stay on
production. `proxy` must be an `https` base URL with a host, and it must carry no query,
no fragment and no credentials. Each native SDK refuses any other value with an error log,
keeps the production host, and drops a trailing slash.

This is a start-time option on both platforms. Neither native SDK has a runtime setter
for it.

**The option has three states, and they are not interchangeable.** Passing `null` clears
the proxy, which is a supported operation and not an error:

| Call | Effect |
|------|--------|
| `proxy: 'https://svc.purchasely.io'` | routes the API host |
| `proxy: null` | **clears** the proxy, back to `api.purchasely.io` |
| the key is absent | leaves the current setting untouched |

So pass the key with `null` to clear, and omit the key to leave the setting alone. Through
the builder:

```js
Purchasely.builder('API_KEY').proxy(null).start();   // clear
Purchasely.builder('API_KEY').start();               // leave untouched
```

`proxy()` with no argument is refused with an error log, because the no-argument native
modifiers disagree: on iOS it routes through Purchasely's own proxy, on Android it clears.
Always pass a URL or `null`.

### Web2App redemption

Listen to the outcome of a Web2App redemption (`{scheme}://ply/redeem/{token}`).

A redemption can settle **during** `start()`, from a cold start the link itself triggered
or from a token a previous launch left pending. Neither native SDK has a runtime setter for
the delegate, so a listener registered after `start()` misses exactly the case the feature
exists for.

Put the listener on the start builder. It subscribes when you chain it, before `start()`
runs, so the ordering cannot go wrong:

```js
Purchasely.builder('API_KEY')
    .webRedemptionListener((result) => {
        if (result.isSuccess) {
            console.log('Redemption granted', result.context && result.context.subscription);
            if (result.replay) {
                console.log('The server reports this token was redeemed before');
            }
        } else {
            // Show errorMessage to the user. Do not log it: see the note below.
            showError(result.errorCode, result.errorMessage);
        }
    })
    .start();
```

The optional second argument is shorthand for `appHandlesRedemptionAlert`:

```js
Purchasely.builder('API_KEY').webRedemptionListener(onRedemption, true).start();
```

**Secondary path, for the runtime case.** `Purchasely.addWebRedemptionListener(cb)` and
`Purchasely.removeWebRedemptionListener()` let an app replace the listener while the SDK
already runs. The trade-off: a redemption that settles during `start()` is missed, so call
it before `start()` if you use it at all.

```js
Purchasely.addWebRedemptionListener((result) => { /* ... */ });

Purchasely.start({
    apiKey: 'API_KEY',
    appHandlesRedemptionAlert: false // default: the SDK shows its own popin
}, onConfigured, onError);
```

The SDK calls the listener on the main thread, exactly once per settled redemption, on
success and on failure alike. `appHandlesRedemptionAlert` decides *when*:

| Value | The SDK shows | The SDK calls the listener |
|-------|---------------|----------------------------|
| `false` (default) | its own result popin | after the user acknowledges the popin |
| `true` | nothing | as soon as the redemption settles |

The result has five fields:

| Field | Description |
|-------|-------------|
| `isSuccess` | `true` for a granted redemption, `false` for a failed one |
| `context` | What the redemption granted, or `null`. `context.subscription` is separately nullable |
| `replay` | `true` when the server reports the token was redeemed before |
| `errorCode` | `'EXPIRED_REDEMPTION_TOKEN'`, `'INVALID_REDEMPTION_TOKEN'`, or `null` |
| `errorMessage` | Human-readable reason, or `null`. **Can carry a masked email address on both platforms — see the privacy note below** |

Three behaviours to know:

- `replay` is a verdict about the **token**, not an observation of the user. The SDK keeps
  no cache and calls the server on every attempt.
- A redemption deeplink is **not** subject to `allowDeeplink`. The native SDK intercepts
  `ply/redeem` before the routing branch that gate sits behind, so a redemption still
  completes with `allowDeeplink: false`.
- **Privacy, on both platforms.** `errorMessage` for an expired link can contain a
  **masked email address**, so you can tell the user where the fresh link went. Show that
  text to the user. Do **not** send it to an analytics stack, to a crash reporter, or to a
  log.

  **The rule is unconditional. Do not gate it on a platform check.** Both native SDKs
  append the hint in their expired-link branch — Android in
  `RedemptionOutcome.Expired.toResult()`, whose own comment reads `masked email = PII`, and
  iOS in its matching branch. The `REDEMPTION_FAILED` event drops the hint on both
  platforms, so the analytics channel is safe; this listener is the only place it appears.

The SDK also emits two analytics events for a redemption, `REDEMPTION_CONSUMED` and
`REDEMPTION_FAILED`. Read them with `Purchasely.addEventListener`. The payload is in
`event.properties.redemption`:

| Field | On | Description |
|-------|----|-------------|
| `token` | both | the redemption link token the event reports on |
| `receipt` | consumed | `{ id, validation_status }`, where `validation_status` is uppercase, e.g. `'COMPLETED'` |
| `subscriptions` | consumed | what the redemption transferred. Active subscriptions and non-consumables only: an expired subscription is absent, because a redemption grants rather than reports history |
| `purchase_context` | consumed | `{ version, source, sandbox, replay, built_in_attributes, custom_attributes }` |
| `error_code` | failed | `'EXPIRED_REDEMPTION_TOKEN'`, `'INVALID_REDEMPTION_TOKEN'`, or absent for a failure that never reached the server |

A failure also carries the reason in the **top-level** `event.properties.error_message`,
not inside `redemption`. The masked email hint never reaches this event, on either
platform: each SDK's `toEvent` drops it, and only the redemption listener carries it.

### A note on subscription fields: the two platforms report absence differently

`purchaseToken`, `nextRenewalDate` and `cancelledDate` can all be absent, and **the two
platforms do not report absence the same way**:

| Platform | What you receive |
|----------|------------------|
| Android | the key is **present** with an explicit `null`. `PLYSubscription.toMap()` assigns it unconditionally from a nullable field |
| iOS | the key is **omitted**, so reading it gives `undefined`. `PLYSubscription+Hybrid.m` only sets a key when the native value is non-nil, and the native `PLYSubscription` has no purchase token property at all, so `purchaseToken` is never emitted |

So "optional" is not enough: handle `null` **and** `undefined`. A truthiness check covers
both; an `=== undefined` check does not.

```js
// Right: covers a present null and an omitted key.
const token = subscription.purchaseToken || null;
const renews = subscription.nextRenewalDate || null;

// Wrong: passes on iOS, keeps a null on Android.
if (subscription.nextRenewalDate !== undefined) { /* ... */ }
```

Never read an absent date as an empty string. Neither platform sends `''`.

This affects `userSubscriptions()` and `userSubscriptionsHistory()` as well as the
redemption `context.subscription`, since the three share one mapper. Cordova ships plain
JavaScript with no type declarations, so nothing enforces this for you.

## What is new in 6.2.0

### Custom events

`Purchasely.emit(name, properties)` sends a custom event. `properties` is optional.

```js
Purchasely.emit('level_up', { level: 3, vip: true });
```

The SDK checks no type. The backend casts each property against the `data_type` that you
declare in the Console. Pass a date as an ISO string. `success` and `error` callbacks are
optional third and fourth arguments, and they are called once after the SDK takes the event.

```js
Purchasely.emit('level_up', { level: 3 },
    () => console.log('Event accepted'),
    (error) => console.log(error)
);
```

### Promotional offer signature over a purchase context token (iOS)

`Purchasely.signPromotionalOfferWithToken` signs a promotional offer over a purchase context
token. The result is the same signature object as `signPromotionalOffer`, plus the
lowercase `purchaseContextToken` that the purchase must carry.

In Observer mode, set StoreKit 1 `applicationUsername` to the returned `purchaseContextToken`
exactly. With StoreKit 2, pass its UUID as the purchase `appAccountToken`. Do not use the
anonymous user id or generate another token: Apple rejects the offer when the purchase
carries a different value from the one used to sign it.

```js
Purchasely.signPromotionalOfferWithToken(
    'com.example.yearly', 'com.example.yearly.winback', null,
    (signature) => console.log(signature.purchaseContextToken),
    (error) => console.log(error)
);
```

Pass `null` to let the SDK make the token. A token string that is not a UUID fails, and the
SDK does not sign. On Android the method resolves with success and does nothing.
`signPromotionalOffer` still works and signs over the anonymous user id. It is deprecated.

## What is new in 6.3.0

Full changelog available at https://docs.purchasely.com/changelog/63-subscription-status-listener.

### User subscription status

`Purchasely.addUserSubscriptionStatusListener(success, error)` replaces `purchasedSubscription()`, which is deprecated.
The callback gets the current status once, then each change. A second call replaces the callback.
`Purchasely.removeUserSubscriptionStatusListener()` stops it.

```js
Purchasely.addUserSubscriptionStatusListener((status) => {
  // { isActive, reason: 'PURCHASED' | 'RESTORED' | 'EXPIRED' | 'WEB_REDEEMED' | null, subscription | null }
});
```

`reason` is `null` for the status call. `subscription` has the shape that `userSubscriptions()` returns.

### Data processing purpose `supportInvestigation`

`Purchasely.DataProcessingPurpose.supportInvestigation` is a new purpose for `revokeDataProcessingConsent`. The native `allNonEssentials` bundle now includes it.

### Campaign experiments

- `Purchasely.exposed(presentation)` reports that the app reached the moment it would have shown a `PresentationType.deactivated` presentation (a campaign NONE arm).
- `Purchasely.clientPresentationDisplayed(presentation)` and `Purchasely.clientPresentationClosed(presentation)` report the own screen of the app for a `PresentationType.client` presentation.
- Pass the object that `preload()` resolved. Any other value fails with the error code `ARG_INVALID`.
- `display()` of a deactivated or client presentation shows nothing. Its Promise resolves once with the outcome, and `outcome.presentation.type` tells the type.
- The events `EXPERIMENT_ASSIGNED` and `EXPERIMENT_EXPOSED` carry `experiment_id` and `experiment_variant_id` in `properties`.
- `getBuiltInAttributes()` and `getBuiltInAttribute(key)` return `ply_experiments` as a list of objects on both platforms. They return `ply_holdout` as an object after the SDK has stored a holdout value.

## What is new in 6.4.0

Full changelog available at https://docs.purchasely.com/changelog.

### Forms

Screens can contain text fields and forms. `Purchasely.addFormListener(success, error)` gives you the answers
when the user submits a form or validates a quiz. A second call replaces the callback.
`Purchasely.removeFormListener()` stops it.

```js
Purchasely.addFormListener(({ formId, values, presentation }) => {
  // values: { email: 'a@b.co', newsletter: true, goals: ['run', 'swim'] }
});
```

A text field gives a string. A selected option gives its value: a boolean when the value is `true` or `false` (a
switch or a radio button), else a string. So a switch with custom values gives a string. A question with several
answers gives an array of strings. A field that is empty or hidden has no key. The next actions of the button do not wait for the callback.

### Other changes

- `Purchasely.Attribute.PIANO_VISITOR_ID` links Purchasely with Piano Analytics. It replaces `AT_INTERNET_ID_CLIENT`, which is deprecated.
- The event `OPTIONS_VALIDATED` carries `component_name` in `properties`.
- `userLogin` with another user while one is logged in now logs the first user out and clears their user attributes. Set the attributes of the new user after `userLogin`.
- `getBuiltInAttributes()` returns `ply_campaigns`, a list of objects. It replaces `ply_experiments`, `ply_number_of_campaigns_displayed`, `ply_campaigns_first_displayed_at`, `ply_campaigns_last_displayed_at` and `ply_campaigns_last_display_session_number`, which are no longer returned.
- The SDK no longer saves the answers given in a screen as user attributes when the user refuses the `personalization` purpose.
- iOS: closing a flow sends one `PRESENTATION_CLOSED`, not one for each step.
- iOS: campaigns that SDK events trigger no longer depend on the `analytics` consent. To stop campaigns, refuse `campaigns`.

## What is new in 6.4.1

Native SDKs: iOS 6.4.1 and Android 6.4.1. Full changelog available at https://docs.purchasely.com/changelog.

### Check your app

- **Default dismiss handler:** `setDefaultPresentationDismissHandler` now also receives the result of a `display()` whose request has no `onDismissed`. If your app also reads the `display()` promise, add `onDismissed` to the request, or your app handles the result two times. A failed display gives `error` and no `presentation`.
- **iOS:** the plugin asks for `cordova-ios` 8 or later. The CocoaPods block is removed, so a machine without CocoaPods can install the plugin.
- **iOS:** the `close` and `close_all` interceptors get `{ closeReason: 'button' }`, not `null`. `open_presentation` also gets `presentationId`.
- **Android:** a flow that the user closes with the system back key gives the close reason `back_system`.
- **Android:** a tap beside a dismissible drawer closes it, as on iOS.
- **Android:** `IN_APP_PURCHASED` arrives only after the payment, not for a pending purchase.
- **Android:** the Google plugin uses the Google Play Billing Library 9.2.1.

### Fixed

- `allProducts`, `userSubscriptions` and `userSubscriptionsHistory` call their `error` callback when the native SDK fails. `planWithIdentifier` and `productWithIdentifier` accept a new optional `error` callback.
- iOS: the plugin builds with Xcode 27.3. With `cordova-ios` 8.1.1, set `deployment-target` to 15.0. With Capacitor, run `npx cap sync ios` after the update.
- iOS: a preloaded presentation can be displayed again after it closes.
- iOS: texts and buttons no longer disappear from a row of percent widths, and column headers no longer disappear from a comparison table.
- iOS: an infinite carousel opens on its first slide, and links and texts below a carousel stay visible.
- Android: purchases work again when Google Play comes back. Before, they failed until the app restarted.
- Android: after a restart, the SDK sends no stored event while the user refuses the `analytics` purpose. It applies the other refused purposes from the start.
- Android: buttons in a row of percent widths are no longer cut.
- Android: a refused font weight, a Lottie error or a failed haptic feedback no longer crashes a screen.

## Data processing consent

Tell the SDK which data processing purposes the user refuses. The native SDK persists the
list and sends it to the backend on every API call.

```js
Purchasely.revokeDataProcessingConsent([
    Purchasely.DataProcessingPurpose.analytics,
    Purchasely.DataProcessingPurpose.refundHandling,
]);
```

| Purpose | Meaning |
|---------|---------|
| `analytics` | Usage analytics |
| `identifiedAnalytics` | Analytics tied to the user's identifiers (vendor id). Part of `allNonEssentials` on both platforms since 6.3.0 |
| `campaigns` | Campaign targeting and triggers |
| `personalization` | Paywall and content personalization |
| `thirdPartyIntegrations` | Forwarding to the third-party integrations you have set up |
| `refundHandling` | iOS 6.2.0+ only. Processing of the consumption data attached to an App Store refund request. Not part of `allNonEssentials`; ignored on Android |
| `supportInvestigation` | SDK 6.3.0+. Processing of the data that Purchasely support uses to investigate an issue reported by the user |
| `allNonEssentials` | Bundle of `analytics`, `identifiedAnalytics`, `campaigns`, `personalization`, `thirdPartyIntegrations`, `supportInvestigation` on both platforms. Neither platform adds `refundHandling` |

**Each call replaces the whole set.** The SDK does not merge with the previous call, so pass
the complete list of refused purposes every time; a call with `[refundHandling]` after a
call with `[analytics]` grants analytics back. Pass `[]` to grant everything back.

`allNonEssentials` never contains `refundHandling`, so an app that already calls it does not
start refusing refund data processing. In 6.3.0 it gains `supportInvestigation` on both
platforms, and `identifiedAnalytics` on iOS. On iOS, list
`refundHandling` explicitly next to it when you want it. The
plugin keeps every purpose in the list, whatever the order:

```js
Purchasely.revokeDataProcessingConsent([
    Purchasely.DataProcessingPurpose.allNonEssentials,
    Purchasely.DataProcessingPurpose.refundHandling,
]);
```

`refundHandling` only carries the refusal to the backend. It gates nothing in the SDK and
nothing in the plugin reads refund state or answers Apple's `CONSUMPTION_REQUEST`.

## 🏁 Documentation

A complete documentation is available on our website [https://docs.purchasely.com](https://docs.purchasely.com/quick-start/sdk-installation/cordova)
