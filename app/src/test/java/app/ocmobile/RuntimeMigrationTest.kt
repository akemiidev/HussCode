package app.ocmobile

import app.ocmobile.runtime.RuntimeMigration
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeMigrationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `migration preserves SQLite files and project links but never imports the old runtime`() {
        val previous = temp.newFolder("previous")
        val next = temp.newFolder("next")
        val workspace = temp.newFolder("workspace")
        val db = File(previous, "root/.local/share/opencode/opencode.db-wal").apply {
            parentFile.mkdirs(); writeText("sessions")
        }
        val oldBinary = File(previous, "usr/local/bin/opencode").apply { parentFile.mkdirs(); writeText("v1") }
        val projectFile = File(previous, "root/work/project/.git/config").apply { parentFile.mkdirs(); writeText("git") }
        Files.createSymbolicLink(File(projectFile.parentFile.parentFile, "link").toPath(), oldBinary.toPath())
        RuntimeMigration.copyUserData(previous, next, workspace)
        assertEquals("sessions", File(next, db.relativeTo(previous).path).readText())
        assertEquals("git", File(workspace, "project/.git/config").readText())
        assertTrue(Files.isSymbolicLink(File(workspace, "project/link").toPath()))
        assertFalse(File(next, oldBinary.relativeTo(previous).path).exists())
        assertTrue(oldBinary.isFile)
    }

    @Test fun `the active private workspace is not overwritten by a previous tree`() {
        val previous = temp.newFolder("previous")
        val next = temp.newFolder("next")
        val workspace = temp.newFolder("workspace")
        File(previous, "root/work/project.txt").apply { parentFile.mkdirs(); writeText("archived") }
        File(workspace, "project.txt").writeText("current")
        RuntimeMigration.copyUserData(previous, next, workspace)
        assertEquals("current", File(workspace, "project.txt").readText())
        assertEquals("archived", File(previous, "root/work/project.txt").readText())
    }
}
