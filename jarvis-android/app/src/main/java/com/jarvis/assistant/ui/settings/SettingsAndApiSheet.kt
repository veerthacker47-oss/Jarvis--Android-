package com.jarvis.assistant.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.ai.model.RoutingDiagnostics
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.ModelCostTier
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.SelectionMode
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.state.PermissionStatusChecker
import com.jarvis.assistant.ui.theme.JarvisColors

private enum class SettingsTab(val title: String) {
    PROVIDERS("AI & Routing"),
    VOICE("Voice"),
    PERMISSIONS("Permissions")
}

@Composable
fun SettingsAndApiSheet(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    onRequestMicPermission: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestScreenCaptureConsent: () -> Unit,
    onClose: () -> Unit
) {
    var activeTab by remember { mutableStateOf(SettingsTab.PROVIDERS) }
    var editingProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var showProviderDialog by remember { mutableStateOf(false) }
    var addKeyProviderId by remember { mutableStateOf<String?>(null) }
    var searchKeyTarget by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = JarvisColors.PureWhite)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("SYSTEM CONFIGURATION", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Settings, AI Providers & Permissions", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(JarvisColors.SurfaceDark)
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Active Time Zone", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
            Text(uiState.activeTimeZoneLabel, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingsTab.entries.forEach { tab ->
                val selected = tab == activeTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                        .clickable { activeTab = tab }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tab.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                    )
                }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        var replaceKeyTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
        when (activeTab) {
            SettingsTab.PROVIDERS -> ProvidersSection(
                providers = uiState.providers,
                testingProviderId = uiState.testingProviderId,
                tavilyConfigured = uiState.tavilyConfigured,
                braveConfigured = uiState.braveConfigured,
                searchModeSummary = uiState.searchModeSummary,
                selectionMode = uiState.selectionMode,
                modelCostPolicy = uiState.modelCostPolicy,
                privacyLevel = uiState.privacyLevel,
                preferredProviderId = uiState.preferredProviderId,
                recentDiagnostics = uiState.recentRoutingDiagnostics,
                resumableCheckpoints = uiState.resumableAgentCheckpoints,
                onUpdateRoutingPolicy = { mode, cost, privacy, prefId ->
                    viewModel.setModelSelectionPolicy(mode, cost, privacy, prefId)
                },
                onResumeCheckpoint = viewModel::resumeAgentCheckpoint,
                onDismissCheckpoint = viewModel::dismissAgentCheckpoint,
                onConfigureTavily = { searchKeyTarget = "Tavily" },
                onClearTavily = viewModel::clearTavilySearchKey,
                onConfigureBrave = { searchKeyTarget = "Brave" },
                onClearBrave = viewModel::clearBraveSearchKey,
                onAddProvider = {
                    editingProvider = null
                    showProviderDialog = true
                },
                onEditProvider = { provider ->
                    editingProvider = provider
                    showProviderDialog = true
                },
                onTestProvider = viewModel::testProviderConnection,
                onToggleProvider = viewModel::toggleProviderEnabled,
                onDeleteProvider = viewModel::deleteProvider,
                onMovePriority = viewModel::moveProviderPriority,
                onAddKey = { addKeyProviderId = it },
                onReplaceKey = { providerId, keyId -> replaceKeyTarget = providerId to keyId },
                onToggleKey = viewModel::toggleKeyEnabled,
                onRemoveKey = viewModel::removeKeyFromProvider,
                modifier = Modifier.weight(1f)
            )

            SettingsTab.VOICE -> VoiceSection(
                uiState = uiState,
                viewModel = viewModel,
                modifier = Modifier.weight(1f)
            )

            SettingsTab.PERMISSIONS -> PermissionsSection(
                uiState = uiState,
                onRequestMic = onRequestMicPermission,
                onRequestCamera = onRequestCameraPermission,
                onRequestNotifications = onRequestNotificationPermission,
                onRequestScreenCapture = onRequestScreenCaptureConsent,
                onRevokeScreenCapture = viewModel::revokeScreenCaptureConsent,
                onToggleOverlay = viewModel::setOverlayEnabled,
                onToggleOverlayReducedMotion = viewModel::setOverlayReducedMotion,
                onToggleNotificationReader = viewModel::setNotificationReaderEnabled,
                onToggleContinuousAwareness = viewModel::setContinuousAwarenessEnabled,
                onPauseAwareness = { viewModel.pauseContinuousAwareness() },
                onResumeAwareness = viewModel::resumeContinuousAwareness,
                onOpenWizard = { viewModel.openModal(ActiveModal.PERMISSION_WIZARD) },
                onRefresh = viewModel::refreshPermissions,
                modifier = Modifier.weight(1f)
            )
        }
        replaceKeyTarget?.let { (providerId, keyId) ->
            ReplaceKeyDialog(
                onDismiss = { replaceKeyTarget = null },
                onReplace = { newKey ->
                    viewModel.replaceKeySecret(providerId, keyId, newKey)
                    replaceKeyTarget = null
                }
            )
        }
        searchKeyTarget?.let { engineName ->
            SearchKeyDialog(
                engineName = engineName,
                onDismiss = { searchKeyTarget = null },
                onSave = { rawKey ->
                    if (engineName == "Tavily") {
                        viewModel.saveTavilySearchKey(rawKey)
                    } else {
                        viewModel.saveBraveSearchKey(rawKey)
                    }
                    searchKeyTarget = null
                }
            )
        }
    }

    if (showProviderDialog) {
        ProviderEditorDialog(
            initial = editingProvider,
            nextPriority = uiState.providers.size + 1,
            onDismiss = { showProviderDialog = false },
            onSave = { kind, name, endpoint, model, voiceModel, visionModel, reasoningModel, imageGenModel, caps, priority, key, omniFallback, privacy, costTier, supportsJson ->
                viewModel.saveProviderFromOnboardingOrSettings(
                    existingId = editingProvider?.id,
                    kind = kind,
                    displayName = name,
                    endpointUrl = endpoint,
                    defaultModel = model,
                    voiceModel = voiceModel,
                    visionModel = visionModel,
                    reasoningModel = reasoningModel,
                    capabilities = caps,
                    priority = priority,
                    apiKeyInput = key,
                    omniRouteFallback = omniFallback,
                    imageGenerationModel = imageGenModel,
                    privacyLevel = privacy,
                    costTier = costTier,
                    supportsJsonMode = supportsJson
                )
                showProviderDialog = false
            }
        )
    }

    addKeyProviderId?.let { providerId ->
        AddKeyDialog(
            onDismiss = { addKeyProviderId = null },
            onAdd = { label, rawKey ->
                viewModel.addKeyToProvider(providerId, label, rawKey)
                addKeyProviderId = null
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProvidersSection(
    providers: List<ProviderConfig>,
    testingProviderId: String?,
    tavilyConfigured: Boolean,
    braveConfigured: Boolean,
    searchModeSummary: String,
    selectionMode: SelectionMode,
    modelCostPolicy: ModelCostPolicy,
    privacyLevel: PrivacyLevel,
    preferredProviderId: String?,
    recentDiagnostics: List<RoutingDiagnostics>,
    resumableCheckpoints: List<AgentTaskCheckpoint>,
    onUpdateRoutingPolicy: (SelectionMode, ModelCostPolicy, PrivacyLevel, String?) -> Unit,
    onResumeCheckpoint: (String) -> Unit,
    onDismissCheckpoint: (String) -> Unit,
    onConfigureTavily: () -> Unit,
    onClearTavily: () -> Unit,
    onConfigureBrave: () -> Unit,
    onClearBrave: () -> Unit,
    onAddProvider: () -> Unit,
    onEditProvider: (ProviderConfig) -> Unit,
    onTestProvider: (String) -> Unit,
    onToggleProvider: (String) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onMovePriority: (String, Int) -> Unit,
    onAddKey: (String) -> Unit,
    onReplaceKey: (String, String) -> Unit,
    onToggleKey: (String, String) -> Unit,
    onRemoveKey: (String, String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Adaptive routing selects the strongest compatible model per task within your privacy & budget limits.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = onAddProvider) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                Text(" Add Provider", color = JarvisColors.PureWhite)
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "adaptive-routing-policy-card") {
                AdaptiveRoutingPolicyCard(
                    providers = providers,
                    selectionMode = selectionMode,
                    modelCostPolicy = modelCostPolicy,
                    privacyLevel = privacyLevel,
                    preferredProviderId = preferredProviderId,
                    recentDiagnostics = recentDiagnostics,
                    resumableCheckpoints = resumableCheckpoints,
                    onUpdateRoutingPolicy = onUpdateRoutingPolicy,
                    onResumeCheckpoint = onResumeCheckpoint,
                    onDismissCheckpoint = onDismissCheckpoint
                )
            }
            if (providers.isEmpty()) {
                item(key = "no-providers-placeholder") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(JarvisColors.SurfaceDark)
                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
                            .padding(16.dp)
                    ) {
                        Text(
                            text = "No AI providers configured yet. Tap Add Provider to configure OpenAI, Groq, Gemini, Anthropic, OpenRouter, xAI/Grok, OmniRoute, or a custom OpenAI-compatible endpoint.",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.TextSecondary
                        )
                    }
                }
            } else {
                items(providers, key = { it.id }) { provider ->
                    val isTesting = testingProviderId == provider.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(JarvisColors.SurfaceDark)
                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "#${provider.priority} ${provider.displayName}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = JarvisColors.TextPrimary
                                )
                                val latencyPart = provider.lastLatencyMs?.let { " • ${it}ms" }.orEmpty()
                                Text(
                                    text = "${provider.kind.displayTitle} • ${provider.defaultModel} • ${provider.healthStatus.label}$latencyPart",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.TextMuted
                                )
                            }
                            IconButton(onClick = { onMovePriority(provider.id, -1) }) {
                                Icon(Icons.Outlined.ArrowUpward, contentDescription = "Higher Priority", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { onMovePriority(provider.id, 1) }) {
                                Icon(Icons.Outlined.ArrowDownward, contentDescription = "Lower Priority", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { onEditProvider(provider) }) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit Provider", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { onDeleteProvider(provider.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove Provider", tint = JarvisColors.StatusDanger)
                            }
                            Switch(checked = provider.enabled, onCheckedChange = { onToggleProvider(provider.id) })
                        }

                        Text(
                            text = "Endpoint: ${provider.endpointUrl}",
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisColors.TextSecondary
                        )

                        provider.lastStatusMessage?.let { statusMsg ->
                            Text(
                                text = statusMsg,
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.AccentIce
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            provider.capabilities.forEach { cap ->
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(JarvisColors.SurfaceElevated)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(cap.label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                                }
                            }
                        }

                        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 4.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("API Keys (${provider.keys.size})", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = { onTestProvider(provider.id) },
                                    enabled = !isTesting && provider.keys.any { it.enabled }
                                ) {
                                    Text(
                                        text = if (isTesting) "Testing..." else "Test Connection",
                                        color = JarvisColors.AccentIce
                                    )
                                }
                                TextButton(onClick = { onAddKey(provider.id) }) {
                                    Icon(Icons.Outlined.Key, contentDescription = null, tint = JarvisColors.AccentSilver)
                                    Text(" Add Key", color = JarvisColors.AccentSilver)
                                }
                            }
                        }

                        provider.keys.forEach { key ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(JarvisColors.SurfaceElevated)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(key.label, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextPrimary)
                                    Text(
                                        text = "${key.maskedPreview} • Used ${key.usageCount}x • Fails ${key.failureCount}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JarvisColors.TextMuted
                                    )
                                    key.lastError?.let { err ->
                                        Text(err, style = MaterialTheme.typography.labelSmall, color = JarvisColors.StatusWarning)
                                    }
                                }
                                TextButton(onClick = { onReplaceKey(provider.id, key.id) }) {
                                    Text("Change", color = JarvisColors.AccentSilver)
                                }
                                Switch(
                                    checked = key.enabled,
                                    onCheckedChange = { onToggleKey(provider.id, key.id) }
                                )
                                IconButton(onClick = { onRemoveKey(provider.id, key.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Key", tint = JarvisColors.StatusDanger)
                                }
                            }
                        }
                    }
                }
            }

            item(key = "web-search-api-card") {
                WebSearchProvidersCard(
                    tavilyConfigured = tavilyConfigured,
                    braveConfigured = braveConfigured,
                    searchModeSummary = searchModeSummary,
                    onConfigureTavily = onConfigureTavily,
                    onClearTavily = onClearTavily,
                    onConfigureBrave = onConfigureBrave,
                    onClearBrave = onClearBrave
                )
            }
        }
    }
}

@Composable
private fun WebSearchProvidersCard(
    tavilyConfigured: Boolean,
    braveConfigured: Boolean,
    searchModeSummary: String,
    onConfigureTavily: () -> Unit,
    onClearTavily: () -> Unit,
    onConfigureBrave: () -> Unit,
    onClearBrave: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "NATIVE WEB SEARCH & DEEP RESEARCH",
            style = MaterialTheme.typography.labelMedium,
            color = JarvisColors.AccentIce
        )
        Text(
            text = "Active Routing: $searchModeSummary",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.TextPrimary
        )
        Text(
            text = "Optional API keys improve freshness & published-date citations. Stored encrypted in Android Keystore. Without keys, DuckDuckGo/Jsoup fallback stays active.",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextMuted
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(JarvisColors.SurfaceElevated)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Tavily Search API", style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                Text(
                    text = if (tavilyConfigured) "Encrypted key saved" else "Not configured",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (tavilyConfigured) JarvisColors.StatusPositive else JarvisColors.TextMuted
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onConfigureTavily) {
                    Text(if (tavilyConfigured) "Replace" else "Add Key", color = JarvisColors.AccentSilver)
                }
                if (tavilyConfigured) {
                    TextButton(onClick = onClearTavily) {
                        Text("Remove", color = JarvisColors.StatusDanger)
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(JarvisColors.SurfaceElevated)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Brave Search API", style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                Text(
                    text = if (braveConfigured) "Encrypted key saved" else "Not configured",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (braveConfigured) JarvisColors.StatusPositive else JarvisColors.TextMuted
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onConfigureBrave) {
                    Text(if (braveConfigured) "Replace" else "Add Key", color = JarvisColors.AccentSilver)
                }
                if (braveConfigured) {
                    TextButton(onClick = onClearBrave) {
                        Text("Remove", color = JarvisColors.StatusDanger)
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceSection(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    modifier: Modifier = Modifier
) {
    VoiceSettingsPanel(
        uiState = uiState,
        viewModel = viewModel,
        modifier = modifier
    )
}

@Composable
private fun VoiceToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PermissionsSection(
    uiState: JarvisUiState,
    onRequestMic: () -> Unit,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestScreenCapture: () -> Unit,
    onRevokeScreenCapture: () -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
    onToggleOverlayReducedMotion: (Boolean) -> Unit,
    onToggleNotificationReader: (Boolean) -> Unit,
    onToggleContinuousAwareness: (Boolean) -> Unit,
    onPauseAwareness: () -> Unit,
    onResumeAwareness: () -> Unit,
    onOpenWizard: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val p = uiState.permissions
    val awarenessPaused = p.awarenessPausedUntilMs > System.currentTimeMillis()

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Live Android 16 permission state. Every permission explains why it is required.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onRefresh) {
                Text("Refresh", color = JarvisColors.AccentSilver)
            }
        }

        Button(
            onClick = onOpenWizard,
            colors = ButtonDefaults.buttonColors(
                containerColor = JarvisColors.PureWhite,
                contentColor = JarvisColors.Obsidian
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Open Guided Permission Wizard")
        }

        PermissionRow(
            title = "Microphone (RECORD_AUDIO)",
            reason = "Required to hear spoken commands, detect voice activity, and support barge-in.",
            granted = p.microphoneGranted,
            actionLabel = "Grant",
            onAction = onRequestMic
        )
        PermissionRow(
            title = "Camera (CAMERA)",
            reason = "Optional. Required for taking live camera photos in chat and Combined Live Vision + Voice mode.",
            granted = p.cameraGranted,
            actionLabel = "Grant",
            onAction = onRequestCamera
        )
        PermissionRow(
            title = "Notifications (POST_NOTIFICATIONS)",
            reason = "Required for active voice foreground notifications, timers, reminders, and agent updates.",
            granted = p.notificationsGranted,
            actionLabel = "Grant",
            onAction = onRequestNotifications
        )
        PermissionRow(
            title = "Accessibility Service",
            reason = "Optional. Required only if you want J.A.R.V.I.S. to read UI trees and tap/type in supported apps.",
            granted = p.accessibilityEnabled,
            actionLabel = "Open Settings",
            onAction = { PermissionStatusChecker.openAccessibilitySettings(context) }
        )
        PermissionRow(
            title = "Display Over Other Apps",
            reason = "Optional. Permits floating confirmation/status overlay when operating across apps.",
            granted = p.overlayGranted,
            actionLabel = "Open Settings",
            onAction = { PermissionStatusChecker.openOverlaySettings(context) }
        )
        if (p.overlayGranted) {
            VoiceToggleRow(
                title = "Floating HUD & Panda Visual Overlay",
                subtitle = "Shows scan sweeps, target reticles, pointer motion, execution ripples, and Pause/Cancel controls.",
                checked = p.overlayFeatureEnabled,
                onCheckedChange = onToggleOverlay
            )
            if (p.overlayFeatureEnabled) {
                VoiceToggleRow(
                    title = "Reduced Motion Overlay",
                    subtitle = "Replaces sweeps and ripples with static target frames and highlights.",
                    checked = uiState.overlayReducedMotion,
                    onCheckedChange = onToggleOverlayReducedMotion
                )
            }
        }
        PermissionRow(
            title = "Screen Capture (MediaProjection)",
            reason = "Optional. Captures a single user-authorized frame for ML Kit OCR & Vision inspection when Accessibility tree text is unavailable.",
            granted = p.screenCaptureConsented,
            actionLabel = "Authorize",
            onAction = onRequestScreenCapture
        )
        if (p.screenCaptureNeedsReauth) {
            Text(
                text = "Screen capture consent is single-use on Android; re-authorize when prompted for fresh OCR/vision inspection.",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.StatusWarning
            )
        }
        if (p.screenCaptureConsented) {
            OutlinedButton(onClick = onRevokeScreenCapture, modifier = Modifier.fillMaxWidth()) {
                Text("Revoke Active Screen Capture Session", color = JarvisColors.StatusDanger)
            }
        }
        PermissionRow(
            title = "Exact Alarms (SCHEDULE_EXACT_ALARM)",
            reason = "Permits timers, reminders, and scheduled tasks to fire at exact requested times.",
            granted = p.exactAlarmAllowed,
            actionLabel = "Open Settings",
            onAction = { PermissionStatusChecker.openExactAlarmSettings(context) }
        )
        PermissionRow(
            title = "Notification Access",
            reason = "Optional. Permits reading incoming app notifications when you enable notification-driven workflows.",
            granted = p.notificationAccessEnabled,
            actionLabel = "Open Settings",
            onAction = { PermissionStatusChecker.openNotificationListenerSettings(context) }
        )
        if (p.notificationAccessEnabled) {
            VoiceToggleRow(
                title = "Notification Reader Filter",
                subtitle = "Turn notification reading on/off; configure per-app allowlist inside the Permission Wizard.",
                checked = p.notificationPolicyEnabled,
                onCheckedChange = onToggleNotificationReader
            )
        }
        VoiceToggleRow(
            title = "Continuous Phone Awareness (${p.authorizedAwarenessPackages.size} apps)",
            subtitle = "Opt-in background & foreground screen awareness for authorized apps (One UI Home, Chrome, WhatsApp, Instagram). Configure apps & rules in Permission Wizard.",
            checked = p.continuousAwarenessEnabled,
            onCheckedChange = onToggleContinuousAwareness
        )
        if (p.continuousAwarenessEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (awarenessPaused) {
                    val mins = ((p.awarenessPausedUntilMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
                    Text(
                        text = "Awareness paused (${mins}m remaining)",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.StatusWarning,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = onResumeAwareness) {
                        Text("Resume Awareness", color = JarvisColors.PureWhite)
                    }
                } else {
                    Text(
                        text = "Awareness monitoring active",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.StatusPositive,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = onPauseAwareness) {
                        Text("Pause 1h", color = JarvisColors.AccentSilver)
                    }
                }
            }
        }
        PermissionRow(
            title = "Battery Optimization Exemption",
            reason = "Optional. Explains Samsung/Android 16 background policies for long-running voice sessions.",
            granted = p.ignoringBatteryOptimizations,
            actionLabel = "Open Settings",
            onAction = { PermissionStatusChecker.openBatteryOptimizationSettings(context) }
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    reason: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                Text(
                    text = if (granted) "GRANTED" else "NOT GRANTED",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (granted) JarvisColors.StatusPositive else JarvisColors.StatusWarning
                )
            }
            Text(reason, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
        }
        if (!granted) {
            OutlinedButton(onClick = onAction) {
                Text(actionLabel, color = JarvisColors.PureWhite)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdaptiveRoutingPolicyCard(
    providers: List<ProviderConfig>,
    selectionMode: SelectionMode,
    modelCostPolicy: ModelCostPolicy,
    privacyLevel: PrivacyLevel,
    preferredProviderId: String?,
    recentDiagnostics: List<RoutingDiagnostics>,
    resumableCheckpoints: List<AgentTaskCheckpoint>,
    onUpdateRoutingPolicy: (SelectionMode, ModelCostPolicy, PrivacyLevel, String?) -> Unit,
    onResumeCheckpoint: (String) -> Unit,
    onDismissCheckpoint: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "ADAPTIVE AI ROUTING & PRIVACY",
            style = MaterialTheme.typography.labelMedium,
            color = JarvisColors.AccentIce
        )
        Text("Selection Mode", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SelectionMode.entries.forEach { mode ->
                val selected = mode == selectionMode
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                        .clickable { onUpdateRoutingPolicy(mode, modelCostPolicy, privacyLevel, preferredProviderId) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(mode.label, style = MaterialTheme.typography.labelSmall, color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                }
            }
        }
        if (selectionMode == SelectionMode.PREFERRED_PROVIDER && providers.isNotEmpty()) {
            Text("Preferred Provider", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                providers.filter { it.enabled }.forEach { prov ->
                    val selected = prov.id == preferredProviderId
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                            .clickable { onUpdateRoutingPolicy(selectionMode, modelCostPolicy, privacyLevel, prov.id) }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Text(prov.displayName, style = MaterialTheme.typography.labelSmall, color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                    }
                }
            }
        }
        Text("Cost Policy", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ModelCostPolicy.entries.forEach { cost ->
                val selected = cost == modelCostPolicy
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                        .clickable { onUpdateRoutingPolicy(selectionMode, cost, privacyLevel, preferredProviderId) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(cost.label, style = MaterialTheme.typography.labelSmall, color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                }
            }
        }
        Text("Privacy Policy", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PrivacyLevel.entries.forEach { priv ->
                val selected = priv == privacyLevel
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                        .clickable { onUpdateRoutingPolicy(selectionMode, modelCostPolicy, priv, preferredProviderId) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(priv.label, style = MaterialTheme.typography.labelSmall, color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                }
            }
        }
        if (recentDiagnostics.isNotEmpty()) {
            HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 2.dp))
            Text("Recent Routing Decisions", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
            recentDiagnostics.take(3).forEach { diag ->
                val relayTag = if (diag.usedVisionRelay) " • Vision->Reasoning Relay" else ""
                Text(
                    text = "${diag.taskClass.label}: ${diag.selectedProviderName}/${diag.selectedModelId} (${diag.latencyMs}ms$relayTag)",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextSecondary
                )
            }
        }
        if (resumableCheckpoints.isNotEmpty()) {
            HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 2.dp))
            Text("Paused / Interrupted UI Agent Checkpoints (${resumableCheckpoints.size})", style = MaterialTheme.typography.labelSmall, color = JarvisColors.StatusWarning)
            resumableCheckpoints.take(3).forEach { cp ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(JarvisColors.SurfaceElevated)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(cp.goal.take(64), style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextPrimary)
                        Text("${cp.status.label} • Step ${cp.currentStepIndex}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
                    }
                    TextButton(onClick = { onResumeCheckpoint(cp.taskId) }) {
                        Text("Resume", color = JarvisColors.AccentIce)
                    }
                    TextButton(onClick = { onDismissCheckpoint(cp.taskId) }) {
                        Text("Dismiss", color = JarvisColors.StatusDanger)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderEditorDialog(
    initial: ProviderConfig?,
    nextPriority: Int,
    onDismiss: () -> Unit,
    onSave: (
        kind: ProviderKind,
        name: String,
        endpoint: String,
        model: String,
        voiceModel: String,
        visionModel: String,
        reasoningModel: String,
        imageGenModel: String,
        capabilities: Set<ModelCapability>,
        priority: Int,
        apiKey: String?,
        omniFallback: Boolean,
        privacyLevel: PrivacyLevel,
        costTier: ModelCostTier,
        supportsJsonMode: Boolean
    ) -> Unit
) {
    var kind by remember(initial) { mutableStateOf(initial?.kind ?: ProviderKind.OPENAI) }
    var name by remember(initial, kind) { mutableStateOf(initial?.displayName ?: kind.displayTitle) }
    var endpoint by remember(initial, kind) { mutableStateOf(initial?.endpointUrl ?: kind.defaultEndpoint) }
    var defaultModel by remember(initial, kind) { mutableStateOf(initial?.defaultModel ?: kind.defaultModel) }
    var voiceModel by remember(initial) { mutableStateOf(initial?.voiceModel.orEmpty()) }
    var visionModel by remember(initial) { mutableStateOf(initial?.visionModel.orEmpty()) }
    var reasoningModel by remember(initial) { mutableStateOf(initial?.reasoningModel.orEmpty()) }
    var imageGenModel by remember(initial) { mutableStateOf(initial?.imageGenerationModel.orEmpty()) }
    var capabilities by remember(initial) {
        mutableStateOf(
            initial?.capabilities ?: setOf(ModelCapability.CHAT, ModelCapability.STREAMING, ModelCapability.TOOL_CALLING)
        )
    }
    var apiKey by remember { mutableStateOf("") }
    var omniFallback by remember(initial) { mutableStateOf(initial?.omniRouteFallbackEnabled ?: true) }
    var providerPrivacy by remember(initial) { mutableStateOf(initial?.privacyLevel ?: PrivacyLevel.STANDARD) }
    var providerCostTier by remember(initial) { mutableStateOf(initial?.costTier ?: ModelCostTier.BALANCED) }
    var supportsJsonMode by remember(initial) { mutableStateOf(initial?.supportsJsonMode ?: true) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (initial == null) "Add AI Provider" else "Edit ${initial.displayName}",
                    color = JarvisColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (initial == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ProviderKind.entries.forEach { item ->
                            val selected = item == kind
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                    .clickable { kind = item }
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Text(item.displayTitle, style = MaterialTheme.typography.labelSmall, color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                            }
                        }
                    }
                }
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Display Name") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("Endpoint URL") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = defaultModel, onValueChange = { defaultModel = it }, label = { Text("Default Model ID") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = voiceModel, onValueChange = { voiceModel = it }, label = { Text("Voice Model ID (optional)") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = visionModel, onValueChange = { visionModel = it }, label = { Text("Vision Model ID (optional)") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = reasoningModel, onValueChange = { reasoningModel = it }, label = { Text("Reasoning Model ID (optional)") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = imageGenModel, onValueChange = { imageGenModel = it }, label = { Text("Image Generation Model ID (optional)") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(if (initial == null) "API Key" else "Add Additional API Key (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Capabilities", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ModelCapability.entries.forEach { cap ->
                        val active = cap in capabilities
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { capabilities = if (active) capabilities - cap else capabilities + cap }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(cap.label, style = MaterialTheme.typography.labelSmall, color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                        }
                    }
                }
                Text("Cost Tier & Privacy Level", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ModelCostTier.entries.forEach { tier ->
                        val active = tier == providerCostTier
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { providerCostTier = tier }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(tier.label, style = MaterialTheme.typography.labelSmall, color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PrivacyLevel.entries.forEach { priv ->
                        val active = priv == providerPrivacy
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { providerPrivacy = priv }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(priv.label, style = MaterialTheme.typography.labelSmall, color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Supports structured JSON action mode", style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                    Switch(checked = supportsJsonMode, onCheckedChange = { supportsJsonMode = it })
                }
                if (kind == ProviderKind.OMNIROUTE) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Enable OmniRoute fallback routing", style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                        Switch(checked = omniFallback, onCheckedChange = { omniFallback = it })
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = {
                        onSave(
                            kind,
                            name,
                            endpoint,
                            defaultModel,
                            voiceModel,
                            visionModel,
                            reasoningModel,
                            imageGenModel,
                            capabilities,
                            initial?.priority ?: nextPriority,
                            apiKey.takeIf { it.isNotBlank() },
                            omniFallback,
                            providerPrivacy,
                            providerCostTier,
                            supportsJsonMode
                        )
                    },
                    enabled = endpoint.isNotBlank() && defaultModel.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save")
                }
            }
        }
    )
}

@Composable
private fun AddKeyDialog(
    onDismiss: () -> Unit,
    onAdd: (label: String, rawKey: String) -> Unit
) {
    var label by remember { mutableStateOf("Backup Key") }
    var rawKey by remember { mutableStateOf("") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Add API Key", color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Key Label") }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = rawKey,
                    onValueChange = { rawKey = it },
                    label = { Text("API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onAdd(label, rawKey) },
                    enabled = rawKey.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Add Key")
                }
            }
        }
    )
}

@Composable
private fun ReplaceKeyDialog(
    onDismiss: () -> Unit,
    onReplace: (newRawKey: String) -> Unit
) {
    var rawKey by remember { mutableStateOf("") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Change API Key Secret", color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            OutlinedTextField(
                value = rawKey,
                onValueChange = { rawKey = it },
                label = { Text("New API Key") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onReplace(rawKey) },
                    enabled = rawKey.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Update")
                }
            }
        }
    )
}

@Composable
private fun SearchKeyDialog(
    engineName: String,
    onDismiss: () -> Unit,
    onSave: (rawKey: String) -> Unit
) {
    var rawKey by remember { mutableStateOf("") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Configure $engineName Search Key", color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            OutlinedTextField(
                value = rawKey,
                onValueChange = { rawKey = it },
                label = { Text("$engineName API Key") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                keyboardOptions = KeyboardOptions.Default,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onSave(rawKey) },
                    enabled = rawKey.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save Encrypted")
                }
            }
        }
    )
}
