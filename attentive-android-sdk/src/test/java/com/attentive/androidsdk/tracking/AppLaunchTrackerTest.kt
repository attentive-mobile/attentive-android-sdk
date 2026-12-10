package com.attentive.androidsdk.tracking

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.attentive.androidsdk.AttentiveApi
import com.attentive.androidsdk.AttentiveEventTracker
import com.attentive.androidsdk.internal.util.Constants
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.mockito.Mockito.after
import org.mockito.Mockito.timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class AppLaunchTrackerTest {

    private lateinit var mockApplication: Application
    private lateinit var mockLifecycle: Lifecycle
    private lateinit var mockEventTracker: AttentiveEventTracker
    private lateinit var activityCallback: Application.ActivityLifecycleCallbacks
    private lateinit var tracker: AppLaunchTracker

    @Before
    fun setup() {
        mockApplication = mock()
        mockLifecycle = mock()
        whenever(mockLifecycle.currentState).thenReturn(Lifecycle.State.INITIALIZED)

        mockEventTracker = mock()
        setAttentiveEventTrackerInstance(mockEventTracker)

        tracker = AppLaunchTracker(mockApplication, mockLifecycle)

        val captor = ArgumentCaptor.forClass(Application.ActivityLifecycleCallbacks::class.java)
        Mockito.verify(mockApplication).registerActivityLifecycleCallbacks(captor.capture())
        activityCallback = captor.value

        // Allow any leaked IO coroutines from prior tests to settle, then clear
        Thread.sleep(100)
        Mockito.clearInvocations(mockEventTracker)
    }

    @After
    fun teardown() {
        setAttentiveEventTrackerInstance(null)
    }

    private fun setAttentiveEventTrackerInstance(instance: AttentiveEventTracker?) {
        val field = AttentiveEventTracker::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        field.set(null, instance)
    }

    private fun getHasSentLaunchEvent(): Boolean {
        val field = AppLaunchTracker::class.java.getDeclaredField("hasSentLaunchEvent")
        field.isAccessible = true
        return field.getBoolean(tracker)
    }

    private fun createMockActivity(
        launchedFromNotification: Boolean,
        notificationData: Map<String, String> = emptyMap(),
        intentFlags: Int = 0,
    ): Activity {
        val activity: Activity = mock()
        val intent: Intent = mock()
        val extras: Bundle = mock()
        // Like a real intent, removeExtra clears the flag for later resumes
        var hasNotificationFlag = launchedFromNotification

        whenever(activity.intent).thenReturn(intent)
        whenever(intent.extras).thenReturn(extras)
        whenever(intent.flags).thenReturn(intentFlags)
        whenever(extras.getBoolean(AppLaunchTracker.LAUNCHED_FROM_NOTIFICATION, false))
            .thenAnswer { hasNotificationFlag }
        whenever(intent.removeExtra(AppLaunchTracker.LAUNCHED_FROM_NOTIFICATION)).thenAnswer {
            hasNotificationFlag = false
            null
        }
        whenever(extras.keySet()).thenAnswer {
            notificationData.keys +
                if (hasNotificationFlag) setOf(AppLaunchTracker.LAUNCHED_FROM_NOTIFICATION) else emptySet()
        }
        notificationData.forEach { (key, value) ->
            whenever(extras.getString(key)).thenReturn(value)
        }

        return activity
    }

    // --- Guard behavior tests ---

    @Test
    fun `first onActivityResumed sets guard flag`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        assertTrue("hasSentLaunchEvent should be true after first resume", getHasSentLaunchEvent())
    }

    @Test
    fun `notification tap while app is already in foreground adds DIRECT_OPEN`() {
        // First resume - normal launch
        activityCallback.onActivityResumed(createMockActivity(false))

        // Push tapped while the app is still open
        activityCallback.onActivityResumed(createMockActivity(true))

        assertTrue(
            "A notification tap should be processed even after the first resume",
            tracker.launchEvents.contains(AttentiveApi.LaunchType.DIRECT_OPEN)
        )
    }

    @Test
    fun `process lifecycle onStop resets guard`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        assertTrue(getHasSentLaunchEvent())

        tracker.onStop(mock<LifecycleOwner>())
        assertFalse("Guard should reset after process onStop", getHasSentLaunchEvent())
    }

    @Test
    fun `new foreground session processes event after guard reset`() {
        // First foreground session
        activityCallback.onActivityResumed(createMockActivity(false))
        assertTrue(getHasSentLaunchEvent())

        // Simulate app backgrounding
        tracker.onStop(mock<LifecycleOwner>())
        activityCallback.onActivityStopped(createMockActivity(false))

        // New foreground session with notification
        activityCallback.onActivityResumed(createMockActivity(true))
        assertTrue(getHasSentLaunchEvent())
        assertTrue(
            "Second session should process new events",
            tracker.launchEvents.contains(AttentiveApi.LaunchType.DIRECT_OPEN)
        )
    }

    // --- Event type tests ---

    @Test
    fun `notification intent adds DIRECT_OPEN to launch events`() {
        activityCallback.onActivityResumed(createMockActivity(true))
        assertTrue(tracker.launchEvents.contains(AttentiveApi.LaunchType.DIRECT_OPEN))
    }

    @Test
    fun `normal launch does not add DIRECT_OPEN`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        assertFalse(tracker.launchEvents.contains(AttentiveApi.LaunchType.DIRECT_OPEN))
    }

    // --- Event sending verification ---

    @Test
    fun `normal launch sends APP_LAUNCHED event`() {
        activityCallback.onActivityResumed(createMockActivity(false))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `notification launch sends DIRECT_OPEN event`() {
        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `duplicate resume sends only one event`() {
        activityCallback.onActivityResumed(createMockActivity(false))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(any(), any(), any())
        }

        // Second resume should be blocked by guard
        activityCallback.onActivityResumed(createMockActivity(false))

        runBlocking {
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(any(), any(), any())
        }
    }

    @Test
    fun `notification tap while app is already in foreground sends DIRECT_OPEN`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }

        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `notification tap does not send a second DIRECT_OPEN on a later resume`() {
        val activity = createMockActivity(true)
        activityCallback.onActivityResumed(activity)
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }

        // e.g. after a dialog closes
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(any(), any(), any())
        }
    }

    @Test
    fun `return from background after a notification tap sends APP_LAUNCHED not DIRECT_OPEN`() {
        val activity = createMockActivity(true)
        activityCallback.onActivityResumed(activity)
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }

        tracker.onStop(mock<LifecycleOwner>())
        activityCallback.onActivityStopped(activity)
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `notification data does not carry over between opens`() {
        val first = tracker.buildNotificationData(
            createMockActivity(true, mapOf("first_key" to "a")).intent.extras
        )
        val second = tracker.buildNotificationData(
            createMockActivity(true, mapOf("second_key" to "b")).intent.extras
        )

        assertEquals(mapOf("first_key" to "a"), first)
        assertEquals(mapOf("second_key" to "b"), second)
    }

    @Test
    fun `notification data leaves out the internal launch flag`() {
        val data = tracker.buildNotificationData(
            createMockActivity(true, mapOf("callback_url" to "x")).intent.extras
        )

        assertFalse(data.containsKey(AppLaunchTracker.LAUNCHED_FROM_NOTIFICATION))
        assertEquals("x", data["callback_url"])
    }

    @Test
    fun `cold start from notification sends only DIRECT_OPEN`() {
        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
            verify(mockEventTracker, after(500).never()).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `DIRECT_OPEN payload carries the notification data`() {
        activityCallback.onActivityResumed(
            createMockActivity(true, mapOf("callback_url" to "x", "message_id" to "42"))
        )

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                eq(mapOf("callback_url" to "x", "message_id" to "42")),
                any()
            )
        }
    }

    @Test
    fun `two notification taps in one foreground session send two DIRECT_OPENs with their own data`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        activityCallback.onActivityResumed(createMockActivity(true, mapOf("first_key" to "a")))
        activityCallback.onActivityResumed(createMockActivity(true, mapOf("second_key" to "b")))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                eq(mapOf("first_key" to "a")),
                any()
            )
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                eq(mapOf("second_key" to "b")),
                any()
            )
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `in-app navigation after a notification tap sends no APP_LAUNCHED`() {
        activityCallback.onActivityResumed(createMockActivity(true))
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }

        activityCallback.onActivityResumed(createMockActivity(false))

        runBlocking {
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(any(), any(), any())
        }
    }

    @Test
    fun `return from background without a notification sends APP_LAUNCHED again`() {
        val activity = createMockActivity(false)
        activityCallback.onActivityResumed(activity)
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }

        tracker.onStop(mock<LifecycleOwner>())
        activityCallback.onActivityStopped(activity)
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS).times(2)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `foreground notification tap is sent right away and not again after a return from background`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        val tapped = createMockActivity(true)
        activityCallback.onActivityResumed(tapped)

        // Sent at tap time, not at the next resume
        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }

        tracker.onStop(mock<LifecycleOwner>())
        activityCallback.onActivityStopped(tapped)
        activityCallback.onActivityResumed(tapped)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS).times(2)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
            verify(mockEventTracker, after(500).times(1)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `activity stopped right after a notification tap still sends DIRECT_OPEN`() {
        // The activity can stop, clearing launchEvents, before the IO coroutine runs
        val activity = createMockActivity(true)
        activityCallback.onActivityResumed(activity)
        activityCallback.onActivityStopped(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `notification tap removes the launch flag from the intent`() {
        val activity = createMockActivity(true)
        activityCallback.onActivityResumed(activity)

        verify(activity.intent).removeExtra(AppLaunchTracker.LAUNCHED_FROM_NOTIFICATION)
    }

    @Test
    fun `resume with no intent sends APP_LAUNCHED`() {
        val activity: Activity = mock() // activity.intent returns null
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `resume with an intent but no extras sends APP_LAUNCHED`() {
        val activity: Activity = mock()
        val intent: Intent = mock() // intent.extras returns null
        whenever(activity.intent).thenReturn(intent)
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
        }
    }

    @Test
    fun `notification title and body are JSON-encoded`() {
        val data = tracker.buildNotificationData(
            createMockActivity(
                true,
                mapOf(
                    Constants.KEY_NOTIFICATION_TITLE to "Say \"hi\"",
                    Constants.KEY_NOTIFICATION_BODY to "line1\nline2",
                    "other_key" to "a\"b",
                )
            ).intent.extras
        )

        assertEquals("Say \\\"hi\\\"", data[Constants.KEY_NOTIFICATION_TITLE])
        assertEquals("line1\\nline2", data[Constants.KEY_NOTIFICATION_BODY])
        assertEquals("a\"b", data["other_key"])
    }

    @Test
    fun `notification data is empty when there are no extras`() {
        assertEquals(emptyMap<String, String>(), tracker.buildNotificationData(null))
    }

    // --- App launch event sent with DIRECT_OPEN ---

    @Test
    fun `notification tap that starts the session also sends the app launch`() {
        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                eq(true)
            )
        }
    }

    @Test
    fun `notification tap while app is open does not send another app launch`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                eq(false)
            )
        }
    }

    @Test
    fun `notification tap after return from background sends the app launch`() {
        activityCallback.onActivityResumed(createMockActivity(false))
        tracker.onStop(mock<LifecycleOwner>())
        activityCallback.onActivityResumed(createMockActivity(true))

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                eq(true)
            )
        }
    }

    // --- Recreated activities ---

    @Test
    fun `activity recreated from saved state does not send a stale DIRECT_OPEN`() {
        val activity = createMockActivity(true)
        activityCallback.onActivityCreated(activity, mock<Bundle>())
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
            verify(mockEventTracker, after(500).never()).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `activity reopened from Recents does not send a stale DIRECT_OPEN`() {
        val activity = createMockActivity(true, intentFlags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        activityCallback.onActivityCreated(activity, null)
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.APP_LAUNCHED),
                any(),
                any()
            )
            verify(mockEventTracker, after(500).never()).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                any()
            )
        }
    }

    @Test
    fun `new activity created from a notification tap sends DIRECT_OPEN`() {
        val activity = createMockActivity(true)
        activityCallback.onActivityCreated(activity, null)
        activityCallback.onActivityResumed(activity)

        runBlocking {
            verify(mockEventTracker, timeout(VERIFY_TIMEOUT_MS)).sendAppLaunchEvent(
                eq(AttentiveApi.LaunchType.DIRECT_OPEN),
                any(),
                eq(true)
            )
        }
    }

    private companion object {
        const val VERIFY_TIMEOUT_MS = 5_000L
    }
}
