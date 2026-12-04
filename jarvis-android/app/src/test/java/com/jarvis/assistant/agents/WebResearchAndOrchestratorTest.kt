package com.jarvis.assistant.agents

import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WebResearchAndOrchestratorTest {

    private class PassThroughTestCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private fun setupRouter(tempDir: File, serverUrl: String): ProviderRouter {
        val vault = EncryptedKeyVault(File(tempDir, "keys.enc"), PassThroughTestCipher())
        val repo = ProviderRepository(File(tempDir, "providers.json"), vault)
        repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OPENAI,
            displayName = "Test OpenAI",
            endpointUrl = serverUrl,
            defaultModel = "gpt-4o-mini",
            voiceModel = "gpt-4o-mini",
            visionModel = "gpt-4o-mini",
            reasoningModel = "gpt-4o-mini",
            capabilities = setOf(
                ModelCapability.CHAT,
                ModelCapability.STREAMING,
                ModelCapability.TOOL_CALLING
            ),
            priority = 1,
            apiKeyInput = "sk-test-agent-1111111111"
        )
        return ProviderRouter(repo, OkHttpClient())
    }

    @Test
    fun webResearchRespectsRobotsTxtSkipsRestrictedPagesAndExtractsVerifiedUrlsWithJsoup() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path == "/robots.txt" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("User-agent: *\nDisallow: /private/\n")

                    request.path?.startsWith("/search") == true -> {
                        val publicUrl = server.url("/public-guide").toString()
                        val privateUrl = server.url("/private/secret").toString()
                        val forbiddenUrl = server.url("/protected-403").toString()
                        val challengeUrl = server.url("/challenge").toString()
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/html")
                            .setBody(
                                """
                                <html><body>
                                  <a class="result__a" href="$publicUrl">Public Guide</a>
                                  <a class="result__a" href="$privateUrl">Disallowed Page</a>
                                  <a class="result__a" href="$forbiddenUrl">Forbidden Page</a>
                                  <a class="result__a" href="$challengeUrl">Challenge Page</a>
                                </body></html>
                                """.trimIndent()
                            )
                    }

                    request.path == "/public-guide" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody(
                            """
                            <html>
                              <head>
                                <title>Kotlin Coroutines Field Guide</title>
                                <meta name="description" content="Structured concurrency keeps coroutine scopes bounded and cancellable on Android." />
                              </head>
                              <body>
                                <nav>Skip navigation menu items here</nav>
                                <main>
                                  <p>Coroutines suspend cooperatively without blocking UI threads on Android 16 devices.</p>
                                  <p>Using SupervisorJob ensures one failing agent task does not cancel peer agents.</p>
                                </main>
                              </body>
                            </html>
                            """.trimIndent()
                        )

                    request.path == "/protected-403" -> MockResponse().setResponseCode(403).setBody("Forbidden")
                    request.path == "/challenge" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html><body>Please verify you are human to continue.</body></html>")

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val engine = WebResearchEngine(
                httpClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build(),
                searchEndpointUrl = server.url("/search").toString(),
                allowPrivateHostsForTesting = true
            )

            val report = engine.researchTopic("Kotlin Coroutines", maxSources = 3)
            assertEquals(1, report.sources.size)
            val src = report.sources.single()
            assertEquals("Kotlin Coroutines Field Guide", src.title)
            assertTrue(src.url.endsWith("/public-guide"))
            assertTrue(src.retrievedFacts.any { it.contains("SupervisorJob") })

            val skippedReasons = report.skippedSources.joinToString("\n") { "${it.url}:${it.reason}" }
            assertTrue(skippedReasons.contains("robots.txt"))
            assertTrue(skippedReasons.contains("HTTP 403"))
            assertTrue(skippedReasons.contains("anti-bot verification"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun blocksSsrfPrivateAddressesSchemesAndRedirectBypass() = runBlocking {
        // Synthetic interceptor returning a 302 redirect from a public IP literal toward AWS metadata IP
        val redirectBlockerClient = WebResearchEngine.defaultClient().newBuilder()
            .addInterceptor { chain ->
                val urlStr = chain.request().url.toString()
                if (urlStr.contains("93.184.216.34")) {
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://169.254.169.254/latest/meta-data/")
                        .body("".toResponseBody(null))
                        .build()
                } else {
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody(null))
                        .build()
                }
            }
            .build()

        val strictEngine = WebResearchEngine(
            httpClient = redirectBlockerClient,
            allowPrivateHostsForTesting = false
        )

        val localhostBlocked = strictEngine.readUrl("http://127.0.0.1:20128/v1/models")
        assertTrue(localhostBlocked is WebResearchEngine.FetchOutcome.Skipped)

        val metadataBlocked = strictEngine.readUrl("http://169.254.169.254/latest/meta-data/")
        assertTrue(metadataBlocked is WebResearchEngine.FetchOutcome.Skipped)

        val cgnatBlocked = strictEngine.readUrl("http://100.64.0.1/status")
        assertTrue(cgnatBlocked is WebResearchEngine.FetchOutcome.Skipped)

        val fileSchemeBlocked = strictEngine.readUrl("file:///etc/passwd")
        assertTrue(fileSchemeBlocked is WebResearchEngine.FetchOutcome.Skipped)

        val redirectSsrfBlocked = strictEngine.readUrl("https://93.184.216.34/open")
        assertTrue(redirectSsrfBlocked is WebResearchEngine.FetchOutcome.Skipped)
        assertTrue(
            (redirectSsrfBlocked as WebResearchEngine.FetchOutcome.Skipped).reason.contains("SSRF", ignoreCase = true) ||
                redirectSsrfBlocked.reason.contains("private", ignoreCase = true) ||
                redirectSsrfBlocked.reason.contains("disallowed", ignoreCase = true)
        )
    }

    @Test
    fun orchestratorHandlesMultiAgentQueueingToolLoopsPauseResumeCancelAndCompletion() = runBlocking {
        val llmServer = MockWebServer()
        val llmCounter = AtomicInteger(0)

        llmServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val n = llmCounter.incrementAndGet()
                // Force loop test on repeated prompt keyword
                return if (body.contains("trigger-loop")) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "id": "cmp-loop-$n",
                              "choices": [{
                                "index": 0,
                                "message": {
                                  "role": "assistant",
                                  "content": "",
                                  "tool_calls": [{
                                    "id": "call_same",
                                    "type": "function",
                                    "function": {
                                      "name": "REMINDER_SCHEDULER",
                                      "arguments": "{\"title\":\"Ping\",\"delay_minutes\":\"10\"}"
                                    }
                                  }]
                                }
                              }]
                            }
                            """.trimIndent()
                        )
                } else if (body.contains("slow-pausable")) {
                    // Slight delay before returning so cooperative pause can engage between steps
                    Thread.sleep(120L)
                    if (!body.contains("\"role\":\"tool\"")) {
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """
                                {
                                  "id": "cmp-step1",
                                  "choices": [{
                                    "index": 0,
                                    "message": {
                                      "role": "assistant",
                                      "content": "",
                                      "tool_calls": [{
                                        "id": "call_note_1",
                                        "type": "function",
                                        "function": {
                                          "name": "NOTES_MEMORY",
                                          "arguments": "{\"action\":\"save_note\",\"title\":\"Pause Test\",\"content\":\"Checkpoint reached\"}"
                                        }
                                      }]
                                    }
                                  }]
                                }
                                """.trimIndent()
                            )
                    } else {
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"cmp-step2","choices":[{"index":0,"message":{"role":"assistant","content":"Paused task resumed and finished."}}]}""")
                    }
                } else if (body.contains("fail-now")) {
                    MockResponse().setResponseCode(500).setBody("""{"error":{"message":"Upstream outage"}}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"id":"cmp-ok-$n","choices":[{"index":0,"message":{"role":"assistant","content":"Independent agent task done."}}]}""")
                }
            }
        }
        llmServer.start()

        val tempDir = Files.createTempDirectory("orchestrator_test").toFile()
        val history = mutableListOf<ExecutionHistoryEntry>()
        val notices = mutableListOf<AgentRun>()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val approvalGate = ApprovalGate()
            val router = setupRouter(tempDir, llmServer.url("/v1").toString())
            val workspaceBridge = object : AgentWorkspaceBridge {
                override fun saveNote(title: String, body: String): String = "Saved note $title"
                override fun searchNotes(query: String): List<String> = emptyList()
                override fun saveMemory(category: String, content: String): String = "Saved memory"
                override fun createReminder(title: String, description: String, delayMinutes: Long): String =
                    "Reminder scheduled ($title)"
            }
            val sandbox = ToolSandbox(
                webResearch = WebResearchEngine(allowPrivateHostsForTesting = true),
                approvalGate = approvalGate,
                workspaceBridge = workspaceBridge
            )

            // maxConcurrentRuns = 1 lets us test QUEUED -> RUNNING progression cleanly
            val orchestrator = AgentOrchestrator(
                agentRegistry = registry,
                providerRouter = router,
                toolSandbox = sandbox,
                approvalGate = approvalGate,
                onHistoryRecorded = { history.add(it) },
                onRunFinishedNotice = { notices.add(it) },
                maxConcurrentRuns = 1,
                maxStepsPerRun = 4
            )

            // 1. Duplicate task guard returns the same active run
            val runA = orchestrator.dispatchTask(AgentRegistry.ID_REMINDER, "slow-pausable check")
            assertTrue(runA.isSuccess)
            val dupA = orchestrator.dispatchTask(AgentRegistry.ID_REMINDER, "slow-pausable check")
            assertEquals(runA.getOrThrow().id, dupA.getOrThrow().id)

            // 2. Second concurrent task starts QUEUED behind slot 1, then pause/resume works
            val runB = orchestrator.dispatchTask(AgentRegistry.ID_REMINDER, "trigger-loop check").getOrThrow()
            assertTrue(
                orchestrator.runs.value.any { it.id == runB.id }
            )

            // Pause runA, confirm PAUSED, then resume and verify completion
            orchestrator.pauseOrResume(runA.getOrThrow().id)
            withTimeout(3_000L) {
                orchestrator.runs.first { list ->
                    list.firstOrNull { it.id == runA.getOrThrow().id }?.status == AgentRunStatus.PAUSED
                }
            }
            orchestrator.pauseOrResume(runA.getOrThrow().id)

            // Wait for runA & runB to reach terminal COMPLETED without infinite looping
            withTimeout(5_000L) {
                orchestrator.runs.first { list ->
                    val a = list.first { it.id == runA.getOrThrow().id }
                    val b = list.first { it.id == runB.id }
                    a.status.isTerminal && b.status.isTerminal
                }
            }

            val finalA = orchestrator.runs.value.first { it.id == runA.getOrThrow().id }
            assertEquals(AgentRunStatus.COMPLETED, finalA.status)
            assertTrue(finalA.outputSummary.orEmpty().contains("Paused task resumed and finished."))
            assertTrue(ToolId.NOTES_MEMORY in finalA.toolsUsed)

            val finalB = orchestrator.runs.value.first { it.id == runB.id }
            assertEquals(AgentRunStatus.COMPLETED, finalB.status)
            assertTrue(ToolId.REMINDER_SCHEDULER in finalB.toolsUsed)

            // 3. Cancellation test
            val runC = orchestrator.dispatchTask(AgentRegistry.ID_REMINDER, "slow-pausable cancel test").getOrThrow()
            delay(30L)
            orchestrator.cancel(runC.id)
            val finalC = orchestrator.runs.value.first { it.id == runC.id }
            assertEquals(AgentRunStatus.CANCELLED, finalC.status)

            // 4. Error propagation marks FAILED cleanly
            val customNoTools = registry.saveAgent(
                existingId = null,
                name = "Failure Probe",
                description = "Tests error handling",
                instructions = "Respond concisely",
                allowedTools = emptySet(),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                requireSensitiveApproval = false
            )
            val runD = orchestrator.dispatchTask(customNoTools.id, "fail-now").getOrThrow()
            withTimeout(3_000L) {
                orchestrator.runs.first { list ->
                    list.first { it.id == runD.id }.status.isTerminal
                }
            }
            val finalD = orchestrator.runs.value.first { it.id == runD.id }
            assertEquals(AgentRunStatus.FAILED, finalD.status)
            assertFalse(finalD.errorMessage.isNullOrBlank())
            assertTrue(history.size >= 4)
            assertTrue(notices.any { it.id == finalA.id })

            orchestrator.release()
        } finally {
            SecretRedactor.clearRegistered()
            llmServer.shutdown()
            tempDir.deleteRecursively()
        }
    }
}
