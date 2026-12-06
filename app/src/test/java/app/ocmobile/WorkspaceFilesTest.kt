package app.ocmobile

import app.ocmobile.data.WorkspaceFiles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WorkspaceFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rejectsSiblingPrefixesAndLinksOutsideRoot() {
        val root = temp.newFolder("work")
        val sibling = temp.newFolder("work-other")
        val secret = File(sibling, "secret").apply { writeText("private") }
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), secret.toPath())
        assertNull(WorkspaceFiles.confined(root, link))
        assertNull(WorkspaceFiles.confined(root, File(root, "../work-other/secret")))
        assertNotNull(WorkspaceFiles.confined(root, File(root, "new.txt")))
    }

    @Test fun zipImportsSourceButNeverPublishesPartialOrOverwritesAProject() = runBlocking {
        val root = temp.newFolder()
        WorkspaceFiles.newProject(root, "demo") { WorkspaceFiles.unzip(archive("src/main.kt"), it) }
        assertEquals("data", File(root, "demo/src/main.kt").readText())
        assertThrows(Exception::class.java) {
            runBlocking { WorkspaceFiles.newProject(root, "demo") { WorkspaceFiles.unzip(archive("different.txt"), it) } }
        }
        assertThrows(Exception::class.java) {
            runBlocking { WorkspaceFiles.newProject(root, "other") { WorkspaceFiles.unzip(archive("normal.txt", "../outside"), it) } }
        }
        assertThrows(Exception::class.java) {
            runBlocking { WorkspaceFiles.newProject(root, "other") { WorkspaceFiles.unzip(archive("project/.git/config"), it) } }
        }
        assertArrayEquals(arrayOf("demo"), root.list())
    }

    @Test fun publicCopyDropsMetadataAndNeverFollowsSymlinks() {
        val root = temp.newFolder()
        val extra = temp.newFile().apply { writeText("private") }
        listOf("README.md", ".env", ".git", "opencode.jsonc", "private.pem", "node_modules").forEach {
            File(root, it).writeText("data")
        }
        Files.createSymbolicLink(File(root, "readme-alias.md").toPath(), extra.toPath())
        assertEquals(listOf("README.md"), root.listFiles()!!.filter(WorkspaceFiles::exportable).map { it.name })
    }

    private fun archive(vararg names: String): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            names.forEach { zip.putNextEntry(ZipEntry(it)); zip.write("data".toByteArray()); zip.closeEntry() }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }
}
