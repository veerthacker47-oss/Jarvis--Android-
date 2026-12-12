package com.jarvis.assistant.domain.model

import java.util.UUID

enum class VoiceCapability(val label: String) {
    STT("Speech-to-Text"),
    TTS("Text-to-Speech"),
    REALTIME_VOICE("Real-Time Voice")
}

enum class VoiceAudioQuality(val label: String, val detail: String) {
    STANDARD("Standard", "Lower bandwidth"),
    HIGH("High", "Balanced clarity"),
    ULTRA("Ultra HD", "Maximum fidelity")
}

enum class VoiceProviderKind(
    val displayTitle: String,
    val defaultEndpoint: String,
    val defaultSttModel: String,
    val defaultTtsModel: String,
    val defaultRealtimeModel: String,
    val maxSupportedCapabilities: Set<VoiceCapability>,
    val supportsVisionInRealtime: Boolean,
    val requiresApiKey: Boolean
) {
    OPENAI_AUDIO(
        displayTitle = "OpenAI Audio",
        defaultEndpoint = "https://api.openai.com/v1",
        defaultSttModel = "gpt-4o-mini-transcribe",
        defaultTtsModel = "gpt-4o-mini-tts",
        defaultRealtimeModel = "gpt-realtime",
        maxSupportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS, VoiceCapability.REALTIME_VOICE),
        supportsVisionInRealtime = true,
        requiresApiKey = true
    ),
    GEMINI_VOICE(
        displayTitle = "Google Gemini Voice",
        defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta",
        defaultSttModel = "gemini-2.5-flash",
        defaultTtsModel = "gemini-2.5-flash-preview-tts",
        defaultRealtimeModel = "gemini-2.5-flash-native-audio-preview-12-2025",
        maxSupportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS, VoiceCapability.REALTIME_VOICE),
        supportsVisionInRealtime = true,
        requiresApiKey = true
    ),
    ELEVENLABS(
        displayTitle = "ElevenLabs",
        defaultEndpoint = "https://api.elevenlabs.io/v1",
        defaultSttModel = "scribe_v1",
        defaultTtsModel = "eleven_multilingual_v2",
        defaultRealtimeModel = "",
        maxSupportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS),
        supportsVisionInRealtime = false,
        requiresApiKey = true
    ),
    GROQ_AUDIO(
        displayTitle = "Groq Whisper STT",
        defaultEndpoint = "https://api.groq.com/openai/v1",
        defaultSttModel = "whisper-large-v3-turbo",
        defaultTtsModel = "",
        defaultRealtimeModel = "",
        maxSupportedCapabilities = setOf(VoiceCapability.STT),
        supportsVisionInRealtime = false,
        requiresApiKey = true
    ),
    CUSTOM_VOICE_API(
        displayTitle = "Custom Voice API",
        defaultEndpoint = "",
        defaultSttModel = "whisper-1",
        defaultTtsModel = "tts-1",
        defaultRealtimeModel = "",
        maxSupportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS, VoiceCapability.REALTIME_VOICE),
        supportsVisionInRealtime = false,
        requiresApiKey = true
    ),
    ANDROID_NATIVE(
        displayTitle = "Android Native Speech",
        defaultEndpoint = "device://android-speech",
        defaultSttModel = "android.speech.SpeechRecognizer",
        defaultTtsModel = "android.speech.tts.TextToSpeech",
        defaultRealtimeModel = "",
        maxSupportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS),
        supportsVisionInRealtime = false,
        requiresApiKey = false
    )
}

data class VoiceOption(
    val id: String,
    val name: String,
    val languageTag: String = "en-US",
    val description: String = ""
)

data class VoiceLanguageOption(
    val tag: String,
    val displayName: String
)

data class VoiceProviderFeatureSupport(
    val supportedCapabilities: Set<VoiceCapability>,
    val supportsVoiceSelection: Boolean,
    val supportsLanguageSelection: Boolean,
    val supportedLanguages: List<VoiceLanguageOption>,
    val supportsSpeakingSpeed: Boolean,
    val minSpeed: Float = 0.6f,
    val maxSpeed: Float = 2.0f,
    val supportsAudioQuality: Boolean,
    val supportedQualities: List<VoiceAudioQuality> = VoiceAudioQuality.entries,
    val supportsVisionWithRealtime: Boolean = false,
    val defaultVoices: List<VoiceOption> = emptyList()
)

data class VoiceProviderConfig(
    val id: String = UUID.randomUUID().toString(),
    val kind: VoiceProviderKind,
    val displayName: String = kind.displayTitle,
    val endpointUrl: String = kind.defaultEndpoint,
    val sttModel: String = kind.defaultSttModel,
    val ttsModel: String = kind.defaultTtsModel,
    val realtimeModel: String = kind.defaultRealtimeModel,
    val supportedCapabilities: Set<VoiceCapability> = kind.maxSupportedCapabilities,
    val priority: Int = 1,
    val enabled: Boolean = true,
    val keyId: String? = null,
    val maskedKeyPreview: String = "",
    val healthStatus: ProviderHealthStatus = if (kind.requiresApiKey) ProviderHealthStatus.UNCONFIGURED else ProviderHealthStatus.READY,
    val lastLatencyMs: Long? = null,
    val lastStatusMessage: String? = null,
    val cachedVoices: List<VoiceOption> = emptyList(),
    val supportsVisionWithRealtime: Boolean = kind.supportsVisionInRealtime
) {
    val isBuiltInNative: Boolean
        get() = kind == VoiceProviderKind.ANDROID_NATIVE

    val hasUsableCredentials: Boolean
        get() = !kind.requiresApiKey || (!keyId.isNullOrBlank() && maskedKeyPreview.isNotBlank())

    fun supports(capability: VoiceCapability): Boolean =
        capability in supportedCapabilities && when (capability) {
            VoiceCapability.STT -> sttModel.isNotBlank() || kind == VoiceProviderKind.ANDROID_NATIVE
            VoiceCapability.TTS -> ttsModel.isNotBlank() || kind == VoiceProviderKind.ANDROID_NATIVE
            VoiceCapability.REALTIME_VOICE -> realtimeModel.isNotBlank()
        }
}
