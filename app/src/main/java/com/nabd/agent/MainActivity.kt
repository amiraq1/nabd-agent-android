package com.nabd.agent

import android.content.Context
import android.os.Bundle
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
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

private const val ONBOARDING_PREFERENCES = "nabd_onboarding"
private const val KEY_ONBOARDING_COMPLETED = "completed"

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
    val context = LocalContext.current
    // The onboarding flag is read once (remember) so the decision is stable for this composition
    // and written back when the user taps start; no other screen ever reads it. Keys match the
    // original PR #5: prefs "nabd_onboarding", key "completed", MODE_PRIVATE.
    val onboardingPreferences = remember(context) {
        context.getSharedPreferences(ONBOARDING_PREFERENCES, Context.MODE_PRIVATE)
    }
    val onboardingCompleted = remember(context) {
        onboardingPreferences.getBoolean(KEY_ONBOARDING_COMPLETED, false)
    }
    var showOnboarding by remember(context) { mutableStateOf(!onboardingCompleted) }

    if (showOnboarding) {
        OnboardingScreen(
            onStart = {
                onboardingPreferences.edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).apply()
                showOnboarding = false
            }
        )
    } else if (state.page == ChatViewModel.PAGE_SETTINGS) {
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
            title = { Text("تعذّر فك تشفير الإعدادات", fontWeight = FontWeight.Bold) },
            text = { Text(ChatViewModel.CORRUPTED_SETTINGS_MESSAGE) },
            confirmButton = {
                Button(onClick = model::clearAllSettings) { Text("مسح وإعادة تعيين") }
            },
            dismissButton = {
                TextButton(onClick = model::dismissCorruptedDialog) { Text("لاحقاً") }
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
        title = { Text("هل تسمح بتنفيذ الأداة؟", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("الأداة: ${ApprovalDisplaySanitizer.sanitizeForDisplay(pending.toolName)}")
                pending.args["url"]?.let { rawUrl ->
                    // Shown LTR and isolated so RTL layout cannot reorder the host visually.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            "المضيف المستهدف: ${ApprovalDisplaySanitizer.extractTargetHost(rawUrl) ?: "(رابط غير صالح)"}",
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                textDirection = TextDirection.Ltr
                            )
                        )
                    }
                }
                Text("المدخلات:")
                pending.args.forEach { (key, value) ->
                    val isUrl = key == "url"
                    Text(
                        "• ${ApprovalDisplaySanitizer.sanitizeForDisplay(key)}: " +
                            ApprovalDisplaySanitizer.sanitizeForDisplay(value),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = if (isUrl) FontFamily.Monospace else FontFamily.Default,
                            textDirection = if (isUrl) TextDirection.Ltr else TextDirection.Content
                        )
                    )
                }
                Text("لن تُنفّذ الأداة إلا بعد اختيار السماح.")
                Text("إن لم تستجب خلال دقيقتين، سيُرفض الطلب تلقائيًا.")
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { pending.secondsLeft / total.toFloat() },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "الوقت المتبقي: ${pending.secondsLeft} ثانية",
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
            Button(onClick = { onResolve(false) }) { Text("رفض") }
        },
        dismissButton = {
            TextButton(onClick = { onResolve(true) }) { Text("السماح مرة واحدة") }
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
                        Text("نبض Agent", fontWeight = FontWeight.Bold)
                        Text(
                            "وكيل على الجهاز",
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
                        Icon(Icons.Default.DeleteSweep, contentDescription = "مسح المحادثة")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "الإعدادات")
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
                            placeholder = { Text("اكتب رسالتك...") },
                            enabled = !isWorking,
                            maxLines = 5,
                            shape = RoundedCornerShape(28.dp)
                        )
                        FilledIconButton(
                            onClick = onSend,
                            enabled = !isWorking && draft.isNotBlank(),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "إرسال")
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
                    "مرحباً",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "اضبط المزود ومفاتيح API من الإعدادات.\nسيطلب التطبيق موافقتك قبل أي أداة.",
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
                            "جارٍ التفكير أو انتظار موافقتك…",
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
                    if (isUser) "أنت" else "Nabd Agent",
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
                title = { Text("الإعدادات") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("إلغاء") }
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
                label = { Text("عنوان API") },
                placeholder = { Text("https://api.openai.com/v1") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            OutlinedTextField(
                value = model,
                onValueChange = onModelChange,
                label = { Text("اسم النموذج") },
                placeholder = { Text("مثال: gpt-4o-mini") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text("مفتاح API") },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true
            )
            OutlinedTextField(
                value = tavilyKey,
                onValueChange = onTavilyKeyChange,
                label = { Text("مفتاح Tavily (اختياري)") },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true
            )
            Text(
                "تُخزّن المفاتيح محلياً بتشفير AES-256-GCM عبر Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    ChatViewModel.NETWORK_EGRESS_DISCLOSURE,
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
                    if (isSaving) "جارٍ الحفظ…" else "حفظ الإعدادات",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
