package cordova.plugin.purchasely

import android.net.Uri
import android.os.Build
import android.util.Log
import io.purchasely.billing.Store
import io.purchasely.ext.Attribute
import io.purchasely.ext.DistributionType
import io.purchasely.ext.EventListener
import io.purchasely.ext.LogLevel
import io.purchasely.ext.PLYActionInterceptorCallback
import io.purchasely.ext.PLYAppTechnology
import io.purchasely.ext.PLYDataProcessingLegalBasis
import io.purchasely.ext.PLYDataProcessingPurpose
import io.purchasely.ext.FormListener
import io.purchasely.ext.PLYEvent
import io.purchasely.ext.PLYInterceptResult
import io.purchasely.ext.PLYInterceptorInfo
import io.purchasely.ext.PLYRunningMode
import io.purchasely.ext.PLYUserSubscriptionStatus
import io.purchasely.ext.PLYWebRedemptionListener
import io.purchasely.ext.UserSubscriptionStatusListener
import io.purchasely.ext.PurchaseListener
import io.purchasely.ext.Purchasely
import io.purchasely.ext.State
import io.purchasely.ext.StoreType
import io.purchasely.ext.UserAttributeListener
import io.purchasely.ext.presentation.PLYPresentation
import io.purchasely.ext.presentation.PLYPresentationAction
import io.purchasely.ext.presentation.PLYPresentationBase
import io.purchasely.ext.presentation.PLYPresentationOutcome
import io.purchasely.ext.presentation.display
import io.purchasely.ext.presentation.preload
import io.purchasely.storage.userData.PLYUserAttributeSource
import io.purchasely.storage.userData.PLYUserAttributeType
import io.purchasely.models.PLYError
import io.purchasely.models.PLYPlan
import io.purchasely.models.PLYPresentationPlan
import io.purchasely.models.PLYProduct
import io.purchasely.models.PLYSubscriptionData
import io.purchasely.models.PLYWebRedemptionResult
import io.purchasely.views.presentation.PLYThemeMode
import io.purchasely.views.presentation.models.PLYDimensionType
import io.purchasely.views.presentation.models.PLYTransition
import io.purchasely.views.presentation.models.PLYTransitionDimension
import io.purchasely.views.presentation.models.PLYTransitionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.apache.cordova.CallbackContext
import org.apache.cordova.CordovaPlugin
import org.apache.cordova.PluginResult
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.ConcurrentHashMap

/**
 * This class echoes a string called from JavaScript.
 */
class PurchaselyPlugin : CordovaPlugin(), CoroutineScope {

    private val job = SupervisorJob()
    override val coroutineContext = job + Dispatchers.Main

    // v6 per-action interceptor state. Each registered action kind keeps its own
    // Cordova callback (to emit intercept events); each intercepted invocation stashes
    // its completion under a unique id so concurrent intercepts resolve independently.
    private val actionInterceptorCallbacks = ConcurrentHashMap<String, CallbackContext>()
    private val pendingInterceptCompletions = ConcurrentHashMap<String, (PLYInterceptResult) -> Unit>()
    private var interceptorInvocationCounter = 0

    // Presentation currently displayed (used for back()/close()).
    private var displayedPresentation: PLYPresentationBase.Loaded? = null
    // Presentations preloaded by fetchPresentation, keyed by a synthetic handle sent back to
    // JS under the private `fetchId` key (NOT `id` -- `screenId` is the authoritative public
    // presentation identifier; `fetchId` is an internal re-display lookup key, never documented
    // as public API) so presentPresentation can re-display them.
    private val loadedPresentations = ConcurrentHashMap<String, PLYPresentationBase.Loaded>()
    // v6: the native SDK fixes onPresented/onCloseRequested at builder.build() time (before
    // preload()) -- there is no display invocation, hence no CallbackContext, yet at fetch
    // time. Seeded closures in fetchPresentation() capture the handle and resolve the live
    // CallbackContext from here lazily, at fire time; presentPresentation() registers the
    // invocation that's actually re-displaying under the same handle just before calling
    // display(). Keyed identically to loadedPresentations.
    private val lifecycleCallbacks = ConcurrentHashMap<String, CallbackContext>()

    override fun onDestroy() {
        job.cancel()
        clearCallbackContexts()
        super.onDestroy()
    }

    /**
     * Cordova calls this when the WebView navigates, which invalidates every callbackId the
     * previous page handed us.
     */
    override fun onReset() {
        clearCallbackContexts()
        super.onReset()
    }

    /**
     * Drop every stored [CallbackContext].
     *
     * These live on the companion object, so they are STATIC: they outlive both the plugin
     * instance and the WebView. Neither teardown path cleared them before, which left two
     * problems. Each stale context holds a reference to the dead CordovaWebView, so the
     * whole view tree leaked. And the native SDK listeners registered at `start()` outlive
     * the activity, so an event arriving after a teardown was sent into a dead bridge
     * instead of being dropped.
     *
     * The redemption case is the one that matters most. `webRedemptionListener` is set on
     * the builder, and `Purchasely.Builder.build()` REASSIGNS the SDK's static listener on
     * every call, so a page reload that starts again replaces the lambda rather than
     * stacking one. Until it does, the lambda from the previous plugin instance is still
     * live and reads `webRedemptionCallback` lazily, at fire time. Clearing here is what
     * makes that window a clean no-op rather than a send into a dead callbackId.
     */
    private fun clearCallbackContexts() {
        defaultCallback = null
        eventsCallback = null
        attributesCallback = null
        webRedemptionCallback = null
        userSubscriptionStatusCallback = null
        formCallback = null
        // The SDK reports a set form listener as used.
        if (Purchasely.formListener === formListener) Purchasely.formListener = null
    }

    override fun execute(
        action: String,
        args: JSONArray,
        callbackContext: CallbackContext
    ): Boolean {
        try {
            when (action) {
                "start" -> start(args.getJSONObject(0), callbackContext)

                "addEventsListener" -> addEventsListener(callbackContext)
                "addUserAttributeListener" -> addUserAttributesListener(callbackContext)
                "removeUserAttributeListener" -> removeUserAttributesListener()
                "removeEventsListener" -> removeEventsListener()
                "addUserSubscriptionStatusListener" -> addUserSubscriptionStatusListener(callbackContext)
                "removeUserSubscriptionStatusListener" -> removeUserSubscriptionStatusListener(callbackContext)
                "addFormListener" -> addFormListener(callbackContext)
                "removeFormListener" -> removeFormListener(callbackContext)
                "addWebRedemptionListener" -> addWebRedemptionListener(callbackContext)
                "removeWebRedemptionListener" -> removeWebRedemptionListener(callbackContext)
                "getAnonymousUserId" -> getAnonymousUserId(callbackContext)
                "isAnonymous" -> isAnonymous(callbackContext)
                "userLogin" -> userLogin(getStringFromJson(args.getString(0)), callbackContext)
                "userLogout" -> userLogout(args.optBoolean(0, true))
                "setLanguage" -> setLanguage(getStringFromJson(args.getString(0)))
                "setLogLevel" -> setLogLevel(args.getInt(0))
                "setThemeMode" -> setThemeMode(args.getInt(0))
                "setAttribute" -> setAttribute(args.getInt(0), getStringFromJson(args.getString(1)))
                "setDefaultPresentationDismissHandler" -> setDefaultPresentationDismissHandler(
                    callbackContext
                )
                "removeDefaultPresentationDismissHandler" -> removeDefaultPresentationDismissHandler(callbackContext)

                "purchasedSubscription" -> purchasedSubscription(callbackContext)
                "allowDeeplink" -> allowDeeplink(args.getBoolean(0))
                "allowCampaigns" -> allowCampaigns(args.getBoolean(0))
                "synchronize" -> synchronize(callbackContext)
                "presentPresentationWithIdentifier" -> presentPresentationWithIdentifier(
                    getStringFromJson(args.getString(0)),
                    getStringFromJson(args.getString(1)),
                    args.optJSONObject(2),
                    callbackContext
                )

                "presentPresentationForPlacement" -> presentPresentationForPlacement(
                    getStringFromJson(args.getString(0)),
                    getStringFromJson(args.getString(1)),
                    args.optJSONObject(2),
                    callbackContext
                )

                "presentPresentationForDefault" -> presentPresentationForDefault(
                    getStringFromJson(args.getString(0)),
                    args.optJSONObject(1),
                    callbackContext
                )

                "fetchPresentation" -> fetchPresentation(
                    getStringFromJson(args.getString(0)),
                    getStringFromJson(args.getString(1)),
                    getStringFromJson(args.getString(2)),
                    callbackContext
                )
                "presentPresentation" -> presentPresentation(
                    args.getJSONObject(0),
                    args.optJSONObject(1),
                    getStringFromJson(args.getString(2)),
                    callbackContext
                )
                "exposed" -> withLoadedPresentation("exposed", args, callbackContext) { it.exposed() }
                "clientPresentationDisplayed" -> withLoadedPresentation("clientPresentationDisplayed", args, callbackContext) {
                    Purchasely.clientPresentationDisplayed(it)
                }
                "clientPresentationClosed" -> withLoadedPresentation("clientPresentationClosed", args, callbackContext) {
                    Purchasely.clientPresentationClosed(it)
                }
                "restoreAllProducts" -> restoreAllProducts(callbackContext)
                "silentRestoreAllProducts" -> restoreAllProducts(callbackContext)
                "userSubscriptions" -> userSubscriptions(args.optBoolean(0, false), callbackContext)
                "userSubscriptionsHistory" -> userSubscriptionsHistory(args.optBoolean(0, false), callbackContext)
                "handleDeeplink" -> handleDeeplink(
                    getStringFromJson(args.getString(0)),
                    callbackContext
                )

                "allProducts" -> allProducts(callbackContext)
                "productWithIdentifier" -> productWithIdentifier(
                    getStringFromJson(args.getString(0)),
                    callbackContext
                )

                "planWithIdentifier" -> planWithIdentifier(
                    getStringFromJson(args.getString(0)),
                    callbackContext
                )

                "purchaseWithPlanVendorId" -> purchaseWithPlanVendorId(
                    getStringFromJson(args.getString(0)),
                    getStringFromJson(args.getString(1)),
                    getStringFromJson(args.getString(2)),
                    callbackContext
                )
                "registerActionInterceptor" -> registerActionInterceptor(getStringFromJson(args.getString(0)), callbackContext)
                "unregisterActionInterceptor" -> unregisterActionInterceptor(getStringFromJson(args.getString(0)))
                "completeActionInterceptor" -> completeActionInterceptor(getStringFromJson(args.getString(0)), getStringFromJson(args.getString(1)))
                "closePresentation" -> closePresentation(callbackContext)
                "closeAllScreens" -> closePresentation(callbackContext)
                "backPresentation" -> backPresentation(callbackContext)
                "userDidConsumeSubscriptionContent" -> userDidConsumeSubscriptionContent()
                "setUserAttributeWithString" -> setUserAttributeWithString(getStringFromJson(args.getString(0)), getStringFromJson(args.getString(1)), getStringFromJson(args.optString(2)))
                "setUserAttributeWithBoolean" -> setUserAttributeWithBoolean(getStringFromJson(args.getString(0)), args.getBoolean(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithInt" -> setUserAttributeWithInt(getStringFromJson(args.getString(0)), args.getInt(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithDouble" -> setUserAttributeWithDouble(getStringFromJson(args.getString(0)), args.getDouble(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithDate" -> setUserAttributeWithDate(getStringFromJson(args.getString(0)), getStringFromJson(args.getString(1)), getStringFromJson(args.optString(2)))
                "setUserAttributeWithStringArray" -> setUserAttributeWithStringArray(getStringFromJson(args.getString(0)), args.getJSONArray(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithIntArray" -> setUserAttributeWithIntArray(getStringFromJson(args.getString(0)), args.getJSONArray(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithDoubleArray" -> setUserAttributeWithDoubleArray(getStringFromJson(args.getString(0)), args.getJSONArray(1), getStringFromJson(args.optString(2)))
                "setUserAttributeWithBooleanArray" -> setUserAttributeWithBooleanArray(getStringFromJson(args.getString(0)), args.getJSONArray(1), getStringFromJson(args.optString(2)))
                "userAttribute" -> userAttribute(getStringFromJson(args.getString(0)), callbackContext)
                "userAttributes" -> userAttributes(callbackContext)
                "incrementUserAttribute" -> incrementUserAttribute(getStringFromJson(args.getString(0)), args.optInt(1, 1))
                "decrementUserAttribute" -> decrementUserAttribute(getStringFromJson(args.getString(0)), args.optInt(1, 1))
                "clearUserAttribute" -> clearUserAttribute(getStringFromJson(args.getString(0)))
                "clearUserAttributes" -> clearUserAttributes()
                "clearBuiltInAttributes" -> clearBuiltInAttributes()
                "getBuiltInAttributes" -> getBuiltInAttributes(callbackContext)
                "getBuiltInAttribute" -> getBuiltInAttribute(getStringFromJson(args.getString(0)), callbackContext)
                "isEligibleForIntroOffer" -> isEligibleForIntroOffer(getStringFromJson(args.getString(0)), callbackContext)
                "signPromotionalOffer" -> signPromotionalOffer(getStringFromJson(args.getString(0)), getStringFromJson(args.getString(1)), callbackContext)
                "signPromotionalOfferWithToken" -> signPromotionalOffer(getStringFromJson(args.getString(0)), getStringFromJson(args.getString(1)), callbackContext)
                "revokeDataProcessingConsent" -> revokeDataProcessingConsent(args.getJSONArray(0))
                "emit" -> emit(if (args.isNull(0)) null else args.getString(0), args.optJSONObject(1), callbackContext)
                "setDebugMode" -> setDebugMode(args.getBoolean(0))
                "setDynamicOffering" -> setDynamicOffering(
                    getStringFromJson(args.getString(0)),
                    getStringFromJson(args.getString(1)),
                    getStringFromJson(args.optString(2)),
                    callbackContext
                )
                "getDynamicOfferings" -> getDynamicOfferings(callbackContext)
                "removeDynamicOffering" -> removeDynamicOffering(getStringFromJson(args.getString(0)))
                "clearDynamicOfferings" -> clearDynamicOfferings()
                else -> return false
            }
        } catch (e: JSONException) {
            Log.e("Purchasely", String.format("Error executing action %s", action), e)
        }
        return true
    }

    private fun getStringFromJson(value: String?): String? {
        return if (value == null || value == "null" || value.isEmpty()) {
            null
        } else value
    }

    //region start
    private fun logLevelFrom(raw: Any?): LogLevel {
        return when (raw) {
            is Number -> LogLevel.values().getOrElse(raw.toInt()) { LogLevel.ERROR }
            is String -> LogLevel.values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: LogLevel.ERROR
            else -> LogLevel.ERROR
        }
    }

    // v6: running mode is passed by NAME ("observer"/"full"). The old int mapping is
    // gone; PLYRunningMode has only Observer (default) and Full.
    private fun runningModeFrom(raw: Any?): PLYRunningMode {
        return when (raw) {
            is Number -> when (raw.toInt()) {
                1 -> PLYRunningMode.Full
                else -> PLYRunningMode.Observer
            }
            is String -> when (raw.lowercase(Locale.US)) {
                "full" -> PLYRunningMode.Full
                else -> PLYRunningMode.Observer
            }
            else -> PLYRunningMode.Observer
        }
    }

    private fun start(options: JSONObject, callbackContext: CallbackContext) {
        val apiKey = getStringFromJson(options.optString("apiKey"))
        if (apiKey == null) {
            callbackContext.error("API Key is null")
            return
        }

        val userId = getStringFromJson(options.optString("appUserId"))
        val logLevel = logLevelFrom(options.opt("logLevel"))
        val runningMode = runningModeFrom(options.opt("runningMode"))

        val storesList = ArrayList<String>()
        options.optJSONArray("stores")?.let { arr ->
            for (i in 0 until arr.length()) {
                try {
                    storesList.add(arr.getString(i))
                } catch (e: JSONException) {
                    Log.e("Purchasely", "Error in store array" + e.message, e)
                }
            }
        }

        val allowDeeplink = if (options.has("allowDeeplink")) options.optBoolean("allowDeeplink") else null
        val allowCampaigns = if (options.has("allowCampaigns")) options.optBoolean("allowCampaigns") else null
        val deeplink = getStringFromJson(options.optString("deeplink"))
        val sdkVersion = getStringFromJson(options.optString("sdkVersion"))
        // Both bridges report a refused-and-skipped option at the SAME severity, and
        // deliberately with a plain log line on both: Log.e here, NSLog on iOS. Neither
        // renders UI. Do not reach for anything that puts an overlay or a dialog in front
        // of the host app: start() continues, the option was simply ignored, and a
        // third-party SDK has no business interrupting someone else's app over an option
        // it chose to skip.
        // v6.1.0: three states, and they are not interchangeable. See [resolveProxyOption].
        val proxyOption = resolveProxyOption(options)
        if (proxyOption is PLYProxyOption.Invalid) {
            Log.e("Purchasely", "`proxy` must be an https base URL, for example " +
                "\"https://svc.purchasely.io\", or null to clear the proxy. Received a " +
                "${proxyOption.rawValue?.length ?: 0}-character value. The proxy is not applied.")
        }
        val appHandlesRedemptionAlert = options.optBoolean("appHandlesRedemptionAlert", false)

        // v6.1.0: JS has no UUID type, so the id crosses the bridge as a string and is parsed
        // here. The native builder takes a UUID?, which is where the guarantee used to live; a
        // string-typed bridge is the only place left to catch a bad value. Refuse it loudly and
        // skip the option. The SDK still starts, matching how native treats an unusable proxy url.
        val anonymousUserIdString = getStringFromJson(options.optString("anonymousUserId"))
        val anonymousUserId = parseCanonicalUuid(anonymousUserIdString)
        if (anonymousUserIdString != null && anonymousUserId == null) {
            // The value is NOT logged. A mis-wired field lands here just as easily as a
            // typo -- an email, an appUserId -- and logcat is collected during support. The
            // length still distinguishes a truncated id from a wrong field. Matches iOS.
            Log.e("Purchasely", "`anonymousUserId` must be a canonical UUID string, for example " +
                "\"3f2504e0-4f89-11d3-9a0c-0305e82c3301\". Received a " +
                "${anonymousUserIdString.length}-character value. " +
                "The anonymous user id is not applied.")
        }
        val anonymousUserIdOverride = options.optBoolean("anonymousUserIdOverride", false)

        Purchasely.Builder(cordova.context)
            .apiKey(apiKey)
            .stores(getStoresInstances(storesList))
            .userId(userId)
            .runningMode(runningMode)
            .logLevel(logLevel)
            .apply {
                allowDeeplink?.let { this.allowDeeplink(it) }
                allowCampaigns?.let { this.allowCampaigns(it) }
                // Cold-start deeplink: replayed automatically once started.
                deeplink?.let { this.handleDeeplink(Uri.parse(it)) }
                // The three 6.1.0 options are applied through a seam so a unit test can
                // verify WHICH builder call each resolver state produces. Without it,
                // swapping the Clear and Set branches passed every test in the repository.
                applyStartOptions(
                    builder = this,
                    proxyOption = proxyOption,
                    anonymousUserId = anonymousUserId,
                    anonymousUserIdOverride = anonymousUserIdOverride,
                    appHandlesRedemptionAlert = appHandlesRedemptionAlert,
                    // Registered unconditionally: the native SDK has no runtime setter on
                    // purpose, because a redemption can settle during start(). It sends
                    // nothing when addWebRedemptionListener recorded no callback.
                    redemptionListener = PLYWebRedemptionListener { result ->
                        deliverRedemption(result)
                    },
                )
            }
            .build()

        Purchasely.sdkBridgeVersion = sdkVersion
        Purchasely.appTechnology = PLYAppTechnology.CORDOVA
        Purchasely.start { error: PLYError? ->
            if (error == null) {
                callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, true))
            } else {
                callbackContext.error(error.message ?: "Purchasely SDK not configured")
            }
        }
    }
    //endregion

    private fun getStoresInstances(stores: List<String>): ArrayList<Store> {
        val result = ArrayList<Store>()
        if (stores.contains("Google") && Package.getPackage("io.purchasely.google") != null) {
            try {
                result.add(Class.forName("io.purchasely.google.GoogleStore").newInstance() as Store)
            } catch (e: Exception) {
                Log.e("Purchasely", "Google Store not found :" + e.message, e)
            }
        }
        if (stores.contains("Huawei") && Package.getPackage("io.purchasely.huawei") != null) {
            try {
                result.add(Class.forName("io.purchasely.huawei.HuaweiStore").newInstance() as Store)
            } catch (e: Exception) {
                Log.e("Purchasely", "Huawei Store not found :" + e.message, e)
            }
        }
        if (stores.contains("Amazon") && Package.getPackage("io.purchasely.amazon") != null) {
            try {
                result.add(Class.forName("io.purchasely.amazon.AmazonStore").newInstance() as Store)
            } catch (e: Exception) {
                Log.e("Purchasely", "Amazon Store not found :" + e.message, e)
            }
        }
        return result
    }

    private fun addUserAttributesListener(callbackContext: CallbackContext) {
        attributesCallback = callbackContext
        Purchasely.userAttributeListener = object: UserAttributeListener {
            override fun onUserAttributeSet(
                key: String,
                type: PLYUserAttributeType,
                value: Any,
                source: PLYUserAttributeSource
            ) {
                val map = HashMap<String, Any?>()
                map["action"] = "add"
                map["key"] = key
                map["type"] = type.name
                map["value"] = if (value is Date) getUserAttributeValueForCordova(value) else value
                map["source"] = source.name

                val pluginResult = PluginResult(PluginResult.Status.OK, JSONObject(map))
                pluginResult.keepCallback = true
                attributesCallback?.sendPluginResult(pluginResult)
            }

            override fun onUserAttributeRemoved(key: String, source: PLYUserAttributeSource) {
                val map = HashMap<String, Any?>()
                map["action"] = "remove"
                map["key"] = key
                map["source"] = source.name

                val pluginResult = PluginResult(PluginResult.Status.OK, JSONObject(map))
                pluginResult.keepCallback = true
                attributesCallback?.sendPluginResult(pluginResult)
            }
        }
    }

    private fun addEventsListener(callbackContext: CallbackContext) {
        eventsCallback = callbackContext
        Purchasely.eventListener = object: EventListener {
            override fun onEvent(event: PLYEvent) {
                val map = HashMap<String?, Any?>()
                map["name"] = event.name
                map["properties"] = event.properties.toMap()
                val pluginResult = PluginResult(PluginResult.Status.OK, JSONObject(map))
                pluginResult.keepCallback = true
                eventsCallback?.sendPluginResult(pluginResult)
            }
        }
    }

    private fun removeUserAttributesListener() {
        attributesCallback = null
        Purchasely.userAttributeListener = null
    }

    private fun removeEventsListener() {
        eventsCallback = null
        Purchasely.eventListener = null
    }

    /**
     * v6.1.0. Record the callback the redemption outcome is routed to.
     *
     * The native [PLYWebRedemptionListener] is registered on the builder chain in [start] (the
     * SDK has no runtime setter, because a redemption can settle during `start()`), so this
     * action only records where to send the outcome. JS must call it BEFORE `start()`.
     */
    private fun addWebRedemptionListener(callbackContext: CallbackContext) {
        // Close the previous stream before replacing it, or its JS closure stays in
        // cordova.callbacks forever. See [releaseCallbackStream].
        releaseCallbackStream(webRedemptionCallback)
        webRedemptionCallback = callbackContext
    }

    private fun removeWebRedemptionListener(callbackContext: CallbackContext) {
        // The native listener stays registered; clearing the callback makes it a no-op.
        releaseCallbackStream(webRedemptionCallback)
        webRedemptionCallback = null
        // Acknowledge the remove itself, so ITS callbackId is freed too. A void action that
        // never answers leaks its own entry exactly like the listener's.
        callbackContext.success()
    }

    /**
     * v6.3.0. Register the one native [UserSubscriptionStatusListener] and record the callback it
     * feeds. Not the single-slot `Purchasely.purchaseListener`: the SDK keeps a list. A second add
     * replaces the JS callback, and the native add runs again so the new callback gets the status
     * call the SDK sends on add.
     */
    private fun addUserSubscriptionStatusListener(callbackContext: CallbackContext) {
        releaseCallbackStream(userSubscriptionStatusCallback)
        userSubscriptionStatusCallback = callbackContext
        Purchasely.removeUserSubscriptionStatusListener(userSubscriptionStatusListener)
        Purchasely.addUserSubscriptionStatusListener(userSubscriptionStatusListener)
    }

    private fun removeUserSubscriptionStatusListener(callbackContext: CallbackContext) {
        Purchasely.removeUserSubscriptionStatusListener(userSubscriptionStatusListener)
        releaseCallbackStream(userSubscriptionStatusCallback)
        userSubscriptionStatusCallback = null
        callbackContext.success()
    }

    /** v6.4.0. A second add replaces the JS callback: the SDK has one form listener. */
    private fun addFormListener(callbackContext: CallbackContext) {
        releaseCallbackStream(formCallback)
        formCallback = callbackContext
        Purchasely.formListener = formListener
    }

    private fun removeFormListener(callbackContext: CallbackContext) {
        Purchasely.formListener = null
        releaseCallbackStream(formCallback)
        formCallback = null
        callbackContext.success()
    }

    /**
     * Send one settled redemption to the JS listener.
     *
     * Everything the SDK hands over crosses here, so a test can fire a fabricated
     * [PLYWebRedemptionResult] through the real delivery path and assert exactly what
     * Cordova receives: the JSON body, and `keepCallback = true` so the stream stays open
     * for the next redemption.
     *
     * A no-op when no listener is registered, which is why registering the SDK listener
     * unconditionally at `start()` is behaviour-neutral.
     */
    internal fun deliverRedemption(result: PLYWebRedemptionResult) {
        val callback = webRedemptionCallback ?: return
        val pluginResult = PluginResult(
            PluginResult.Status.OK,
            webRedemptionResultToJson(result, Companion::transformSubscriptionToMap)
        )
        pluginResult.keepCallback = true
        callback.sendPluginResult(pluginResult)
    }

    /**
     * End a kept-alive Cordova callback stream, freeing its JavaScript closure.
     *
     * Every result the bridge sends a listener carries `keepCallback = true`, so dropping
     * the native reference alone leaks the JS closure until the WebView reloads. NO_RESULT
     * with `keepCallback = false` is cordova.js's own documented way out: it "is used to
     * remove a callback from the list without calling the callbacks".
     */
    private fun releaseCallbackStream(callback: CallbackContext?) {
        if (callback == null) return
        val terminal = PluginResult(PluginResult.Status.NO_RESULT)
        terminal.keepCallback = false
        callback.sendPluginResult(terminal)
    }

    private fun getAnonymousUserId(callbackContext: CallbackContext) {
        callbackContext.success(Purchasely.anonymousUserId)
    }

    // REC-12 / PAR-04
    private fun isAnonymous(callbackContext: CallbackContext) {
        callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, Purchasely.isAnonymous()))
    }

    private fun userLogin(userId: String?, callbackContext: CallbackContext) {
        if(userId == null) {
            callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, false))
            return
        }

        Purchasely.userLogin(userId) { refresh ->
            callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, refresh))
        }
    }

    // PAR-30: clearUserAttributes defaults to true (matches the JS-side default).
    private fun userLogout(clearUserAttributes: Boolean) {
        Purchasely.userLogout(clearUserAttributes)
    }

    private fun setLogLevel(logLevel: Int) {
        // CDV-W-13: values()[logLevel] throws ArrayIndexOutOfBoundsException for an
        // out-of-range value, uncaught by execute()'s JSONException-only catch. Reuse the
        // already-bounded helper start() relies on.
        Purchasely.logLevel = logLevelFrom(logLevel)
    }

    private fun setLanguage(language: String?) {
        try {
            Purchasely.language = Locale(language ?: "en")
        } catch (e: Exception) {
            Purchasely.language = Locale.getDefault()
        }
    }

    private fun allowDeeplink(allow: Boolean) {
        Purchasely.allowDeeplink = allow
    }

    private fun allowCampaigns(allow: Boolean) {
        Purchasely.allowCampaigns = allow
    }

    private fun setThemeMode(mode: Int) {
        Purchasely.setThemeMode(PLYThemeMode.values()[mode])
    }

    private fun setAttribute(attribute: Int, value: String?) {
        if(value == null) return

        val attributeKey = when (attribute) {
            CordovaPLYAttribute.firebase_app_instance_id.ordinal -> Attribute.FIREBASE_APP_INSTANCE_ID
            CordovaPLYAttribute.airship_channel_id.ordinal -> Attribute.AIRSHIP_CHANNEL_ID
            CordovaPLYAttribute.airship_user_id.ordinal -> Attribute.AIRSHIP_USER_ID
            CordovaPLYAttribute.batch_installation_id.ordinal -> Attribute.BATCH_INSTALLATION_ID
            CordovaPLYAttribute.adjust_id.ordinal -> Attribute.ADJUST_ID
            CordovaPLYAttribute.appsflyer_id.ordinal -> Attribute.APPSFLYER_ID
            CordovaPLYAttribute.mixpanel_distinct_id.ordinal -> Attribute.MIXPANEL_DISTINCT_ID
            CordovaPLYAttribute.clever_tap_id.ordinal -> Attribute.CLEVER_TAP_ID
            CordovaPLYAttribute.sendinblueUserEmail.ordinal -> Attribute.SENDINBLUE_USER_EMAIL
            CordovaPLYAttribute.iterableUserEmail.ordinal -> Attribute.ITERABLE_USER_EMAIL
            CordovaPLYAttribute.iterableUserId.ordinal -> Attribute.ITERABLE_USER_ID
            CordovaPLYAttribute.atInternetIdClient.ordinal -> Attribute.AT_INTERNET_ID_CLIENT
            CordovaPLYAttribute.mParticleUserId.ordinal -> Attribute.MPARTICLE_USER_ID
            CordovaPLYAttribute.customerioUserId.ordinal -> Attribute.CUSTOMERIO_USER_ID
            CordovaPLYAttribute.customerioUserEmail.ordinal -> Attribute.CUSTOMERIO_USER_EMAIL
            CordovaPLYAttribute.branchUserDeveloperIdentity.ordinal -> Attribute.BRANCH_USER_DEVELOPER_IDENTITY
            CordovaPLYAttribute.amplitudeUserId.ordinal -> Attribute.AMPLITUDE_USER_ID
            CordovaPLYAttribute.amplitudeDeviceId.ordinal -> Attribute.AMPLITUDE_DEVICE_ID
            CordovaPLYAttribute.moengageUniqueId.ordinal -> Attribute.MOENGAGE_UNIQUE_ID
            CordovaPLYAttribute.oneSignalExternalId.ordinal -> Attribute.ONESIGNAL_EXTERNAL_ID
            CordovaPLYAttribute.batchCustomUserId.ordinal -> Attribute.BATCH_CUSTOM_USER_ID
            CordovaPLYAttribute.oneSignalUserId.ordinal -> Attribute.ONESIGNAL_USER_ID
            CordovaPLYAttribute.pianoVisitorId.ordinal -> Attribute.PIANO_VISITOR_ID
            else -> null
        }

        attributeKey?.let {
            Purchasely.setAttribute(attribute = it, value = value)
        }
    }

    //region Default presentation dismiss handler
    private fun setDefaultPresentationDismissHandler(callbackContext: CallbackContext) {
        defaultCallback = callbackContext
        Purchasely.setDefaultPresentationDismissHandler { outcome: PLYPresentationOutcome ->
            val pluginResult = PluginResult(PluginResult.Status.OK, JSONObject(outcomeToMap(outcome)))
            pluginResult.keepCallback = true
            defaultCallback?.sendPluginResult(pluginResult)
        }
    }
    //endregion

    private fun purchasedSubscription(callbackContext: CallbackContext) {
        Purchasely.purchaseListener = object : PurchaseListener {
            override fun onPurchaseStateChanged(state: State) {
                if (state is State.PurchaseComplete || state is State.RestorationComplete) {
                    val pluginResult = PluginResult(PluginResult.Status.OK, "")
                    pluginResult.keepCallback = true
                    callbackContext.sendPluginResult(pluginResult)
                }
            }

        }
    }

    private fun synchronize(callbackContext: CallbackContext) {
        Purchasely.synchronize(
            onSuccess = {
                callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, true))
            },
            onError = { error ->
                callbackContext.error(error?.message ?: "Synchronization failed")
            }
        )
    }

    private fun userDidConsumeSubscriptionContent() {
        Purchasely.userDidConsumeSubscriptionContent()
    }

    //region Presentation lifecycle
    // v6: the presentation activities are gone. A presentation is built via the
    // builder DSL, preloaded, then displayed. `displayMode` maps to a PLYTransition.
    private fun presentPresentationWithIdentifier(
        presentationVendorId: String?,
        contentId: String?,
        transition: JSONObject?,
        callbackContext: CallbackContext
    ) {
        displayPresentation(
            screenId = presentationVendorId,
            placementId = null,
            contentId = contentId,
            transition = transition,
            callbackContext = callbackContext
        )
    }

    private fun presentPresentationForPlacement(
        placementVendorId: String?,
        contentId: String?,
        transition: JSONObject?,
        callbackContext: CallbackContext
    ) {
        displayPresentation(
            screenId = null,
            placementId = placementVendorId,
            contentId = contentId,
            transition = transition,
            callbackContext = callbackContext
        )
    }

    // v6: present the default (audience-targeted) presentation — no placement/screen id.
    private fun presentPresentationForDefault(
        contentId: String?,
        transition: JSONObject?,
        callbackContext: CallbackContext
    ) {
        displayPresentation(
            screenId = null,
            placementId = null,
            contentId = contentId,
            transition = transition,
            callbackContext = callbackContext
        )
    }

    private fun displayPresentation(
        screenId: String?,
        placementId: String?,
        contentId: String?,
        transition: JSONObject?,
        callbackContext: CallbackContext
    ) {
        launch {
            try {
                val builder = PLYPresentationBase.builder().apply {
                    when {
                        placementId != null -> this.placementId(placementId)
                        screenId != null -> this.screenId(screenId)
                        // else: default (audience-targeted) source — no id
                    }
                    contentId(contentId)
                    // v6: stream the presentation lifecycle to the JS callback via keep-alive
                    // envelopes; the dismiss outcome is delivered as the final (non-kept)
                    // result, resolved directly against this invocation's own callbackContext
                    // (CDV-W-07: no shared/global callback slot, so overlapping present* calls
                    // can never cross-wire, matching iOS's per-invocation closure capture).
                    onPresented { presentation, error ->
                        val env = mutableMapOf<String, Any?>("event" to "presented")
                        presentation?.let { env["presentation"] = presentationToMap(it) }
                        error?.let { env["error"] = it.message }
                        val r = PluginResult(PluginResult.Status.OK, JSONObject(env))
                        r.keepCallback = true
                        callbackContext.sendPluginResult(r)
                    }
                    onCloseRequested {
                        val r = PluginResult(PluginResult.Status.OK, JSONObject(mapOf("event" to "closeRequested")))
                        r.keepCallback = true
                        callbackContext.sendPluginResult(r)
                    }
                }
                val loaded = builder.build().preload()
                displayedPresentation = loaded
                loaded.display(cordova.activity, transitionFromMap(transition)) { outcome ->
                    callbackContext.success(JSONObject(outcomeToMap(outcome)))
                }
            } catch (t: Throwable) {
                callbackContext.error(t.message ?: "Unable to present presentation")
            }
        }
    }

    private fun fetchPresentation(
        placementId: String?,
        presentationId: String?,
        contentId: String?,
        callbackContext: CallbackContext) {
        launch {
            try {
                // Synthetic handle so presentPresentation can re-display this preloaded
                // presentation. Private re-display key: `fetchId`, NOT `id` -- `screenId`
                // (already set by presentationToMap) is the sole authoritative public
                // identifier. Generated up front so the onPresented/onCloseRequested closures
                // below can capture it -- the native SDK fixes those on the builder, before
                // preload(), so they must be seeded here rather than at re-display time.
                val handle = "ply_fetch_${System.nanoTime()}"
                val builder = PLYPresentationBase.builder().apply {
                    when {
                        placementId != null -> this.placementId(placementId)
                        presentationId != null -> this.screenId(presentationId)
                        // else: neither id → the default (audience-targeted) presentation
                    }
                    contentId(contentId)
                    // v6: these fire on whichever invocation ends up re-displaying this
                    // presentation (via presentPresentation), not this fetch call -- resolve the
                    // live CallbackContext from lifecycleCallbacks lazily, at fire time, instead
                    // of capturing this fetch's own (long-finished) callbackContext. If nothing
                    // is registered yet (fired before any display), it's a silent no-op: there is
                    // no invocation to observe it.
                    onPresented { presentation, error ->
                        val cb = lifecycleCallbacks[handle] ?: return@onPresented
                        val env = mutableMapOf<String, Any?>("event" to "presented")
                        presentation?.let { env["presentation"] = presentationToMap(it) }
                        error?.let { env["error"] = it.message }
                        val r = PluginResult(PluginResult.Status.OK, JSONObject(env))
                        r.keepCallback = true
                        cb.sendPluginResult(r)
                    }
                    onCloseRequested {
                        val cb = lifecycleCallbacks[handle] ?: return@onCloseRequested
                        val r = PluginResult(PluginResult.Status.OK, JSONObject(mapOf("event" to "closeRequested")))
                        r.keepCallback = true
                        cb.sendPluginResult(r)
                    }
                }
                val loaded = builder.build().preload()
                loadedPresentations[handle] = loaded
                val map = presentationToMap(loaded).toMutableMap()
                map["fetchId"] = handle
                callbackContext.success(JSONObject(map))
            } catch (t: Throwable) {
                callbackContext.error(t.message ?: "Unable to fetch presentation")
            }
        }
    }

    private fun presentPresentation(presentationMap: JSONObject?,
                            transition: JSONObject?,
                            loadingBackgroundColor: String?,
                            callbackContext: CallbackContext) {
        if (presentationMap == null) {
            callbackContext.error("presentation cannot be null")
            return
        }

        // Private re-display key: `fetchId` (see fetchPresentation above). `id` is tolerated
        // as an internal belt-and-braces fallback only -- never a documented public key.
        val handle = when {
            presentationMap.has("fetchId") -> presentationMap.optString("fetchId")
            presentationMap.has("id") -> presentationMap.optString("id")
            else -> null
        }
        val loaded = handle?.let { loadedPresentations[it] }
        if (loaded == null || handle == null) {
            callbackContext.error("presentation cannot be found")
            return
        }

        displayedPresentation = loaded

        // TODO(v6-verify): loadingBackgroundColor cannot be applied to an already-preloaded
        // presentation in v6 (colors are builder options set before preload).
        //
        // v6: onPresented/onCloseRequested were seeded on the builder back in
        // fetchPresentation() (fixed at build time, before preload -- the native SDK doesn't
        // allow setting them later) and resolve their live CallbackContext from
        // lifecycleCallbacks lazily, at fire time. Register THIS invocation's callbackContext
        // under `handle` before triggering display() so those events reach it, matching the
        // direct present* path's envelopes exactly (same event/presentation/error keys,
        // keepCallback=true). Confirmed against the native SDK sources: display(callback) only
        // replaces onDismissed, never onPresented/onCloseRequested (PLYPresentationBase.
        // dispatchDisplay).
        //
        // CDV-W-07: resolve directly against this invocation's own callbackContext (no shared
        // slot). Remove the registration as soon as this invocation's dismiss outcome is
        // delivered, or immediately on any early-return error below -- otherwise a failed
        // display leaves a stale entry routing future lifecycle events to a callback that will
        // never fire again.
        lifecycleCallbacks[handle] = callbackContext

        val activity = cordova.activity
        if (activity == null) {
            lifecycleCallbacks.remove(handle)
            callbackContext.error("No activity available to display presentation")
            return
        }
        activity.runOnUiThread {
            loaded.display(activity, transitionFromMap(transition)) { outcome ->
                lifecycleCallbacks.remove(handle)
                callbackContext.success(JSONObject(outcomeToMap(outcome)))
            }
        }
    }

    // Runs a native call on the presentation kept by fetchPresentation. args[0] is the presentation
    // JS sent back (its private `fetchId`); no kept presentation answers ARG_INVALID.
    private fun withLoadedPresentation(
        action: String,
        args: JSONArray,
        callbackContext: CallbackContext,
        call: (PLYPresentationBase.Loaded) -> Unit
    ) {
        val loaded = args.optJSONObject(0)?.optString("fetchId")?.let { loadedPresentations[it] }
        if (loaded == null) {
            callbackContext.error(JSONObject(mapOf(
                "code" to "ARG_INVALID",
                "message" to "$action: no loaded presentation, pass a presentation returned by preload()"
            )))
            return
        }
        call(loaded)
        callbackContext.success()
    }

    // v6: stop receiving default (campaign/deeplink) presentation dismiss outcomes.
    private fun removeDefaultPresentationDismissHandler(callbackContext: CallbackContext) {
        // Android's setter is non-null; install a no-op handler and drop the JS callback
        // so default (campaign/deeplink) dismiss outcomes are no longer forwarded.
        Purchasely.setDefaultPresentationDismissHandler { }
        defaultCallback = null
        callbackContext.success()
    }

    // Maps the JS transition object to a v6 PLYTransition. Shape:
    //   { type, dismissible?, width?: {type,value}, height?: {type,value} }
    // width is popin-only; height drives drawer+popin. Null → surface default.
    private fun transitionFromMap(map: JSONObject?): PLYTransition? {
        if (map == null) return null
        val type = when (map.optString("type")) {
            "fullScreen" -> PLYTransitionType.FULLSCREEN
            "push" -> PLYTransitionType.PUSH
            "modal" -> PLYTransitionType.MODAL
            "drawer" -> PLYTransitionType.DRAWER
            "popin" -> PLYTransitionType.POPIN
            "inlinePaywall" -> PLYTransitionType.INLINE_PAYWALL
            else -> return null
        }
        return PLYTransition(
            type = type,
            width = dimensionFromMap(map.optJSONObject("width")),
            height = dimensionFromMap(map.optJSONObject("height")),
            dismissible = map.optBoolean("dismissible", true)
        )
    }

    // { type: 'pixel'|'percentage', value: Number } → PLYTransitionDimension. Null when absent.
    private fun dimensionFromMap(map: JSONObject?): PLYTransitionDimension? {
        if (map == null || !map.has("value")) return null
        val value = map.optDouble("value").toFloat()
        val type = if (map.optString("type") == "pixel") PLYDimensionType.PIXEL else PLYDimensionType.PERCENTAGE
        return PLYTransitionDimension(type, value)
    }

    private fun closePresentation(callbackContext: CallbackContext) {
        Purchasely.closeAllScreens()
        displayedPresentation = null
        callbackContext.success()
    }

    private fun backPresentation(callbackContext: CallbackContext) {
        cordova.activity?.runOnUiThread { displayedPresentation?.back() }
        callbackContext.success()
    }
    //endregion

    private fun restoreAllProducts(callbackContext: CallbackContext) {
        Purchasely.restoreAllProducts(
            onSuccess = {
                callbackContext.success()
            },
            onError = { plyError: PLYError? ->
                callbackContext.error(plyError?.message)
            }
        )
    }

    // PAR-29: invalidateCache defaults to false (exposed from JS; was hardcoded true).
    private fun userSubscriptions(invalidateCache: Boolean, callbackContext: CallbackContext) {
        launch {
            try {
                val list = Purchasely.userSubscriptions(invalidateCache)
                callbackContext.success(transformSubscriptionsToJson(list))
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    private fun userSubscriptionsHistory(invalidateCache: Boolean, callbackContext: CallbackContext) {
        launch {
            try {
                val list = Purchasely.userSubscriptionsHistory(invalidateCache)
                callbackContext.success(transformSubscriptionsToJson(list))
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    private fun transformSubscriptionsToJson(list: List<PLYSubscriptionData>): JSONArray {
        val result = JSONArray()
        for (data in list) {
            result.put(JSONObject(transformSubscriptionToMap(data)))
        }
        return result
    }

    private fun handleDeeplink(deeplink: String?, callbackContext: CallbackContext) {
        if (deeplink == null) {
            callbackContext.error("Deeplink must not be null")
            return
        }
        val uri = Uri.parse(deeplink)
        callbackContext.sendPluginResult(
            PluginResult(
                PluginResult.Status.OK,
                Purchasely.handleDeeplink(uri, cordova.activity)
            )
        )
    }

    private fun allProducts(callbackContext: CallbackContext) {
        launch {
            try {
                val list = Purchasely.allProducts()
                val result = JSONArray()
                for (product in list) {
                    result.put(JSONObject(normalizeProductPlans(product.toMap())))
                }
                callbackContext.success(result)
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    private fun productWithIdentifier(vendorId: String?, callbackContext: CallbackContext) {
        if(vendorId == null) {
            callbackContext.error("No product found with $vendorId")
            return
        }
        launch {
            try {
                val product: PLYProduct? = Purchasely.product(vendorId)
                if (product != null) {
                    callbackContext.success(JSONObject(normalizeProductPlans(product.toMap())))
                } else {
                    callbackContext.error("No product found with $vendorId")
                }
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    private fun planWithIdentifier(vendorId: String?, callbackContext: CallbackContext) {
        if(vendorId == null) {
            callbackContext.error("No plan found with $vendorId")
            return
        }
        launch {
            try {
                val plan: PLYPlan? = Purchasely.plan(vendorId)
                if (plan != null) {
                    callbackContext.success(JSONObject(transformPlanToMap(plan)))
                } else {
                    callbackContext.error("No plan found with $vendorId")
                }
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    private fun purchaseWithPlanVendorId(
        planVendorId: String?,
        offerId: String?,
        contentId: String?,
        callbackContext: CallbackContext
    ) {
        if(planVendorId == null) {
            callbackContext.error("No plan found with $planVendorId")
            return
        }

        launch {
            try {
                val plyPlan: PLYPlan? = Purchasely.plan(planVendorId)
                if (plyPlan != null) {
                    val offer = plyPlan.promoOffers.firstOrNull { it.vendorId == offerId }
                    Purchasely.purchase(cordova.activity, plyPlan, offer, contentId,
                        onSuccess = { plyPlan1: PLYPlan? ->
                            callbackContext.success(JSONObject(transformPlanToMap(plyPlan1)))
                        },
                        onError = { plyError: PLYError? ->
                            callbackContext.error(plyError?.message)
                        })
                } else {
                    callbackContext.error("No plan found with $planVendorId")
                }
            } catch (e: Exception) {
                callbackContext.error(e.message)
            }
        }
    }

    //region Action interceptor
    // v6: register a JS handler for a single action kind. Each intercept emits an
    // event carrying a unique callbackId; JS replies via completeActionInterceptor.
    private fun registerActionInterceptor(kind: String?, callbackContext: CallbackContext) {
        if (kind == null) return
        val clazz = PLYPresentationAction.fromValue(kind)?.java
        if (clazz == null) {
            Log.w("Purchasely", "Unknown interceptor kind: $kind")
            return
        }
        actionInterceptorCallbacks[kind] = callbackContext
        Purchasely.interceptAction(clazz, object : PLYActionInterceptorCallback {
            override fun onIntercept(
                info: PLYInterceptorInfo,
                action: PLYPresentationAction,
                completion: (PLYInterceptResult) -> Unit
            ) {
                val callback = actionInterceptorCallbacks[kind]
                if (callback == null) {
                    completion(PLYInterceptResult.NOT_HANDLED)
                    return
                }
                // Unique id per intercepted invocation so concurrent intercepts resolve independently.
                val invocationId = "$kind#${++interceptorInvocationCounter}"
                pendingInterceptCompletions[invocationId] = completion

                val map = hashMapOf<String, Any?>(
                    "action" to kind,
                    "callbackId" to invocationId,
                    "info" to mapOf(
                        // TODO(v6-verify): presentationId derived from info.presentation?.screenId;
                        // v6 PLYInterceptorInfo exposes {contentId, presentation}, not a raw id.
                        "contentId" to info.contentId,
                        "presentationId" to info.presentation?.screenId
                    ),
                    "parameters" to (actionPayloadToMap(action) ?: emptyMap<String, Any?>())
                )
                val result = PluginResult(PluginResult.Status.OK, JSONObject(map))
                result.keepCallback = true
                callback.sendPluginResult(result)
            }
        })
    }

    // v6: stop intercepting a single action kind.
    private fun unregisterActionInterceptor(kind: String?) {
        if (kind == null) return
        val clazz = PLYPresentationAction.fromValue(kind)?.java ?: return
        actionInterceptorCallbacks.remove(kind)
        runCatching { Purchasely.removeActionInterceptor(clazz) }.onFailure {
            Log.w("Purchasely", "removeActionInterceptor($kind) failed: ${it.message}")
        }
    }

    private fun actionPayloadToMap(action: PLYPresentationAction): Map<String, Any?>? {
        return when (action) {
            is PLYPresentationAction.Navigate -> mapOf(
                "url" to action.url?.toString(),
                "title" to action.title
            )
            is PLYPresentationAction.Purchase -> mapOf(
                "plan" to transformPlanToMap(action.plan),
                "subscriptionOffer" to action.subscriptionOffer?.toMap(),
                "offer" to action.offer?.let { offer ->
                    mapOf(
                        "vendorId" to offer.vendorId,
                        "storeOfferId" to offer.storeOfferId
                    )
                }
            )
            is PLYPresentationAction.Close -> mapOf("closeReason" to action.closeReason.value)
            is PLYPresentationAction.CloseAll -> mapOf("closeReason" to action.closeReason.value)
            is PLYPresentationAction.OpenPresentation -> mapOf("presentationId" to action.presentationId)
            is PLYPresentationAction.OpenPlacement -> mapOf("placementId" to action.placementId)
            is PLYPresentationAction.WebCheckout -> mapOf(
                "url" to action.url?.toString(),
                "clientReferenceId" to action.clientReferenceId,
                "queryParameterKey" to action.queryParameterKey,
                "webCheckoutProvider" to action.webCheckoutProvider?.name
            )
            else -> null
        }
    }

    // v6: JS reports how an intercepted action was handled, keyed by the invocation id
    // carried on the intercept event. Result is "success"/"failed"/"notHandled".
    private fun completeActionInterceptor(callbackId: String?, result: String?) {
        if (callbackId == null) return
        val completion = pendingInterceptCompletions.remove(callbackId) ?: return
        val plyResult = when (result) {
            "success" -> PLYInterceptResult.SUCCESS
            "failed" -> PLYInterceptResult.FAILED
            else -> PLYInterceptResult.NOT_HANDLED
        }
        val activity = cordova.activity
        if (activity != null) {
            activity.runOnUiThread { completion.invoke(plyResult) }
        } else {
            completion.invoke(plyResult)
        }
    }
    //endregion

    fun setUserAttributeWithStringArray(key: String?, value: JSONArray?, legalBasisString: String?) {
        if(key == null || value == null) return
        val list = mutableListOf<String>()
        for (i in 0 until value.length()) {
            try {
                list.add(value.getString(i))
            } catch (e: JSONException) {
                Log.e("Purchasely", "Error in string array" + e.message, e)
            }
        }
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, list.toTypedArray(), processingLegalBasis)
    }

    fun setUserAttributeWithIntArray(key: String?, value: JSONArray?, legalBasisString: String?) {
        if(key == null || value == null) return
        val list = mutableListOf<Int>()
        for (i in 0 until value.length()) {
            try {
                list.add(value.getInt(i))
            } catch (e: JSONException) {
                Log.e("Purchasely", "Error in int array" + e.message, e)
            }
        }
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, list.toTypedArray(), processingLegalBasis)
    }

    fun setUserAttributeWithDoubleArray(key: String?, value: JSONArray?, legalBasisString: String?) {
        if (key == null || value == null) return
        val list = mutableListOf<Float>()
        for (i in 0 until value.length()) {
            try {
                list.add(value.getDouble(i).toFloat())
            } catch (e: JSONException) {
                Log.e("Purchasely", "Error in double array: ${e.message}", e)
            }
        }
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, list.toTypedArray(), processingLegalBasis)
    }

    fun setUserAttributeWithBooleanArray(key: String?, value: JSONArray?, legalBasisString: String?) {
        if(key == null || value == null) return
        val list = mutableListOf<Boolean>()
        for (i in 0 until value.length()) {
            try {
                list.add(value.getBoolean(i))
            } catch (e: JSONException) {
                Log.e("Purchasely", "Error in boolean array" + e.message, e)
            }
        }
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, list.toTypedArray(), processingLegalBasis)
    }

    fun setUserAttributeWithString(key: String?, value: String?, legalBasisString: String?) {
        if(key == null || value == null) return
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, value, processingLegalBasis)
    }

    fun setUserAttributeWithInt(key: String?, value: Int?, legalBasisString: String?) {
        if(key == null || value == null) return
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, value, processingLegalBasis)
    }

    fun setUserAttributeWithDouble(key: String?, value: Double?, legalBasisString: String?) {
        if(key == null || value == null) return
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, value.toFloat(), processingLegalBasis)
    }

    fun setUserAttributeWithBoolean(key: String?, value: Boolean?, legalBasisString: String?) {
        if(key == null || value == null) return
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        Purchasely.setUserAttribute(key, value, processingLegalBasis)
    }

    fun setUserAttributeWithDate(key: String?, value: String?, legalBasisString: String?) {
        if(key == null || value == null) return
        val processingLegalBasis = when (legalBasisString?.uppercase()) {
            "ESSENTIAL" -> PLYDataProcessingLegalBasis.ESSENTIAL
            else -> PLYDataProcessingLegalBasis.OPTIONAL
        }
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX", Locale.getDefault())
        } else {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault())
        }
        format.timeZone = TimeZone.getTimeZone("GMT")
        val calendar = Calendar.getInstance()
        try {
            format.parse(value)?.let {
                calendar.time = it
            }
            Purchasely.setUserAttribute(key, calendar.time, processingLegalBasis)
        } catch (e: Exception) {
            Log.e("Purchasely", "Cannot save date attribute $key", e)
        }
    }

    fun userAttribute(key: String?, callbackContext: CallbackContext) {
        if(key == null) return
        val result = getUserAttributeValueForCordova(Purchasely.userAttribute(key))
        when (result) {
            is JSONArray -> callbackContext.success(result)
            is String -> callbackContext.success(result)
            is Int -> callbackContext.success(result)
            // CDV-W-06: getUserAttributeValueForCordova converts a Float attribute to a Double
            // (to preserve precision); this branch was missing, so reading back any
            // setUserAttributeWithDouble value always fell through to the error case below.
            is Double -> callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, result.toFloat()))
            // CDV-W-09: send a real JSON boolean (matches iOS) instead of 0/1.
            is Boolean -> callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, result))
            else -> callbackContext.error("No user attribute found with $key")
        }
    }

    // REC-12 / PAR-03: bulk read, same per-value conversion as the single-key read above.
    private fun userAttributes(callbackContext: CallbackContext) {
        val result = JSONObject()
        Purchasely.userAttributes().forEach { (key, value) ->
            result.put(key, getUserAttributeValueForCordova(value))
        }
        callbackContext.success(result)
    }

    // REC-12 / PAR-02
    private fun incrementUserAttribute(key: String?, value: Int) {
        if (key == null) return
        Purchasely.incrementUserAttribute(key, value)
    }

    private fun decrementUserAttribute(key: String?, value: Int) {
        if (key == null) return
        Purchasely.decrementUserAttribute(key, value)
    }

    fun clearUserAttribute(key: String?) {
        if(key == null) return
        Purchasely.clearUserAttribute(key)
    }

    fun clearUserAttributes() {
        Purchasely.clearUserAttributes()
    }

    fun clearBuiltInAttributes() {
        Purchasely.clearBuiltInAttributes()
    }

    // PAR-07
    private fun getBuiltInAttributes(callbackContext: CallbackContext) {
        val result = JSONObject()
        Purchasely.getBuiltInAttributes().forEach { (key, value) ->
            result.put(key, getUserAttributeValueForCordova(value))
        }
        callbackContext.success(result)
    }

    private fun getBuiltInAttribute(key: String?, callbackContext: CallbackContext) {
        if (key == null) {
            callbackContext.success()
            return
        }
        val value = getUserAttributeValueForCordova(Purchasely.getBuiltInAttribute(key))
        when (value) {
            is JSONArray -> callbackContext.success(value)
            is JSONObject -> callbackContext.success(value)
            is String -> callbackContext.success(value)
            is Int -> callbackContext.success(value)
            is Double -> callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, value.toFloat()))
            is Boolean -> callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, value))
            // No attribute for this key: resolve success with no value (undefined in JS),
            // matching iOS's nullable id? return.
            else -> callbackContext.success()
        }
    }

    private fun isEligibleForIntroOffer(planId: String?, callbackContext: CallbackContext) {
        launch {
            try {
                val plan = Purchasely.plan(planId ?: "")
                val eligible = plan?.isEligibleToOffer(null) ?: false
                callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, eligible))
            } catch (e: Exception) {
                callbackContext.error(e.message ?: "Unable to fetch plan")
            }
        }
    }

    // REC-04: iOS-only feature (StoreKit promotional offer signing). No error on Android by
    // design (Kevin's call) -- signPromotionalOffer resolves as a no-op success so shared JS
    // calling it unconditionally on both platforms doesn't have to special-case Android.
    private fun signPromotionalOffer(storeProductId: String?, storeOfferId: String?, callbackContext: CallbackContext) {
        callbackContext.success()
    }

    // PAR-05: Dynamic Offerings. Payload keys (reference/planVendorId/offerVendorId) match
    // the Cordova JS↔native contract (not the native SDK's own reference/planId/offerId
    // property names on PLYDynamicOffering).
    private fun setDynamicOffering(reference: String?, planVendorId: String?, offerVendorId: String?, callbackContext: CallbackContext) {
        if (reference == null || planVendorId == null) {
            callbackContext.error("reference and planVendorId are required")
            return
        }
        Purchasely.setDynamicOffering(reference, planVendorId, offerVendorId) { success ->
            callbackContext.sendPluginResult(PluginResult(PluginResult.Status.OK, success))
        }
    }

    private fun getDynamicOfferings(callbackContext: CallbackContext) {
        Purchasely.getDynamicOfferings { offerings ->
            val result = JSONArray()
            offerings.forEach { offering ->
                result.put(JSONObject(mapOf(
                    "reference" to offering.reference,
                    "planVendorId" to offering.planId,
                    "offerVendorId" to (offering.offerId ?: JSONObject.NULL)
                )))
            }
            callbackContext.success(result)
        }
    }

    private fun removeDynamicOffering(reference: String?) {
        if (reference == null) return
        Purchasely.removeDynamicOffering(reference)
    }

    private fun clearDynamicOfferings() {
        Purchasely.clearDynamicOfferings()
    }

    private fun revokeDataProcessingConsent(purposes: JSONArray?) {
        if(purposes == null) return
        var mappedPurposes = mutableSetOf<PLYDataProcessingPurpose>()
        for (i in 0 until purposes.length()) {
            try {
                when (purposes.getString(i)) {
                    "ALL_NON_ESSENTIALS" -> {
                        mappedPurposes = mutableSetOf(PLYDataProcessingPurpose.AllNonEssentials)
                        break
                    }
                    "ANALYTICS" -> mappedPurposes.add(PLYDataProcessingPurpose.Analytics)
                    "IDENTIFIED_ANALYTICS" -> mappedPurposes.add(PLYDataProcessingPurpose.IdentifiedAnalytics)
                    "CAMPAIGNS" -> mappedPurposes.add(PLYDataProcessingPurpose.Campaigns)
                    "PERSONALIZATION" -> mappedPurposes.add(PLYDataProcessingPurpose.Personalization)
                    "THIRD_PARTY_INTEGRATIONS" -> mappedPurposes.add(PLYDataProcessingPurpose.ThirdPartyIntegrations)
                    "SUPPORT_INVESTIGATION" -> mappedPurposes.add(PLYDataProcessingPurpose.SupportInvestigation)
                }
            } catch (e: JSONException) {
                Log.e("Purchasely", "Error in string array" + e.message, e)
            }
        }
        Purchasely.revokeDataProcessingConsent(mappedPurposes)
    }

    // Custom event. The terminal result closes the JS callback; the event itself is fire-and-forget.
    private fun emit(name: String?, properties: JSONObject?, callbackContext: CallbackContext) {
        if (name.isNullOrEmpty()) {
            callbackContext.error("name is required")
            return
        }
        // The name goes through as given: getStringFromJson would read the name "null" as missing.
        Purchasely.emit(name, customEventProperties(properties))
        callbackContext.success()
    }

    fun setDebugMode(enabled: Boolean) {
        Purchasely.debugMode = enabled
    }

    companion object {
        var defaultCallback: CallbackContext? = null
        var eventsCallback: CallbackContext? = null
        var attributesCallback: CallbackContext? = null
        var webRedemptionCallback: CallbackContext? = null
        var userSubscriptionStatusCallback: CallbackContext? = null

        // The one native status listener. In the companion, like the callback it reads lazily, so a
        // page reload that adds again does not stack a second one.
        private val userSubscriptionStatusListener = UserSubscriptionStatusListener { status ->
            val callback = userSubscriptionStatusCallback ?: return@UserSubscriptionStatusListener
            val result = PluginResult(
                PluginResult.Status.OK,
                userSubscriptionStatusToJson(status, Companion::transformSubscriptionToMap)
            )
            result.keepCallback = true
            callback.sendPluginResult(result)
        }

        var formCallback: CallbackContext? = null

        // In the companion, like the callback it reads lazily: see userSubscriptionStatusListener.
        internal val formListener = object : FormListener {
            override fun onFormSubmitted(formId: String, values: Map<String, Any>, presentation: PLYPresentation?) {
                val callback = formCallback ?: return
                val body = JSONObject()
                    .put("formId", formId)
                    .put("values", getUserAttributeValueForCordova(values))
                    .put("presentation", presentation?.let { JSONObject(presentationToMap(it)) } ?: JSONObject.NULL)
                val result = PluginResult(PluginResult.Status.OK, body)
                result.keepCallback = true
                callback.sendPluginResult(result)
            }
        }

        // Serializes a v6 PLYPresentationOutcome to the wire contract. `result` is kept as an
        // int (PurchaseResult 0/1/2) for back-compat with the pre-6.0 JS layer.
        fun outcomeToMap(outcome: PLYPresentationOutcome): Map<String?, Any?> {
            val result = when (outcome.purchaseResult?.name?.lowercase(Locale.US)) {
                "purchased" -> 0
                "cancelled" -> 1
                "restored" -> 2
                else -> 1 // no purchase (plain dismiss) → cancelled
            }
            val map = HashMap<String?, Any?>()
            map["result"] = result
            // v6: also expose the string purchaseResult ('purchased'|'cancelled'|'restored'|null)
            // alongside the legacy int `result`, matching the Flutter outcome contract.
            map["purchaseResult"] = outcome.purchaseResult?.name?.lowercase(Locale.US)
            // CDV-W-05: transformPlanToMap(null) returns {} (not null), so setting the key
            // unconditionally made a naive `if (outcome.plan)` truthy check on Android but
            // falsy (key omitted) on iOS for the same no-purchase dismissal. Omit the key
            // entirely when there is no plan, matching iOS.
            outcome.plan?.let { map["plan"] = transformPlanToMap(it) }
            map["closeReason"] = outcome.closeReason?.value
            map["error"] = outcome.error?.message
            map["presentation"] = outcome.presentation?.let { presentationToMap(it) }
            return map
        }

        fun presentationToMap(p: PLYPresentationBase.Loaded): Map<String, Any?> {
            return mapOf(
                "screenId" to p.screenId,
                "placementId" to p.placementId,
                "contentId" to p.contentId,
                "audienceId" to p.audienceId,
                "abTestId" to p.abTestId,
                "abTestVariantId" to p.abTestVariantId,
                "campaignId" to p.campaignId,
                "flowId" to p.flowId,
                "language" to p.language,
                "type" to p.type.ordinal,
                "height" to p.height,
                "plans" to p.plans.map { presentationPlanToMap(it) }
            )
        }

        private fun presentationPlanToMap(plan: PLYPresentationPlan): Map<String, Any?> {
            return mapOf(
                "planVendorId" to plan.planVendorId,
                "storeProductId" to plan.storeProductId,
                "basePlanId" to plan.basePlanId,
                "offerId" to plan.storeOfferId
            )
        }

        // These three live in the companion, not on the instance, so that
        // `Companion::transformSubscriptionToMap` is an UNBOUND reference. The SDK keeps
        // the redemption listener in a static (Purchasely.webRedemptionListener), so a
        // bound reference would keep the plugin, its Activity and its WebView reachable
        // for as long as that static holds the lambda. None of them touches instance state.
        // Hardening for the upcoming rc.4 native release: PLYPlan.toMap()'s raw "type" entry is
        // moving from an ordinal (Int) to the DistributionType name (String). transformPlanToMap
        // already overwrites "type" explicitly wherever it's used, but allProducts/
        // productWithIdentifier/the subscription's nested "product" field pass product.toMap()
        // straight through -- normalize those raw plan entries so the JS PlanType contract
        // (an ordinal) stays stable across both native formats. Both formats resolve to the same
        // ordinal since DistributionType's declared order already matches Purchasely.PlanType.
        private fun normalizePlanTypeOrdinal(raw: Any?): Int? = when (raw) {
            is Number -> raw.toInt()
            is String -> runCatching { DistributionType.valueOf(raw).ordinal }.getOrNull()
            else -> null
        }

        private fun normalizeProductPlans(map: Map<String, Any?>): Map<String, Any?> {
            val plans = map["plans"] as? List<*> ?: return map
            val normalized = plans.map { plan ->
                val planMap = plan as? Map<*, *> ?: return@map plan
                HashMap(planMap).apply { this["type"] = normalizePlanTypeOrdinal(this["type"]) }
            }
            return HashMap(map).apply { this["plans"] = normalized }
        }

        /**
         * Map one [PLYSubscriptionData] to the JS subscription shape.
         *
         * Shared by `userSubscriptions`, `userSubscriptionsHistory` and the web redemption
         * listener, whose `context.subscription` is the same type, so the three report one shape.
         */
        internal fun transformSubscriptionToMap(data: PLYSubscriptionData): Map<String, Any?> {
            return HashMap(data.data.toMap()).apply {
                this["plan"] = transformPlanToMap(data.plan)
                this["product"] = normalizeProductPlans(data.product.toMap())
                this["subscriptionSource"] = subscriptionSourceFor(data.data.storeType)
            }
        }

        private fun transformPlanToMap(plan: PLYPlan?): Map<String?, Any?> {
            if (plan == null) return HashMap()
            val map = HashMap(plan.toMap())
            map["type"] = when (plan.type) {
                DistributionType.RENEWING_SUBSCRIPTION -> DistributionType.RENEWING_SUBSCRIPTION.ordinal
                DistributionType.NON_RENEWING_SUBSCRIPTION -> DistributionType.NON_RENEWING_SUBSCRIPTION.ordinal
                DistributionType.CONSUMABLE -> DistributionType.CONSUMABLE.ordinal
                DistributionType.NON_CONSUMABLE -> DistributionType.NON_CONSUMABLE.ordinal
                DistributionType.UNKNOWN -> DistributionType.UNKNOWN.ordinal
                else -> null
            }
            map["isEligibleForIntroOffer"] = plan.isEligibleToOffer(null)
            return map
        }
    }

    // WARNING: This enum must be strictly identical (same declaration order) to the one in
    // the JS side (Purchasely.js) and iOS's CordovaPLYAttribute typedef.
    enum class CordovaPLYAttribute {
        firebase_app_instance_id,
        airship_channel_id,
        airship_user_id,
        batch_installation_id,
        adjust_id,
        appsflyer_id,
        mixpanel_distinct_id,
        clever_tap_id,
        sendinblueUserEmail,
        iterableUserEmail,
        iterableUserId,
        atInternetIdClient,
        mParticleUserId,
        customerioUserId,
        customerioUserEmail,
        branchUserDeveloperIdentity,
        amplitudeUserId,
        amplitudeDeviceId,
        moengageUniqueId,
        oneSignalExternalId,
        batchCustomUserId,
        oneSignalUserId,
        pianoVisitorId,

        /*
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
            AT_INTERNET_ID_CLIENT: 11,
            MPARTICLE_USER_ID: 12,
            CUSTOMERIO_USER_ID: 13,
            CUSTOMERIO_USER_EMAIL: 14,
            BRANCH_USER_DEVELOPER_IDENTITY: 15,
            AMPLITUDE_USER_ID: 16,
            AMPLITUDE_DEVICE_ID: 17,
            MOENGAGE_UNIQUE_ID: 18,
            ONESIGNAL_EXTERNAL_ID: 19,
            BATCH_CUSTOM_USER_ID: 20,
         */
    }
}

/**
 * Map a native [StoreType] to the `subscriptionSource` wire value.
 *
 * The ordinal IS the wire value, and it matches iOS's `PLYSubscriptionSource` one for one:
 * apple 0, google 1, amazon 2, huawei 3, stripe 4, none 5. Verified against the shipped
 * 6.1.0 artifacts on both platforms, so there is no per-platform translation here.
 *
 * Listed exhaustively on purpose, and `internal` so a unit test drives THIS function
 * rather than re-deriving the mapping. The previous version named four stores and
 * collapsed `NONE` and `WEB_CHECKOUT_STRIPE` into a hardcoded 4, on the stated but FALSE
 * premise that iOS's `None` was 4. It is 5, and 4 is Stripe. So a Web2App subscription
 * reported `none`, and a sourceless one reported Stripe's value. An `else` branch is what
 * let that pass unnoticed; without one, a store type added by a future SDK fails the
 * Kotlin build here instead of silently reporting the wrong source.
 */
internal fun subscriptionSourceFor(storeType: StoreType?): Int? = when (storeType) {
    StoreType.APPLE_APP_STORE -> StoreType.APPLE_APP_STORE.ordinal
    StoreType.GOOGLE_PLAY_STORE -> StoreType.GOOGLE_PLAY_STORE.ordinal
    StoreType.AMAZON_APP_STORE -> StoreType.AMAZON_APP_STORE.ordinal
    StoreType.HUAWEI_APP_GALLERY -> StoreType.HUAWEI_APP_GALLERY.ordinal
    StoreType.STRIPE -> StoreType.STRIPE.ordinal
    StoreType.NONE -> StoreType.NONE.ordinal
    null -> null
}

/**
 * Apply the three 6.1.0 start options to a [Purchasely.Builder].
 *
 * Extracted so a unit test can assert WHICH builder call each resolver state produces. The
 * resolvers were covered on their own, but the branch consuming them was not: swapping the
 * `Clear` and `Set` cases, or inverting the override flag, passed every test in the
 * repository. That branch is the whole point of the release.
 *
 * `Absent` and `Invalid` make NO call, so the SDK keeps whatever it already has. `Clear`
 * calls `proxy(null)`, which is a real native operation and not the same as making no call.
 */
internal fun applyStartOptions(
    builder: Purchasely.Builder,
    proxyOption: PLYProxyOption,
    anonymousUserId: UUID?,
    anonymousUserIdOverride: Boolean,
    appHandlesRedemptionAlert: Boolean,
    redemptionListener: PLYWebRedemptionListener,
) {
    when (proxyOption) {
        is PLYProxyOption.Absent -> {}
        is PLYProxyOption.Invalid -> {}
        is PLYProxyOption.Clear -> builder.proxy(null)
        is PLYProxyOption.Set -> builder.proxy(proxyOption.api)
    }
    anonymousUserId?.let { builder.anonymousUserId(it, anonymousUserIdOverride) }
    builder.webRedemptionListener(appHandlesRedemptionAlert, redemptionListener)
}

/**
 * How the `proxy` start option resolves. Purchasely 6.1.0.
 *
 * The three JS states are not interchangeable, and a fourth case exists for a value that
 * will not convert to a URI. Collapsing [Absent] into [Clear] would turn every start into
 * an implicit clear; collapsing [Clear] into [Absent] would make a clear silently do
 * nothing.
 */
internal sealed class PLYProxyOption {
    /** The key is absent. Make no native call: leave the current setting untouched. */
    object Absent : PLYProxyOption()

    /** The key is present and null. Call `proxy(null)` to clear the proxy. */
    object Clear : PLYProxyOption()

    /** The key holds a usable value. Call `proxy(api)`. */
    data class Set(val api: String) : PLYProxyOption()

    /** The key holds a value that will not convert. Log it and make no native call. */
    data class Invalid(val rawValue: String?) : PLYProxyOption()
}

/**
 * Resolve the `proxy` start option.
 *
 * Pure, and `internal` so a unit test drives the real bridge logic instead of a copy.
 *
 * `JSONObject.has` is what separates an absent key from an explicit null, and
 * `JSONObject.isNull` separates the null from a value. `optString` cannot do this on its
 * own: it renders `JSONObject.NULL` as the STRING `"null"`, which is exactly how a clear
 * used to be swallowed into the absent branch.
 *
 * The scheme, the host, and the absence of a query, a fragment and credentials are the
 * native SDK's business: it refuses a bad value with an error log and keeps the production
 * host, and it drops a trailing slash. This only rejects what will not convert at all,
 * which keeps the accepted set the same as the iOS bridge's `NSURL` conversion.
 */
internal fun resolveProxyOption(options: JSONObject): PLYProxyOption {
    if (!options.has("proxy")) return PLYProxyOption.Absent
    if (options.isNull("proxy")) return PLYProxyOption.Clear

    val raw = options.opt("proxy")
    if (raw !is String) return PLYProxyOption.Invalid(raw?.toString())
    // A blank value is refused HERE, to match iOS: `[NSURL URLWithString:@""]` is nil, so
    // the iOS bridge resolves Invalid and never calls native. Leaving it to the SDK would
    // make the two platforms accept different sets of strings for the same option.
    if (raw.isBlank()) return PLYProxyOption.Invalid(raw)
    return try {
        URI(raw)
        PLYProxyOption.Set(raw)
    } catch (e: URISyntaxException) {
        PLYProxyOption.Invalid(raw)
    }
}

/**
 * Flatten a [PLYWebRedemptionResult] to the 5-key shape the JS listener receives.
 * See `addWebRedemptionListener` in www/Purchasely.js for the shape itself.
 *
 * [subscriptionToMap] is injected so a unit test can drive this without constructing an SDK
 * [PLYSubscriptionData]. Production passes the plugin's own `transformSubscriptionToMap`.
 *
 * EVERY NULL IS PUT AS [JSONObject.NULL] EXPLICITLY, and the object is built here rather
 * than returned as a `Map` for the caller to wrap. `JSONObject(Map)` disagrees across
 * implementations: Android's wraps a null and keeps the key, the reference `org.json` DROPS
 * the entry — which would reach JS as `undefined` instead of `null`.
 */
internal fun webRedemptionResultToJson(
    result: PLYWebRedemptionResult,
    subscriptionToMap: (PLYSubscriptionData) -> Map<String, Any?>,
): JSONObject {
    val json = JSONObject()
    when (result) {
        is PLYWebRedemptionResult.Success -> {
            json.put("isSuccess", true)
            val context = result.context
            if (context == null) {
                json.put("context", JSONObject.NULL)
            } else {
                val subscription = context.subscription
                json.put("context", JSONObject().put(
                    "subscription",
                    if (subscription == null) JSONObject.NULL
                    else JSONObject(subscriptionToMap(subscription))
                ))
            }
            json.put("replay", result.replay)
            json.put("errorCode", JSONObject.NULL)
            json.put("errorMessage", JSONObject.NULL)
        }
        is PLYWebRedemptionResult.Failure -> {
            json.put("isSuccess", false)
            json.put("context", JSONObject.NULL)
            // A failure still reports replay, so the shape never changes between branches.
            json.put("replay", false)
            json.put("errorCode", result.errorCode ?: JSONObject.NULL)
            json.put("errorMessage", result.errorMessage ?: JSONObject.NULL)
        }
    }
    return json
}

/**
 * The payload of the user subscription status listener: `{ isActive, reason, subscription }`.
 * `reason` is the enum name, or null for a status call. `subscription` is the object
 * `userSubscriptions()` returns, or null. Nulls are [JSONObject.NULL] for the reason given on
 * [webRedemptionResultToJson].
 */
internal fun userSubscriptionStatusToJson(
    status: PLYUserSubscriptionStatus,
    subscriptionToMap: (PLYSubscriptionData) -> Map<String, Any?>,
): JSONObject = JSONObject()
    .put("isActive", status.isActive)
    .put("reason", status.reason?.name ?: JSONObject.NULL)
    .put("subscription", status.subscription?.let { JSONObject(subscriptionToMap(it)) } ?: JSONObject.NULL)

/**
 * Parse a canonical UUID string, or return null.
 *
 * JS has no UUID type, so an anonymous user id crosses the bridge as a string.
 * `UUID.fromString` is lenient and accepts a short form such as `"1-2-3-4-5"` that the iOS
 * `NSUUID` parser refuses. The round-trip check makes both platforms agree on what
 * "canonical" means, so one id string is accepted, or refused, on both.
 *
 * `internal` so a unit test drives it without an Android logger. The caller logs a refusal.
 */
internal fun parseCanonicalUuid(value: String?): UUID? {
    if (value == null) return null
    val parsed = try {
        UUID.fromString(value)
    } catch (e: IllegalArgumentException) {
        return null
    }
    return if (parsed.toString().equals(value, ignoreCase = true)) parsed else null
}

/**
 * The native `emit` drops `org.json` values, so convert the JS object to kotlinx elements,
 * which it accepts. Integers stay integers. `internal` so a unit test drives it.
 */
internal fun customEventProperties(json: JSONObject?): Map<String, Any?> =
    json?.let { Json.parseToJsonElement(it.toString()).jsonObject } ?: emptyMap()

/**
 * Converts a user or built-in attribute value of the native SDK to a value that a Cordova
 * callback can carry. `internal` so a unit test drives it.
 */
internal fun getUserAttributeValueForCordova(value: Any?): Any? {
    return when (value) {
        is Date -> {
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX", Locale.getDefault())
            } else {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault())
            }
            format.timeZone = TimeZone.getTimeZone("GMT")
            try {
                format.format(value)
            } catch (e: Exception) {
                ""
            }
        }
        is Int -> value
        //awful but to keep same precision so 1.2f = 1.2 double and not 1.20000056
        is Float -> value.toString().toDouble()
        is String -> value
        is Boolean -> value
        is Array<*> -> {
            val jsonArray = JSONArray()
            value.forEach {
                jsonArray.put(getUserAttributeValueForCordova(it))
            }
            jsonArray
        }
        // Keep native JSON types ahead of List and Map so their primitives and explicit nulls survive.
        is JsonArray -> JSONArray(value.toString())
        is JsonObject -> JSONObject(value.toString())
        is List<*> -> JSONArray().apply { value.forEach { put(getUserAttributeValueForCordova(it)) } }
        is Map<*, *> -> JSONObject().apply {
            value.forEach { (k, v) -> if (k != null) put(k.toString(), getUserAttributeValueForCordova(v)) }
        }
        else -> null
    }
}
