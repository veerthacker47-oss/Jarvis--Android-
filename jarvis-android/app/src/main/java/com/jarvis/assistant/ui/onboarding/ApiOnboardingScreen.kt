package com.jarvis.assistant.ui.onboarding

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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.ui.face.ParticleHumanFace
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.ui.theme.JarvisColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApiOnboardingScreen(
    onSaveProvider: (
        kind: ProviderKind,
        displayName: String,
        endpointUrl: String,
        defaultModel: String,
        apiKey: String
    ) -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedKind by remember { mutableStateOf(ProviderKind.GEMINI) }
    var displayName by remember(selectedKind) { mutableStateOf(selectedKind.displayTitle) }
    var endpointUrl by remember(selectedKind) { mutableStateOf(selectedKind.defaultEndpoint) }
    var modelId by remember(selectedKind) { mutableStateOf(selectedKind.defaultModel) }
    var apiKey by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .windowInsetsPadding(WindowInsets.statusBars)
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(145.dp),
            contentAlignment = Alignment.Center
        ) {
            ParticleHumanFace(
                phase = AssistantPhase.IDLE,
                audioLevel = 0f,
                modifier = Modifier.fillMaxSize()
            )
        }

        Text(
            text = "J.A.R.V.I.S. ONLINE AI SETUP",
            style = MaterialTheme.typography.labelMedium,
            color = JarvisColors.AccentIce
        )
        Text(
            text = "Configure your primary online AI provider",
            style = MaterialTheme.typography.headlineSmall,
            color = JarvisColors.TextPrimary
        )
        Text(
            text = "J.A.R.V.I.S. runs exclusively with online AI providers. Keys stay on your device and are never hardcoded into the app. Additional providers, backup keys, and automatic fallback can be configured in Settings.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.TextSecondary
        )

        Text(
            text = "SELECT PROVIDER",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextMuted
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ProviderKind.entries.forEach { kind ->
                val selected = kind == selectedKind
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                        .border(
                            1.dp,
                            if (selected) JarvisColors.PureWhite else JarvisColors.Hairline,
                            RoundedCornerShape(8.dp)
                        )
                        .clickable { selectedKind = kind }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = kind.displayTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) JarvisColors.Obsidian else JarvisColors.TextPrimary
                    )
                }
            }
        }

        val fieldColors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = JarvisColors.SurfaceDark,
            unfocusedContainerColor = JarvisColors.SurfaceDark,
            focusedBorderColor = JarvisColors.AccentSilver,
            unfocusedBorderColor = JarvisColors.Hairline,
            focusedTextColor = JarvisColors.TextPrimary,
            unfocusedTextColor = JarvisColors.TextPrimary
        )

        OutlinedTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = { Text("Provider Name") },
            singleLine = true,
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = endpointUrl,
            onValueChange = { endpointUrl = it },
            label = { Text("API Endpoint URL") },
            singleLine = true,
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = modelId,
            onValueChange = { modelId = it },
            label = { Text("Model ID") },
            singleLine = true,
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("API Key") },
            placeholder = { Text("Paste key (stored locally; never logged)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onSkip,
                modifier = Modifier.weight(1f)
            ) {
                Text("Configure Later", color = JarvisColors.TextSecondary)
            }
            Button(
                onClick = {
                    onSaveProvider(selectedKind, displayName, endpointUrl, modelId, apiKey)
                },
                enabled = apiKey.isNotBlank() && endpointUrl.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = JarvisColors.PureWhite,
                    contentColor = JarvisColors.Obsidian
                ),
                modifier = Modifier.weight(1f)
            ) {
                Text("Save & Continue")
            }
        }
    }
}
