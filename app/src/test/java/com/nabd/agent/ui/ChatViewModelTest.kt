package com.nabd.agent.ui

import androidx.lifecycle.SavedStateHandle
import com.nabd.agent.agent.AgentError
import com.nabd.agent.agent.AgentException
import com.nabd.agent.security.ApprovalGate
import com.nabd.agent.security.SecureSettings
import com.nabd.agent.security.SecureSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        savedState: SavedStateHandle = SavedStateHandle(),
        settings: SecureSettingsStore = FakeSecureSettings(),
        runner: FakeAgentRunner = FakeAgentRunner()
    ) = ChatViewModel(
        savedStateHandle = savedState,
        secureSettings = settings,
        agentRunnerFactory = { gate -> runner.apply { this.gate = gate } },
        ioDispatcher = dispatcher,
        mainDispatcher = dispatcher
    )

    @Test
    fun sendMessageAppendsUserAndAssistantReplies() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply { reply = "أهلاً بك" }
        val model = viewModel(runner = runner)

        model.loadSettings()
        advanceUntilIdle()
        assertNotNull(model.uiState.value.loadedValues)

        model.onDraftChange("مرحباً")
        model.sendMessage()
        advanceUntilIdle()

        assertEquals(
            listOf(true to "مرحباً", false to "أهلاً بك"),
            model.uiState.value.lines.map { it.fromUser to it.text }
        )
        assertEquals("", model.uiState.value.draft)
        assertFalse(model.uiState.value.isWorking)
        assertNull(model.uiState.value.requestError)
        assertEquals(1, runner.calls)
        // The fake appends only the assistant reply; AgentLoop itself adds the user message.
        assertEquals(1, model.historySize())
    }

    @Test
    fun approvalGateSuspendsUntilUserRespondsAndClearsPendingDialog() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply {
            reply = "تم"
            // Goes through the real gate, exactly as AgentLoop does before executing a tool.
            requestTool = "fetch_url" to mapOf("url" to "https://example.test/path")
        }
        val model = viewModel(runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        model.onDraftChange("افحص الرابط")
        model.sendMessage()
        // Deliberately not advanceUntilIdle(): the gate's own 120s timeout lives in the same
        // virtual clock, so idling would expire the approval before the test could answer it.
        advanceTimeBy(100L)

        // The gate is suspended: still working, no reply yet.
        assertTrue(model.uiState.value.isWorking)
        assertEquals(1, model.uiState.value.lines.size)

        val pending = model.uiState.value.pendingApproval
        assertNotNull(pending)
        assertEquals("fetch_url", pending?.toolName)
        assertEquals("https://example.test/path", pending?.args?.get("url"))
        // The countdown derives from the gate's own deadline, never a duplicated constant.
        assertEquals(
            (ApprovalGate.DEFAULT_TIMEOUT_MILLIS / 1_000L).toInt(),
            pending?.secondsLeft
        )

        model.resolveApproval(approved = true)
        advanceUntilIdle()

        assertNull(model.uiState.value.pendingApproval)
        assertEquals(listOf(true), model.uiState.value.approvalDecisions)
        assertEquals("تم", model.uiState.value.lines.last().text)
        assertFalse(model.uiState.value.isWorking)
    }

    @Test
    fun clearChatClearsLinesHistoryAndErrorAndIgnoredWhileWorking() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply { reply = "رد" }
        val model = viewModel(runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        model.onDraftChange("سؤال")
        model.sendMessage()
        advanceUntilIdle()
        assertEquals(2, model.uiState.value.lines.size)
        assertEquals(1, model.historySize())

        // While a request is in flight the clear action is inert.
        runner.hold = true
        model.onDraftChange("سؤال ثانٍ")
        model.sendMessage()
        advanceUntilIdle()
        assertTrue(model.uiState.value.isWorking)

        // The second user bubble is appended at send time (correct UX), so 3 lines are live.
        assertEquals(3, model.uiState.value.lines.size)

        // The clear action is inert mid-flight: nothing is dropped.
        model.clearConversation()
        assertEquals(3, model.uiState.value.lines.size)
        assertTrue(model.uiState.value.isWorking)

        runner.release()
        advanceUntilIdle()
        assertEquals(4, model.uiState.value.lines.size)

        model.onDraftChange("مسودة")
        model.setRequestError("خطأ قديم")
        model.clearConversation()
        advanceUntilIdle()

        assertTrue(model.uiState.value.lines.isEmpty())
        assertEquals("", model.uiState.value.draft)
        assertNull(model.uiState.value.requestError)
        assertEquals(0, model.historySize())
    }

    @Test
    fun corruptedSettingsSetsRecoveryFlagAndClearAllResetsIt() = runTest(dispatcher) {
        val settings = FakeSecureSettings(corrupted = true)
        val model = viewModel(settings = settings)

        model.loadSettings()
        advanceUntilIdle()

        assertTrue(model.uiState.value.corruptedSettings)
        assertNull(model.uiState.value.loadedValues)
        assertEquals(
            "تعذّر فك تشفير الإعدادات المحفوظة. يمكنك مسح الإعدادات التالفة وإعادة إدخالها.",
            model.uiState.value.settingsError
        )

        model.clearAllSettings()
        advanceUntilIdle()

        assertTrue(settings.clearAllCalled)
        assertFalse(model.uiState.value.corruptedSettings)
        assertNull(model.uiState.value.settingsError)
        assertEquals(ChatViewModel.DEFAULT_BASE_URL, model.uiState.value.loadedValues?.baseUrl)
        assertEquals(ChatViewModel.PAGE_SETTINGS, model.uiState.value.page)
    }

    @Test
    fun processDeathWhileInFlightShowsArabicInterruptedMessage() = runTest(dispatcher) {
        // A fresh process whose SavedStateHandle still carries the in-flight marker.
        val savedState = SavedStateHandle(mapOf(ChatViewModel.KEY_REQUEST_IN_FLIGHT to true))
        val model = viewModel(savedState = savedState)

        model.loadSettings()
        advanceUntilIdle()

        assertEquals(
            "انقطع الطلب السابق بسبب إغلاق النظام للتطبيق. يمكنك إعادة الإرسال.",
            model.uiState.value.requestError
        )
        assertFalse(model.uiState.value.isWorking)
        assertFalse(savedState.get<Boolean>(ChatViewModel.KEY_REQUEST_IN_FLIGHT) ?: false)
    }

    @Test
    fun inFlightFlagIsSetWhileRunningAndClearedAfterwards() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val runner = FakeAgentRunner().apply { reply = "رد" }
        val model = viewModel(savedState = savedState, runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        runner.hold = true
        model.onDraftChange("سؤال")
        model.sendMessage()
        advanceUntilIdle()
        assertTrue(savedState.get<Boolean>(ChatViewModel.KEY_REQUEST_IN_FLIGHT) ?: false)

        runner.release()
        advanceUntilIdle()
        assertFalse(savedState.get<Boolean>(ChatViewModel.KEY_REQUEST_IN_FLIGHT) ?: false)
        assertNull(model.uiState.value.requestError)
    }

    @Test
    fun countdownTicksDownFromGateDeadline() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply {
            requestTool = "fetch_url" to mapOf("url" to "https://example.test")
        }
        val model = viewModel(runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        model.onDraftChange("افحص")
        model.sendMessage()
        advanceTimeBy(100L)

        val start = model.uiState.value.pendingApproval?.secondsLeft
        assertEquals(ChatViewModel.APPROVAL_TIMEOUT_SECONDS, start)

        // runCurrent() first so the ticker coroutine actually starts and registers its first
        // delay at t=0. advanceUntilIdle is unusable here: it would drive the gate's 120s
        // virtual deadline to completion and expire the dialog this test is measuring.
        runCurrent()
        repeat(3) {
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertEquals(start!! - 3, model.uiState.value.pendingApproval?.secondsLeft)
    }

    @Test
    fun typedAgentErrorSurfacesArabicMessageOnly() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply {
            failure = AgentException(AgentError.Http(429))
        }
        val model = viewModel(runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        model.onDraftChange("سؤال")
        model.sendMessage()
        advanceUntilIdle()

        assertEquals(
            "تجاوزت حد الطلبات. انتظر قليلاً ثم أعد المحاولة.",
            model.uiState.value.requestError
        )
        assertFalse(model.uiState.value.isWorking)
        // A failed turn leaves only the user's message on screen.
        assertEquals(1, model.uiState.value.lines.size)
    }

    @Test
    fun unknownFailureNeverLeaksRawExceptionText() = runTest(dispatcher) {
        val runner = FakeAgentRunner().apply {
            failure = IllegalStateException("Bearer sk-secret leaked provider body")
        }
        val model = viewModel(runner = runner)
        model.loadSettings()
        advanceUntilIdle()

        model.onDraftChange("سؤال")
        model.sendMessage()
        advanceUntilIdle()

        assertEquals(
            ChatViewModel.GENERIC_REQUEST_ERROR,
            model.uiState.value.requestError
        )
    }

    private class FakeAgentRunner : AgentRunner {
        var reply: String = ""
        var failure: Exception? = null
        var requestTool: Pair<String, Map<String, String>>? = null
        var gate: ApprovalGate? = null
        var calls: Int = 0
            private set

        /**
         * A real suspension point rather than a spin loop: under `StandardTestDispatcher`
         * a `yield()` loop never lets `advanceUntilIdle` finish.
         */
        var hold: Boolean = false
        private var held: CompletableDeferred<Unit>? = null

        fun release() {
            held?.complete(Unit)
        }

        override suspend fun run(
            config: AgentLoopConfig,
            userMessage: String,
            history: MutableList<JsonObject>
        ): String {
            calls++
            requestTool?.let { (name, args) ->
                // Mirrors AgentLoop: a tool cannot execute until the gate says yes.
                gate?.request(name, args)
            }
            if (hold) {
                val latch = CompletableDeferred<Unit>()
                held = latch
                latch.await()
            }
            failure?.let { throw it }
            history.add(buildJsonObject {
                put("role", JsonPrimitive("assistant"))
                put("content", JsonPrimitive(reply))
            })
            return reply
        }
    }

    private class FakeSecureSettings(
        private val corrupted: Boolean = false
    ) : SecureSettingsStore {
        var clearAllCalled: Boolean = false
            private set

        override fun read(name: String): SecureSettings.ReadResult =
            if (corrupted) SecureSettings.ReadResult.Corrupted else SecureSettings.ReadResult.Missing

        override fun put(name: String, value: String) = Unit

        override fun remove(name: String) = Unit

        override fun clearAll() {
            clearAllCalled = true
        }
    }
}
