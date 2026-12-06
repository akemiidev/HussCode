package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val code: Int, message: String) : IOException(message)

/** REST API client for the local `opencode serve` (OpenCode 1.x). */
class OpenCodeApi(private val prefs: Prefs) {
    val baseUrl get() = Graph.devices.active()?.url ?: "http://127.0.0.1:${prefs.serverPort}"
    private val password get() = Graph.devices.active()?.password ?: prefs.serverPassword
    private val jsonType = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 32 })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** SSE client: the server sends a heartbeat every 10 s, so 30 s of silence means a dropped connection and we reconnect. */
    val streamHttp: OkHttpClient = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()

    fun request(path: String, query: Map<String, String?> = emptyMap()): Request.Builder {
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        return Request.Builder().url(url).header("Authorization", Credentials.basic("opencode", password))
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (!c.isCancelled) c.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { c.resume(response) }
        })
    }

    private suspend fun call(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
    ): JsonElement? {
        val rb = body?.let { OcJson.encodeToString(JsonElement.serializer(), it).toRequestBody(jsonType) }
            ?: if (method == "GET" || method == "DELETE" && body == null) null else "{}".toRequestBody(jsonType)
        val req = request(path, query).method(method, rb).build()
        return http.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            if (!r.isSuccessful) throw ApiException(r.code, errorText(text, r.code))
            if (text.isBlank()) null else runCatching { OcJson.parseToJsonElement(text) }
                .getOrElse { throw IOException("Invalid JSON from $path", it) }
        }
    }

    private fun errorText(body: String, code: Int): String {
        val o = runCatching { OcJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val msg = o?.str("message") ?: (o?.obj("data"))?.str("message") ?: (o?.arr("error")?.firstOrNull() as? JsonObject)?.str("message")
        return msg ?: "HTTP $code" + body.take(200).let { if (it.isBlank()) "" else ": $it" }
    }

    private fun dir(d: String?) = mapOf("directory" to d)
    private fun sessionPath(path: String = "") = if (localV2) "/api/session$path" else "/session$path"
    private fun data(value: JsonElement?): JsonElement? = if (localV2) (value as? JsonObject)?.get("data") else value
    private fun rules(value: JsonArray) = if (!localV2) value else buildJsonArray {
        for (entry in value) {
            val rule = entry as? JsonObject ?: throw IOException("Invalid permission rule")
            add(buildJsonObject {
                put("action", rule.str("permission") ?: throw IOException("Missing permission action"))
                put("resource", rule.str("pattern") ?: throw IOException("Missing permission resource"))
                put("effect", rule.str("action") ?: throw IOException("Missing permission effect"))
            })
        }
    }
    private fun session(value: JsonElement?): Session {
        val obj = data(value) as? JsonObject ?: throw IOException("Missing session")
        return OcJson.decodeFromJsonElement(Session.serializer(), if (localV2) JsonObject(obj +
            ("directory" to JsonPrimitive(obj.obj("location")?.str("directory").orEmpty()))) else obj)
    }

    // ---------- server ----------

    /** For readiness polling: a short timeout so a stuck request doesn't delay the next try. */
    private val healthHttp by lazy { http.newBuilder().callTimeout(2, TimeUnit.SECONDS).build() }

    /** Remote devices may run V1 or V2: accept whichever health schema answers. */
    private suspend fun remoteVersion(url: String, password: String): String? {
        val client = healthHttp.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()
        var unauthorized = false
        var answered = false
        for (path in arrayOf("/api/info", "/global/health")) {
            val req = Request.Builder().url(url.trimEnd('/') + path)
                .header("Authorization", Credentials.basic("opencode", password)).build()
            val response = runCatching { client.newCall(req).await() }.getOrNull() ?: continue
            response.use { r ->
                if (r.code == 401) { unauthorized = true; return@use }
                if (!r.isSuccessful) return@use
                answered = true
                if ("json" !in r.body.contentType()?.subtype.orEmpty()) return@use
                val text = withContext(Dispatchers.IO) { r.body.string() }
                val obj = runCatching { OcJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@use
                val version = obj.str("version")
                if (!version.isNullOrBlank()) return version
            }
        }
        if (unauthorized) throw ApiException(401, "Wrong password")
        if (!answered) throw IOException("Not reachable — is it on, on the same network, and is `opencode serve` running?")
        return null
    }

    /** Checks another server before switching to it: does it answer and does the password fit. null means fine, otherwise the reason. */
    suspend fun reachable(url: String, password: String): String? = try {
        if (remoteVersion(url, password) == null) "Not an OpenCode server" else null
    } catch (e: Exception) { e.message }

    suspend fun healthVersion(): String? = try {
        (call("GET", if (localV2) "/api/info" else "/global/health") as? JsonObject)
            ?.takeIf { localV2 || it.bool("healthy") == true }?.str("version")
    } catch (_: Exception) { null }

    /** Checks a remote server's address and password before saving; returns the OpenCode version or throws with the reason. */
    suspend fun probe(url: String, password: String): String =
        remoteVersion(url, password) ?: throw IOException("Not an OpenCode server")

    // ---------- sessions ----------

    suspend fun listSessions(directory: String? = null, limit: Int = 500, search: String? = null): List<Session> {
        if (!localV2) {
            val response = call("GET", sessionPath(), dir(directory) + mapOf("limit" to limit.toString(), "search" to search))
            val items = data(response) as? JsonArray ?: throw IOException("Missing session list")
            return items.map { session(it) }
        }
        val found = ArrayList<Session>()
        val seen = HashSet<String>()
        var cursor: String? = null
        for (page in 0 until 200) {
            val query = if (cursor == null) mapOf("limit" to ApiLimits.clamp(limit).toString(), "search" to search)
            else mapOf("cursor" to cursor)
            val response = call("GET", sessionPath(), dir(directory) + query) as? JsonObject
                ?: throw IOException("Missing session list")
            val items = response.arr("data") ?: throw IOException("Invalid V2 session list")
            val before = found.size
            items.forEach { entry ->
                val s = session(JsonObject(mapOf("data" to entry)))
                if (seen.add(s.id)) found.add(s)
            }
            cursor = response.obj("cursor")?.str("next")
            if (cursor.isNullOrBlank() || items.isEmpty() || found.size == before) break
        }
        return found
    }

    suspend fun createSession(directory: String, title: String? = null, permission: JsonArray? = null): Session {
        val body = buildJsonObject {
            title?.let { put("title", it) }
            permission?.let { put(if (localV2) "permissions" else "permission", rules(it)) }
            if (localV2) putJsonObject("location") { put("directory", directory) }
        }
        return session(call("POST", sessionPath(), if (localV2) emptyMap() else dir(directory), body))
    }

    suspend fun getSession(id: String, directory: String?): Session =
        session(call("GET", sessionPath("/$id"), dir(directory)))

    suspend fun renameSession(id: String, directory: String?, title: String) {
        call("PATCH", sessionPath("/$id"), dir(directory), buildJsonObject { put("title", title) })
    }

    suspend fun archiveSession(id: String, directory: String?) {
        call("PATCH", sessionPath("/$id"), dir(directory), buildJsonObject {
            if (localV2) put("archived", true) else putJsonObject("time") { put("archived", System.currentTimeMillis()) }
        })
    }

    suspend fun setSessionPermission(id: String, directory: String?, rules: JsonArray) {
        call("PATCH", sessionPath("/$id"), dir(directory), buildJsonObject { put(if (localV2) "permissions" else "permission", rules(rules)) })
    }

    suspend fun deleteSession(id: String, directory: String?) { call("DELETE", sessionPath("/$id"), dir(directory)) }

    suspend fun forkSession(id: String, directory: String?, messageID: String?): Session =
        session(call("POST", sessionPath("/$id/fork"), dir(directory), buildJsonObject {
            messageID?.let { put(if (localV2) "before" else "messageID", it) }
        }))

    suspend fun summarize(id: String, directory: String?, providerID: String, modelID: String) {
        if (localV2) call("POST", "/api/session/$id/compact", body = buildJsonObject { })
        else call("POST", "/session/$id/summarize", dir(directory), buildJsonObject { put("providerID", providerID); put("modelID", modelID) })
    }

    suspend fun deleteMessage(id: String, directory: String?, messageID: String) {
        call("DELETE", if (localV2) "/api/session/$id/message/$messageID" else "/session/$id/message/$messageID", dir(directory))
    }

    suspend fun abort(id: String, directory: String?) { call("POST", sessionPath("/$id/${if (localV2) "interrupt" else "abort"}"), dir(directory)) }

    /** V2 reverts a whole session (DELETE); it has no message-level revert body. */
    suspend fun revert(id: String, directory: String?, messageID: String) {
        if (localV2) call("DELETE", "/api/session/$id/revert")
        else call("POST", "/session/$id/revert", dir(directory), buildJsonObject { put("messageID", messageID) })
    }

    suspend fun unrevert(id: String, directory: String?) {
        if (!localV2) call("POST", "/session/$id/unrevert", dir(directory))
    }

    suspend fun statuses(directory: String?): Map<String, JsonObject> =
        (data(call("GET", sessionPath(if (localV2) "/active" else "/status"), dir(directory))) as? JsonObject)
            ?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap().orEmpty()

    private fun v2Message(entry: JsonElement, sessionId: String): MessageWithParts? {
        val obj = entry as? JsonObject ?: return null
        val role = obj.str("type")?.takeIf { it == "user" || it == "assistant" } ?: return null
        val mid = obj.str("id") ?: return null
        val model = obj.obj("model")
        val info = JsonObject(obj + mapOf("role" to JsonPrimitive(role), "sessionID" to JsonPrimitive(sessionId),
            "modelID" to JsonPrimitive(model?.str("id")), "providerID" to JsonPrimitive(model?.str("providerID"))))
        val content = if (role == "user") listOf(buildJsonObject { put("type", "text"); put("text", obj.str("text").orEmpty()) }) else obj.arr("content").orEmpty()
        return MessageWithParts(OcJson.decodeFromJsonElement(MessageInfo.serializer(), info), content.mapIndexedNotNull { index, item ->
            val part = item as? JsonObject ?: return@mapIndexedNotNull null
            Part(JsonObject(part + mapOf("id" to JsonPrimitive("$mid-${index + 1}"), "messageID" to JsonPrimitive(mid)) +
                if (part.str("type") == "tool") mapOf("tool" to JsonPrimitive(part.str("name"))) else emptyMap()))
        })
    }

    /**
     * V2 defaults to newest-first and rejects pages above 200. Walk every page with its opaque cursor,
     * then return one chronological, deduplicated history. [newestFirst] serves callers that only want the tail.
     */
    suspend fun messages(id: String, directory: String?, limit: Int = 400, newestFirst: Boolean = false): List<MessageWithParts> {
        if (!localV2) {
            val response = data(call("GET", sessionPath("/$id/message"), dir(directory) + mapOf("limit" to limit.toString())))
            return parseMessages(response as? JsonArray ?: throw IOException("Missing messages"))
        }
        val pageSize = ApiLimits.clamp(limit)
        val found = ArrayList<MessageWithParts>()
        val seen = HashSet<String>()
        var cursor: String? = null
        for (page in 0 until 200) {
            val query = if (cursor == null) mapOf("limit" to pageSize.toString(), "order" to "asc") else mapOf("cursor" to cursor)
            val response = call("GET", sessionPath("/$id/message"), dir(directory) + query) as? JsonObject
                ?: throw IOException("Missing messages")
            val items = response.arr("data") ?: throw IOException("Invalid V2 message page")
            val before = found.size
            items.forEach { entry -> v2Message(entry, id)?.let { if (seen.add(it.info.id)) found.add(it) } }
            if (newestFirst || items.isEmpty()) break
            cursor = response.obj("cursor")?.str("next")
            if (cursor.isNullOrBlank() || found.size == before) break
        }
        val ordered = MessageOrder.sorted(found) { it.info.time.created to it.info.id }
        return if (newestFirst) ordered.asReversed() else ordered
    }

    suspend fun todos(id: String, directory: String?): JsonArray =
        call("GET", "/session/$id/todo", dir(directory)) as? JsonArray ?: JsonArray(emptyList())

    suspend fun diff(id: String, directory: String?): JsonArray =
        data(call("GET", sessionPath("/$id/diff"), dir(directory))) as? JsonArray ?: JsonArray(emptyList())

    /** [parts] are ready-made parts: text and files (images as data: URLs). */
    suspend fun promptAsync(
        id: String,
        directory: String?,
        parts: JsonArray,
        providerID: String?,
        modelID: String?,
        agent: String?,
        variant: String?,
        system: String? = null,
    ) {
        if (localV2) {
            if (!agent.isNullOrBlank()) call("POST", "/api/session/$id/agent", body = buildJsonObject { put("agent", agent) })
            if (!providerID.isNullOrBlank() && !modelID.isNullOrBlank()) call("POST", "/api/session/$id/model", body = buildJsonObject {
                putJsonObject("model") { put("id", modelID); put("providerID", providerID); if (!variant.isNullOrBlank()) put("variant", variant) }
            })
            val objects = parts.mapNotNull { it as? JsonObject }
            val text = objects.mapNotNull { it.takeIf { p -> p.str("type") == "text" }?.str("text") }.joinToString("\n\n")
            call("POST", "/api/session/$id/prompt", body = buildJsonObject {
                put("text", listOfNotNull(system, text).filter { it.isNotBlank() }.joinToString("\n\n"))
                val files = objects.filter { it.str("type") == "file" }
                if (files.isNotEmpty()) putJsonArray("files") {
                    files.forEach { file -> add(buildJsonObject {
                        put("uri", file.str("url") ?: throw IOException("Missing attachment URL"))
                        file.str("filename")?.let { put("name", it) }
                    }) }
                }
            })
            return
        }
        val body = buildJsonObject {
            if (!providerID.isNullOrBlank() && !modelID.isNullOrBlank()) {
                putJsonObject("model") { put("providerID", providerID); put("modelID", modelID) }
            }
            if (!agent.isNullOrBlank()) put("agent", agent)
            if (!variant.isNullOrBlank()) put("variant", variant)
            if (!system.isNullOrBlank()) put("system", system)
            put("parts", parts)
        }
        call("POST", "/session/$id/prompt_async", dir(directory), body)
    }

    // ---------- permissions and questions ----------

    suspend fun permissions(directory: String?): List<PermissionReq> =
        (data(call("GET", if (localV2) "/api/permission/request" else "/permission",
            if (localV2) mapOf("location[directory]" to directory) else dir(directory))) as? JsonArray)
            .orEmpty().mapNotNull { (it as? JsonObject)?.let(::parsePermission) }

    suspend fun replyPermission(requestId: String, directory: String?, reply: String, sessionId: String? = null) {
        val path = if (localV2) {
            val sid = sessionId ?: Graph.chats.permissions.value.firstOrNull { it.id == requestId }?.sessionID
                ?: throw IOException("Permission request has no session")
            "/api/session/$sid/permission/$requestId/reply"
        } else "/permission/$requestId/reply"
        call("POST", path, dir(directory), buildJsonObject { put(if (localV2) "decision" else "reply", reply) })
    }

    suspend fun questions(directory: String?): List<QuestionReq> =
        (call("GET", "/question", dir(directory)) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseQuestion) }

    suspend fun replyQuestion(requestId: String, directory: String?, answers: List<List<String>>) {
        call("POST", "/question/$requestId/reply", dir(directory), buildJsonObject {
            putJsonArray("answers") { answers.forEach { a -> add(buildJsonArray { a.forEach { add(JsonPrimitive(it)) } }) } }
        })
    }

    suspend fun rejectQuestion(requestId: String, directory: String?) { call("POST", "/question/$requestId/reject", dir(directory)) }

    // ---------- providers and models ----------

    private suspend fun catalogV2(resource: String, directory: String? = prefs.currentDir): List<JsonObject> =
        (data(call("GET", "/api/$resource", mapOf("location[directory]" to directory))) as? JsonArray
            ?: throw IOException("Invalid V2 $resource catalog")).mapNotNull { it as? JsonObject }

    suspend fun connectedProviders(): ProvidersResponse {
        if (!localV2) return OcJson.decodeFromJsonElement(ProvidersResponse.serializer(), call("GET", "/config/providers")!!)
        val models = catalogV2("model").filter { it.bool("enabled") != false }.groupBy { it.str("providerID") }
        return ProvidersResponse(catalogV2("provider").mapNotNull { p ->
            val pid = p.str("id") ?: return@mapNotNull null
            ProviderInfo(pid, p.str("name") ?: pid, models = models[pid].orEmpty().mapNotNull { m ->
                val id = m.str("id") ?: return@mapNotNull null
                val inputs = m.obj("capabilities")?.arr("input").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
                id to ModelInfo(id, m.str("name") ?: id, pid, m.str("family"), m.str("status"),
                    Caps(toolcall = m.obj("capabilities")?.bool("tools") == true, input = Modalities(image = "image" in inputs, pdf = "pdf" in inputs)),
                    m.obj("limit")?.let { Limit(it.long("context") ?: 0, it.long("output") ?: 0) }, m.obj("cost"),
                    m.arr("variants")?.mapNotNull { variant -> (variant as? JsonObject)?.let { v -> v.str("id")?.let { it to v } } }?.toMap())
            }.toMap())
        })
    }

    suspend fun allProviders(): AllProvidersResponse = if (localV2) {
        val connected = connectedProviders().providers.map { it.id }
        AllProvidersResponse(catalogV2("integration").mapNotNull { p ->
            p.str("id")?.let { AllProvider(it, p.str("name") ?: it) }
        }, connected)
    } else OcJson.decodeFromJsonElement(AllProvidersResponse.serializer(), call("GET", "/provider")!!)

    suspend fun providerAuthMethods(): Map<String, List<AuthMethod>> =
        OcJson.decodeFromJsonElement(
            MapSerializer(String.serializer(), ListSerializer(AuthMethod.serializer())),
            call("GET", "/provider/auth") ?: JsonObject(emptyMap()),
        )

    suspend fun setApiKey(providerId: String, key: String) {
        if (localV2) call("POST", "/api/integration/$providerId/connect/key", body = buildJsonObject { put("key", key) })
        else call("PUT", "/auth/$providerId", body = buildJsonObject { put("type", "api"); put("key", key) })
    }

    suspend fun removeAuth(providerId: String) { call("DELETE", "/auth/$providerId") }

    /** Returns the sign-in link and a hint; method is an index from [providerAuthMethods]. */
    suspend fun oauthAuthorize(providerId: String, method: Int, inputs: Map<String, String> = emptyMap()): JsonObject =
        call("POST", "/provider/$providerId/oauth/authorize", body = buildJsonObject {
            put("method", method)
            if (inputs.isNotEmpty()) putJsonObject("inputs") { inputs.forEach { (k, v) -> put(k, v) } }
        }) as? JsonObject ?: JsonObject(emptyMap())

    /** Device-code sign-in waits for the user to confirm in the browser, hence the long timeout. */
    private val longHttp by lazy { http.newBuilder().readTimeout(10, TimeUnit.MINUTES).callTimeout(0, TimeUnit.MILLISECONDS).build() }

    suspend fun oauthCallback(providerId: String, method: Int, code: String?) {
        val body = OcJson.encodeToString(JsonElement.serializer(), buildJsonObject { put("method", method); code?.let { put("code", it) } }).toRequestBody(jsonType)
        val req = request("/provider/$providerId/oauth/callback").post(body).build()
        longHttp.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            if (!r.isSuccessful) throw ApiException(r.code, errorText(text, r.code))
        }
    }

    /** After keys change, instances must be recreated to see the new providers. */
    suspend fun disposeAll() { call("POST", if (localV2) "/api/location/reload" else "/global/dispose") }

    // ---------- config, agents, MCP ----------

    suspend fun config(): JsonObject = if (localV2) {
        val file = java.io.File(Graph.paths.host("/root/.config/opencode"), "opencode.json")
        runCatching { OcJson.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
    } else call("GET", "/config") as? JsonObject ?: JsonObject(emptyMap())

    /** V2 has no config PATCH route; local settings are merged into its private config file. */
    private fun patchLocalConfig(patch: JsonObject) {
        val dir = Graph.paths.host("/root/.config/opencode")
        dir.mkdirs()
        val file = java.io.File(dir, "opencode.json")
        val stored = runCatching { org.json.JSONObject(file.readText()) }.getOrDefault(org.json.JSONObject())
        fun merge(target: org.json.JSONObject, source: org.json.JSONObject) {
            val keys = source.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = source.opt(key)
                if (value is org.json.JSONObject && target.optJSONObject(key) != null) merge(target.getJSONObject(key), value)
                else target.put(key, value)
            }
        }
        merge(stored, org.json.JSONObject(OcJson.encodeToString(JsonObject.serializer(), patch)))
        file.writeText(stored.toString(2))
    }

    /** Global config (~/.config/opencode): the V1 server writes it itself; V2 reads the file. */
    suspend fun patchGlobalConfig(patch: JsonObject): JsonObject {
        if (localV2) {
            patchLocalConfig(patch)
            runCatching { call("POST", "/api/location/reload") }
        } else call("PATCH", "/global/config", body = patch)
        return patch
    }

    suspend fun patchConfig(patch: JsonObject): JsonObject {
        if (localV2) return patchGlobalConfig(patch)
        return call("PATCH", "/config", body = patch) as? JsonObject ?: JsonObject(emptyMap())
    }

    suspend fun agents(): List<AgentInfo> = if (localV2) catalogV2("agent").mapNotNull { a ->
        a.str("id")?.let { AgentInfo(it, a.str("description"), a.str("mode") ?: "primary", hidden = a.bool("hidden") == true) }
    } else OcJson.decodeFromJsonElement(ListSerializer(AgentInfo.serializer()), call("GET", "/agent") ?: JsonArray(emptyList()))

    val localV2 get() = Graph.devices.active() == null

    suspend fun commands(directory: String? = null): List<NamedItem> {
        val response = if (localV2) {
            val obj = call("GET", "/api/command", mapOf("location[directory]" to directory)) as? JsonObject
            obj?.arr("data") ?: throw IOException("Invalid V2 command catalog")
        } else call("GET", "/command", dir(directory)) ?: JsonArray(emptyList())
        return OcJson.decodeFromJsonElement(ListSerializer(NamedItem.serializer()), response)
    }

    suspend fun executeCommand(id: String, name: String, arguments: String) {
        check(localV2)
        call("POST", "/api/session/$id/command", body = buildJsonObject {
            put("name", name)
            put("text", arguments)
        })
    }

    suspend fun skills(directory: String? = prefs.currentDir): List<NamedItem> = if (localV2) catalogV2("skill", directory).mapNotNull { s ->
        s.str("id")?.let { NamedItem(it, s.str("description"), "skill", location = s.str("path"), content = s.str("content")) }
    } else OcJson.decodeFromJsonElement(ListSerializer(NamedItem.serializer()), call("GET", "/skill", dir(directory)) ?: JsonArray(emptyList()))

    /** Tools the server gives the model (built-in and MCP), with descriptions and parameter schemas. */
    suspend fun tools(providerId: String, modelId: String, directory: String?): JsonArray =
        call("GET", "/experimental/tool", mapOf("provider" to providerId, "model" to modelId, "directory" to directory)) as? JsonArray ?: JsonArray(emptyList())

    suspend fun mcpStatus(): JsonObject = if (localV2) JsonObject(catalogV2("mcp").mapNotNull { server ->
        val name = server.str("name") ?: return@mapNotNull null
        name to (server.obj("status") ?: return@mapNotNull null)
    }.toMap()) else call("GET", "/mcp") as? JsonObject ?: JsonObject(emptyMap())

    suspend fun mcpConnect(name: String) { call("POST", if (localV2) "/api/experimental/mcp/$name/connect" else "/mcp/$name/connect") }
    suspend fun mcpDisconnect(name: String) { call("POST", if (localV2) "/api/experimental/mcp/$name/disconnect" else "/mcp/$name/disconnect") }

    suspend fun mcpAdd(name: String, config: JsonObject) {
        if (localV2) call("PUT", "/api/experimental/mcp/$name", body = buildJsonObject {
            put("config", JsonObject(config - "enabled" + ("disabled" to JsonPrimitive(config.bool("enabled") == false))))
        }) else call("POST", "/mcp", body = buildJsonObject { put("name", name); put("config", config) })
    }

    /** The server's default working directory (for a remote device, where the app has no projects of its own). */
    suspend fun serverDirectory(): String? = if (localV2) {
        (call("GET", "/api/location") as? JsonObject)?.str("directory")
    } else (call("GET", "/path") as? JsonObject)?.str("directory")

    suspend fun projects(): JsonArray {
        if (!localV2) return call("GET", "/project") as? JsonArray ?: JsonArray(emptyList())
        val response = call("GET", "/api/project") as? JsonArray ?: return JsonArray(emptyList())
        // V2 calls the project root "canonical"; ChatHub expects the V1 "worktree" field.
        return JsonArray(response.map { entry ->
            val p = entry as? JsonObject ?: return@map entry
            JsonObject(p + mapOf("worktree" to JsonPrimitive(p.str("worktree") ?: p.str("canonical").orEmpty())))
        })
    }

    suspend fun findFiles(query: String, directory: String?): List<String> {
        if (!localV2) return (call("GET", "/find/file", dir(directory) + mapOf("query" to query, "limit" to "20")) as? JsonArray)
            .orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        val response = call("GET", "/api/fs/find", mapOf("location[directory]" to directory, "query" to query, "type" to "file", "limit" to "20")) as? JsonObject
            ?: return emptyList()
        return (data(response) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("path") }
    }

    /**
     * A file's contents from the server's computer (inside the project): text as is, anything else as
     * base64 with its type. For Remote Control, where the files are not on this phone.
     */
    suspend fun fileContent(path: String, directory: String?): JsonObject? = if (localV2) null
    else call("GET", "/file/content", dir(directory) + mapOf("path" to path)) as? JsonObject

    private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())
}
