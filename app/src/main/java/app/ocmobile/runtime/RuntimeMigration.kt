package app.ocmobile.runtime

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.attribute.BasicFileAttributes

internal object RuntimeMigration {
    fun copyUserData(previous: File, next: File, workspace: File) {
        val home = File(previous, "root").toPath()
        if (!Files.isDirectory(home, NOFOLLOW_LINKS)) return
        copyTree(home, File(next, "root").toPath(), setOf("work", ".cache"))
        val oldWork = home.resolve("work")
        if (Files.isDirectory(oldWork, NOFOLLOW_LINKS)) copyTree(oldWork, workspace.toPath())
    }

    private fun copyTree(source: Path, dest: Path, excludeTopLevel: Set<String> = emptySet()) {
        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = source.relativize(dir)
                if (rel.toString() in excludeTopLevel) return FileVisitResult.SKIP_SUBTREE
                val target = dest.resolve(rel)
                if (!Files.exists(target, NOFOLLOW_LINKS)) {
                    Files.copy(dir, target, NOFOLLOW_LINKS, COPY_ATTRIBUTES)
                }
                return if (Files.isDirectory(target, NOFOLLOW_LINKS)) FileVisitResult.CONTINUE else FileVisitResult.SKIP_SUBTREE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = source.relativize(file)
                val target = dest.resolve(rel)
                if (rel.toString() !in excludeTopLevel && !Files.exists(target, NOFOLLOW_LINKS)) {
                    when {
                        attrs.isSymbolicLink -> Files.createSymbolicLink(target, Files.readSymbolicLink(file))
                        attrs.isRegularFile -> Files.copy(file, target, NOFOLLOW_LINKS, COPY_ATTRIBUTES)
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })
    }
}
