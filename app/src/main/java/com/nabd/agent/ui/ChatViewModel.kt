package com.nabd.agent.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nabd.agent.agent.AgentException
import com.nabd.agent.agent.AgentLoop
import com.nabd.agent.security.ApprovalGate
import com.nabd.agent.security.SecureSettings
import com.nabd.agent.security.SecureSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** One rendered chat bubble. Kept in state so the UI is a pure function of [ChatUiState]. */
data class ChatLine(val id: Long, val fromUser: Boolean, val text: String)

/** The approval dialog's contents. The gate still owns the real deadline. */
data class PendingApproval(
    val toolName: String,
    val args: Map<String, String>,
    val secondsLeft: Int,
    val decision: CompletableDeferred<Boolean>
)

/** Settings as read back from encrypted storage at startup. */
data class StoredValues(
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = "",
    val apiKey: String = "",
    val tavilyKey: String = ""
)

/** Everything the chat screen renders, in one immutable snapshot. */
data class ChatUiState(
    val loadedValues: StoredValues? = null,
    val page: String = PAGE_CHAT,
    val draft: String = "",
    val lines: List<ChatLine> = emptyList(),
    val isWorking: Boolean = false,
    val isSavingSettings: Boolean = false,
    val requestError: String? = null,
    val settingsError: String? = null,
    val corruptedSettings: Boolean = false,
    val pendingApproval: PendingApproval? = null,
    /** Ordered record of what the user answered, so tests and logs can assert the gate ran. */
    val approvalDecisions: List<Boolean> = emptyList()
)

internal const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
internal const val PAGE_CHAT = "chat"
internal const val PAGE_SETTINGS = "settings"

/** Thin seam over [AgentLoop] so the ViewModel can be driven by a fake in JVM tests. */
interface AgentRunner {
    suspend fun run(
        config: AgentLoopConfig,
        userMessage: String,
        history: MutableList<JsonObject>
    ): String
}

/** Mirror of [AgentLoop.Config] with a no-arg default, so the seam does not leak the loop. */
data class AgentLoopConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val systemPrompt: String = AgentLoop.DEFAULT_SYSTEM
)

private class LoopAgentRunner(private val loop: AgentLoop) : AgentRunner {
    override suspend fun run(
        config: AgentLoopConfig,
        userMessage: String,
        history: MutableList<JsonObject>
    ): String = loop.run(
        config = AgentLoop.Config(
            baseUrl = config.baseUrl,
            apiKey = config.apiKey,
            model = config.model,
            systemPrompt = config.systemPrompt
        ),
        userMessage = userMessage,
        history = history
    )
}

/**
 * Owns every piece of chat/settings/approval state that used to live in `remember {}` blocks.
 *
 * Surviving configuration changes is the point: a rotation during a model call keeps the
 * in-flight request, the transcript and the approval dialog instead of dropping them.
 */
class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val secureSettings: SecureSettingsStore,
    agentRunnerFactory: (ApprovalGate) -> AgentRunner,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    /** Trimmed history handed to the model. Not part of the UI state: it never renders. */
    private val history = mutableListOf<JsonObject>()

    // The gate is created once, outside the Compose tree, so its approval callback can reach
    // the ViewModel's state without a composition-local hand-off.
    private val approvalGate = ApprovalGate(
        onRequestApproval = { toolName, args -> awaitApproval(toolName, args) },
        mainDispatcher = mainDispatcher
    )

    private val agentRunner: AgentRunner = agentRunnerFactory(approvalGate)

    private var nextLineId: Long = 0L

    init {
        // A process death mid-request leaves no coroutine to finish, so the flag is the only
        // evidence the user gets that their message was lost rather than answered.
        if (savedStateHandle.get<Boolean>(KEY_REQUEST_IN_FLIGHT) == true) {
            savedStateHandle[KEY_REQUEST_IN_FLIGHT] = false
            _uiState.update { it.copy(requestError = INTERRUPTED_BY_PROCESS_DEATH) }
        }
    }

    fun loadSettings() {
        viewModelScope.launch {
            val reads = withContext(ioDispatcher) {
                listOf(KEY_BASE_URL, KEY_MODEL, KEY_API_KEY, KEY_TAVILY_KEY)
                    .associateWith { secureSettings.read(it) }
            }
            if (reads.values.any { it is SecureSettings.ReadResult.Corrupted }) {
                _uiState.update {
                    it.copy(
                        corruptedSettings = true,
                        settingsError = CORRUPTED_SETTINGS_MESSAGE,
                        loadedValues = null
                    )
                }
            } else {
                fun stored(key: String): String? =
                    (reads[key] as? SecureSettings.ReadResult.Found)?.value

                _uiState.update {
                    it.copy(
                        loadedValues = StoredValues(
                            baseUrl = stored(KEY_BASE_URL) ?: DEFAULT_BASE_URL,
                            model = stored(KEY_MODEL).orEmpty(),
                            apiKey = stored(KEY_API_KEY).orEmpty(),
                            tavilyKey = stored(KEY_TAVILY_KEY).orEmpty()
                        ),
                        settingsError = null
                    )
                }
            }
        }
    }

    fun onDraftChange(value: String) = _uiState.update { it.copy(draft = value) }

    fun onOpenSettings() = _uiState.update { it.copy(page = PAGE_SETTINGS) }

    fun onCloseSettings() = _uiState.update { it.copy(page = PAGE_CHAT) }

    fun setRequestError(message: String?) = _uiState.update { it.copy(requestError = message) }

    fun onSettingsFieldChange(field: SettingsField, value: String) = _uiState.update { state ->
        val current = state.loadedValues ?: StoredValues()
        val updated = when (field) {
            SettingsField.BASE_URL -> current.copy(baseUrl = value)
            SettingsField.MODEL -> current.copy(model = value)
            SettingsField.API_KEY -> current.copy(apiKey = value)
            SettingsField.TAVILY_KEY -> current.copy(tavilyKey = value)
        }
        state.copy(loadedValues = updated, settingsError = null)
    }

    fun saveSettings() {
        val state = _uiState.value
        if (state.isSavingSettings) return
        val values = state.loadedValues ?: return
        _uiState.update { it.copy(isSavingSettings = true) }
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    secureSettings.put(KEY_BASE_URL, values.baseUrl.trim())
                    secureSettings.put(KEY_MODEL, values.model.trim())
                    if (values.apiKey.isBlank()) secureSettings.remove(KEY_API_KEY)
                    else secureSettings.put(KEY_API_KEY, values.apiKey)
                    if (values.tavilyKey.isBlank()) secureSettings.remove(KEY_TAVILY_KEY)
                    else secureSettings.put(KEY_TAVILY_KEY, values.tavilyKey)
                }
                _uiState.update { it.copy(settingsError = null, page = PAGE_CHAT) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(settingsError = SAVE_FAILED_PREFIX + (error.message ?: SAVE_FAILED_FALLBACK))
                }
            } finally {
                _uiState.update { it.copy(isSavingSettings = false) }
            }
        }
    }

    /** Recovery path for [SecureSettings.ReadResult.Corrupted]; never throws. */
    fun clearAllSettings() {
        _uiState.update { it.copy(corruptedSettings = false) }
        viewModelScope.launch {
            withContext(ioDispatcher) { secureSettings.clearAll() }
            _uiState.update {
                it.copy(
                    loadedValues = StoredValues(),
                    settingsError = null,
                    page = PAGE_SETTINGS
                )
            }
        }
    }

    fun dismissCorruptedDialog() = _uiState.update { it.copy(corruptedSettings = false) }

    fun clearConversation() {
        if (_uiState.value.isWorking) return
        history.clear()
        _uiState.update { it.copy(lines = emptyList(), draft = "", requestError = null) }
    }

    fun sendMessage() {
        val state = _uiState.value
        val message = state.draft.trim()
        if (message.isEmpty() || state.isWorking) return
        val values = state.loadedValues ?: StoredValues()

        _uiState.update {
            it.copy(
                draft = "",
                requestError = null,
                isWorking = true,
                lines = it.lines + ChatLine(nextLineId++, fromUser = true, text = message)
            )
        }
        // Written before the call and cleared after it: surviving as `true` means the process
        // died mid-flight.
        savedStateHandle[KEY_REQUEST_IN_FLIGHT] = true

        viewModelScope.launch {
            try {
                val response = try {
                    agentRunner.run(
                        config = AgentLoopConfig(
                            baseUrl = values.baseUrl.trim(),
                            apiKey = values.apiKey,
                            model = values.model.trim()
                        ),
                        userMessage = message,
                        history = history
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _uiState.update { it.copy(requestError = arabicMessageFor(error)) }
                    null
                }
                if (response != null) {
                    _uiState.update {
                        it.copy(lines = it.lines + ChatLine(nextLineId++, fromUser = false, text = response))
                    }
                }
            } finally {
                savedStateHandle[KEY_REQUEST_IN_FLIGHT] = false
                _uiState.update { it.copy(isWorking = false) }
            }
        }
    }

    fun resolveApproval(approved: Boolean) {
        val pending = _uiState.value.pendingApproval ?: return
        _uiState.update {
            it.copy(pendingApproval = null, approvalDecisions = it.approvalDecisions + approved)
        }
        pending.decision.complete(approved)
    }

    /** Number of model messages retained; exposed so tests can assert the transcript was reset. */
    fun historySize(): Int = history.size

    /**
     * The single approval path: publishes the dialog, ticks the countdown and suspends until the
     * user answers or the gate's own deadline cancels this coroutine.
     */
    private suspend fun awaitApproval(toolName: String, args: Map<String, String>): Boolean {
        val pending = PendingApproval(
            toolName = toolName,
            args = args,
            secondsLeft = APPROVAL_TIMEOUT_SECONDS,
            decision = CompletableDeferred()
        )
        withContext(mainDispatcher) {
            _uiState.update { it.copy(pendingApproval = pending) }
        }
        // Started only after the dialog is visible, so the first tick measures a real second
        // of the dialog being on screen rather than of a coroutine still being dispatched.
        val ticker = viewModelScope.launch {
            while (true) {
                delay(1_000L)
                var advanced = false
                _uiState.update { current ->
                    val live = current.pendingApproval
                    // Identity cannot be used here: each tick replaces the object with a copy,
                    // so the comparison must be by decision token, not by reference.
                    if (live == null || live.decision !== pending.decision || live.secondsLeft <= 0) {
                        current
                    } else {
                        advanced = true
                        current.copy(pendingApproval = live.copy(secondsLeft = live.secondsLeft - 1))
                    }
                }
                if (!advanced) return@launch
            }
        }
        try {
            return pending.decision.await()
        } finally {
            ticker.cancel()
            // NonCancellable: on timeout the gate cancels this coroutine, and a cancelled scope
            // would skip the dispatch and leave a dead dialog on screen.
            withContext(NonCancellable + mainDispatcher) {
                _uiState.update { current ->
                    if (current.pendingApproval === pending) current.copy(pendingApproval = null)
                    else current
                }
            }
        }
    }

    private fun arabicMessageFor(error: Exception): String = when (error) {
        // Only our own Arabic messages reach the user; raw exception text never does.
        is AgentException -> error.error.arabicMessage
        is IllegalArgumentException -> error.message ?: GENERIC_REQUEST_ERROR
        else -> GENERIC_REQUEST_ERROR
    }

    companion object {
        /** Presence in [SavedStateHandle] means a request was in flight when the process died. */
        const val KEY_REQUEST_IN_FLIGHT = "request_in_flight"

        const val PAGE_CHAT = "chat"
        const val PAGE_SETTINGS = "settings"

        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

        const val GENERIC_REQUEST_ERROR = "تعذّر إكمال الطلب."
        const val INTERRUPTED_BY_PROCESS_DEATH =
            "انقطع الطلب السابق بسبب إغلاق النظام للتطبيق. يمكنك إعادة الإرسال."

        const val CORRUPTED_SETTINGS_MESSAGE =
            "تعذّر فك تشفير الإعدادات المحفوظة. يمكنك مسح الإعدادات التالفة وإعادة إدخالها."

        const val NETWORK_EGRESS_DISCLOSURE =
            "يُرسل نص محادثتك ومحتوى الصفحات التي تجلبها إلى مزوّد النموذج الذي تُحدّده. " +
                "لا يُخزَّن شيء على أي خادم يملكه التطبيق."

        private const val SAVE_FAILED_PREFIX = "تعذر حفظ الإعدادات المشفرة: "
        private const val SAVE_FAILED_FALLBACK = "خطأ تخزين"

        /** Derived, never duplicated: the gate owns the deadline. */
        val APPROVAL_TIMEOUT_SECONDS: Int = (ApprovalGate.DEFAULT_TIMEOUT_MILLIS / 1_000L).toInt()

        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
        const val KEY_API_KEY = "provider_api_key"
        const val KEY_TAVILY_KEY = "tavily_api_key"

        /** Builds a runner from the gate the ViewModel owns, so the loop cannot bypass it. */
        fun loopRunnerFactory(buildLoop: (ApprovalGate) -> AgentLoop): (ApprovalGate) -> AgentRunner =
            { gate -> LoopAgentRunner(buildLoop(gate)) }
    }
}

/** Which settings field a text change applies to. */
enum class SettingsField { BASE_URL, MODEL, API_KEY, TAVILY_KEY }
