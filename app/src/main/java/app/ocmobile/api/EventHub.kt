package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.runtime.RuntimeController
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One global SSE connection to `/global/event`: events of all projects and sessions. */
class EventHub(private val api: OpenCodeApi, private val runtime: RuntimeController) {
    data class Event(val directory: String?, val type: String, val props: JsonObject)

    val events = MutableSharedFlow<Event>(extraBufferCapacity = 1024)
    val connected = MutableStateFlow(false)
    /** Grows on every (re)connect: subscribers must reload their state. */
    val generation = MutableStateFlow(0)

    fun start(scope: CoroutineScope) {
        scope.launch {
            // Connect to the local server when it runs, or to the selected remote device.
            combine(runtime.state, Graph.devices.activeId) { s, d -> if (d.isNotEmpty()) "remote:$d" else if (s is RuntimeState.Running) "local" else "" }
                .distinctUntilChanged()
                .collectLatest { target ->
                    if (target.isNotEmpty()) connectLoop() else connected.value = false
                }
        }
    }

    private suspend fun connectLoop() {
        var backoff = 500L
        while (currentCoroutineContext().isActive) {
            try {
                withContext(Dispatchers.IO) { stream { backoff = 500L } }
            } catch (_: Exception) { }
            connected.value = false
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(8000)
        }
    }

    private suspend fun stream(onOpen: () -> Unit) {
        val v2 = api.localV2
        val call = api.streamHttp.newCall(api.request(if (v2) "/api/event" else "/global/event").header("Accept", "text/event-stream").build())
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful || r.body.contentType()?.subtype != "event-stream") return
                onOpen()
                connected.value = true
                generation.value++
                val src = r.body.source()
                val data = StringBuilder()
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) { dispatch(data.toString(), v2); data.setLength(0) }
                    } else if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            }
        } finally { handle.dispose() }
    }

    private suspend fun dispatch(json: String, v2: Boolean) {
        val o = runCatching { OcJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return
        if (v2) {
            val type = o.str("type") ?: return
            val raw = o.obj("data") ?: return
            // V2 puts the event clock at the top level; SSE-only placeholders need it to sort after the user's message.
            val props = if (raw["time"] == null) JsonObject(raw + ("time" to buildJsonObject {
                put("created", o.long("created") ?: System.currentTimeMillis())
            })) else raw
            val directory = o.obj("location")?.str("directory")
            if (type in setOf("session.text.started", "session.text.delta", "session.reasoning.started", "session.reasoning.delta")) {
                val mid = props.str("assistantMessageID") ?: return
                val index = props.str("ordinal") ?: return
                val partType = if (type.startsWith("session.text.")) "text" else "reasoning"
                val partId = "$mid-$index"
                if (type.endsWith(".started")) {
                    events.emit(Event(directory, "message.part.updated", buildJsonObject {
                        put("sessionID", props.str("sessionID")); put("time", props["time"] ?: JsonObject(emptyMap())); put("part", buildJsonObject {
                            put("id", partId); put("messageID", mid); put("type", partType); put("text", "")
                        })
                    }))
                } else events.emit(Event(directory, "message.part.delta", buildJsonObject {
                    put("sessionID", props.str("sessionID")); put("messageID", mid); put("partID", partId)
                    put("field", "text"); put("delta", props.str("delta"))
                }))
            } else if (type == "SessionStatusUpdated") {
                events.emit(Event(directory, "session.status", props))
            } else if (type == "session.execution.failed") {
                events.emit(Event(directory, "session.error", buildJsonObject {
                    put("sessionID", props.str("sessionID"))
                    put("error", props["error"] ?: JsonObject(emptyMap()))
                }))
                events.emit(Event(directory, type, props))
            } else events.emit(Event(directory, type, props))
            return
        }
        val payload = o.obj("payload") ?: o
        val type = payload.str("type") ?: return
        events.tryEmit(Event(o.str("directory"), type, payload.obj("properties") ?: JsonObject(emptyMap())))
    }
}
