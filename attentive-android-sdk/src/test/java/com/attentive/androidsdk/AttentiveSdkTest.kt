package com.attentive.androidsdk

import android.app.Application
import android.content.Context
import com.attentive.androidsdk.internal.util.AppInfo
import com.attentive.androidsdk.internal.util.AppInfo.isDebuggable
import com.attentive.androidsdk.inbox.InboxState
import com.attentive.androidsdk.inbox.Style
import com.attentive.androidsdk.internal.identity.IdentitySyncStore
import com.attentive.androidsdk.internal.network.DeleteMessageRequest
import com.attentive.androidsdk.internal.network.DeleteMessageResponse
import com.attentive.androidsdk.internal.network.GetMessagesRequest
import com.attentive.androidsdk.internal.network.InboxMessageDto
import com.attentive.androidsdk.internal.network.InboxResponse
import com.attentive.androidsdk.internal.network.MarkMessagesReadEntry
import com.attentive.androidsdk.internal.network.MarkMessagesReadRequest
import com.attentive.androidsdk.internal.network.MarkMessagesReadResponse
import com.attentive.androidsdk.internal.network.RetrofitInboxApiService
import com.attentive.androidsdk.internal.network.TrackClickRequest
import com.attentive.androidsdk.internal.network.UnreadCountRequest
import com.attentive.androidsdk.internal.network.UnreadCountResponse
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import retrofit2.Response
import com.attentive.androidsdk.internal.util.Constants
import com.attentive.androidsdk.push.TokenProvider
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.stubbing.Answer
import timber.log.Timber
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.whenever
import kotlin.coroutines.cancellation.CancellationException

class AttentiveSdkTest {
    private lateinit var remoteMessage: RemoteMessage
    private lateinit var application: Application
    private lateinit var context: Context
    private lateinit var callback: AttentiveSdk.PushTokenCallback
    private lateinit var factoryMocks: FactoryMocks
    private var mockedAppInfo: MockedStatic<AppInfo>? = null
    private val storedValues = mutableMapOf<String, String>()

    @Before
    fun setUp() {
        remoteMessage = mock(RemoteMessage::class.java)
        application = mock(Application::class.java)
        context = mock(Context::class.java)
        callback = mock(AttentiveSdk.PushTokenCallback::class.java)

        factoryMocks = FactoryMocks.mockFactoryObjects()
        Mockito.doReturn(VISITOR_ID).`when`(factoryMocks.visitorService).visitorId
        Mockito.doReturn(NEW_VISITOR_ID).`when`(factoryMocks.visitorService).createNewVisitorId()
        backPersistentStorageWithMap()

        mockedAppInfo = Mockito.mockStatic(AppInfo::class.java)
        Mockito.`when`(isDebuggable(any())).thenReturn(false)

        // Set push token on the real TokenProvider singleton
        TokenProvider.getInstance().token = PUSH_TOKEN

        // Set _config directly to avoid AttentiveEventTracker.initialize which requires main looper
        setConfig(buildConfig())
        setInboxDeferredForPushToken(false)
    }

    private fun buildConfig(pushEnabled: Boolean = true, inboxEnabled: Boolean = true): AttentiveConfig =
        AttentiveConfig.Builder()
            .domain(DOMAIN)
            .mode(AttentiveConfig.Mode.DEBUG)
            .applicationContext(mock(Application::class.java))
            .pushEnabled(pushEnabled)
            .inboxEnabled(inboxEnabled)
            .build()

    private fun setConfig(config: AttentiveConfig?) {
        val field = AttentiveSdk::class.java.getDeclaredField("_config")
        field.isAccessible = true
        field.set(AttentiveSdk, config)
    }

    /** Resets the pending-fetch flag, which is global state on the AttentiveSdk object. */
    private fun setInboxDeferredForPushToken(deferred: Boolean) {
        val field = AttentiveSdk::class.java.getDeclaredField("inboxDeferredForPushToken")
        field.isAccessible = true
        (field.get(AttentiveSdk) as java.util.concurrent.atomic.AtomicBoolean).set(deferred)
    }

    /**
     * Makes the mocked [PersistentStorage] behave like a real one so the identity-sync record
     * written after a successful `/user-update` is visible to the next read.
     */
    private fun backPersistentStorageWithMap() {
        storedValues.clear()
        Mockito.doAnswer { storedValues[it.getArgument<String>(0)] }
            .`when`(factoryMocks.persistentStorage).read(anyOrNull())
        Mockito.doAnswer { invocation ->
            val key = invocation.getArgument<String?>(0)
            val value = invocation.getArgument<String?>(1)
            if (key != null && value != null) {
                storedValues[key] = value
            }
            null
        }.`when`(factoryMocks.persistentStorage).save(anyOrNull<String>(), anyOrNull<String>())
        Mockito.doAnswer { storedValues.remove(it.getArgument<String>(0)) }
            .`when`(factoryMocks.persistentStorage).delete(anyOrNull())
    }

    @After
    fun tearDown() {
        // Cancel before tearing down state. initializeInbox() launches a fire-and-forget
        // refreshInbox() that captures the mocked inboxApi; if it lands after the mocks close
        // it mutates _inboxState during the next test's setUp and makes assertions
        // order-dependently flaky. Cancel the scope's children (not the SupervisorJob itself,
        // which has to survive for the remaining tests) and join so nothing is in flight.
        val inboxJob = AttentiveSdk.inboxScope.coroutineContext[Job]!!
        inboxJob.cancelChildren()
        runBlocking { inboxJob.children.toList().forEach { it.join() } }

        storedValues.clear()
        factoryMocks.close()
        mockedAppInfo?.close()
        TokenProvider.getInstance().token = null
        setInboxApi(null)
        setInboxState(InboxState())
        setNextPageToken(null)
        setInboxDeferredForPushToken(false)
        setLastInboxFetchPushToken(null)
        setInboxDisabledWarningLogged(false)
    }

    private fun setInboxDisabledWarningLogged(logged: Boolean) {
        val field = AttentiveSdk::class.java.getDeclaredField("inboxDisabledWarningLogged")
        field.isAccessible = true
        field.setBoolean(AttentiveSdk, logged)
    }

    private fun setInboxApi(api: RetrofitInboxApiService?) {
        val field = AttentiveSdk::class.java.getDeclaredField("inboxApi")
        field.isAccessible = true
        field.set(AttentiveSdk, api)
    }

    private fun setInboxState(state: InboxState) {
        val field = AttentiveSdk::class.java.getDeclaredField("_inboxState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(AttentiveSdk) as MutableStateFlow<InboxState>).value = state
    }

    @Test
    fun isAttentiveFirebaseMessage_returnsTrue_whenAttentiveKeyPresent() {
        whenever(remoteMessage.data).thenReturn(mapOf(Constants.Companion.KEY_NOTIFICATION_TITLE to "Test"))
        assertTrue(AttentiveSdk.isAttentiveFirebaseMessage(remoteMessage))
    }

    @Test
    fun isAttentiveFirebaseMessage_returnsFalse_whenNoAttentiveKey() {
        whenever(remoteMessage.data).thenReturn(mapOf("other_key" to "Test"))
        assertFalse(AttentiveSdk.isAttentiveFirebaseMessage(remoteMessage))
    }

    @Test
    fun clearUser_callsSendUserUpdateWithNullIdentifiers() {
        seedUserIdentifiers(email = EMAIL)

        AttentiveSdk.clearUser()

        // sendUserUpdate is launched on Dispatchers.IO; give it time to execute
        Thread.sleep(100)

        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), isNull(), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun clearUser_resetsIdentifiers() {
        seedUserIdentifiers(email = EMAIL)

        AttentiveSdk.clearUser()

        verify(factoryMocks.visitorService).createNewVisitorId()
    }

    @Test
    fun clearUser_withOnlyVisitorId_andConfirmedDetach_isNoOp() {
        // Fresh config from @Before holds nothing but a visitor ID — there is no user to clear —
        // and the backend already confirmed this token carries no contact info.
        seedLastSync()

        AttentiveSdk.clearUser()

        Thread.sleep(100)

        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, never()).sendUserUpdate(any(), any(), any(), any(), any(), any())
        }
        assertEquals(VISITOR_ID, sdkConfig().userIdentifiers.visitorId)
    }

    @Test
    fun clearUser_withOnlyVisitorId_andNoConfirmedDetach_sendsWithoutRotating() {
        // Nothing to clear locally, but the backend never confirmed the detach (fresh install, or
        // a prior request that failed), so the request goes out on the existing visitor ID.
        stubSendUserUpdate(Result.success(Unit))

        AttentiveSdk.clearUser()

        Thread.sleep(100)

        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), isNull(), isNull(), eq(VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun clearUser_withRotatedPushToken_sendsAgainWithoutRotating() {
        // The record matches on contact info but not on the token, so the new token still needs
        // detaching — without minting a visitor ID for it.
        seedLastSync(pushToken = "staleToken")
        stubSendUserUpdate(Result.success(Unit))

        AttentiveSdk.clearUser()

        Thread.sleep(100)

        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), isNull(), isNull(), eq(VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun clearUser_afterSuccess_isNoOpOnTheSecondCall() {
        seedUserIdentifiers(email = EMAIL)
        stubSendUserUpdate(Result.success(Unit))

        AttentiveSdk.clearUser()
        Thread.sleep(100)
        AttentiveSdk.clearUser()
        Thread.sleep(100)

        // The first call cleared a real user; the second had nothing to do and the detach was
        // already confirmed, so it sent nothing.
        runBlocking {
            verify(factoryMocks.attentiveApi, Mockito.times(1)).sendUserUpdate(
                any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        }
        verify(factoryMocks.visitorService, Mockito.times(1)).createNewVisitorId()
    }

    @Test
    fun clearUser_withOnlyCustomIdentifiers_clearsAndEmits() {
        sdkConfig().userIdentifiers = UserIdentifiers(
            visitorId = VISITOR_ID,
            customIdentifiers = mapOf("loyaltyId" to "abc123"),
        )

        AttentiveSdk.clearUser()

        Thread.sleep(100)

        verify(factoryMocks.visitorService).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), isNull(), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withIdenticalIdentifiers_andConfirmedSync_isNoOp() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        seedLastSync(email = EMAIL, phone = PHONE)

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, never()).sendUserUpdate(any(), any(), any(), any(), any(), any())
        }
        assertEquals(VISITOR_ID, sdkConfig().userIdentifiers.visitorId)
    }

    /**
     * The cold-launch case. [setUp] leaves the SDK in exactly the state a recreated process is in:
     * identifiers rebuilt from the persisted visitor ID alone, with no email or phone in memory —
     * deliberately *without* [seedUserIdentifiers], since a relaunch cannot produce that state.
     *
     * A host that re-issues the same updateUser on every launch must not rotate the visitor ID
     * here, or every cold start grows the identity graph — the churn this guard exists to stop.
     */
    @Test
    fun updateUser_afterProcessRecreation_withConfirmedSync_isNoOp() {
        seedLastSync(email = EMAIL, phone = PHONE)

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, never()).sendUserUpdate(any(), any(), any(), any(), any(), any())
        }
        assertEquals(VISITOR_ID, sdkConfig().userIdentifiers.visitorId)
    }

    /**
     * Same cold launch, but the confirmed identifiers are adopted in memory rather than left null,
     * so events recorded after the skipped update still carry the user's contact info.
     */
    @Test
    fun updateUser_afterProcessRecreation_restoresTheConfirmedIdentifiersLocally() {
        seedLastSync(email = EMAIL, phone = PHONE)

        runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertEquals(EMAIL, sdkConfig().userIdentifiers.email)
        assertEquals(PHONE, sdkConfig().userIdentifiers.phone)
    }

    /**
     * A cold launch for a *different* user is a genuine identity change and still rotates — the
     * confirmed record doesn't match, so the missing in-memory state isn't excused.
     */
    @Test
    fun updateUser_afterProcessRecreation_withDifferentUser_regenerates() {
        seedLastSync(email = "someoneelse@email.com", phone = PHONE)
        stubSendUserUpdate(Result.success(Unit))

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), eq(PHONE), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    /**
     * A confirmed sync belongs to the domain it was sent for. After [AttentiveConfig.changeDomain]
     * the new Attentive account has never heard of this user, so an identical updateUser has to
     * reach the backend — on the existing visitor ID, since the identity itself didn't change.
     */
    @Test
    fun updateUser_afterDomainChange_resendsForTheNewDomain() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        seedLastSync(email = EMAIL, phone = PHONE, domain = "previousDomain")
        stubSendUserUpdate(Result.success(Unit))

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), eq(PHONE), eq(VISITOR_ID), any(), any()
            )
        }
    }

    /**
     * The association hangs off the visitor, so a record from a rotated-away visitor ID says
     * nothing about the current one.
     */
    @Test
    fun updateUser_withSyncConfirmedForAnotherVisitorId_resendsWithoutRotating() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        seedLastSync(email = EMAIL, phone = PHONE, visitorId = "rotatedAwayVisitorId")
        stubSendUserUpdate(Result.success(Unit))

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), eq(PHONE), eq(VISITOR_ID), any(), any()
            )
        }
    }

    /** Same domain scoping for the logout path. */
    @Test
    fun clearUser_afterDomainChange_resendsForTheNewDomain() {
        seedLastSync(domain = "previousDomain")
        stubSendUserUpdate(Result.success(Unit))

        AttentiveSdk.clearUser()

        Thread.sleep(100)

        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), isNull(), isNull(), eq(VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withDifferentEmail_regeneratesAndEmits() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        stubSendUserUpdate(Result.success(Unit))

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = OTHER_EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(OTHER_EMAIL), eq(PHONE), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withPhoneRemoved_regeneratesAndEmits() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        stubSendUserUpdate(Result.success(Unit))

        runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        verify(factoryMocks.visitorService).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withMatchingEmailButExtraStoredIdentifier_regeneratesAndEmits() {
        // A client user ID would be dropped by a real update, so skipping isn't equivalent.
        sdkConfig().userIdentifiers = UserIdentifiers(
            visitorId = VISITOR_ID,
            email = EMAIL,
            clientUserId = "client-123",
        )
        stubSendUserUpdate(Result.success(Unit))

        runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        verify(factoryMocks.visitorService).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withIdenticalIdentifiers_butNoConfirmedSync_resendsWithoutRotating() {
        // Same process, identifiers already installed, but nothing on disk says the backend ever
        // heard about them — a failed or in-flight earlier attempt. Resend on the existing visitor
        // ID. (The cold-launch variant, where the identifiers are *not* installed, is covered by
        // updateUser_afterProcessRecreation_* below.)
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        stubSendUserUpdate(Result.success(Unit))

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        assertTrue(result.isSuccess)
        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), eq(PHONE), eq(VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_withRotatedPushToken_resendsWithoutRotatingVisitorId() {
        seedUserIdentifiers(email = EMAIL, phone = PHONE)
        seedLastSync(email = EMAIL, phone = PHONE, pushToken = "staleToken")
        stubSendUserUpdate(Result.success(Unit))

        runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL, phoneNumber = PHONE) }

        verify(factoryMocks.visitorService, never()).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), eq(PHONE), eq(VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_afterSuccess_isNoOpOnTheSecondCall() {
        stubSendUserUpdate(Result.success(Unit))

        val first = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }
        val second = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        assertTrue(first.isSuccess)
        assertTrue(second.isSuccess)
        verify(factoryMocks.visitorService, Mockito.times(1)).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, Mockito.times(1)).sendUserUpdate(
                any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        }
    }

    @Test
    fun updateUser_afterFailedUpdate_retriesWithoutRotatingAgain() {
        // The real AttentiveApi.sendUserUpdate stores the identifiers before the request
        // completes, so a failed update leaves local state looking current. Nothing was recorded
        // as synced, so the retry still fires — on the same visitor ID.
        answerSendUserUpdate { unboxed(Result.failure(RuntimeException("boom"))) }

        val first = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }
        assertTrue(first.isFailure)

        stubSendUserUpdate(Result.success(Unit))
        val second = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        assertTrue(second.isSuccess)
        // Only the first call was a genuine identity change; the retry reused its visitor ID.
        verify(factoryMocks.visitorService, Mockito.times(1)).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, Mockito.times(2)).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_afterCancelledUpdate_retriesWithoutRotatingAgain() {
        // sendUserUpdate rethrows CancellationException without recording a sync, so the next
        // identical call still reaches the backend rather than being treated as a no-op.
        answerSendUserUpdate { throw CancellationException("caller went away") }

        try {
            runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            // expected
        }

        stubSendUserUpdate(Result.success(Unit))
        val retry = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        assertTrue(retry.isSuccess)
        verify(factoryMocks.visitorService, Mockito.times(1)).createNewVisitorId()
        runBlocking {
            verify(factoryMocks.attentiveApi, Mockito.times(2)).sendUserUpdate(
                eq(DOMAIN), eq(EMAIL), isNull(), eq(NEW_VISITOR_ID), any(), any()
            )
        }
    }

    @Test
    fun updateUser_failureDoesNotClobberANewerIdentity() {
        // Simulate losing a race: while this update is in flight a newer one lands and installs
        // its own visitor ID and contact info. The loser must leave that alone.
        answerSendUserUpdate {
            sdkConfig().userIdentifiers =
                UserIdentifiers(visitorId = "newerVisitorId", email = OTHER_EMAIL, phone = PHONE)
            unboxed(Result.failure(RuntimeException("boom")))
        }

        val result = runBlocking { AttentiveSdk.updateUserSuspend(email = EMAIL) }

        assertTrue(result.isFailure)
        val identifiers = sdkConfig().userIdentifiers
        assertEquals("newerVisitorId", identifiers.visitorId)
        assertEquals(OTHER_EMAIL, identifiers.email)
        assertEquals(PHONE, identifiers.phone)
    }

    @Test
    fun updateUser_withWhitespaceOnlyEmail_doesNotCallSendUserUpdate() {
        AttentiveSdk.updateUser(email = "   ")

        runBlocking {
            verify(factoryMocks.attentiveApi, never()).sendUserUpdate(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun updateUser_withBothNullParams_doesNotCallSendUserUpdate() {
        AttentiveSdk.updateUser(email = null, phoneNumber = null)

        runBlocking {
            verify(factoryMocks.attentiveApi, never()).sendUserUpdate(any(), any(), any(), any(), any(), any())
        }
    }

    private fun getInboxApi(): RetrofitInboxApiService? {
        val field = AttentiveSdk::class.java.getDeclaredField("inboxApi")
        field.isAccessible = true
        return field.get(AttentiveSdk) as RetrofitInboxApiService?
    }

    @Test
    fun inboxState_collect_optsInToInbox() {
        assertNull("inbox should start uninitialized", getInboxApi())

        // first() suspends until the current value is emitted, which only happens after
        // the collector has triggered lazy initialization.
        runBlocking { AttentiveSdk.inboxState.first() }

        assertNotNull("collecting inboxState should initialize the inbox", getInboxApi())
    }

    @Test
    fun inboxState_valueRead_doesNotOptInToInbox() {
        assertNull(getInboxApi())

        AttentiveSdk.inboxState.value

        // Reading .value must stay a pure snapshot — non-collecting callers (Java,
        // bridge layers) opt in via startInbox() instead.
        assertNull("reading .value should not initialize the inbox", getInboxApi())
    }

    @Test
    fun startInbox_optsInToInbox() {
        assertNull(getInboxApi())

        AttentiveSdk.startInbox()

        assertNotNull("startInbox should initialize the inbox", getInboxApi())
    }

    @Test
    fun startInbox_isIdempotent() {
        AttentiveSdk.startInbox()
        val firstApi = getInboxApi()

        AttentiveSdk.startInbox()

        assertSame("repeat startInbox should not rebuild the client", firstApi, getInboxApi())
    }

    @Test
    fun refreshInbox_populatesInboxStateFromServer() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any())).thenReturn(
                InboxResponse(
                    messages = listOf(
                        InboxMessageDto(inboxMessageId = "m1", title = "hi", isRead = false),
                        InboxMessageDto(inboxMessageId = "m2", title = "there", isRead = true),
                    ),
                    nextPageToken = "next",
                ),
            )
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(1))
        }
        setInboxApi(inboxApi)

        runBlocking { AttentiveSdk.refreshInbox() }

        val state = AttentiveSdk.inboxState.value
        assertEquals(2, state.messages.size)
        assertEquals("m1", state.messages[0].id)
        assertEquals(2, state.currentOffset)
        assertTrue(state.hasMoreMessages)
    }

    @Test
    fun refreshInbox_skips_whenInboxApiNotConfigured() {
        // inboxApi is null in @Before; refreshInbox should be a no-op with no network calls.
        runBlocking { AttentiveSdk.refreshInbox() }
        // Nothing to verify beyond "no throw"; asserting no state mutation.
        assertEquals(0, AttentiveSdk.inboxState.value.messages.size)
    }

    @Test
    fun refreshInbox_swallowsApiException() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any())).thenThrow(RuntimeException("boom"))
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(0))
        }
        setInboxApi(inboxApi)

        runBlocking { AttentiveSdk.refreshInbox() }
        // API errors are logged and swallowed; state stays untouched (no
        // silent mock fallback).
        assertEquals(0, AttentiveSdk.inboxState.value.messages.size)
    }

    @Test
    fun refreshInboxUnreadCount_prefixesPushTokenWithFcm() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(0))
        }
        setInboxApi(inboxApi)

        runBlocking { AttentiveSdk.refreshInboxUnreadCount() }

        val bodyCaptor = argumentCaptor<UnreadCountRequest>()
        runBlocking { verify(inboxApi).getUnreadCount(any(), bodyCaptor.capture()) }
        assertEquals("fcm:$PUSH_TOKEN", bodyCaptor.firstValue.pushToken)
    }

    @Test
    fun refreshInbox_defersRequest_whenPushTokenMissing() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = null

        runBlocking { AttentiveSdk.refreshInbox() }

        runBlocking {
            verify(inboxApi, never()).getMessages(any(), any())
            verify(inboxApi, never()).getUnreadCount(any(), any())
        }
    }

    @Test
    fun refreshInboxUnreadCount_defersRequest_whenPushTokenMissing() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = null

        runBlocking { AttentiveSdk.refreshInboxUnreadCount() }

        runBlocking { verify(inboxApi, never()).getUnreadCount(any(), any()) }
    }

    @Test
    fun refreshInbox_makesNoRequest_whenPushDisabled() {
        setConfig(buildConfig(pushEnabled = false))
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = null

        runBlocking { AttentiveSdk.refreshInbox() }

        Mockito.verifyNoInteractions(inboxApi)
    }

    @Test
    fun inboxEnabled_defaultsToTrue() {
        val config = AttentiveConfig.Builder()
            .domain(DOMAIN)
            .mode(AttentiveConfig.Mode.DEBUG)
            .applicationContext(mock(Application::class.java))
            .build()

        assertTrue(config.inboxEnabled)
    }

    @Test
    fun builderToString_includesInboxEnabled() {
        val builder = AttentiveConfig.Builder()
            .domain(DOMAIN)
            .mode(AttentiveConfig.Mode.DEBUG)
            .applicationContext(mock(Application::class.java))
            .inboxEnabled(false)

        assertTrue(builder.toString().contains("inboxEnabled=false"))
    }

    @Test
    fun initializeInbox_fetches_withDefaultConfig() {
        val inboxApi = stubbedInboxApi()
        factoryMocks.stubInboxApi(inboxApi)

        assertTrue(AttentiveSdk.initializeInbox())

        runBlocking { verify(inboxApi, Mockito.timeout(ASYNC_TIMEOUT_MS)).getMessages(any(), any()) }
    }

    @Test
    fun initializeInbox_makesNoRequestAndShowsEmptyState_whenInboxDisabled() {
        assertInitializeInboxIsOff(buildConfig(inboxEnabled = false))
    }

    @Test
    fun initializeInbox_makesNoRequestAndShowsEmptyState_whenPushDisabled() {
        assertInitializeInboxIsOff(buildConfig(pushEnabled = false))
    }

    @Test
    fun inboxCalls_makeNoRequests_whenInboxDisabled() {
        assertInboxCallsMakeNoRequests(buildConfig(inboxEnabled = false))
    }

    @Test
    fun inboxCalls_makeNoRequests_whenPushDisabled() {
        assertInboxCallsMakeNoRequests(buildConfig(pushEnabled = false))
    }

    @Test
    fun resetInboxForIdentityChange_keepsNoMoreMessages_whenInboxDisabled() {
        setConfig(buildConfig(inboxEnabled = false))

        AttentiveSdk.resetInboxForIdentityChange()

        assertEquals(InboxState(hasMoreMessages = false), AttentiveSdk.inboxState.value)
    }

    @Test
    fun initializeInbox_throwsOnEveryCall_beforeInitialize() {
        setConfig(null)
        val inboxApi = stubbedInboxApi()
        factoryMocks.stubInboxApi(inboxApi)

        assertThrows(IllegalStateException::class.java) { AttentiveSdk.initializeInbox() }
        assertThrows(IllegalStateException::class.java) { AttentiveSdk.initializeInbox() }

        Mockito.verifyNoInteractions(inboxApi)
        assertEquals(InboxState(), AttentiveSdk.inboxState.value)
    }

    @Test
    fun initializeInbox_logsDisabledWarning_afterCallBeforeInitialize() {
        setInboxDisabledWarningLogged(false)
        setConfig(null)
        assertThrows(IllegalStateException::class.java) { AttentiveSdk.initializeInbox() }

        val logs = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs += message
            }
        }
        Timber.plant(tree)
        try {
            setConfig(buildConfig(inboxEnabled = false))
            assertFalse(AttentiveSdk.initializeInbox())
        } finally {
            Timber.uproot(tree)
        }

        assertTrue(logs.any { it.contains("Inbox is disabled via AttentiveConfig.Builder.inboxEnabled(false)") })
    }

    private fun assertInitializeInboxIsOff(config: AttentiveConfig) {
        setConfig(config)
        val inboxApi = stubbedInboxApi()
        factoryMocks.stubInboxApi(inboxApi)
        setInboxState(InboxState(isLoadingMore = true))

        assertFalse(AttentiveSdk.initializeInbox())
        AttentiveSdk.startInbox()

        Thread.sleep(SETTLE_MS)
        Mockito.verifyNoInteractions(inboxApi)
        assertEquals(InboxState(hasMoreMessages = false), AttentiveSdk.inboxState.value)
    }

    /**
     * Covers the paths that can request even after setup: the ON_RESUME and push-receipt
     * refreshes, paging, and the message mutations. An inbox client is present so only the
     * config gates them.
     */
    private fun assertInboxCallsMakeNoRequests(config: AttentiveConfig) {
        setConfig(config)
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        setInboxState(InboxState(hasMoreMessages = true))

        runBlocking {
            AttentiveSdk.refreshInbox()
            AttentiveSdk.refreshInboxUnreadCount()
            AttentiveSdk.loadMoreInboxMessages()
        }
        AttentiveSdk.markRead(MESSAGE_ID)
        AttentiveSdk.markUnread(MESSAGE_ID)
        AttentiveSdk.deleteMessage(MESSAGE_ID)
        AttentiveSdk.trackInboxClick(MESSAGE_ID)

        Thread.sleep(SETTLE_MS)
        Mockito.verifyNoInteractions(inboxApi)
        assertTrue(AttentiveSdk.inboxState.value.messages.isEmpty())
    }

    @Test
    fun watchPushTokenForInbox_runsDeferredFetch_whenTokenArrives() {
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = null

        runBlocking { AttentiveSdk.refreshInbox() }
        runBlocking { verify(inboxApi, never()).getMessages(any(), any()) }

        launchPushTokenWatcher()
        TokenProvider.getInstance().token = PUSH_TOKEN

        val bodyCaptor = argumentCaptor<GetMessagesRequest>()
        runBlocking { verify(inboxApi, Mockito.timeout(ASYNC_TIMEOUT_MS)).getMessages(any(), bodyCaptor.capture()) }
        assertEquals("fcm:$PUSH_TOKEN", bodyCaptor.firstValue.pushToken)
    }

    @Test
    fun watchPushTokenForInbox_doesNotRefetch_whenNothingWasDeferred() {
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = PUSH_TOKEN

        launchPushTokenWatcher()

        runBlocking { verify(inboxApi, Mockito.after(SETTLE_MS).never()).getMessages(any(), any()) }
    }

    @Test
    fun initialInboxFetch_isNotDuplicated_whenTokenAlreadyKnown() {
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = PUSH_TOKEN

        runBlocking { AttentiveSdk.refreshInbox() }
        launchPushTokenWatcher()

        runBlocking { verify(inboxApi, Mockito.after(SETTLE_MS).times(1)).getMessages(any(), any()) }
    }

    @Test
    fun watchPushTokenForInbox_refetches_whenTokenRotates() {
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        TokenProvider.getInstance().token = PUSH_TOKEN
        runBlocking { AttentiveSdk.refreshInbox() }

        launchPushTokenWatcher()
        TokenProvider.getInstance().token = ROTATED_PUSH_TOKEN

        val bodyCaptor = argumentCaptor<GetMessagesRequest>()
        runBlocking {
            verify(inboxApi, Mockito.timeout(ASYNC_TIMEOUT_MS).times(2)).getMessages(any(), bodyCaptor.capture())
        }
        assertEquals("fcm:$ROTATED_PUSH_TOKEN", bodyCaptor.lastValue.pushToken)
    }

    @Test
    fun startInbox_defersInitialFetch_untilPushTokenArrives() {
        val inboxApi = stubbedInboxApi()
        factoryMocks.stubInboxApi(inboxApi)
        TokenProvider.getInstance().token = null

        AttentiveSdk.startInbox()

        awaitUntil { isInboxDeferredForPushToken() }
        runBlocking { verify(inboxApi, never()).getMessages(any(), any()) }

        TokenProvider.getInstance().token = PUSH_TOKEN

        val bodyCaptor = argumentCaptor<GetMessagesRequest>()
        runBlocking { verify(inboxApi, Mockito.timeout(ASYNC_TIMEOUT_MS)).getMessages(any(), bodyCaptor.capture()) }
        assertEquals("fcm:$PUSH_TOKEN", bodyCaptor.firstValue.pushToken)
        runBlocking { verify(inboxApi, Mockito.after(SETTLE_MS).times(1)).getMessages(any(), any()) }
    }

    @Test
    fun loadMoreInboxMessages_defersRequest_whenPushTokenMissing() {
        val inboxApi = stubbedInboxApi()
        setInboxApi(inboxApi)
        setInboxState(InboxState(hasMoreMessages = true))
        TokenProvider.getInstance().token = null

        runBlocking { AttentiveSdk.loadMoreInboxMessages() }

        runBlocking { verify(inboxApi, never()).getMessages(any(), any()) }
        assertFalse(AttentiveSdk.inboxState.value.isLoadingMore)
        assertTrue(isInboxDeferredForPushToken())
    }

    /** An inbox API mock that answers every fetch with an empty inbox. */
    private fun stubbedInboxApi(): RetrofitInboxApiService {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any()))
                .thenReturn(InboxResponse(messages = emptyList(), nextPageToken = null))
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(0))
        }
        return inboxApi
    }

    /** Starts the push token watcher on the inbox scope, which tearDown cancels. */
    private fun launchPushTokenWatcher() {
        AttentiveSdk.inboxScope.launch { AttentiveSdk.watchPushTokenForInbox() }
    }

    private fun isInboxDeferredForPushToken(): Boolean {
        val field = AttentiveSdk::class.java.getDeclaredField("inboxDeferredForPushToken")
        field.isAccessible = true
        return (field.get(AttentiveSdk) as java.util.concurrent.atomic.AtomicBoolean).get()
    }

    private fun setLastInboxFetchPushToken(token: String?) {
        val field = AttentiveSdk::class.java.getDeclaredField("lastInboxFetchPushToken")
        field.isAccessible = true
        field.set(AttentiveSdk, token)
    }

    /** Polls [condition] until it holds, failing the test after [ASYNC_TIMEOUT_MS]. */
    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ASYNC_TIMEOUT_MS
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Condition not met within ${ASYNC_TIMEOUT_MS}ms")
            Thread.sleep(10)
        }
    }

    @Test
    fun refreshInbox_mapsInboxMessageDtoFields() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any())).thenReturn(
                InboxResponse(
                    messages = listOf(
                        InboxMessageDto(
                            inboxMessageId = "m1",
                            title = "Hello",
                            body = "World",
                            imageUrl = "https://example.com/i.png",
                            actionUrl = "https://example.com/action",
                            sentAt = null,
                            isRead = false,
                        ),
                        InboxMessageDto(
                            inboxMessageId = "m2",
                            title = "No image",
                            body = "Small style",
                            imageUrl = null,
                            actionUrl = "https://example.com/other",
                            isRead = true,
                        ),
                    ),
                    nextPageToken = null,
                ),
            )
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(1))
        }
        setInboxApi(inboxApi)

        runBlocking { AttentiveSdk.refreshInbox() }

        val messages = AttentiveSdk.inboxState.value.messages
        assertEquals("m1", messages[0].id)
        assertEquals("Hello", messages[0].title)
        assertEquals("World", messages[0].body)
        assertEquals("https://example.com/i.png", messages[0].imageUrl)
        assertEquals("https://example.com/action", messages[0].actionUrl)
        assertFalse(messages[0].isRead)
        assertEquals(Style.Large, messages[0].style)
        // No image → Small style
        assertNull(messages[1].imageUrl)
        assertEquals(Style.Small, messages[1].style)
        assertEquals("https://example.com/other", messages[1].actionUrl)
    }

    @Test
    fun loadMoreInboxMessages_appendsPage_andUpdatesOffset() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any())).thenReturn(
                InboxResponse(
                    messages = listOf(
                        InboxMessageDto(inboxMessageId = "m3", title = "third", isRead = false),
                        InboxMessageDto(inboxMessageId = "m4", title = "fourth", isRead = false),
                    ),
                    nextPageToken = null,
                ),
            )
        }
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = listOf(
                    fakeMessage("m1", isRead = true),
                    fakeMessage("m2", isRead = false),
                ),
                unreadCount = 1,
                currentOffset = 2,
                hasMoreMessages = true,
            ),
        )

        runBlocking { AttentiveSdk.loadMoreInboxMessages() }

        val state = AttentiveSdk.inboxState.value
        assertEquals(4, state.messages.size)
        assertEquals(listOf("m1", "m2", "m3", "m4"), state.messages.map { it.id })
        assertEquals(4, state.currentOffset)
        assertFalse(state.hasMoreMessages)
        assertFalse(state.isLoadingMore)
        assertEquals(3, state.unreadCount)
    }

    @Test
    fun loadMoreInboxMessages_skips_whenNoMoreMessages() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = listOf(fakeMessage("m1", isRead = false)),
                unreadCount = 1,
                currentOffset = 1,
                hasMoreMessages = false,
            ),
        )

        runBlocking { AttentiveSdk.loadMoreInboxMessages() }

        runBlocking { verify(inboxApi, never()).getMessages(any(), any()) }
    }

    @Test
    fun loadMoreInboxMessages_skips_whenAlreadyLoading() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = emptyList(),
                hasMoreMessages = true,
                isLoadingMore = true,
            ),
        )

        runBlocking { AttentiveSdk.loadMoreInboxMessages() }

        runBlocking { verify(inboxApi, never()).getMessages(any(), any()) }
    }

    @Test
    fun markRead_updatesLocalStateOptimistically_andCallsServer() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.markMessagesRead(any(), any())).thenReturn(
                MarkMessagesReadResponse(
                    messages = listOf(MarkMessagesReadEntry(messageId = "m1", isRead = true)),
                    unreadCount = 0,
                ),
            )
        }
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = listOf(
                    fakeMessage("m1", isRead = false),
                    fakeMessage("m2", isRead = false),
                ),
                unreadCount = 2,
            ),
        )

        AttentiveSdk.markRead("m1")

        // Optimistic: local state immediately reflects m1 as read.
        val local = AttentiveSdk.inboxState.value
        assertTrue(local.messages.first { it.id == "m1" }.isRead)
        assertFalse(local.messages.first { it.id == "m2" }.isRead)

        // Wait for fire-and-forget IO coroutine.
        Thread.sleep(150)

        val bodyCaptor = argumentCaptor<MarkMessagesReadRequest>()
        runBlocking { verify(inboxApi).markMessagesRead(any(), bodyCaptor.capture()) }
        assertEquals(listOf("m1"), bodyCaptor.firstValue.messageIds)
        assertEquals(0, AttentiveSdk.inboxState.value.unreadCount)
    }

    @Test
    fun markUnread_updatesLocalStateOptimistically_andCallsServer() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.markMessagesUnread(any(), any())).thenReturn(
                MarkMessagesReadResponse(
                    messages = listOf(MarkMessagesReadEntry(messageId = "m1", isRead = false)),
                    unreadCount = 2,
                ),
            )
        }
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = listOf(fakeMessage("m1", isRead = true)),
                unreadCount = 0,
            ),
        )

        AttentiveSdk.markUnread("m1")

        // Optimistic local update is synchronous and flips the message flag.
        // Don't assert the interim unreadCount here — the fire-and-forget IO
        // coroutine can race with this thread on fast CI runners and land the
        // server-provided count before we can observe the optimistic one.
        assertFalse(AttentiveSdk.inboxState.value.messages.first().isRead)

        Thread.sleep(150)

        runBlocking { verify(inboxApi).markMessagesUnread(any(), any()) }
        // Server-provided unreadCount overrides whatever the optimistic pass
        // computed.
        assertEquals(2, AttentiveSdk.inboxState.value.unreadCount)
    }

    @Test
    fun deleteMessage_removesLocally_andCallsServer() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            @Suppress("UNCHECKED_CAST")
            whenever(inboxApi.deleteMessage(any(), any())).thenReturn(
                Response.success(DeleteMessageResponse(messageId = "m1"))
                    as Response<DeleteMessageResponse>,
            )
        }
        setInboxApi(inboxApi)
        setInboxState(
            InboxState(
                messages = listOf(
                    fakeMessage("m1", isRead = false),
                    fakeMessage("m2", isRead = false),
                ),
                unreadCount = 2,
            ),
        )

        AttentiveSdk.deleteMessage("m1")

        val local = AttentiveSdk.inboxState.value
        assertEquals(listOf("m2"), local.messages.map { it.id })
        assertEquals(1, local.unreadCount)

        Thread.sleep(150)

        val urlCaptor = argumentCaptor<String>()
        runBlocking { verify(inboxApi).deleteMessage(urlCaptor.capture(), any()) }
        assertTrue(urlCaptor.firstValue.endsWith("/inbox/messages/m1"))
    }

    @Test
    fun trackInboxClick_sendsRequestWithMessageIdAndActionUrl() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            @Suppress("UNCHECKED_CAST")
            whenever(inboxApi.trackClick(any(), any())).thenReturn(
                Response.success(Unit) as Response<Unit>,
            )
        }
        setInboxApi(inboxApi)

        AttentiveSdk.trackInboxClick("m1", "https://example.com/action")

        Thread.sleep(150)

        val bodyCaptor = argumentCaptor<TrackClickRequest>()
        runBlocking { verify(inboxApi).trackClick(any(), bodyCaptor.capture()) }
        assertEquals("m1", bodyCaptor.firstValue.messageId)
        assertEquals("https://example.com/action", bodyCaptor.firstValue.actionUrl)
    }

    @Test
    fun clearUser_resetsInboxStateToEmpty() {
        seedUserIdentifiers(email = EMAIL)
        setInboxState(
            InboxState(
                messages = listOf(fakeMessage("m1", isRead = false), fakeMessage("m2", isRead = true)),
                unreadCount = 1,
                currentOffset = 2,
                hasMoreMessages = true,
            ),
        )
        // Seed a non-null nextPageToken so we can assert it's cleared too.
        setNextPageToken("token-abc")

        AttentiveSdk.clearUser()

        val state = AttentiveSdk.inboxState.value
        assertEquals(0, state.messages.size)
        assertEquals(0, state.unreadCount)
        assertEquals(0, state.currentOffset)
        // Reset returns a fresh InboxState() — hasMoreMessages defaults to true
        // (we don't know yet), which is fine; the empty messages list is what matters.
        assertNull(readNextPageToken())
    }

    @Test
    fun refreshInbox_discardsResponseWhenIdentityChangesMidFlight() {
        val inboxApi = mock(RetrofitInboxApiService::class.java)
        runBlocking {
            whenever(inboxApi.getMessages(any(), any())).thenAnswer {
                // Simulate an identity change occurring while the request is in flight.
                AttentiveSdk.resetInboxForIdentityChange()
                InboxResponse(
                    messages = listOf(
                        InboxMessageDto(inboxMessageId = "stale1", title = "stale", isRead = false),
                    ),
                    nextPageToken = "stale-token",
                )
            }
            whenever(inboxApi.getUnreadCount(any(), any())).thenReturn(UnreadCountResponse(0))
        }
        setInboxApi(inboxApi)

        runBlocking { AttentiveSdk.refreshInbox() }

        // The stale response should NOT have populated state — resetInboxForIdentityChange
        // ran mid-flight and bumped the generation, so refreshInbox discards the response.
        val state = AttentiveSdk.inboxState.value
        assertEquals(0, state.messages.size)
        assertNull(readNextPageToken())
    }

    private fun sdkConfig(): AttentiveConfig {
        val field = AttentiveSdk::class.java.getDeclaredField("_config")
        field.isAccessible = true
        return field.get(AttentiveSdk) as AttentiveConfig
    }

    /** Puts the SDK into a "logged in" state without going through the network. */
    private fun seedUserIdentifiers(email: String? = null, phone: String? = null) {
        sdkConfig().userIdentifiers =
            UserIdentifiers(visitorId = VISITOR_ID, email = email, phone = phone)
    }

    /**
     * Pretends the backend already confirmed a `/user-update` carrying these values, which is what
     * makes an identical call a no-op rather than a resend.
     */
    private fun seedLastSync(
        email: String? = null,
        phone: String? = null,
        pushToken: String = PUSH_TOKEN,
        domain: String = DOMAIN,
        visitorId: String = VISITOR_ID,
    ) {
        storedValues[IdentitySyncStore.DOMAIN_KEY] = domain
        storedValues[IdentitySyncStore.VISITOR_ID_KEY] = visitorId
        storedValues[IdentitySyncStore.PUSH_TOKEN_KEY] = pushToken
        email?.let { storedValues[IdentitySyncStore.EMAIL_KEY] = it }
        phone?.let { storedValues[IdentitySyncStore.PHONE_KEY] = it }
    }

    private fun stubSendUserUpdate(result: Result<Unit>) {
        answerSendUserUpdate { unboxed(result) }
    }

    /**
     * Stubs `sendUserUpdate` using the `doAnswer` form, which — unlike `whenever` — doesn't
     * invoke the mock (and therefore any previously installed answer) while stubbing.
     */
    private fun answerSendUserUpdate(answer: () -> Any?) {
        runBlocking {
            Mockito.doAnswer(Answer<Any?> { answer() })
                .`when`(factoryMocks.attentiveApi)
                .sendUserUpdate(
                    anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                )
        }
    }

    /**
     * A suspend function returning [Result] is erased to its *unboxed* underlying value, so a
     * Mockito answer must hand back that value. Returning a boxed [Result] instead leaves the
     * caller holding a Result wrapping a Result, which always looks like a success.
     */
    private fun unboxed(result: Result<Unit>): Any? {
        val boxed: Any = result
        return boxed.javaClass.getDeclaredField("value")
            .apply { isAccessible = true }
            .get(boxed)
    }

    private fun setNextPageToken(token: String?) {
        val field = AttentiveSdk::class.java.getDeclaredField("nextPageToken")
        field.isAccessible = true
        field.set(AttentiveSdk, token)
    }

    private fun readNextPageToken(): String? {
        val field = AttentiveSdk::class.java.getDeclaredField("nextPageToken")
        field.isAccessible = true
        return field.get(AttentiveSdk) as String?
    }

    private fun fakeMessage(id: String, isRead: Boolean) =
        com.attentive.androidsdk.inbox.Message(
            id = id,
            title = "title $id",
            body = "body $id",
            timestamp = 0L,
            isRead = isRead,
            imageUrl = null,
            actionUrl = null,
            style = Style.Small,
        )

    companion object {
        private const val DOMAIN = "testDomain"
        private const val VISITOR_ID = "visitorIdValue"
        private const val NEW_VISITOR_ID = "newVisitorIdValue"
        private const val PUSH_TOKEN = "testPushToken"
        private const val ROTATED_PUSH_TOKEN = "rotatedPushToken"
        private const val ASYNC_TIMEOUT_MS = 2_000L
        private const val SETTLE_MS = 300L
        private const val MESSAGE_ID = "messageId"
        private const val EMAIL = "user@example.com"
        private const val OTHER_EMAIL = "other@example.com"
        private const val PHONE = "+15551234567"
    }
}
