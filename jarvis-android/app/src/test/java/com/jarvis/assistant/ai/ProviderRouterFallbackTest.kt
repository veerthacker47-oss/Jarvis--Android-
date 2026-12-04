package com.jarvis.assistant.ai

import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProviderRouterFallbackTest {

    private class PassThroughTestCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private fun openAiJsonReply(reply: String): String =
        """{"id":"chatcmpl-test","choices":[{"index":0,"message":{"role":"assistant","content":"$reply"}}]}"""

    @Test
    fun fallsBackOnRateLimitAndQuotaExhaustedAcrossProviders() = runBlocking {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("router_fallback").toFile()
        try {
            // Priority 1 returns 429 rate limit, Priority 2 returns 402 quota exhausted, Priority 3 succeeds
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Rate limit exceeded"}}"""))
            server.enqueue(MockResponse().setResponseCode(402).setBody("""{"error":{"message":"Quota exhausted"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(openAiJsonReply("Online fallback response ready."))
            )

            val vault = EncryptedKeyVault(File(tempDir, "keys.enc"), PassThroughTestCipher())
            val repo = ProviderRepository(File(tempDir, "providers.json"), vault)

            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.OPENAI,
                displayName = "Primary OpenAI",
                endpointUrl = server.url("/p1/v1").toString(),
                defaultModel = "gpt-4o-mini",
                voiceModel = "gpt-4o-mini",
                visionModel = "gpt-4o-mini",
                reasoningModel = "gpt-4o-mini",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.STREAMING),
                priority = 1,
                apiKeyInput = "sk-primary-1111111111"
            )
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.GROQ,
                displayName = "Backup Groq",
                endpointUrl = server.url("/p2/v1").toString(),
                defaultModel = "llama-3.3-70b-versatile",
                voiceModel = "llama-3.3-70b-versatile",
                visionModel = "llama-3.3-70b-versatile",
                reasoningModel = "llama-3.3-70b-versatile",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.STREAMING),
                priority = 2,
                apiKeyInput = "gsk-backup-2222222222"
            )
            val third = repo.saveProvider(
                existingId = null,
                kind = ProviderKind.XAI_GROK,
                displayName = "Grok Fallback",
                endpointUrl = server.url("/p3/v1").toString(),
                defaultModel = "grok-3-mini",
                voiceModel = "grok-3-mini",
                visionModel = "grok-3-mini",
                reasoningModel = "grok-3-mini",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.STREAMING),
                priority = 3,
                apiKeyInput = "xai-third-3333333333"
            )

            val router = ProviderRouter(repo, OkHttpClient())
            val deltas = StringBuilder()
            val outcome = router.routeAndComplete(
                AiChatRequest(
                    systemPrompt = "You are JARVIS.",
                    messages = listOf(AiChatMessage(AiRole.USER, "Status check"))
                )
            ) { deltas.append(it) }

            assertTrue(outcome is ProviderRouter.RoutingOutcome.Success)
            val success = outcome as ProviderRouter.RoutingOutcome.Success
            assertEquals(third.id, success.response.providerId)
            assertEquals("Online fallback response ready.", success.response.text)
            assertEquals(2, success.fallbackNotes.size)

            val refreshed = repo.snapshot()
            assertEquals(ProviderHealthStatus.RATE_LIMITED, refreshed[0].healthStatus)
            assertEquals(ProviderHealthStatus.QUOTA_EXHAUSTED, refreshed[1].healthStatus)
            assertEquals(ProviderHealthStatus.HEALTHY, refreshed[2].healthStatus)
            assertEquals(1, refreshed[2].keys.first().usageCount)
        } finally {
            SecretRedactor.clearRegistered()
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun skipsIncompatibleProvidersAndSendsOmniRouteHeaders() = runBlocking {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("router_caps").toFile()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(openAiJsonReply("Vision OK"))
            )

            val vault = EncryptedKeyVault(File(tempDir, "keys.enc"), PassThroughTestCipher())
            val repo = ProviderRepository(File(tempDir, "providers.json"), vault)

            // Priority 1 lacks VISION capability -> must be skipped without hitting server
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.GROQ,
                displayName = "Text Only Provider",
                endpointUrl = server.url("/skip/v1").toString(),
                defaultModel = "text-only",
                voiceModel = "text-only",
                visionModel = "text-only",
                reasoningModel = "text-only",
                capabilities = setOf(ModelCapability.CHAT),
                priority = 1,
                apiKeyInput = "gsk-text-1111111111"
            )

            // Priority 2 is OmniRoute supporting VISION
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.OMNIROUTE,
                displayName = "OmniRoute",
                endpointUrl = server.url("/omni/v1").toString(),
                defaultModel = "auto",
                voiceModel = "auto",
                visionModel = "vision-route",
                reasoningModel = "auto",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION),
                priority = 2,
                apiKeyInput = "sk-omni-9999999999",
                omniRouteFallback = true
            )

            val router = ProviderRouter(repo, OkHttpClient())
            val outcome = router.routeAndComplete(
                AiChatRequest(
                    systemPrompt = "",
                    messages = listOf(AiChatMessage(AiRole.USER, "Analyze image")),
                    requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION)
                )
            ) {}

            assertTrue(outcome is ProviderRouter.RoutingOutcome.Success)
            assertEquals(1, server.requestCount)
            val recorded = server.takeRequest()
            assertEquals("/omni/v1/chat/completions", recorded.path)
            assertEquals("vision-route", recorded.getHeader("X-OmniRoute-Model"))
            assertEquals("true", recorded.getHeader("X-OmniRoute-Fallback"))
            assertFalse(recorded.getHeader("Authorization").isNullOrBlank())
        } finally {
            SecretRedactor.clearRegistered()
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rotatesMultipleKeysOnFailure() = runBlocking {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("router_multikey").toFile()
        try {
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":"Backend overloaded"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(openAiJsonReply("Second key succeeded"))
            )

            val vault = EncryptedKeyVault(File(tempDir, "keys.enc"), PassThroughTestCipher())
            val repo = ProviderRepository(File(tempDir, "providers.json"), vault)

            val p = repo.saveProvider(
                existingId = null,
                kind = ProviderKind.OPENAI,
                displayName = "MultiKey OpenAI",
                endpointUrl = server.url("/v1").toString(),
                defaultModel = "gpt-4o-mini",
                voiceModel = "gpt-4o-mini",
                visionModel = "gpt-4o-mini",
                reasoningModel = "gpt-4o-mini",
                capabilities = setOf(ModelCapability.CHAT),
                priority = 1,
                apiKeyInput = "sk-first-key-11111111"
            )
            repo.addKey(p.id, "Backup Key", "sk-second-key-22222222")

            val router = ProviderRouter(repo, OkHttpClient())
            val outcome = router.routeAndComplete(
                AiChatRequest(
                    systemPrompt = "",
                    messages = listOf(AiChatMessage(AiRole.USER, "Ping"))
                )
            ) {}

            assertTrue(outcome is ProviderRouter.RoutingOutcome.Success)
            val success = outcome as ProviderRouter.RoutingOutcome.Success
            assertEquals("Second key succeeded", success.response.text)
            assertEquals(2, server.requestCount)
        } finally {
            SecretRedactor.clearRegistered()
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }
}
