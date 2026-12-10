package com.nabd.agent

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.nabd.agent.agent.AgentException
import com.nabd.agent.agent.AgentLoop
import com.nabd.agent.agent.ToolRegistry
import com.nabd.agent.security.ApprovalDisplaySanitizer
import com.nabd.agent.security.ApprovalGate
import com.nabd.agent.security.SecureSettings
import com.nabd.agent.tools.FetchUrlTool
import com.nabd.agent.tools.TavilySearchTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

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

private data class ChatLine(val id: Long, val fromUser: Boolean, val text: String)

private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

private const val GENERIC_REQUEST_ERROR = "تعذّر إكمال الطلب."

/** Derived, never duplicated: the gate owns the deadline. */
private val APPROVAL_TIMEOUT_SECONDS: Int = (ApprovalGate.DEFAULT_TIMEOUT_MILLIS / 1_000L).toInt()

private const val NETWORK_EGRESS_DISCLOSURE =
    "يُرسل نص محادثتك ومحتوى الصفحات التي تجلبها إلى مزوّد النموذج الذي تُحدّده. " +
        "لا يُخزَّن شيء على أي خادم يملكه التطبيق."

private const val CORRUPTED_SETTINGS_MESSAGE =
    "تعذّر فك تشفير الإعدادات المحفوظة. يمكنك مسح الإعدادات التالفة وإعادة إدخالها."

private data class StoredValues(
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = "",
    val apiKey: String = "",
    val tavilyKey: String = "",
    val error: String? = null,
    val corrupted: Boolean = false
)

private data class PendingApproval(
    val toolName: String,
    val args: Map<String, String>,
    val decision: CompletableDeferred<Boolean>
)

@Composable
private fun NabdAgentApp(secureSettings: SecureSettings) {
    var loadedValues by remember { mutableStateOf<StoredValues?>(null) }
    LaunchedEffect(secureSettings) {
        loadedValues = withContext(Dispatchers.IO) {
            val reads = listOf(KEY_BASE_URL, KEY_MODEL, KEY_API_KEY, KEY_TAVILY_KEY)
                .associateWith { secureSettings.read(it) }
            if (reads.values.any { it is SecureSettings.ReadResult.Corrupted }) {
                StoredValues(error = CORRUPTED_SETTINGS_MESSAGE, corrupted = true)
            } else {
                fun stored(key: String): String? =
                    (reads[key] as? SecureSettings.ReadResult.Found)?.value

                StoredValues(
                    baseUrl = stored(KEY_BASE_URL) ?: DEFAULT_BASE_URL,
                    model = stored(KEY_MODEL).orEmpty(),
                    apiKey = stored(KEY_API_KEY).orEmpty(),
                    tavilyKey = stored(KEY_TAVILY_KEY).orEmpty()
                )
            }
        }
    }

    val initialValues = loadedValues
    if (initialValues == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    NabdAgentAppContent(secureSettings, initialValues)
}

@Composable
private fun NabdAgentAppContent(secureSettings: SecureSettings, loadedValues: StoredValues) {
    var baseUrl by remember { mutableStateOf(loadedValues.baseUrl) }
    var model by remember { mutableStateOf(loadedValues.model) }
    var apiKey by remember { mutableStateOf(loadedValues.apiKey) }
    var tavilyKey by remember { mutableStateOf(loadedValues.tavilyKey) }
    var settingsError by remember { mutableStateOf(loadedValues.error) }
    var corruptedSettings by remember { mutableStateOf(loadedValues.corrupted) }
    var page by remember { mutableStateOf("chat") }
    var draft by remember { mutableStateOf("") }
    var isWorking by remember { mutableStateOf(false) }
    var isSavingSettings by remember { mutableStateOf(false) }
    var requestError by remember { mutableStateOf<String?>(null) }
    val chatLines = remember { mutableStateListOf<ChatLine>() }
    var nextChatLineId by remember { mutableLongStateOf(0L) }
    val history = remember { mutableListOf<JsonObject>() }
    val approvalState = remember { mutableStateOf<PendingApproval?>(null) }
    val scope = rememberCoroutineScope()

    // Keep the current fail-closed, one-approval-per-tool-execution gate intact.
    val gate = remember {
        ApprovalGate(onRequestApproval = { toolName, args ->
            val request = PendingApproval(toolName, args, CompletableDeferred())
            withContext(Dispatchers.Main.immediate) { approvalState.value = request }
            try {
                request.decision.await()
            } finally {
                // NonCancellable: on timeout the gate cancels this coroutine, and a cancelled
                // scope would skip the dispatch, leaving a dead dialog on screen.
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (approvalState.value === request) approvalState.value = null
                }
            }
        })
    }
    val registry = remember {
        ToolRegistry(
            listOf(
                TavilySearchTool(apiKeyProvider = { secureSettings.get(KEY_TAVILY_KEY) }),
                FetchUrlTool()
            )
        )
    }
    val agentLoop = remember { AgentLoop(toolRegistry = registry, approvalGate = gate) }

    if (page == "settings") {
        SettingsScreen(
            baseUrl = baseUrl,
            onBaseUrlChange = { baseUrl = it },
            model = model,
            onModelChange = { model = it },
            apiKey = apiKey,
            onApiKeyChange = { apiKey = it },
            tavilyKey = tavilyKey,
            onTavilyKeyChange = { tavilyKey = it },
            error = settingsError,
            isSaving = isSavingSettings,
            onSave = {
                if (!isSavingSettings) {
                    isSavingSettings = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                secureSettings.put(KEY_BASE_URL, baseUrl.trim())
                                secureSettings.put(KEY_MODEL, model.trim())
                                if (apiKey.isBlank()) secureSettings.remove(KEY_API_KEY)
                                else secureSettings.put(KEY_API_KEY, apiKey)
                                if (tavilyKey.isBlank()) secureSettings.remove(KEY_TAVILY_KEY)
                                else secureSettings.put(KEY_TAVILY_KEY, tavilyKey)
                            }
                            settingsError = null
                            page = "chat"
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            settingsError = "تعذر حفظ الإعدادات المشفرة: ${error.message ?: "خطأ تخزين"}"
                        } finally {
                            isSavingSettings = false
                        }
                    }
                }
            },
            onBack = { page = "chat" }
        )
    } else {
        ChatScreen(
            chatLines = chatLines,
            draft = draft,
            onDraftChange = { draft = it },
            isWorking = isWorking,
            requestError = requestError,
            onOpenSettings = { page = "settings" },
            onClearConversation = {
                if (!isWorking) {
                    chatLines.clear()
                    history.clear()
                    requestError = null
                    draft = ""
                }
            },
            onSend = {
                val message = draft.trim()
                if (message.isNotEmpty() && !isWorking) {
                    draft = ""
                    requestError = null
                    chatLines.add(ChatLine(id = nextChatLineId++, fromUser = true, text = message))
                    isWorking = true
                    scope.launch {
                        try {
                            val response = runAgentRequestWithErrorReporting(
                                request = {
                                    agentLoop.run(
                                        config = AgentLoop.Config(
                                            baseUrl = baseUrl.trim(),
                                            apiKey = apiKey,
                                            model = model.trim()
                                        ),
                                        userMessage = message,
                                        history = history
                                    )
                                },
                                onError = { error ->
                                    // Only our own Arabic messages reach the user; raw exception
                                    // text (provider bodies, English I/O errors) never does.
                                    requestError = when (error) {
                                        is AgentException -> error.error.arabicMessage
                                        is IllegalArgumentException ->
                                            error.message ?: GENERIC_REQUEST_ERROR
                                        else -> GENERIC_REQUEST_ERROR
                                    }
                                }
                            )
                            if (response != null) {
                                chatLines.add(ChatLine(id = nextChatLineId++, fromUser = false, text = response))
                            }
                        } finally {
                            isWorking = false
                        }
                    }
                }
            }
        )
    }

    if (corruptedSettings) {
        AlertDialog(
            onDismissRequest = { corruptedSettings = false },
            title = { Text("تعذّر فك تشفير الإعدادات", fontWeight = FontWeight.Bold) },
            text = { Text(CORRUPTED_SETTINGS_MESSAGE) },
            confirmButton = {
                Button(
                    onClick = {
                        corruptedSettings = false
                        scope.launch {
                            withContext(Dispatchers.IO) { secureSettings.clearAll() }
                            baseUrl = DEFAULT_BASE_URL
                            model = ""
                            apiKey = ""
                            tavilyKey = ""
                            settingsError = null
                            page = "settings"
                        }
                    }
                ) { Text("مسح وإعادة تعيين") }
            },
            dismissButton = {
                TextButton(onClick = { corruptedSettings = false }) { Text("لاحقاً") }
            }
        )
    }

    approvalState.value?.let { pending ->
        // Mirrors ApprovalGate.DEFAULT_TIMEOUT_MILLIS; the gate owns the real deadline and the
        // counter below is only its visual echo.
        var secondsLeft by remember(pending) { mutableIntStateOf(APPROVAL_TIMEOUT_SECONDS) }
        LaunchedEffect(pending) {
            while (secondsLeft > 0) {
                delay(1_000L)
                secondsLeft--
            }
        }
        AlertDialog(
            onDismissRequest = { pending.decision.complete(false) },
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
                        progress = { secondsLeft / APPROVAL_TIMEOUT_SECONDS.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "الوقت المتبقي: $secondsLeft ثانية",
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
                Button(onClick = { pending.decision.complete(false) }) { Text("رفض") }
            },
            dismissButton = {
                TextButton(onClick = { pending.decision.complete(true) }) {
                    Text("السماح مرة واحدة")
                }
            }
        )
    }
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
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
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
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                singleLine = true
            )
            OutlinedTextField(
                value = tavilyKey,
                onValueChange = onTavilyKeyChange,
                label = { Text("مفتاح Tavily (اختياري)") },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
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
                    NETWORK_EGRESS_DISCLOSURE,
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

private const val KEY_BASE_URL = "base_url"
private const val KEY_MODEL = "model"
private const val KEY_API_KEY = "provider_api_key"
private const val KEY_TAVILY_KEY = "tavily_api_key"
