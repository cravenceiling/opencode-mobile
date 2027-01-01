package ai.opencode.server.live

import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.internal.WireDecodingException
import ai.opencode.server.internal.WireJson
import ai.opencode.server.internal.bool
import ai.opencode.server.internal.int
import ai.opencode.server.internal.list
import ai.opencode.server.internal.lng
import ai.opencode.server.internal.obj
import ai.opencode.server.internal.opt
import ai.opencode.server.internal.optString
import ai.opencode.server.internal.req
import ai.opencode.server.internal.reqString
import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationsListResult
import ai.opencode.server.model.CreateAutomationRequest
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.UpdateAutomationRequest
import ai.opencode.server.model.decodeAutomationAction
import ai.opencode.server.model.decodeAutomationTrigger
import ai.opencode.server.retry.RequestIdempotency
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DateTimeException
import java.time.OffsetDateTime

private const val AUTOMATION_ROUTE = "/api/experimental/automation"

private fun automationRoute(automationID: String) = AUTOMATION_ROUTE + "/" + pathComponent(automationID)

private fun automationAction(automationID: String, action: String) = automationRoute(automationID) + "/" + action

/** The server's automations, oldest first. A server too old for the routes, or with automations off, is a value, not a failure. */
internal suspend fun requestListAutomations(
    server: OpenCodeServer,
    directory: String? = null,
    sessionID: String? = null,
): AutomationsListResult {
    val query = buildList {
        sessionID?.let { add("sessionID" to it) }
        directory?.let { add("directory" to it) }
    }
    val response = try {
        perform(AUTOMATION_ROUTE, query = query, server = server, mapStatusError = ::mapAutomationStatusError)
    } catch (error: OpenCodeClientError) {
        return when (error.statusCode) {
            401 -> AutomationsListResult.Unauthorized
            403 -> AutomationsListResult.Disabled
            404, 405, 501 -> AutomationsListResult.Unsupported
            else -> AutomationsListResult.Failed(error.message, error.statusCode)
        }
    }
    return try {
        val automations = decoded(response.data) { root ->
            root.obj().req("data") { it.list(::decodeAutomationInfo) }
        }
        AutomationsListResult.Loaded(automations)
    } catch (error: OpenCodeClientError) {
        AutomationsListResult.Failed(error.message)
    }
}

internal suspend fun requestGetAutomation(server: OpenCodeServer, id: String): OpenCodeAutomation =
    requestAutomation(automationRoute(id), server = server)

internal suspend fun requestCreateAutomation(server: OpenCodeServer, request: CreateAutomationRequest): OpenCodeAutomation =
    requestAutomation(AUTOMATION_ROUTE, method = "POST", body = encodedBody(request, "automation"), server = server)

internal suspend fun requestUpdateAutomation(server: OpenCodeServer, id: String, request: UpdateAutomationRequest): OpenCodeAutomation =
    requestAutomation(
        automationRoute(id),
        method = "PATCH",
        body = encodedBody(request, "automation"),
        idempotency = RequestIdempotency.Idempotent,
        server = server,
    )

internal suspend fun requestPauseAutomation(server: OpenCodeServer, id: String): OpenCodeAutomation =
    requestAutomation(automationAction(id, "pause"), method = "POST", idempotency = RequestIdempotency.Idempotent, server = server)

internal suspend fun requestResumeAutomation(server: OpenCodeServer, id: String): OpenCodeAutomation =
    requestAutomation(automationAction(id, "resume"), method = "POST", idempotency = RequestIdempotency.Idempotent, server = server)

internal suspend fun requestRunAutomation(server: OpenCodeServer, id: String): OpenCodeAutomation =
    requestAutomation(automationAction(id, "run"), method = "POST", timeout = 300.seconds, server = server)

internal suspend fun requestDeleteAutomation(server: OpenCodeServer, id: String) {
    perform(automationRoute(id), method = "DELETE", server = server, mapStatusError = ::mapAutomationStatusError)
}

private suspend fun requestAutomation(
    path: String,
    method: String = "GET",
    body: ByteArray? = null,
    idempotency: RequestIdempotency? = null,
    timeout: Duration = 10.seconds,
    server: OpenCodeServer,
): OpenCodeAutomation {
    val response = perform(
        path,
        method = method,
        body = body,
        timeout = timeout,
        idempotency = idempotency,
        server = server,
        mapStatusError = ::mapAutomationStatusError,
    )
    return decoded(response.data) { root -> decodeAutomationInfo(root.obj().req("data") { it }) }
}

internal fun decodeAutomationInfo(element: JsonElement): OpenCodeAutomation {
    val o = element.obj()
    val time = o.req("time") { it.obj() }
    return OpenCodeAutomation(
        id = o.reqString("id"),
        name = o.reqString("name"),
        projectID = o.reqString("projectID"),
        sessionID = o.optString("sessionID"),
        directory = o.reqString("directory"),
        trigger = o.req("trigger", ::decodeAutomationTrigger),
        tz = o.reqString("tz"),
        action = o.req("action", ::decodeAutomationAction),
        expires = o.opt("expires") { automationMillis(it) },
        // A status this app doesn't know yet must not read as still active.
        status = AutomationStatus.of(o.reqString("status")) ?: AutomationStatus.Done,
        nextDueAt = o.opt("nextDueAt") { automationMillis(it) },
        runCount = o.req("runCount") { it.int() },
        lastRunAt = o.opt("lastRunAt") { automationMillis(it) },
        lastOutcome = o.optString("lastOutcome")?.let(AutomationOutcome::of),
        lastOutput = o.optString("lastOutput"),
        timeout = o.optString("timeout"),
        running = o.opt("running") { it.bool() } ?: false,
        state = o.opt("state") { it },
        createdAt = time.req("created") { automationMillis(it) },
        updatedAt = time.req("updated") { automationMillis(it) },
    )
}

/** `DateTimeUtcFromMillis` is epoch milliseconds; an ISO-8601 instant reads too. */
private fun automationMillis(element: JsonElement): Long {
    val primitive = element as? JsonPrimitive ?: throw WireDecodingException("expected a timestamp")
    if (!primitive.isString) return element.lng()
    return try {
        OffsetDateTime.parse(primitive.content).toInstant().toEpochMilli()
    } catch (_: DateTimeException) {
        throw WireDecodingException("expected a timestamp")
    }
}

private fun mapAutomationStatusError(error: OpenCodeClientError, body: ByteArray): OpenCodeClientError {
    // A rejected sign-in reads the app-wide credentials copy.
    if (error.statusCode == 401) return error
    val message = automationErrorMessage(body) ?: return error
    return error.copy(message = message)
}

/** The server's own words for a refused automation call: `reason`, `message`, or `error`. */
private fun automationErrorMessage(body: ByteArray): String? {
    val obj = runCatching { WireJson.parseToJsonElement(body.decodeToString()) as? JsonObject }.getOrNull() ?: return null
    for (key in listOf("reason", "message", "error")) {
        val text = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        if (text != null) return text
    }
    return null
}
