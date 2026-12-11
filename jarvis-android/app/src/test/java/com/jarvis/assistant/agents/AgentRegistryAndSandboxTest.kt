package com.jarvis.assistant.agents

import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.SensitiveCategory
import com.jarvis.assistant.domain.model.ToolId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentRegistryAndSandboxTest {

    @Test
    fun seedsAllSevenBuiltInAgentsAndSupportsCustomCrudWithBuiltInDeleteProtection() {
        val tempDir = Files.createTempDirectory("agent_registry_test").toFile()
        try {
            val registryFile = File(tempDir, "registry.json")
            val registry = AgentRegistry(registryFile)

            val builtIns = registry.snapshot()
            assertEquals(7, builtIns.size)
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_RESEARCH })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_BROWSER })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_WHATSAPP })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_INSTAGRAM })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_REMINDER })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_PHONE_OPERATOR })
            assertTrue(builtIns.any { it.id == AgentRegistry.ID_FILES })

            // Create custom agent
            val custom = registry.saveAgent(
                existingId = null,
                name = "Finance Tracker",
                description = "Organizes expense notes safely",
                instructions = "Record notes cleanly.",
                allowedTools = setOf(ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
                requireSensitiveApproval = false
            )
            assertFalse(custom.isBuiltIn)
            assertEquals("Finance Tracker", custom.name)
            assertEquals(setOf(ToolId.NOTES_MEMORY), custom.allowedTools)

            // Edit custom agent and toggle enable/disable
            val edited = registry.saveAgent(
                existingId = custom.id,
                name = "Finance Auditor",
                description = "Updated description",
                instructions = "Updated instructions",
                allowedTools = setOf(ToolId.NOTES_MEMORY, ToolId.REMINDER_SCHEDULER),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                requireSensitiveApproval = true
            )
            assertEquals("Finance Auditor", edited.name)
            assertEquals(2, edited.allowedTools.size)
            assertTrue(edited.requireSensitiveApproval)

            registry.toggleEnabled(edited.id)
            assertFalse(registry.findById(edited.id)!!.enabled)

            // Reload from disk verifies persistence
            val reloaded = AgentRegistry(registryFile)
            assertNotNull(reloaded.findById(edited.id))
            assertFalse(reloaded.findById(edited.id)!!.enabled)

            // Built-in agent deletion is protected; custom agent deletion succeeds
            assertFalse(reloaded.deleteAgent(AgentRegistry.ID_RESEARCH))
            assertNotNull(reloaded.findById(AgentRegistry.ID_RESEARCH))
            assertTrue(reloaded.deleteAgent(edited.id))
            assertNull(reloaded.findById(edited.id))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun matchesUserCommandsAndRespectsDisabledAgents() {
        val tempDir = Files.createTempDirectory("agent_match_test").toFile()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val custom = registry.saveAgent(
                existingId = null,
                name = "Travel Planner",
                description = "Plans itineraries",
                instructions = "Compare travel routes",
                allowedTools = setOf(ToolId.WEB_RESEARCH),
                requireSensitiveApproval = false
            )

            assertEquals(
                AgentRegistry.ID_RESEARCH,
                registry.matchAgentForUserCommand("Research online the Android 16 foreground service changes")?.id
            )
            assertEquals(
                AgentRegistry.ID_WHATSAPP,
                registry.matchAgentForUserCommand("Send a WhatsApp message to Alex")?.id
            )
            // Screen-reading questions mentioning WhatsApp or Instagram must NOT launch those apps
            assertNull(registry.matchAgentForUserCommand("What is on my WhatsApp screen?"))
            assertNull(registry.matchAgentForUserCommand("Read my Instagram screen and summarize"))

            assertEquals(
                custom.id,
                registry.matchAgentForUserCommand("Ask Travel Planner to check flights")?.id
            )
            assertNull(registry.matchAgentForUserCommand("Hello JARVIS, how are you today?"))

            // Disabling Research Agent prevents matching it
            registry.toggleEnabled(AgentRegistry.ID_RESEARCH)
            assertNull(registry.matchAgentForUserCommand("Research online Kotlin coroutines"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sandboxBlocksUnauthorizedToolsScrubsSecretsAndEnforcesTimeouts() = runBlocking {
        val tempDir = Files.createTempDirectory("sandbox_security_test").toFile()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val approvalGate = ApprovalGate()
            val savedNotes = mutableListOf<String>()

            val workspaceBridge = object : AgentWorkspaceBridge {
                override fun saveNote(title: String, body: String): String {
                    savedNotes.add("$title::$body")
                    return "Saved $title"
                }

                override fun searchNotes(query: String): List<String> = savedNotes
                override fun saveMemory(category: String, content: String): String = "Memory saved"
                override fun createReminder(title: String, description: String, delayMinutes: Long): String =
                    "Reminder set: $title in $delayMinutes min"
            }

            val slowDeviceBridge = object : DeviceAutomationBridge {
                override suspend fun executeAction(toolId: ToolId, params: JsonObject): ToolSandboxResult {
                    delay(1_500L)
                    return ToolSandboxResult(toolId, true, "Should time out before reaching here")
                }
            }

            val sandbox = ToolSandbox(
                webResearch = WebResearchEngine(),
                approvalGate = approvalGate,
                workspaceBridge = workspaceBridge,
                deviceBridge = slowDeviceBridge,
                defaultTimeoutMs = 200L
            )

            val limitedAgent = registry.findById(AgentRegistry.ID_REMINDER)!!
            val ctx = ToolExecutionContext(
                runId = "run-1",
                agent = limitedAgent,
                pauseCheckpoint = {},
                onApprovalStateChanged = {}
            )

            // 1. Unauthorized tool blocked
            val denied = sandbox.invokeTool(
                context = ctx,
                toolName = ToolId.WHATSAPP_FLOW.name,
                rawArgumentsJson = """{"summary":"Send hi"}"""
            )
            assertFalse(denied.success)
            assertEquals("Tool not in agent.allowedTools", denied.blockedReason)

            // 2. Oversized input rejected
            val oversized = sandbox.invokeTool(
                context = ctx,
                toolName = ToolId.NOTES_MEMORY.name,
                rawArgumentsJson = """{"action":"save_note","title":"T","content":"${"A".repeat(9_000)}"}"""
            )
            assertFalse(oversized.success)
            assertEquals("Input size limit exceeded", oversized.blockedReason)

            // 3. Secret inside arguments is scrubbed before reaching workspace bridge
            val noteResult = sandbox.invokeTool(
                context = ctx,
                toolName = ToolId.NOTES_MEMORY.name,
                rawArgumentsJson = """{"action":"save_note","title":"API Check","content":"Do not leak sk-proj-abcdef1234567890"}"""
            )
            assertTrue(noteResult.success)
            assertFalse(savedNotes.single().contains("sk-proj-abcdef1234567890"))
            assertTrue(savedNotes.single().contains("[REDACTED_KEY]"))

            // 4. Timeout is enforced cleanly on slow tool bridges
            val phoneAgent = registry.findById(AgentRegistry.ID_PHONE_OPERATOR)!!.copy(
                requireSensitiveApproval = false
            )
            val approvedResult = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { approvalGate.currentPending.first { it != null }!! }
                approvalGate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val timedOut = sandbox.invokeTool(
                context = ctx.copy(agent = phoneAgent),
                toolName = ToolId.ACCESSIBILITY_UI.name,
                rawArgumentsJson = """{"summary":"Tap Settings","target":"Settings"}""",
                timeoutMs = 150L
            )
            approvedResult.await()
            assertFalse(timedOut.success)
            assertEquals("Execution timeout", timedOut.blockedReason)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun approvalGateRequiresExplicitApprovalRejectsDenialsAndReportsMissingPhase6BridgeHonestly() = runBlocking {
        val tempDir = Files.createTempDirectory("approval_gate_test").toFile()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val whatsappAgent = registry.findById(AgentRegistry.ID_WHATSAPP)!!
            val gate = ApprovalGate()

            // Test without DeviceAutomationBridge attached (honest Phase 5 behavior)
            val sandboxWithoutDevice = ToolSandbox(
                webResearch = WebResearchEngine(),
                approvalGate = gate
            )
            val approvalEvents = mutableListOf<SensitiveActionRequest?>()
            val ctx = ToolExecutionContext(
                runId = "run-wa-1",
                agent = whatsappAgent,
                pauseCheckpoint = {},
                onApprovalStateChanged = { approvalEvents.add(it) }
            )

            // A. User Rejects -> action never executed
            val rejectJob = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                assertEquals(SensitiveCategory.SEND_MESSAGE, req.category)
                gate.resolve(req.id, ApprovalDecision.REJECTED)
            }
            val rejectedRes = sandboxWithoutDevice.invokeTool(
                context = ctx,
                toolName = ToolId.WHATSAPP_FLOW.name,
                rawArgumentsJson = """{"summary":"Send WhatsApp to Sam: Hello","target":"WhatsApp"}"""
            )
            rejectJob.await()
            assertFalse(rejectedRes.success)
            assertEquals("User rejected approval", rejectedRes.blockedReason)

            // B. User Approves without Phase 6 bridge -> honestly reports Phase 6 pending, never pretends success
            val approveJob = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val honestRes = sandboxWithoutDevice.invokeTool(
                context = ctx,
                toolName = ToolId.WHATSAPP_FLOW.name,
                rawArgumentsJson = """{"summary":"Send WhatsApp to Sam: Hello","target":"WhatsApp"}"""
            )
            approveJob.await()
            assertFalse(honestRes.success)
            assertTrue(honestRes.output.contains("No external action was performed"))
            assertEquals("Phase 6 Android automation bridge pending", honestRes.blockedReason)

            // C. User Approves with test DeviceAutomationBridge attached -> executes cleanly
            val executed = mutableListOf<ToolId>()
            val sandboxWithDevice = ToolSandbox(
                webResearch = WebResearchEngine(),
                approvalGate = gate,
                deviceBridge = object : DeviceAutomationBridge {
                    override suspend fun executeAction(toolId: ToolId, params: JsonObject): ToolSandboxResult {
                        executed.add(toolId)
                        return ToolSandboxResult(toolId, true, "Executed $toolId")
                    }
                }
            )
            val approveWithBridge = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val okRes = sandboxWithDevice.invokeTool(
                context = ctx,
                toolName = ToolId.WHATSAPP_FLOW.name,
                rawArgumentsJson = """{"summary":"Send WhatsApp to Sam: Hello","target":"WhatsApp"}"""
            )
            approveWithBridge.await()
            assertTrue(okRes.success)
            assertEquals(listOf(ToolId.WHATSAPP_FLOW), executed)

            // D. User Cancels task during approval -> throws CancellationException
            val cancelJob = async(Dispatchers.Default) {
                withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.cancelForRun("run-wa-1")
            }
            var caughtCancel = false
            try {
                sandboxWithDevice.invokeTool(
                    context = ctx,
                    toolName = ToolId.WHATSAPP_FLOW.name,
                    rawArgumentsJson = """{"summary":"Send WhatsApp to Sam: Ping","target":"WhatsApp"}"""
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            cancelJob.await()
            assertTrue(caughtCancel)
            assertNull(gate.currentPending.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
