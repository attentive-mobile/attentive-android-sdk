package com.attentive.androidsdk.tracking

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.attentive.androidsdk.AttentiveApi
import com.attentive.androidsdk.AttentiveEventTracker
import com.attentive.androidsdk.internal.util.Constants
import com.attentive.androidsdk.internal.util.toJsonEncodedString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import timber.log.Timber

internal class AppLaunchTracker(
    internal val application: Application,
    internal val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle
) : DefaultLifecycleObserver {
    init {
        registerAppLaunchTracker()
        registerActivityCallback()
    }

    val launchEvents = mutableListOf<AttentiveApi.LaunchType>()
    private var hasSentLaunchEvent = false


    override fun onCreate(owner: LifecycleOwner) {
        super.onCreate(owner)
        Timber.d("onCreate")
    }

    override fun onStart(owner: LifecycleOwner) {
        super.onStart(owner)
        Timber.d("onStart")
        AttentiveEventTracker.instance.config?.applicationContext?.let {
            CoroutineScope(Dispatchers.IO).launch {
                AttentiveEventTracker.instance.registerPushToken(it)
            }
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        super.onResume(owner)
        Timber.d("onResume")
    }

    override fun onStop(owner: LifecycleOwner) {
        super.onStop(owner)
        hasSentLaunchEvent = false
    }

    fun registerAppLaunchTracker() {
        Timber.d("Adding lifecycle observer")
        lifecycle.addObserver(this)
        Timber.d("Current state: ${lifecycle.currentState}.")

        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onStart(ProcessLifecycleOwner.get())
        }
    }

    private fun registerActivityCallback() {
        application.registerActivityLifecycleCallbacks(object :
            Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // A recreated activity, or one reopened from Recents, gets its original launch intent
                // back with the flag still set. That push open was already sent.
                val launchedFromHistory =
                    ((activity.intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
                if (savedInstanceState != null || launchedFromHistory) {
                    activity.intent?.removeExtra(LAUNCHED_FROM_NOTIFICATION)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                Timber.d("onActivityStarted")
            }


            override fun onActivityStopped(activity: Activity) {
                launchEvents.clear()
            }

            override fun onActivityResumed(activity: Activity) {
                Timber.d("onActivityResumed")

                // Check in onActivityResumed (not onActivityStarted) because onResume always fires
                // after onNewIntent. This ensures activity.intent is up to date for singleTop/singleTask
                // activities that call setIntent(intent) in onNewIntent().
                // Checked on every resume, not just the first, so taps while the app is open count.
                val extras = activity.intent?.extras
                val wasLaunchedFromNotification =
                    extras?.getBoolean(LAUNCHED_FROM_NOTIFICATION, false) == true

                if (wasLaunchedFromNotification) {
                    Timber.d("Launched from notification")
                    // A tap that starts the session is also the app launch. A tap while the app is open isn't.
                    val includeAppLaunch = !hasSentLaunchEvent
                    hasSentLaunchEvent = true
                    launchEvents.add(AttentiveApi.LaunchType.DIRECT_OPEN)
                    val openData = buildNotificationData(extras)
                    // So later resumes of this activity don't send another DIRECT_OPEN
                    activity.intent?.removeExtra(LAUNCHED_FROM_NOTIFICATION)

                    CoroutineScope(Dispatchers.IO).launch {
                        Timber.d("Sending DIRECT_OPEN")
                        AttentiveEventTracker.instance.sendAppLaunchEvent(
                            AttentiveApi.LaunchType.DIRECT_OPEN,
                            openData,
                            includeAppLaunch,
                        )
                    }
                    return
                }

                // One APP_LAUNCHED per foreground session
                if (hasSentLaunchEvent) return
                hasSentLaunchEvent = true

                CoroutineScope(Dispatchers.IO).launch {
                    Timber.d("Sending APP_LAUNCHED")
                    AttentiveEventTracker.instance.sendAppLaunchEvent(AttentiveApi.LaunchType.APP_LAUNCHED)
                }
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Notification metadata from the launch intent, sent back to the backend with DIRECT_OPEN. */
    internal fun buildNotificationData(extras: Bundle?): Map<String, String> {
        val data = mutableMapOf<String, String>()
        extras?.keySet()?.forEach { key ->
            if (key != LAUNCHED_FROM_NOTIFICATION) {
                data[key] = extras.getString(key).toString()
            }
        }
        data[Constants.Companion.KEY_NOTIFICATION_BODY]?.let {
            data[Constants.Companion.KEY_NOTIFICATION_BODY] = it.toJsonEncodedString()
        }
        data[Constants.Companion.KEY_NOTIFICATION_TITLE]?.let {
            data[Constants.Companion.KEY_NOTIFICATION_TITLE] = it.toJsonEncodedString()
        }
        return data
    }

    companion object {
        val LAUNCHED_FROM_NOTIFICATION = "launched_from_notification"
    }
}
