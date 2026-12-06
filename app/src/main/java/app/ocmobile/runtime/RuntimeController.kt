package app.ocmobile.runtime

import app.ocmobile.data.Vault
import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import app.ocmobile.data.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Owns the local server: installs Debian and OpenCode, runs
 * `opencode serve` inside proot and keeps the process alive.
 */
class RuntimeController(
    private val app: Application,
    val paths: RuntimePaths,
    private val prefs: Prefs,
) {
    companion object {
        const val OC_VERSION = RuntimeArtifacts.OC_VERSION
        const val OC_BIN = "/usr/local/bin/opencode"
    }

    val state = MutableStateFlow<RuntimeState>(
        if (!paths.localSupported || paths.rootfsReady) RuntimeState.Stopped else RuntimeState.NotInstalled
    )
    val log = MutableStateFlow<List<String>>(emptyList())

    private val proot = ProotCommand(paths)
    private val healthClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
        .callTimeout(3, TimeUnit.SECONDS).build()
    @Volatile private var process: Process? = null
    @Volatile private var stopRequested = false
    private val installLock = Mutex()

    fun logLine(s: String) = log.update { (it + s).takeLast(600) }

    // ---------- install ----------

    suspend fun install() = withContext(Dispatchers.IO) {
        if (!paths.localSupported || !installLock.tryLock()) return@withContext
        try {
            if (paths.rootfsReady) return@withContext
            check(!serverAlive) { "Stop the local server before replacing the runtime" }
            prefs.runtimeReady = false
            step("Preparing", null)
            paths.libDir.mkdirs()
            File(paths.nativeDir, "libtalloc.so").copyTo(File(paths.libDir, "libtalloc.so.2"), overwrite = true)

            val debian = download("Debian 12 Slim", "debian-12-slim-arm64.tar.gz", RuntimeArtifacts.DEBIAN_URL, RuntimeArtifacts.DEBIAN_SHA) {
                JSONObject(Downloader.getText(RuntimeArtifacts.DEBIAN_TOKEN)).getString("token")
            }
            val node = download("Node.js ${RuntimeArtifacts.NODE_VERSION}", "${RuntimeArtifacts.NODE_DIR}.tar.gz", RuntimeArtifacts.NODE_URL, RuntimeArtifacts.NODE_SHA)
            val oc = download("OpenCode $OC_VERSION", "opencode-$OC_VERSION.tgz", RuntimeArtifacts.OC_URL, RuntimeArtifacts.OC_SHA)

            val stage = paths.staging
            deleteTree(stage)
            unpack("Debian 12 Slim", debian, stage)
            configureRootfs(stage)
            unpack("Node.js", node, File(stage, "opt"))
            val binDir = File(stage, "usr/local/bin").apply { mkdirs() }
            for (command in listOf("node", "npm", "npx", "corepack")) {
                Files.createSymbolicLink(File(binDir, command).toPath(), File("../../../opt/${RuntimeArtifacts.NODE_DIR}/bin/$command").toPath())
            }
            installOpencode(oc, stage)
            step("Checking runtime versions", null)
            smokeTest(stage)

            // Move the entire old rootfs out of the active location before publishing the new one.
            // If migration is interrupted after the move, the next attempt resumes from this archive.
            val archived = if (paths.rootfs.exists()) archiveRootfs() else
                paths.previousRootfs.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
            if (archived != null) {
                step("Keeping projects and session data", null)
                RuntimeMigration.copyUserData(archived, stage, paths.workspace)
            }
            File(stage, RuntimePaths.READY_MARKER).writeText("$OC_VERSION\n")
            Files.move(stage.toPath(), paths.rootfs.toPath(), ATOMIC_MOVE)
            Vault.restore()
            listOf(debian, node, oc).forEach { it.delete() }

            prefs.opencodeVersion = OC_VERSION
            prefs.runtimeReady = true
            state.value = RuntimeState.Stopped
        } catch (e: CancellationException) {
            state.value = RuntimeState.NotInstalled
            throw e
        } catch (e: Exception) {
            logLine("Install failed: ${e.message}")
            state.value = RuntimeState.InstallFailed(e.message ?: e.javaClass.simpleName)
        } finally {
            installLock.unlock()
        }
    }

    private fun download(label: String, name: String, url: String, sha: String, bearer: (() -> String)? = null): File {
        val archive = File(paths.downloads, name)
        step("Downloading $label", 0f)
        Downloader.fetch(url, archive, sha, bearer) { d, t -> step("Downloading $label", frac(d, t), mb(d, t)) }
        return archive
    }

    private fun unpack(label: String, archive: File, target: File) {
        step("Unpacking $label", 0f)
        TarExtractor.extract(archive, target) { d, t -> step("Unpacking $label", frac(d, t)) }
    }

    private fun installOpencode(archive: File, stage: File) {
        val tmp = File(stage, "opt/oc-extract")
        unpack("OpenCode $OC_VERSION", archive, tmp)
        val metadata = JSONObject(File(tmp, "package/package.json").readText())
        check(metadata.getString("name") == "@opencode/cli-linux-arm64" && metadata.getString("version") == OC_VERSION)
        val bin = File(tmp, "package/bin/opencode")
        check(bin.isFile && bin.canExecute()) { "OpenCode CLI is missing or not executable" }
        val target = File(stage, OC_BIN.trimStart('/'))
        target.parentFile?.mkdirs()
        Files.move(bin.toPath(), target.toPath(), ATOMIC_MOVE)
        deleteTree(tmp)
    }

    private suspend fun smokeTest(stage: File) {
        for ((bin, expected) in listOf("/opt/${RuntimeArtifacts.NODE_DIR}/bin/node" to "v${RuntimeArtifacts.NODE_VERSION}", OC_BIN to "opencode v$OC_VERSION")) {
            val out = StringBuilder()
            val code = runProcess(proot.process(listOf(bin, "--version"), "/root", rootfs = stage), 120) { out.appendLine(it) }
            check(code == 0 && out.lineSequence().any { it.trim() == expected }) {
                "Expected $expected in PRoot (exit $code): ${out.trim().takeLast(400)}"
            }
        }
    }

    private fun configureRootfs(stage: File) {
        fun w(guest: String, text: String) {
            val f = File(stage, guest.trimStart('/'))
            f.parentFile?.mkdirs()
            f.delete()
            f.writeText(text)
        }
        w("/etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        w("/etc/hosts", "127.0.0.1 localhost\n::1 localhost ip6-localhost\n")
        w("/etc/hostname", "opencode-mobile\n")
        w("/etc/apt/apt.conf.d/99cl0udly-slim", Storage.APT_SLIM)
        w("/etc/apt/apt.conf.d/99proot", "Acquire::Retries \"3\";\n")
        val pem = app.assets.open("cacert.pem").use { it.readBytes() }
        for (p in listOf("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/cert.pem")) {
            val f = File(stage, p.trimStart('/')); f.parentFile?.mkdirs(); f.delete(); f.writeBytes(pem)
        }
        listOf("root/work", "workspace", "tmp").forEach { File(stage, it).mkdirs() }
    }

    private fun archiveRootfs(): File {
        paths.previousRootfs.mkdirs()
        val archive = File(paths.previousRootfs, System.currentTimeMillis().toString())
        Files.move(paths.rootfs.toPath(), archive.toPath(), ATOMIC_MOVE)
        return archive
    }

    private fun deleteTree(dir: File) {
        if (!Files.exists(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(dir.toPath()).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }

    private fun step(name: String, p: Float?, detail: String = "") {
        state.value = RuntimeState.Installing(name, p, detail)
    }
    private fun frac(d: Long, t: Long) = if (t > 0) (d.toFloat() / t).coerceIn(0f, 1f) else null
    private fun mb(d: Long, t: Long) = if (t > 0) "%.0f / %.0f MB".format(d / 1e6, t / 1e6) else "%.0f MB".format(d / 1e6)

    // ---------- run ----------

    private fun healthVersion(requireAuth: Boolean = false): String? {
        val req = Request.Builder().url("http://127.0.0.1:${prefs.serverPort}/api/info").get()
        if (requireAuth && !healthClient.newCall(req.build()).execute().use { it.code == 401 }) return null
        return healthClient.newCall(req.header("Authorization", Credentials.basic("opencode", prefs.serverPassword)).build())
            .execute().use { r ->
                if (!r.isSuccessful || r.body.contentType()?.subtype != "json") null
                else JSONObject(r.body.string()).optString("version").takeIf { it == OC_VERSION }
            }
    }

    suspend fun supervise() = withContext(Dispatchers.IO) {
        if (!paths.rootfsReady || !paths.localSupported) return@withContext
        stopRequested = false
        Storage.slimApt(paths)
        var failures = 0
        var windowStart = System.currentTimeMillis()
        while (isActive && !stopRequested) {
            state.value = RuntimeState.Starting
            val password = prefs.serverPassword
            if (password.isBlank()) {
                state.value = RuntimeState.Crashed("The local server needs a password")
                return@withContext
            }
            val pb = proot.process(
                listOf(OC_BIN, "serve", "--hostname", "127.0.0.1", "--port", prefs.serverPort),
                cwd = RuntimePaths.WORKSPACE,
                extraEnv = mapOf(
                    "OPENCODE_SERVER_USERNAME" to "opencode",
                    "OPENCODE_SERVER_PASSWORD" to password,
                    "OPENCODE_DISABLE_AUTOUPDATE" to "true",
                ),
            )
            val p = try { pb.start() } catch (e: Exception) {
                state.value = RuntimeState.Crashed("Could not start proot: ${e.message}")
                return@withContext
            }
            process = p
            val reader = launch { runCatching { p.inputStream.bufferedReader().forEachLine { logLine(it.replace(password, "[redacted]")) } } }
            try {
                var version: String? = null
                val deadline = System.currentTimeMillis() + 120_000
                while (isActive && p.isAlive && System.currentTimeMillis() < deadline && version == null) {
                    version = runCatching { healthVersion(requireAuth = true) }.getOrNull()
                    if (version == null) delay(250)
                }
                if (version != null) {
                    state.value = RuntimeState.Running(version)
                    prefs.opencodeVersion = version
                    failures = 0
                } else if (p.isAlive) {
                    logLine("OpenCode $OC_VERSION did not answer its authenticated health check")
                    p.destroyForcibly()
                }
                // Watchdog: the process is alive but not answering (hung), so restart it instead of waiting forever.
                val dog = launch {
                    var bad = 0
                    while (isActive && p.isAlive) {
                        delay(15_000)
                        val ok = runCatching { healthVersion() }.getOrNull() != null
                        bad = if (ok) 0 else bad + 1
                        if (bad >= 3) { logLine("Server stopped answering — restarting"); p.destroy(); break }
                    }
                }
                runInterruptible { p.waitFor() }
                dog.cancel()
            } finally {
                p.destroy()
                if (p.isAlive) { runCatching { p.waitFor(3, TimeUnit.SECONDS) }; if (p.isAlive) p.destroyForcibly() }
                process = null
                reader.cancel()
            }
            if (stopRequested) break
            val code = runCatching { p.exitValue() }.getOrDefault(-1)
            logLine("Server exited (code $code)")
            val now = System.currentTimeMillis()
            if (now - windowStart > 120_000) { failures = 0; windowStart = now }
            failures++
            state.value = RuntimeState.Crashed("Server stopped (code $code). Restarting…")
            // don't give up: restart with a growing pause (up to 30 s) until the user stops the server
            delay((1500L * failures).coerceAtMost(30_000))
        }
        state.value = RuntimeState.Stopped
    }

    /** The user stopped the server: then we don't start it when they come back to the app. */
    @Volatile var userStopped = false

    /** The server process is still alive (after stopServer it doesn't exit right away). */
    val serverAlive get() = process != null

    fun requestStop() {
        stopRequested = true
        process?.destroy()
    }

    /** Start the server through a foreground service, otherwise Android kills the process in the background. */
    fun startServer() {
        val s = state.value
        if (!paths.localSupported || !paths.rootfsReady || installLock.isLocked) return
        if (s is RuntimeState.NotInstalled || s is RuntimeState.Installing || s is RuntimeState.InstallFailed) return
        userStopped = false
        ContextCompat.startForegroundService(app, Intent(app, ServerService::class.java).setAction(ServerService.ACTION_START))
    }

    fun stopServer() {
        userStopped = true
        requestStop()
        app.stopService(Intent(app, ServerService::class.java))
        if (paths.rootfsReady) state.value = RuntimeState.Stopped
    }

    /** A long-running integration process inside Debian; the caller stops it. */
    fun startGuest(argv: List<String>, cwd: String, extraEnv: Map<String, String>, logTo: File): Process {
        check(paths.rootfsReady) { "Install the Debian runtime first" }
        return proot.process(argv, cwd, extraEnv).redirectOutput(logTo).start()
    }

    /** Run a command inside Debian. */
    suspend fun runGuest(
        argv: List<String>,
        cwd: String = "/root",
        timeoutSec: Long = 900,
        extraEnv: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        check(paths.rootfsReady) { "Install the Debian runtime first" }
        runProcess(proot.process(argv, cwd, extraEnv), timeoutSec, onLine)
    }

    private suspend fun runProcess(pb: ProcessBuilder, timeoutSec: Long, onLine: (String) -> Unit): Int = kotlinx.coroutines.coroutineScope {
        val p = pb.start()
        val rd = launch { runCatching { p.inputStream.bufferedReader().forEachLine { onLine(it); logLine(it) } } }
        val done = try { runInterruptible { p.waitFor(timeoutSec, TimeUnit.SECONDS) } } finally { if (p.isAlive) p.destroyForcibly() }
        if (!done) { rd.cancel(); return@coroutineScope -1 }
        rd.join()
        p.exitValue()
    }

    /**
     * git, ripgrep and other optional Debian tools. Compilers (gcc, g++, make,
     * about 250 MB) only when asked. Old uncompressed package lists go first, so the new ones are gzipped.
     */
    suspend fun installDevTools(compilers: Boolean = false, onLine: (String) -> Unit): Int {
        Storage.slimApt(paths)
        val pkgs = if (compilers) "build-essential" else "git ripgrep curl ca-certificates openssh-client unzip less nano python3"
        val script = "rm -rf /var/lib/apt/lists/* && apt-get update && apt-get install -y --no-install-recommends $pkgs; rc=\$?; apt-get clean; exit \$rc"
        return runGuest(listOf("/bin/bash", "-lc", script), onLine = onLine)
    }

    fun resetRuntime() {
        if (!installLock.tryLock()) return
        try {
            Vault.save()
            stopServer()
            // A stopped foreground service can still be reaping the old PRoot process.
            if (serverAlive) {
                logLine("Wait for the server to stop, then reinstall Debian")
                return
            }
            if (paths.rootfs.exists()) archiveRootfs()
            prefs.runtimeReady = false
            state.value = RuntimeState.NotInstalled
        } finally {
            installLock.unlock()
        }
    }
}
