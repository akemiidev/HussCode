package app.ocmobile.data

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.ZipInputStream

internal object WorkspaceFiles {
    fun guestFile(guest: String, rootfs: File, workspace: File, host: (String) -> File): File? {
        if (!guest.startsWith('/') || guest.startsWith("//") || guest.split('/').any { it == "." || it == ".." || it.startsWith(".huss-backup-") }) return null
        val work = listOf("/workspace", "/root/work").any { guest == it || guest.startsWith("$it/") }
        val root = if (work) workspace else rootfs
        return confined(root, host(guest))?.takeUnless { root.canonicalFile.toPath().relativize(it.toPath()).any { part -> part.toString().startsWith(".huss-backup-") } }
    }

    fun confined(root: File, file: File): File? = runCatching {
        val base = root.canonicalFile.toPath()
        val resolved = file.canonicalFile
        // File.canonicalFile can leave a dangling final symlink unresolved.
        val relative = base.relativize(resolved.toPath())
        var current = base
        resolved.takeIf {
            resolved.toPath().startsWith(base) && relative.none { name ->
                current = current.resolve(name)
                Files.isSymbolicLink(current)
            }
        }
    }.getOrNull()

    fun validName(name: String) = name.length in 1..120 && !name.startsWith('.') &&
        name.all { it.isLetterOrDigit() || it in "-_. " } && name == name.trim()

    suspend fun newProject(root: File, name: String, fill: suspend (File) -> Unit) {
        require(validName(name)) { "Use letters, digits, space, - _ ." }
        check(!Files.isSymbolicLink(root.toPath()) && (root.isDirectory || root.mkdirs())) { "Cannot open private WorkSpace" }
        val target = File(root, name).toPath()
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "Project already exists: $name" }
        val stage = Files.createTempDirectory(root.toPath(), ".import-").toFile()
        try {
            fill(stage)
            Files.move(stage.toPath(), target)
        } finally {
            // Do not follow symlinks in failed Git checkouts.
            if (Files.exists(stage.toPath(), NOFOLLOW_LINKS)) {
                Files.walk(stage.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
            }
        }
    }

    fun copyBounded(input: InputStream, dest: File, limit: Long): Long {
        var total = 0L
        Files.newOutputStream(dest.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "Import exceeds 2 GiB" }
                out.write(buffer, 0, count)
            }
        }
        return total
    }

    fun unzip(input: InputStream, dest: File) {
        var remaining = 2L * 1024 * 1024 * 1024
        var count = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= 50_000) { "ZIP has too many entries" }
                val pieces = entry.name.removeSuffix("/").split('/')
                require(pieces.size <= 64 && pieces.all { it.isNotEmpty() && it !in listOf(".", "..") && '\\' !in it && ':' !in it }) { "Unsafe ZIP path" }
                require(pieces.none { it.equals(".git", true) }) { "ZIP contains Git metadata. Clone the repository instead." }
                val file = File(dest, pieces.joinToString("/"))
                if (entry.isDirectory) {
                    require(entry.size <= 0 && (file.isDirectory || file.mkdirs())) { "Invalid ZIP directory" }
                    require(zip.read() == -1) { "Invalid ZIP directory" }
                } else {
                    check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "Cannot create ZIP directory" }
                    remaining -= copyBounded(zip, file, remaining)
                }
                zip.closeEntry()
            }
        }
        require(count > 0) { "Empty or invalid ZIP" }
    }

    fun exportable(file: File): Boolean {
        val name = file.name.lowercase(java.util.Locale.ROOT)
        if (name.startsWith('.') || name in setOf("node_modules", "auth.json", "opencode.json", "opencode.jsonc", "credentials.json", "secrets.json", "id_rsa", "id_ed25519")) return false
        if (file.extension.lowercase(java.util.Locale.ROOT) in setOf("pem", "key", "p12", "pfx", "keystore")) return false
        return Files.isDirectory(file.toPath(), NOFOLLOW_LINKS) || Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
    }
}
