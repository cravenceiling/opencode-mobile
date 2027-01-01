package ai.opencode.server.model

import ai.opencode.server.internal.ElementSerializer
import ai.opencode.server.internal.WireDecodingException
import ai.opencode.server.internal.obj
import ai.opencode.server.internal.opt
import ai.opencode.server.internal.optString
import ai.opencode.server.internal.req
import ai.opencode.server.internal.reqString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One automation as the server holds it (`Automation.Info`). */
data class OpenCodeAutomation(
    val id: String,
    val name: String,
    val projectID: String,
    /** The Session that created it, if any; deleting that Session keeps the automation. */
    val sessionID: String? = null,
    val directory: String,
    val trigger: AutomationTrigger,
    val tz: String,
    val action: AutomationAction,
    /** When it stops for good, in epoch milliseconds. */
    val expires: Long? = null,
    val status: AutomationStatus,
    /** The next slot it runs at, in epoch milliseconds. */
    val nextDueAt: Long? = null,
    val runCount: Int = 0,
    val lastRunAt: Long? = null,
    val lastOutcome: AutomationOutcome? = null,
    val lastOutput: String? = null,
    /** A run that takes longer than this is stopped and recorded as failed. */
    val timeout: String? = null,
    /** True while a shell command or code run is in progress on the server that answered. */
    val running: Boolean = false,
    val state: JsonElement? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

/** When an automation runs (`Automation.Trigger`). */
@Serializable(with = AutomationTriggerSerializer::class)
sealed interface AutomationTrigger {
    /** Runs once: an instant with an offset, a wall-clock time in [tz] such as `2026-10-27T09:00`, or `in 10 minutes`. */
    data class At(val at: String, val tz: String? = null) : AutomationTrigger

    /** Repeats: a duration such as `90 seconds`, `5 minutes` or `2 hours`. */
    data class Every(val every: String, val tz: String? = null) : AutomationTrigger

    /** Runs on a cron schedule in [tz]. */
    data class Cron(val cron: String, val tz: String? = null) : AutomationTrigger

    /** Watches an event from a connected MCP server. */
    data class Event(val server: String, val event: String, val args: Map<String, JsonElement>? = null) : AutomationTrigger

    /** A trigger this app does not know yet; its [type] is kept so the automation still reads. */
    data class Unknown(val type: String) : AutomationTrigger
}

internal object AutomationTriggerSerializer : ElementSerializer<AutomationTrigger>(
    decode = ::decodeAutomationTrigger,
    encode = ::encodeAutomationTrigger,
)

internal fun decodeAutomationTrigger(element: JsonElement): AutomationTrigger {
    val o = element.obj()
    val type = o.reqString("type")
    return when (type) {
        "at" -> AutomationTrigger.At(at = o.reqString("at"), tz = o.optString("tz"))
        "every" -> AutomationTrigger.Every(every = o.reqString("every"), tz = o.optString("tz"))
        "cron" -> AutomationTrigger.Cron(cron = o.reqString("cron"), tz = o.optString("tz"))
        "event" -> AutomationTrigger.Event(
            server = o.reqString("server"),
            event = o.reqString("event"),
            args = o.opt("args") { it.obj() },
        )
        else -> AutomationTrigger.Unknown(type)
    }
}

internal fun encodeAutomationTrigger(trigger: AutomationTrigger): JsonElement = buildJsonObject {
    when (trigger) {
        is AutomationTrigger.At -> {
            put("type", "at")
            put("at", trigger.at)
            trigger.tz?.let { put("tz", it) }
        }
        is AutomationTrigger.Every -> {
            put("type", "every")
            put("every", trigger.every)
            trigger.tz?.let { put("tz", it) }
        }
        is AutomationTrigger.Cron -> {
            put("type", "cron")
            put("cron", trigger.cron)
            trigger.tz?.let { put("tz", it) }
        }
        is AutomationTrigger.Event -> {
            put("type", "event")
            put("server", trigger.server)
            put("event", trigger.event)
            trigger.args?.let { put("args", JsonObject(it)) }
        }
        is AutomationTrigger.Unknown -> put("type", trigger.type)
    }
}

/** Where a prompt action goes: an existing Session, or a new child of the creating Session. */
sealed interface AutomationTarget {
    data class Session(val session: String) : AutomationTarget

    /** Starts a new child of the creating Session each run; [model] is `providerID/modelID` (or with a `#variant`). */
    data class Subagent(val subagent: String, val model: String? = null) : AutomationTarget
}

internal fun decodeAutomationTarget(element: JsonElement): AutomationTarget {
    val o = element.obj()
    val session = o.optString("session")
    if (session != null) return AutomationTarget.Session(session)
    return AutomationTarget.Subagent(subagent = o.reqString("subagent"), model = o.optString("model"))
}

internal fun encodeAutomationTarget(target: AutomationTarget): JsonElement = buildJsonObject {
    when (target) {
        is AutomationTarget.Session -> put("session", target.session)
        is AutomationTarget.Subagent -> {
            put("subagent", target.subagent)
            target.model?.let { put("model", it) }
        }
    }
}

/** What an automation does when it fires (`Automation.Action`). */
@Serializable(with = AutomationActionSerializer::class)
sealed interface AutomationAction {
    data class Prompt(val prompt: String, val to: AutomationTarget) : AutomationAction

    /** A Code Mode program run with no model; [args] reaches it as `input.args`. */
    data class Code(val code: String, val args: JsonElement? = null) : AutomationAction

    data class Shell(val command: String) : AutomationAction

    /** An action this app does not know yet; its [type] is kept so the automation still reads. */
    data class Unknown(val type: String) : AutomationAction
}

internal object AutomationActionSerializer : ElementSerializer<AutomationAction>(
    decode = ::decodeAutomationAction,
    encode = ::encodeAutomationAction,
)

internal fun decodeAutomationAction(element: JsonElement): AutomationAction {
    val o = element.obj()
    val type = o.reqString("type")
    return when (type) {
        "prompt" -> AutomationAction.Prompt(prompt = o.reqString("prompt"), to = decodeAutomationTarget(o.req("to") { it }))
        "code" -> AutomationAction.Code(code = o.reqString("code"), args = o.opt("args") { it })
        "shell" -> AutomationAction.Shell(command = o.reqString("command"))
        else -> AutomationAction.Unknown(type)
    }
}

internal fun encodeAutomationAction(action: AutomationAction): JsonElement = buildJsonObject {
    when (action) {
        is AutomationAction.Prompt -> {
            put("type", "prompt")
            put("prompt", action.prompt)
            put("to", encodeAutomationTarget(action.to))
        }
        is AutomationAction.Code -> {
            put("type", "code")
            put("code", action.code)
            action.args?.let { put("args", it) }
        }
        is AutomationAction.Shell -> {
            put("type", "shell")
            put("command", action.command)
        }
        is AutomationAction.Unknown -> put("type", action.type)
    }
}

/** An action as a request names it (`Automation.ActionInput`). */
@Serializable(with = AutomationActionInputSerializer::class)
sealed interface AutomationActionInput {
    /** [to] null sends the prompt to the creating Session. */
    data class Prompt(val prompt: String, val to: AutomationTarget? = null) : AutomationActionInput

    data class Code(val code: String, val args: JsonElement? = null) : AutomationActionInput

    data class Shell(val command: String) : AutomationActionInput
}

internal object AutomationActionInputSerializer : ElementSerializer<AutomationActionInput>(
    decode = ::decodeAutomationActionInput,
    encode = ::encodeAutomationActionInput,
)

internal fun decodeAutomationActionInput(element: JsonElement): AutomationActionInput {
    val o = element.obj()
    val type = o.reqString("type")
    return when (type) {
        "prompt" -> AutomationActionInput.Prompt(prompt = o.reqString("prompt"), to = o.opt("to") { decodeAutomationTarget(it) })
        "code" -> AutomationActionInput.Code(code = o.reqString("code"), args = o.opt("args") { it })
        "shell" -> AutomationActionInput.Shell(command = o.reqString("command"))
        else -> throw WireDecodingException("unknown action type: $type")
    }
}

internal fun encodeAutomationActionInput(action: AutomationActionInput): JsonElement = buildJsonObject {
    when (action) {
        is AutomationActionInput.Prompt -> {
            put("type", "prompt")
            put("prompt", action.prompt)
            action.to?.let { put("to", encodeAutomationTarget(it)) }
        }
        is AutomationActionInput.Code -> {
            put("type", "code")
            put("code", action.code)
            action.args?.let { args -> put("args", args) }
        }
        is AutomationActionInput.Shell -> {
            put("type", "shell")
            put("command", action.command)
        }
    }
}

/** A change to when an automation stops for good: a new time, or [Clear] to remove it. */
@Serializable(with = AutomationExpiryUpdateSerializer::class)
sealed interface AutomationExpiryUpdate {
    /** An instant, a wall-clock time in the automation's zone, or `in 8 hours`. */
    data class At(val value: String) : AutomationExpiryUpdate

    /** Removes the expiry; the server reads the JSON `false`. */
    data object Clear : AutomationExpiryUpdate
}

internal object AutomationExpiryUpdateSerializer : ElementSerializer<AutomationExpiryUpdate>(
    decode = { element ->
        val primitive = element as? JsonPrimitive ?: throw WireDecodingException("expected a time or false")
        when {
            primitive.isString -> AutomationExpiryUpdate.At(primitive.content)
            primitive.booleanOrNull == false -> AutomationExpiryUpdate.Clear
            else -> throw WireDecodingException("expected a time or false")
        }
    },
    encode = { update ->
        when (update) {
            is AutomationExpiryUpdate.At -> JsonPrimitive(update.value)
            AutomationExpiryUpdate.Clear -> JsonPrimitive(false)
        }
    },
)

enum class AutomationStatus(val rawValue: String) {
    Active("active"), Paused("paused"), Done("done");

    companion object {
        fun of(raw: String): AutomationStatus? = entries.firstOrNull { it.rawValue == raw }
    }
}

enum class AutomationOutcome(val rawValue: String) {
    Fired("fired"), Late("late"), Skipped("skipped"), Disabled("disabled"), Failed("failed"), Expired("expired");

    companion object {
        fun of(raw: String): AutomationOutcome? = entries.firstOrNull { it.rawValue == raw }
    }
}

/** Creates an automation (`POST /api/experimental/automation`). */
@Serializable
data class CreateAutomationRequest(
    /** The Session that creates it: supplies the directory, the default prompt recipient, and authority for code and child actions. */
    val sessionID: String? = null,
    /** Where it runs when there is no [sessionID]; the server's home folder when null too. */
    val directory: String? = null,
    val name: String,
    val trigger: AutomationTrigger,
    val action: AutomationActionInput,
    /** An instant, a wall-clock time in the zone, or `in 8 hours`. */
    val expires: String? = null,
)

/** Changes to an automation (`PATCH /api/experimental/automation/:id`); fields left out stay as they are. */
@Serializable
data class UpdateAutomationRequest(
    val name: String? = null,
    val trigger: AutomationTrigger? = null,
    val action: AutomationActionInput? = null,
    val expires: AutomationExpiryUpdate? = null,
)

/** What reading a server's automations produced: its list, or why there isn't one. */
sealed interface AutomationsListResult {
    data class Loaded(val automations: List<OpenCodeAutomation>) : AutomationsListResult

    /** The server predates the automation routes. */
    data object Unsupported : AutomationsListResult

    /** Automations are turned off in the server's config. */
    data object Disabled : AutomationsListResult

    /** The server rejected this phone's credentials. */
    data object Unauthorized : AutomationsListResult

    data class Failed(val message: String, val statusCode: Int? = null) : AutomationsListResult
}
