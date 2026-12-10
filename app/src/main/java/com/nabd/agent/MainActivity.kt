package com.nabd.agent

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nabd.agent.agent.AgentLoop
import com.nabd.agent.agent.ToolRegistry
import com.nabd.agent.security.ApprovalDisplaySanitizer
import com.nabd.agent.security.SecureSettings
import com.nabd.agent.tools.FetchUrlTool
import com.nabd.agent.tools.TavilySearchTool
import com.nabd.agent.ui.ChatLine
import com.nabd.agent.ui.ChatUiState
import com.nabd.agent.ui.ChatViewModel
import com.nabd.agent.ui.PendingApproval
import com.nabd.agent.ui.SettingsField

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keeps the conversation out of screenshots and the recents thumbnail.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        val secureSettings = SecureSettings(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        NabdAgentApp(secureSettings)
                    }
                }
            }
        }
        // L-07: on API 26-30 an overlay could pass touches through to the approval dialog and
        // let a click-jacking window "grant" a network-capable tool. FLAG_WINDOW_IS_OBSCURED
        // is the only signal available on those levels; API 31+ already filters by default.
        findViewById<View>(android.R.id.content)?.filterTouchesWhenObscured = true
    }
}

@Composable
private fun NabdAgentApp(secureSettings: SecureSettings) {
    // The factory keeps the ViewModel free of Context while still binding it to this activity's
    // ViewModelStore, so configuration changes no longer drop the transcript or an in-flight call.
    val factory = remember(secureSettings) {
        viewModelFactory {
            initializer {
                val registry = ToolRegistry(
                    listOf(
                        TavilySearchTool(
                            apiKeyProvider = {
                                secureSettings.get(ChatViewModel.KEY_TAVILY_KEY)
                            }
                        ),
                        FetchUrlTool()
                    )
                )
                ChatViewModel(
                    savedStateHandle = createSavedStateHandle(),
                    secureSettings = secureSettings,
                    // The ViewModel owns the gate, so the loop is built around the gate it passes in.
                    agentRunnerFactory = ChatViewModel.loopRunnerFactory { gate ->
                        AgentLoop(toolRegistry = registry, approvalGate = gate)
                    }
                )
            }
        }
    }
    val model: ChatViewModel = viewModel(factory = factory)
    val state by model.uiState.collectAsState()

    LaunchedEffect(model) { model.loadSettings() }

    if (state.loadedValues == null && !state.corruptedSettings) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    NabdAgentAppContent(model, state)
}

@Composable
private fun NabdAgentAppContent(model: ChatViewModel, state: ChatUiState) {
    if (state.page == ChatViewModel.PAGE_SETTINGS) {
        val values = state.loadedValues ?: return
        SettingsScreen(
            baseUrl = values.baseUrl,
            onBaseUrlChange = { model.onSettingsFieldChange(SettingsField.BASE_URL, it) },
            model = values.model,
            onModelChange = { model.onSettingsFieldChange(SettingsField.MODEL, it) },
            apiKey = values.apiKey,
            onApiKeyChange = { model.onSettingsFieldChange(SettingsField.API_KEY, it) },
            tavilyKey = values.tavilyKey,
            onTavilyKeyChange = { model.onSettingsFieldChange(SettingsField.TAVILY_KEY, it) },
            error = state.settingsError,
            isSaving = state.isSavingSettings,
            onSave = model::saveSettings,
            onBack = model::onCloseSettings
        )
    } else {
        ChatScreen(
            chatLines = state.lines,
            draft = state.draft,
            onDraftChange = model::onDraftChange,
            isWorking = state.isWorking,
            requestError = state.requestError,
            onOpenSettings = model::onOpenSettings,
            onClearConversation = model::clearConversation,
            onSend = model::sendMessage
        )
    }

    if (state.corruptedSettings) {
        AlertDialog(
            onDismissRequest = model::dismissCorruptedDialog,
            title = { Text(stringResource(R.string.corrupted_settings_title), fontWeight = FontWeight.Bold) },
            text = { Text(ChatViewModel.CORRUPTED_SETTINGS_MESSAGE) },
            confirmButton = {
                Button(onClick = model::clearAllSettings) {
                    Text(stringResource(R.string.corrupted_settings_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = model::dismissCorruptedDialog) {
                    Text(stringResource(R.string.corrupted_settings_later))
                }
            }
        )
    }

    state.pendingApproval?.let { pending ->
        ApprovalDialog(pending = pending, onResolve = model::resolveApproval)
    }
}

@Composable
private fun ApprovalDialog(pending: PendingApproval, onResolve: (Boolean) -> Unit) {
    // The counter is owned by the ViewModel and derived from ApprovalGate.DEFAULT_TIMEOUT_MILLIS;
    // the gate itself still owns the real deadline.
    val total = ChatViewModel.APPROVAL_TIMEOUT_SECONDS
    AlertDialog(
        onDismissRequest = { onResolve(false) },
        title = { Text(stringResource(R.string.approval_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    stringResource(
                        R.string.approval_tool_name,
                        ApprovalDisplaySanitizer.sanitizeForDisplay(pending.toolName)
                    )
                )
                pending.args["url"]?.let { rawUrl ->
                    // Shown LTR and isolated so RTL layout cannot reorder the host visually.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            stringResource(
                                R.string.approval_target_host,
                                ApprovalDisplaySanitizer.extractTargetHost(rawUrl)
                                    ?: stringResource(R.string.approval_invalid_url)
                            ),
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                textDirection = TextDirection.Ltr
                            )
                        )
                    }
                }
                Text(stringResource(R.string.approval_args_heading))
                pending.args.forEach { (key, value) ->
                    val isUrl = key == "url"
                    Text(
                        stringResource(
                            R.string.approval_arg_entry,
                            ApprovalDisplaySanitizer.sanitizeForDisplay(key),
                            ApprovalDisplaySanitizer.sanitizeForDisplay(value)
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = if (isUrl) FontFamily.Monospace else FontFamily.Default,
                            textDirection = if (isUrl) TextDirection.Ltr else TextDirection.Content
                        )
                    )
                }
                Text(stringResource(R.string.approval_notice_requires_allow))
                Text(stringResource(R.string.approval_notice_auto_deny))
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { pending.secondsLeft / total.toFloat() },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    stringResource(R.string.approval_time_remaining, pending.secondsLeft),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        },
        // The safe choice is the visually dominant one: refusing is the filled button, while
        // granting a network-capable tool takes a deliberate tap on the quieter control.
        confirmButton = {
            Button(onClick = { onResolve(false) }) { Text(stringResource(R.string.approval_deny)) }
        },
        dismissButton = {
            TextButton(onClick = { onResolve(true) }) {
                Text(stringResource(R.string.approval_allow_once))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(
    chatLines: List<ChatLine>,
    draft: String,
    onDraftChange: (String) -> Unit,
    isWorking: Boolean,
    requestError: String?,
    onOpenSettings: () -> Unit,
    onClearConversation: () -> Unit,
    onSend: () -> Unit
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.app_title), fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.app_subtitle),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onClearConversation,
                        enabled = !isWorking && chatLines.isNotEmpty()
                    ) {
                        Icon(
                            Icons.Default.DeleteSweep,
                            contentDescription = stringResource(R.string.action_clear_conversation)
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_open_settings)
                        )
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    requestError?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = onDraftChange,
                            modifier = Modifier.weight(1f),
                            placeholder = { Text(stringResource(R.string.chat_draft_placeholder)) },
                            enabled = !isWorking,
                            maxLines = 5,
                            shape = RoundedCornerShape(28.dp)
                        )
                        FilledIconButton(
                            onClick = onSend,
                            enabled = !isWorking && draft.isNotBlank(),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = stringResource(R.string.action_send)
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        if (chatLines.isEmpty()) {
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    stringResource(R.string.chat_greeting_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.chat_greeting_body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(chatLines, key = { line -> line.id }) { line ->
                    ChatBubble(line)
                }
                if (isWorking) {
                    item {
                        Text(
                            stringResource(R.string.chat_working_indicator),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, top = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(line: ChatLine) {
    val isUser = line.fromUser
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            color = if (isUser) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomStart = if (isUser) 20.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 20.dp
            ),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    stringResource(
                        if (isUser) R.string.chat_speaker_user else R.string.chat_speaker_agent
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(line.text, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    baseUrl: String,
    onBaseUrlChange: (String) -> Unit,
    model: String,
    onModelChange: (String) -> Unit,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    tavilyKey: String,
    onTavilyKeyChange: (String) -> Unit,
    error: String?,
    isSaving: Boolean,
    onSave: () -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(stringResource(R.string.settings_cancel)) }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = baseUrl,
                onValueChange = onBaseUrlChange,
                label = { Text(stringResource(R.string.settings_base_url_label)) },
                placeholder = { Text(stringResource(R.string.settings_base_url_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            OutlinedTextField(
                value = model,
                onValueChange = onModelChange,
                label = { Text(stringResource(R.string.settings_model_label)) },
                placeholder = { Text(stringResource(R.string.settings_model_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text(stringResource(R.string.settings_api_key_label)) },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true
            )
            OutlinedTextField(
                value = tavilyKey,
                onValueChange = onTavilyKeyChange,
                label = { Text(stringResource(R.string.settings_tavily_key_label)) },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true
            )
            Text(
                stringResource(R.string.settings_storage_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    stringResource(R.string.settings_privacy_disclosure),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp)
                )
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onSave,
                enabled = !isSaving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text(
                    stringResource(
                        if (isSaving) R.string.settings_saving else R.string.settings_save
                    ),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
