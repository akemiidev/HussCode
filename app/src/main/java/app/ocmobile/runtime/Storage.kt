package app.ocmobile.runtime

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** What the local Debian takes on the phone, in bytes. */
data class StorageUse(val opencode: Long, val aptCache: Long, val home: Long, val system: Long) {
    val total get() = opencode + aptCache + home + system
    /** What [Storage.clean] can give back without touching chats or files. */
    val freeable get() = aptCache
}

/**
 * Keeps the install small: apt drops downloaded packages and keeps its lists compressed.
 */
object Storage {
    /** Keep apt package lists compressed and remove .deb files after installation. */
    const val APT_SLIM = "APT::Keep-Downloaded-Packages \"false\";\n" +
        "Binary::apt::APT::Keep-Downloaded-Packages \"false\";\n" +
        "Acquire::GzipIndexes \"true\";\n" +
        "Acquire::CompressionTypes::Order:: \"gz\";\n" +
        "DPkg::Post-Invoke { \"rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb /var/cache/apt/*.bin || true\"; };\n"

    /** Writes [APT_SLIM] when it is missing or older; cheap, so it runs on every server start. */
    fun slimApt(paths: RuntimePaths) {
        runCatching {
            val f = paths.host("/etc/apt/apt.conf.d/99cl0udly-slim")
            if (f.isFile && f.readText() == APT_SLIM) return
            f.parentFile?.mkdirs(); f.writeText(APT_SLIM)
        }
    }

    fun measure(paths: RuntimePaths): StorageUse {
        val root = paths.rootfs
        val oc = size(paths.opencodeBin)
        val apt = size(paths.host("/var/cache/apt")) + size(paths.host("/var/lib/apt/lists"))
        val workspace = size(paths.workspace)
        val home = size(paths.host("/root")) + workspace
        val all = size(root) + workspace + size(paths.downloads) + size(paths.previousRootfs) + size(paths.staging)
        return StorageUse(oc, apt, home, (all - oc - apt - home).coerceAtLeast(0))
    }

    /**
     * Deletes apt's downloaded packages and lists (the next install fetches them again).
     */
    fun clean(paths: RuntimePaths) {
        paths.host("/var/cache/apt").listFiles()?.forEach { if (it.isFile) it.delete() }
        paths.host("/var/cache/apt/archives").listFiles()?.forEach { if (it.isFile && it.name.endsWith(".deb")) it.delete() }
        paths.host("/var/cache/apt/archives/partial").listFiles()?.forEach { it.delete() }
        paths.host("/var/lib/apt/lists").listFiles()?.forEach { if (it.isFile && it.name != "lock") it.delete() }
        paths.host("/var/lib/apt/lists/partial").listFiles()?.forEach { it.delete() }
    }

    /** Bytes under [f] without following links: the rootfs is full of them, and proot's hard links are links too. */
    fun size(f: File): Long {
        if (!f.exists()) return 0
        var n = 0L
        runCatching {
            Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, a: BasicFileAttributes): FileVisitResult { if (a.isRegularFile) n += a.size(); return FileVisitResult.CONTINUE }
                override fun visitFileFailed(file: Path, e: IOException) = FileVisitResult.CONTINUE
            })
        }
        return n
    }
}
