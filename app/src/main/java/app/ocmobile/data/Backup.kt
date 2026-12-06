package app.ocmobile.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import app.ocmobile.Graph
import app.ocmobile.MainActivity
import app.ocmobile.ui.theme.AppIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Local snapshot; never exposed through SAF, MediaStore, or FileProvider. */
object Backup {
    private const val PREFS_FILE = "prefs.json"
    private val lock = Mutex()
    private val exclusions = listOf("root/.cache", "root/.npm", "root/.bun/install/cache", "root/.local/share/opencode/log", "root/.local/share/opencode/bin", "root/.ocmobile-prefs.json", "root/outbox/opencode-backup-*", "*/node_modules")

    sealed interface State {
        data object Idle : State
        data class Working(val step: String) : State
        data class Saved(val where: String, val bytes: Long) : State
        data object Restored : State
        data class Failed(val message: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    private fun snapshot(ctx: Context) = File(ctx.noBackupFilesDir, "husscode-snapshot.tar.gz")

    fun hasSnapshot(ctx: Context) = snapshot(ctx).isFile

    private fun prefsJson(ctx: Context): String = buildJsonObject {
        ctx.getSharedPreferences("oc", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            when (v) {
                is String -> put(k, buildJsonObject { put("text", v) })
                is Boolean -> put(k, v)
                is Int -> put(k, "i:$v")
                is Long -> put(k, v)
                is Float -> put(k, "f:$v")
                else -> {}
            }
        }
    }.toString()

    private fun scratch(): File {
        val dir = Graph.paths.host("/tmp")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot prepare private backup folder." }
        return Files.createTempDirectory(dir.toPath(), ".huss-backup-").toFile()
    }

    /** Stop SQLite before reading or replacing the server's files. */
    private suspend fun <T> withServerStopped(restartAfter: Boolean = true, block: suspend () -> T): T {
        val rt = Graph.runtime
        val wasRunning = !rt.userStopped
        var done = false
        rt.stopServer()
        try {
            withTimeout(20_000) { while (rt.serverAlive) delay(200) }
            return block().also { done = true }
        } finally {
            if (wasRunning && (restartAfter || !done)) rt.startServer()
        }
    }

    suspend fun export(ctx: Context) = operation {
        val stage = scratch()
        val out = File(stage, "snapshot.tar.gz")
        try {
            state.value = State.Working("Stopping the server")
            withServerStopped {
                File(stage, PREFS_FILE).writeText(prefsJson(ctx))
                state.value = State.Working("Packing chats, memory, skills and projects")
                val guest = "/tmp/${stage.name}"
                val args = listOf("tar", "-czf", "$guest/${out.name}") + exclusions.map { "--exclude=$it" } +
                    listOf("-C", "/", "root", "workspace", "-C", guest, PREFS_FILE)
                check(Graph.runtime.runGuest(args, cwd = "/", timeoutSec = 1800) == 0) { "Backup could not read all files. Previous backup was kept." }
            }
            val target = snapshot(ctx)
            Files.move(out.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            state.value = State.Saved("Private storage on this phone", target.length())
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun restore(ctx: Context) = operation {
        val archive = snapshot(ctx)
        require(archive.isFile) { "No private backup exists." }
        val stage = scratch()
        try {
            state.value = State.Working("Stopping the server")
            withServerStopped(restartAfter = false) {
                state.value = State.Working("Unpacking into private staging")
                val input = archive.copyTo(File(stage, "snapshot.tar.gz"))
                val unpacked = File(stage, "unpacked").apply { check(mkdir()) }
                val guest = "/tmp/${stage.name}"
                val args = listOf("tar", "-xzf", "$guest/${input.name}", "--no-same-owner", "-C", "$guest/${unpacked.name}")
                check(Graph.runtime.runGuest(args, cwd = "/", timeoutSec = 1800) == 0) { "Invalid backup; existing files were kept." }
                val prefs = Json.parseToJsonElement(File(unpacked, PREFS_FILE).readText()).jsonObject
                val pairs = listOf(File(unpacked, "root") to Graph.paths.host("/root"), File(unpacked, "workspace") to Graph.paths.workspace)
                check(pairs.all { (from, to) -> Files.isDirectory(from.toPath(), NOFOLLOW_LINKS) && Files.isDirectory(to.toPath(), NOFOLLOW_LINKS) }) { "Incomplete backup; existing files were kept." }
                replaceData(ctx, pairs, prefs)
            }
            state.value = State.Restored
        } finally {
            stage.deleteRecursively()
        }
        restart(ctx)
    }

    private fun replaceData(ctx: Context, pairs: List<Pair<File, File>>, prefs: JsonObject) {
        // Keep the previous trees outside staging if a crash or failed rollback interrupts restore.
        val recovery = Files.createTempDirectory(ctx.noBackupFilesDir.toPath(), "before-restore-").toFile()
        val moved = mutableListOf<Triple<File, File, File>>()
        try {
            for ((source, target) in pairs) {
                val previous = File(recovery, source.name)
                Files.move(target.toPath(), previous.toPath(), ATOMIC_MOVE)
                moved += Triple(source, target, previous)
                Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE)
            }
            applyPrefs(ctx, prefs)
        } catch (e: Exception) {
            for ((source, target, previous) in moved.asReversed()) {
                if (target.exists()) Files.move(target.toPath(), source.toPath(), ATOMIC_MOVE)
                Files.move(previous.toPath(), target.toPath(), ATOMIC_MOVE)
            }
            throw e
        }
        recovery.deleteRecursively()
    }

    private suspend fun operation(block: suspend () -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                require(!Graph.devices.isRemote && Graph.paths.rootfsReady) { "Set up and select the local environment first." }
                block()
            } catch (e: TimeoutCancellationException) {
                state.value = State.Failed("Could not stop the local server in time.")
            } catch (e: CancellationException) {
                state.value = State.Idle
                throw e
            } catch (e: Exception) {
                state.value = State.Failed(e.message ?: "Backup operation failed")
            }
        }
    }

    private fun applyPrefs(ctx: Context, prefs: JsonObject) {
        val editor = ctx.getSharedPreferences("oc", Context.MODE_PRIVATE).edit()
        prefs.forEach { (k, value) ->
            when (value) {
                is JsonObject -> (value["text"] as? JsonPrimitive)?.let { editor.putString(k, it.content) }
                is JsonPrimitive -> when {
                    value.isString && value.content.startsWith("i:") -> value.content.drop(2).toIntOrNull()?.let { editor.putInt(k, it) }
                    value.isString && value.content.startsWith("f:") -> value.content.drop(2).toFloatOrNull()?.let { editor.putFloat(k, it) }
                    value.booleanOrNull != null -> editor.putBoolean(k, value.booleanOrNull!!)
                    value.longOrNull != null -> editor.putLong(k, value.longOrNull!!)
                    else -> Unit
                }
                else -> Unit
            }
        }
        editor.putBoolean("onboarded", true)
        check(editor.commit()) { "Could not restore settings." }
        ((prefs["app_icon"] as? JsonObject)?.get("text") as? JsonPrimitive)?.let { runCatching { AppIcons.apply(ctx, it.content) } }
    }

    private suspend fun restart(ctx: Context) {
        withContext(Dispatchers.Main) {
            ctx.startActivity(Intent.makeRestartActivityTask(ComponentName(ctx, MainActivity::class.java)))
        }
        delay(300)
        Runtime.getRuntime().exit(0)
    }
}
