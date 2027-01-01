package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.live.decodeAutomationInfo
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationActionInput
import ai.opencode.server.model.AutomationExpiryUpdate
import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationTarget
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.AutomationsListResult
import ai.opencode.server.model.CreateAutomationRequest
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.UpdateAutomationRequest
import ai.opencode.server.model.decodeAutomationAction
import ai.opencode.server.model.decodeAutomationTrigger
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.time.OffsetDateTime
import java.util.Base64

/** The automation routes, their request bodies, and what every response shape means. */
class AutomationClientTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun decode(text: String): OpenCodeAutomation = decodeAutomationInfo(json(text))

    /** A complete `Automation.Info`: every field a server can send. */
    private fun infoJson(
        id: String = "aut_1",
        trigger: String = """{"type":"every","every":"1 hour"}""",
        action: String = """{"type":"prompt","prompt":"Check the build","to":{"session":"ses_1"}}""",
        status: String = "active",
        outcome: String = "fired",
    ): String =
        """{"id":"$id","name":"Morning check","projectID":"prj_1","sessionID":"ses_1","directory":"/work/app",""" +
            """"trigger":$trigger,"tz":"America/Chicago","action":$action,"expires":1780000000000,""" +
            """"status":"$status","nextDueAt":1767225600000,"runCount":3,"lastRunAt":1767222000000,""" +
            """"lastOutcome":"$outcome","lastOutput":"Build passed","timeout":"10 minutes","running":true,""" +
            """"state":{"attempt":2},"time":{"created":1767000000000,"updated":1767225000000}}"""

    private fun data(text: String): String = """{"data":$text}"""

    private val basicAuth: String get() = "Basic " + Base64.getEncoder().encodeToString("user:secret".toByteArray())

    private suspend fun <T> withFixture(fixture: WireFixture, block: suspend (WireFixture) -> T): T =
        try { block(fixture) } finally { fixture.close() }

    private suspend fun expectClientError(block: suspend () -> Unit): OpenCodeClientError {
        try {
            block()
        } catch (error: OpenCodeClientError) {
            return error
        }
        fail("Expected an OpenCodeClientError")
        throw AssertionError()
    }

    @Test
    fun anAutomationInfoDecodesEveryField() {
        val automation = decode(infoJson())

        assertEquals("aut_1", automation.id)
        assertEquals("Morning check", automation.name)
        assertEquals("prj_1", automation.projectID)
        assertEquals("ses_1", automation.sessionID)
        assertEquals("/work/app", automation.directory)
        assertEquals(AutomationTrigger.Every("1 hour"), automation.trigger)
        assertEquals("America/Chicago", automation.tz)
        assertEquals(AutomationAction.Prompt("Check the build", AutomationTarget.Session("ses_1")), automation.action)
        assertEquals(1780000000000L, automation.expires)
        assertEquals(AutomationStatus.Active, automation.status)
        assertEquals(1767225600000L, automation.nextDueAt)
        assertEquals(3, automation.runCount)
        assertEquals(1767222000000L, automation.lastRunAt)
        assertEquals(AutomationOutcome.Fired, automation.lastOutcome)
        assertEquals("Build passed", automation.lastOutput)
        assertEquals("10 minutes", automation.timeout)
        assertTrue(automation.running)
        assertEquals(json("""{"attempt":2}"""), automation.state)
        assertEquals(1767000000000L, automation.createdAt)
        assertEquals(1767225000000L, automation.updatedAt)
    }

    @Test
    fun anAutomationInfoWithoutOptionalFieldsReadsAsIdle() {
        val automation = decode(
            """{"id":"aut_2","name":"Nightly","projectID":"prj_1","directory":"/work/app",""" +
                """"trigger":{"type":"cron","cron":"0 3 * * *"},"tz":"UTC","action":{"type":"shell","command":"bun test"},""" +
                """"status":"paused","runCount":0,"time":{"created":1,"updated":2}}""",
        )

        assertNull(automation.sessionID)
        assertNull(automation.expires)
        assertNull(automation.nextDueAt)
        assertNull(automation.lastRunAt)
        assertNull(automation.lastOutcome)
        assertNull(automation.lastOutput)
        assertNull(automation.timeout)
        assertNull(automation.state)
        assertFalse(automation.running)
        assertEquals(0, automation.runCount)
        assertEquals("UTC", automation.tz)
        assertEquals(1L, automation.createdAt)
        assertEquals(2L, automation.updatedAt)
    }

    @Test
    fun everyTriggerKindDecodes() {
        val cases = listOf(
            """{"type":"at","at":"2026-10-27T09:00","tz":"America/Chicago"}""" to
                AutomationTrigger.At("2026-10-27T09:00", "America/Chicago"),
            """{"type":"every","every":"90 seconds"}""" to AutomationTrigger.Every("90 seconds"),
            """{"type":"cron","cron":"0 9 * * 1-5","tz":"UTC"}""" to AutomationTrigger.Cron("0 9 * * 1-5", "UTC"),
            """{"type":"event","server":"github","event":"pull_request","args":{"repo":"opencode","number":7}}""" to
                AutomationTrigger.Event("github", "pull_request", mapOf("repo" to JsonPrimitive("opencode"), "number" to JsonPrimitive(7))),
            """{"type":"webhook"}""" to AutomationTrigger.Unknown("webhook"),
        )

        for ((text, expected) in cases) assertEquals(text, expected, decodeAutomationTrigger(json(text)))
    }

    @Test
    fun everyActionKindDecodes() {
        val cases = listOf(
            """{"type":"prompt","prompt":"Ship it","to":{"session":"ses_1"}}""" to
                AutomationAction.Prompt("Ship it", AutomationTarget.Session("ses_1")),
            """{"type":"prompt","prompt":"Review the diff","to":{"subagent":"reviewer","model":"anthropic/claude-opus-5"}}""" to
                AutomationAction.Prompt("Review the diff", AutomationTarget.Subagent("reviewer", "anthropic/claude-opus-5")),
            """{"type":"prompt","prompt":"Check","to":{"subagent":"reviewer"}}""" to
                AutomationAction.Prompt("Check", AutomationTarget.Subagent("reviewer")),
            """{"type":"code","code":"return { done: runs > 2 }","args":{"repo":"opencode"}}""" to
                AutomationAction.Code("return { done: runs > 2 }", json("""{"repo":"opencode"}""")),
            """{"type":"shell","command":"bun test"}""" to AutomationAction.Shell("bun test"),
            """{"type":"mcp"}""" to AutomationAction.Unknown("mcp"),
        )

        for ((text, expected) in cases) assertEquals(text, expected, decodeAutomationAction(json(text)))
    }

    @Test
    fun statusesAndOutcomesDecodeToTheirKinds() {
        val statuses = listOf("active" to AutomationStatus.Active, "paused" to AutomationStatus.Paused, "done" to AutomationStatus.Done)
        for ((wire, expected) in statuses) assertEquals(wire, expected, decode(infoJson(status = wire)).status)

        val outcomes = listOf("fired", "late", "skipped", "disabled", "failed", "expired")
        for (wire in outcomes) assertEquals(wire, AutomationOutcome.of(wire), decode(infoJson(outcome = wire)).lastOutcome)

        // A status or outcome this app doesn't know yet still reads the automation.
        assertEquals(AutomationStatus.Done, decode(infoJson(status = "scheduled")).status)
        assertNull(decode(infoJson(outcome = "throttled")).lastOutcome)
    }

    @Test
    fun iso8601TimestampsReadAsEpochMillis() {
        val automation = decode(
            """{"id":"aut_3","name":"Iso","projectID":"prj_1","directory":"/work/app","trigger":{"type":"at","at":"in 5 minutes"},""" +
                """"tz":"UTC","action":{"type":"shell","command":"ls"},"expires":"2026-10-27T09:00:00Z",""" +
                """"nextDueAt":"2026-10-27T09:00:00+02:00","lastRunAt":1767222000000,"status":"done","runCount":1,""" +
                """"time":{"created":"2026-10-01T00:00:00Z","updated":1767225000000}}""",
        )

        assertEquals(OffsetDateTime.parse("2026-10-27T09:00:00Z").toInstant().toEpochMilli(), automation.expires)
        assertEquals(OffsetDateTime.parse("2026-10-27T09:00:00+02:00").toInstant().toEpochMilli(), automation.nextDueAt)
        assertEquals(1767222000000L, automation.lastRunAt)
        assertEquals(OffsetDateTime.parse("2026-10-01T00:00:00Z").toInstant().toEpochMilli(), automation.createdAt)
        assertEquals(1767225000000L, automation.updatedAt)
    }

    @Test
    fun listingAutomationsReadsTheServersList() = runTest {
        val first = infoJson(id = "aut_1")
        val second = infoJson(id = "aut_2", status = "paused")
        withFixture(WireFixture { Reply.Json(200, """{"data":[$first,$second]}""") }) { fixture ->
            val result = OpenCodeClient.liveValue.listAutomations(fixture.server, "/work/app", "ses_1")
            if (result !is AutomationsListResult.Loaded) throw AssertionError("Expected Loaded, got $result")
            assertEquals(listOf("aut_1", "aut_2"), result.automations.map { it.id })
            assertEquals(AutomationStatus.Paused, result.automations[1].status)

            assertTrue(OpenCodeClient.liveValue.listAutomations(fixture.server, null, null) is AutomationsListResult.Loaded)

            val requests = fixture.requests
            assertEquals(
                listOf("GET /api/experimental/automation", "GET /api/experimental/automation"),
                requests.map { it.route },
            )
            assertEquals(listOf("sessionID" to "ses_1", "directory" to "/work/app"), requests[0].queryItems)
            assertTrue(requests[1].queryItems.isEmpty())
            assertEquals(basicAuth, requests[0].header("Authorization"))
        }
    }

    @Test
    fun aServerWithoutAutomationRoutesIsUnsupported() = runTest {
        for (status in listOf(404, 405, 501)) {
            withFixture(WireFixture { Reply.status(status) }) { fixture ->
                assertEquals(
                    "HTTP $status",
                    AutomationsListResult.Unsupported,
                    OpenCodeClient.liveValue.listAutomations(fixture.server, null, null),
                )
            }
        }
    }

    @Test
    fun disabledRejectedAndFailedReadsAreClassified() = runTest {
        withFixture(WireFixture { Reply.Json(403, """{"_tag":"ForbiddenError","message":"Automations are disabled in config."}""") }) { fixture ->
            assertEquals(AutomationsListResult.Disabled, OpenCodeClient.liveValue.listAutomations(fixture.server, null, null))
        }
        withFixture(WireFixture { Reply.status(401) }) { fixture ->
            assertEquals(AutomationsListResult.Unauthorized, OpenCodeClient.liveValue.listAutomations(fixture.server, null, null))
        }
        withFixture(WireFixture { Reply.status(500) }) { fixture ->
            assertEquals(
                AutomationsListResult.Failed("The server returned HTTP 500.", 500),
                OpenCodeClient.liveValue.listAutomations(fixture.server, null, null),
            )
        }
        withFixture(WireFixture { Reply.Json(400, """{"reason":"Directory not found: /nope"}""") }) { fixture ->
            assertEquals(
                AutomationsListResult.Failed("Directory not found: /nope", 400),
                OpenCodeClient.liveValue.listAutomations(fixture.server, "/nope", null),
            )
        }
        withFixture(WireFixture { Reply.Json(200, """{"data":{}}""") }) { fixture ->
            val result = OpenCodeClient.liveValue.listAutomations(fixture.server, null, null)
            assertTrue(result is AutomationsListResult.Failed && result.statusCode == null)
        }
    }

    @Test
    fun creatingAnAutomationPostsItsRequest() = runTest {
        withFixture(WireFixture { Reply.Json(200, data(infoJson())) }) { fixture ->
            val created = OpenCodeClient.liveValue.createAutomation(
                fixture.server,
                CreateAutomationRequest(
                    sessionID = "ses_1",
                    name = "Morning check",
                    trigger = AutomationTrigger.Every("1 hour", tz = "America/Chicago"),
                    action = AutomationActionInput.Prompt("Check the build."),
                    expires = "in 8 hours",
                ),
            )

            assertEquals("aut_1", created.id)
            val request = fixture.requests.single()
            assertEquals("POST /api/experimental/automation", request.route)
            assertEquals(
                json(
                    """{"sessionID":"ses_1","name":"Morning check","trigger":{"type":"every","every":"1 hour","tz":"America/Chicago"},""" +
                        """"action":{"type":"prompt","prompt":"Check the build."},"expires":"in 8 hours"}""",
                ),
                request.json(),
            )
            assertEquals(basicAuth, request.header("Authorization"))
        }
    }

    @Test
    fun creatingAnAutomationEncodesEveryTriggerAndAction() = runTest {
        withFixture(WireFixture { Reply.Json(200, data(infoJson())) }) { fixture ->
            val client = OpenCodeClient.liveValue
            client.createAutomation(
                fixture.server,
                CreateAutomationRequest(
                    directory = "/work/app",
                    name = "At",
                    trigger = AutomationTrigger.At("2026-10-27T09:00", tz = "UTC"),
                    action = AutomationActionInput.Shell("bun test"),
                ),
            )
            client.createAutomation(
                fixture.server,
                CreateAutomationRequest(
                    sessionID = "ses_1",
                    name = "Cron",
                    trigger = AutomationTrigger.Cron("0 9 * * 1-5"),
                    action = AutomationActionInput.Code("return { done: runs > 2 }", args = json("""{"repo":"opencode"}""")),
                ),
            )
            client.createAutomation(
                fixture.server,
                CreateAutomationRequest(
                    sessionID = "ses_1",
                    name = "Review",
                    trigger = AutomationTrigger.Every("5 minutes"),
                    action = AutomationActionInput.Prompt("Review the diff", to = AutomationTarget.Subagent("reviewer", "anthropic/claude-opus-5")),
                ),
            )
            client.createAutomation(
                fixture.server,
                CreateAutomationRequest(
                    sessionID = "ses_1",
                    name = "Reply",
                    trigger = AutomationTrigger.Every("1 minute"),
                    action = AutomationActionInput.Prompt("Say hi", to = AutomationTarget.Session("ses_2")),
                ),
            )

            val bodies = fixture.requests.map { it.json() }
            assertEquals(
                json("""{"directory":"/work/app","name":"At","trigger":{"type":"at","at":"2026-10-27T09:00","tz":"UTC"},"action":{"type":"shell","command":"bun test"}}"""),
                bodies[0],
            )
            assertEquals(
                json("""{"sessionID":"ses_1","name":"Cron","trigger":{"type":"cron","cron":"0 9 * * 1-5"},"action":{"type":"code","code":"return { done: runs > 2 }","args":{"repo":"opencode"}}}"""),
                bodies[1],
            )
            assertEquals(
                json("""{"sessionID":"ses_1","name":"Review","trigger":{"type":"every","every":"5 minutes"},"action":{"type":"prompt","prompt":"Review the diff","to":{"subagent":"reviewer","model":"anthropic/claude-opus-5"}}}"""),
                bodies[2],
            )
            assertEquals(
                json("""{"sessionID":"ses_1","name":"Reply","trigger":{"type":"every","every":"1 minute"},"action":{"type":"prompt","prompt":"Say hi","to":{"session":"ses_2"}}}"""),
                bodies[3],
            )
        }
    }

    @Test
    fun updatingAnAutomationPatchesOnlyWhatChanged() = runTest {
        withFixture(WireFixture { Reply.Json(200, data(infoJson())) }) { fixture ->
            val client = OpenCodeClient.liveValue
            client.updateAutomation(fixture.server, "aut_1", UpdateAutomationRequest(name = "Renamed", expires = AutomationExpiryUpdate.Clear))
            client.updateAutomation(
                fixture.server,
                "aut_1",
                UpdateAutomationRequest(
                    trigger = AutomationTrigger.At("in 20 minutes"),
                    action = AutomationActionInput.Prompt("Go", to = AutomationTarget.Session("ses_2")),
                    expires = AutomationExpiryUpdate.At("2026-10-27T09:00"),
                ),
            )
            client.updateAutomation(fixture.server, "aut_1", UpdateAutomationRequest())

            val requests = fixture.requests
            assertEquals(
                listOf(
                    "PATCH /api/experimental/automation/aut_1",
                    "PATCH /api/experimental/automation/aut_1",
                    "PATCH /api/experimental/automation/aut_1",
                ),
                requests.map { it.route },
            )
            // `Clear` travels as JSON false so the server removes the expiry.
            assertEquals(json("""{"name":"Renamed","expires":false}"""), requests[0].json())
            assertEquals(
                json("""{"trigger":{"type":"at","at":"in 20 minutes"},"action":{"type":"prompt","prompt":"Go","to":{"session":"ses_2"}},"expires":"2026-10-27T09:00"}"""),
                requests[1].json(),
            )
            assertEquals(json("{}"), requests[2].json())
        }
    }

    @Test
    fun automationRoutesMatchTheContract() = runTest {
        withFixture(
            WireFixture { request ->
                if (request.route == "DELETE /api/experimental/automation/aut_1") Reply.status(204) else Reply.Json(200, data(infoJson()))
            },
        ) { fixture ->
            val client = OpenCodeClient.liveValue
            assertEquals(decode(infoJson()), client.getAutomation(fixture.server, "aut_1"))
            assertEquals("aut_1", client.pauseAutomation(fixture.server, "aut_1").id)
            assertEquals("aut_1", client.resumeAutomation(fixture.server, "aut_1").id)
            assertEquals("aut_1", client.runAutomation(fixture.server, "aut_1").id)
            client.deleteAutomation(fixture.server, "aut_1")

            val requests = fixture.requests
            assertEquals(
                listOf(
                    "GET /api/experimental/automation/aut_1",
                    "POST /api/experimental/automation/aut_1/pause",
                    "POST /api/experimental/automation/aut_1/resume",
                    "POST /api/experimental/automation/aut_1/run",
                    "DELETE /api/experimental/automation/aut_1",
                ),
                requests.map { it.route },
            )
            assertTrue(requests.all { it.header("Authorization") == basicAuth })
            assertTrue(requests.drop(1).all { it.body.isEmpty() })
        }
    }

    @Test
    fun aRefusedAutomationChangeShowsTheServersReason() = runTest {
        val client = OpenCodeClient.liveValue
        withFixture(WireFixture { Reply.Json(400, """{"_tag":"InvalidRequestError","message":"Cron expression is invalid."}""") }) { fixture ->
            val error = expectClientError {
                client.createAutomation(
                    fixture.server,
                    CreateAutomationRequest(name = "Bad", trigger = AutomationTrigger.Cron("nope"), action = AutomationActionInput.Shell("ls")),
                )
            }
            assertEquals(400, error.statusCode)
            assertEquals("Cron expression is invalid.", error.message)
        }
        withFixture(WireFixture { Reply.Json(404, """{"_tag":"AutomationNotFoundError","reason":"Automation not found: aut_9"}""") }) { fixture ->
            val error = expectClientError { client.pauseAutomation(fixture.server, "aut_9") }
            assertEquals(404, error.statusCode)
            assertEquals("Automation not found: aut_9", error.message)
        }
        withFixture(WireFixture { Reply.Json(500, """{"error":"The scheduler is down."}""") }) { fixture ->
            val error = expectClientError { client.runAutomation(fixture.server, "aut_1") }
            assertEquals(500, error.statusCode)
            assertEquals("The scheduler is down.", error.message)
        }
        withFixture(WireFixture { Reply.Json(403, """{"_tag":"ForbiddenError","message":"Automations are disabled in config."}""") }) { fixture ->
            val error = expectClientError { client.resumeAutomation(fixture.server, "aut_1") }
            assertEquals(403, error.statusCode)
            assertEquals("Automations are disabled in config.", error.message)
        }
        withFixture(WireFixture { Reply.Json(401, """{"message":"Unauthorized"}""") }) { fixture ->
            val error = expectClientError { client.deleteAutomation(fixture.server, "aut_1") }
            assertEquals(401, error.statusCode)
            assertEquals("The server rejected these credentials.", error.message)
        }
    }
}