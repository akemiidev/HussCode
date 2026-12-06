package app.ocmobile.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import app.ocmobile.Graph
import app.ocmobile.runtime.RuntimePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

internal object Workspace {
    private const val PROVIDER = "com.android.externalstorage.documents"
    private const val TREE = "primary:Download/WorkSpace"
    private const val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val lock = Mutex()
    val downloads: Uri get() = Docs.buildDocumentUri(PROVIDER, "primary:Download")

    fun link(ctx: Context, uri: Uri) {
        require(uri.authority == PROVIDER && Docs.getTreeDocumentId(uri) == TREE) { "Select Download/WorkSpace on internal storage." }
        ctx.contentResolver.takePersistableUriPermission(uri, FLAGS)
    }

    fun linked(ctx: Context): Uri? = ctx.contentResolver.persistedUriPermissions.firstOrNull {
        it.isReadPermission && it.isWritePermission && it.uri.authority == PROVIDER &&
            runCatching { Docs.getTreeDocumentId(it.uri) == TREE }.getOrDefault(false)
    }?.uri

    private data class Doc(val id: String, val name: String, val type: String) {
        val directory get() = type == Docs.Document.MIME_TYPE_DIR
    }

    private fun children(ctx: Context, tree: Uri, id: String): List<Doc> = ctx.contentResolver.query(
        Docs.buildChildDocumentsUriUsingTree(tree, id),
        arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME, Docs.Document.COLUMN_MIME_TYPE),
        null, null, null,
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                require(size < 50_000) { "Too many files in the folder" }
                add(Doc(cursor.getString(0), cursor.getString(1), cursor.getString(2)))
            }
        }
    } ?: error("Cannot read WorkSpace. Check Android folder access.")

    suspend fun importFolders(ctx: Context, tree: Uri): String = withContext(Dispatchers.IO) {
        lock.withLock {
            val imported = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            for (doc in children(ctx, tree, TREE).filter { it.directory }) {
                val root = Graph.paths.workspace
                if (!WorkspaceFiles.validName(doc.name) || Files.exists(File(root, doc.name).toPath(), NOFOLLOW_LINKS)) {
                    skipped += doc.name
                    continue
                }
                WorkspaceFiles.newProject(root, doc.name) { stage ->
                    var left = 2L * 1024 * 1024 * 1024
                    var entries = 0
                    fun copy(id: String, dest: File, depth: Int) {
                        require(depth <= 64) { "Project folders are too deeply nested" }
                        for (child in children(ctx, tree, id)) {
                            require(++entries <= 50_000) { "Project has too many entries" }
                            val name = child.name
                            require(name.isNotBlank() && name !in listOf(".", "..") && '/' !in name && '\\' !in name) { "Invalid document name" }
                            // Recreate Git metadata only by cloning; shared Git config can contain executable hooks.
                            if (name.equals(".git", true) || name == "node_modules") continue
                            val file = File(dest, name)
                            if (child.directory) {
                                check(file.mkdir()) { "Duplicate project path" }
                                copy(child.id, file, depth + 1)
                            } else {
                                val uri = Docs.buildDocumentUriUsingTree(tree, child.id)
                                val input = ctx.contentResolver.openInputStream(uri) ?: error("Cannot read a project file")
                                left -= input.use { WorkspaceFiles.copyBounded(it, file, left) }
                            }
                        }
                    }
                    copy(doc.id, stage, 0)
                }
                imported += doc.name
            }
            "Imported ${imported.size} project(s). Skipped ${skipped.size} folder(s) with existing or invalid names."
        }
    }

    suspend fun importZip(ctx: Context, uri: Uri, name: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            WorkspaceFiles.newProject(Graph.paths.workspace, name) { stage ->
                val input = ctx.contentResolver.openInputStream(uri) ?: error("Cannot open ZIP")
                input.use { WorkspaceFiles.unzip(it, stage) }
            }
        }
    }

    suspend fun clone(url: String, name: String) = withContext(Dispatchers.IO) {
        val remote = runCatching { java.net.URI(url.trim()) }.getOrNull()
        require(remote?.scheme == "https" && remote.host != null && remote.userInfo == null &&
            remote.query == null && remote.fragment == null && !remote.path.isNullOrBlank()) { "Enter an HTTPS Git URL without credentials." }
        lock.withLock {
            require(Graph.paths.host("/usr/bin/git").canExecute()) { "Install Git in Settings → Tools first." }
            WorkspaceFiles.newProject(Graph.paths.workspace, name) { stage ->
                val rc = Graph.runtime.runGuest(
                    listOf("git", "-c", "core.hooksPath=/dev/null", "-c", "credential.helper=", "-c", "protocol.file.allow=never",
                        "clone", "--no-recurse-submodules", "--", remote.toASCIIString(), "${RuntimePaths.WORKSPACE}/${stage.name}"),
                    cwd = RuntimePaths.WORKSPACE,
                    extraEnv = mapOf("GIT_TERMINAL_PROMPT" to "0", "GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_SYSTEM" to "/dev/null"),
                )
                check(rc == 0) { "Git clone failed. Check the HTTPS URL and your network connection." }
            }
        }
    }

    fun selectedProject(): File? {
        if (Graph.devices.isRemote) return null
        val guest = Graph.prefs.currentDir
        if (listOf(RuntimePaths.WORKSPACE, RuntimePaths.LEGACY_WORKSPACE).none { guest.startsWith("$it/") }) return null
        val root = Graph.paths.workspace
        val file = Graph.paths.host(guest)
        return file.takeIf {
            it.parentFile == root && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) && WorkspaceFiles.validName(it.name)
        }
    }

    suspend fun exportProject(ctx: Context, tree: Uri, project: File): String = withContext(Dispatchers.IO) {
        lock.withLock {
            val resolver = ctx.contentResolver
            val parent = Docs.buildDocumentUriUsingTree(tree, TREE)
            val name = "${project.name}-copy-${UUID.randomUUID().toString().take(8)}"
            val dir = Docs.createDocument(resolver, parent, Docs.Document.MIME_TYPE_DIR, name) ?: error("Cannot create copy")
            try {
                fun copy(source: File, dest: Uri) {
                    check(Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) { "Project folder changed during copy" }
                    for (file in source.listFiles() ?: error("Cannot read the private project")) {
                        if (!WorkspaceFiles.exportable(file)) continue
                        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
                            copy(file, Docs.createDocument(resolver, dest, Docs.Document.MIME_TYPE_DIR, file.name) ?: error("Cannot create folder"))
                        } else {
                            val item = Docs.createDocument(resolver, dest, "application/octet-stream", file.name) ?: error("Cannot create project file")
                            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                                resolver.openOutputStream(item, "w")?.use { input.copyTo(it) } ?: error("Cannot write project file")
                            }
                        }
                    }
                }
                copy(project, dir)
                "Copied to Download/WorkSpace/$name"
            } catch (e: Exception) {
                if (runCatching { Docs.deleteDocument(resolver, dir) }.getOrDefault(false)) throw e
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw IllegalStateException("Copy failed and a partial folder remains in WorkSpace: $name", e)
            }
        }
    }
}
