package com.attentive.androidsdk.tracking

import android.app.Activity
import android.app.Application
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
                //
                // A notification tap is checked on every resume, before the once-per-foreground
                // guard, so a tap while the app is already open still sends DIRECT_OPEN (MSDK-616).
                val extras = activity.intent?.extras
                val wasLaunchedFromNotification =
                    extras?.getBoolean(LAUNCHED_FROM_NOTIFICATION, false) == true

                if (wasLaunchedFromNotification) {
                    Timber.d("Launched from notification")
                    hasSentLaunchEvent = true
                    launchEvents.add(AttentiveApi.LaunchType.DIRECT_OPEN)
                    // Read the notification data before removing the flag, and build a new map for
                    // every open so data from an earlier push can't carry over into this one.
                    val openData = buildNotificationData(extras)
                    // Clear the flag so later resumes of this activity don't send another DIRECT_OPEN
                    activity.intent?.removeExtra(LAUNCHED_FROM_NOTIFICATION)

                    CoroutineScope(Dispatchers.IO).launch {
                        Timber.d("Sending DIRECT_OPEN")
                        AttentiveEventTracker.instance.sendAppLaunchEvent(
                            AttentiveApi.LaunchType.DIRECT_OPEN,
                            openData
                        )
                    }
                    return
                }

                // Only one APP_LAUNCHED per foreground session; repeated resumes (dialogs, in-app
                // navigation) are ignored until the process goes to the background.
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

    /**
     * Copies the notification metadata from the launch intent. The Attentive backend needs it sent
     * back when a notification is tapped. [LAUNCHED_FROM_NOTIFICATION] is internal and is left out.
     */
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
