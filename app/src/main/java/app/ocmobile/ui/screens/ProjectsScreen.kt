package app.ocmobile.ui.screens

import app.ocmobile.ui.theme.screenBackdrop
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.Workspace
import app.ocmobile.data.WorkspaceFiles
import app.ocmobile.runtime.RuntimePaths
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.ChoiceRow
import app.ocmobile.ui.components.EmptyState
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcDialog
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.Pill
import app.ocmobile.ui.components.SettingsGroup
import app.ocmobile.ui.components.SettingsRow
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

const val WORK_ROOT = RuntimePaths.WORKSPACE

/** Private workspace projects plus the original paths of existing sessions. */
fun knownProjects(): List<Pair<String, Int>> {
    val counts = Graph.chats.sessions.value.groupingBy { it.directory }.eachCount()
    // A remote device has no phone directories: take only what's known from sessions.
    if (Graph.devices.isRemote) return (counts.keys + listOf(Graph.prefs.currentDir)).filter { it.isNotBlank() }.distinct().map { it to (counts[it] ?: 0) }
    val onDisk = Graph.paths.workspace.listFiles { f ->
        java.nio.file.Files.isDirectory(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && !f.name.startsWith(".")
    }?.map { "$WORK_ROOT/${it.name}" }?.sorted().orEmpty()
    return (listOf(WORK_ROOT) + onDisk + counts.keys).distinct().map { it to (counts[it] ?: 0) }
}

@Composable
fun ProjectsScreen(nav: Nav, onMenu: () -> Unit) {
    val c = Oc.c
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessions by Graph.chats.sessions.collectAsState()
    var newProject by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    var tree by remember { mutableStateOf(Workspace.linked(ctx)) }
    var zip by remember { mutableStateOf<Uri?>(null) }
    var clone by remember { mutableStateOf(false) }
    var export by remember { mutableStateOf<File?>(null) }
    var projectName by remember { mutableStateOf("") }
    var gitUrl by remember { mutableStateOf("") }
    fun run(label: String, operation: suspend () -> String) {
        if (busy) return
        busy = true
        status = label
        scope.launch {
            try { status = operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "WorkSpace operation failed." }
            finally { busy = false; revision++ }
        }
    }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) run("Linking WorkSpace…") { Workspace.link(ctx, uri); tree = uri; "WorkSpace linked." }
    }
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { projectName = ""; zip = uri }
    }
    val projects = remember(sessions, newProject, revision) { knownProjects() }
    Box(Modifier.fillMaxSize().screenBackdrop("ProjectsScreen1")) {
        Column(Modifier.fillMaxSize()) {
            TopBar("Projects", left = { app.ocmobile.ui.components.MenuBtn(onMenu) })
            if (projects.isEmpty()) EmptyState(Ic.Folder, "No projects yet", "Projects you create show up here.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 120.dp)) {
                item {
                    SettingsGroup {
                        projects.forEach { (dir, n) ->
                            SettingsRow(
                                title = dir.removePrefix("/root/").ifBlank { "/" }, subtitle = "$n session${if (n == 1) "" else "s"}", icon = Ic.Folder,
                                trailing = { if (Graph.prefs.currentDir == dir) Txt("Active", size = 14.sp, color = c.link) },
                                onClick = { Graph.prefs.currentDir = dir; nav.root(app.ocmobile.ui.Route.Home) },
                            )
                        }
                    }
                }
                if (!Graph.devices.isRemote) item {
                    SettingsGroup {
                        SettingsRow("Link Download/WorkSpace", subtitle = if (tree != null) "Linked" else "Create WorkSpace inside Downloads, then select it", icon = Ic.Folder,
                            onClick = { if (!busy) treePicker.launch(Workspace.downloads) })
                        tree?.let { linked ->
                            SettingsRow("Import WorkSpace folders", subtitle = "Copies new folders to private storage; existing projects are skipped", icon = Ic.Download,
                                onClick = { run("Importing folders…") { Workspace.importFolders(ctx, linked) } })
                            SettingsRow("Copy active project to WorkSpace", subtitle = "Creates a separate public copy; does not overwrite", icon = Ic.Folder,
                                onClick = { if (!busy) { export = Workspace.selectedProject(); if (export == null) status = "Choose a project inside /workspace first." } })
                        }
                        SettingsRow("Import ZIP", subtitle = "Extracts into a new private project", icon = Ic.Download,
                            onClick = { if (!busy) zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) })
                        SettingsRow("Clone Git repository", subtitle = "HTTPS, into a new private project", icon = Ic.Plus,
                            onClick = { if (!busy) { projectName = ""; gitUrl = ""; clone = true } })
                    }
                    if (status.isNotBlank()) Txt(status, Modifier.padding(16.dp), size = 14.sp, color = c.textDim)
                }
            }
        }
        if (!Graph.devices.isRemote) Box(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(16.dp)) {
            Pill("New project", { if (!busy) newProject = true }, icon = Ic.Plus)
        }
    }
    if (newProject) NewProjectDialog { newProject = false }
    zip?.let { uri ->
        OcDialog("Import ZIP", { zip = null }, "Import", {
            val name = projectName.trim()
            if (!WorkspaceFiles.validName(name)) { status = "Enter a valid project name."; return@OcDialog }
            zip = null
            run("Importing ZIP…") { Workspace.importZip(ctx, uri, name); Graph.prefs.currentDir = "$WORK_ROOT/$name"; "Imported $name." }
        }) { OcTextField(projectName, { projectName = it }, placeholder = "Project name") }
    }
    if (clone) OcDialog("Clone Git repository", { clone = false }, "Clone", {
        val name = projectName.trim()
        val url = gitUrl.trim()
        if (!WorkspaceFiles.validName(name)) { status = "Enter a valid project name."; return@OcDialog }
        clone = false
        run("Cloning repository…") { Workspace.clone(url, name); Graph.prefs.currentDir = "$WORK_ROOT/$name"; "Cloned $name." }
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OcTextField(gitUrl, { gitUrl = it }, placeholder = "HTTPS Git URL")
            OcTextField(projectName, { projectName = it }, placeholder = "Project name")
        }
    }
    export?.let { project ->
        OcDialog("Copy to public WorkSpace?", { export = null }, "Copy", {
            export = null
            tree?.let { linked -> run("Copying project…") { Workspace.exportProject(ctx, linked, project) } }
        }) { Txt("The copy can be read outside HussCode. Hidden files, common credential files, Git history and symlinks are skipped. Review your source files for other secrets before copying.", size = 15.sp, color = c.textDim) }
    }
}

@Composable
fun NewProjectDialog(onDone: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    OcDialog("New project", onDone, "Create", {
        val trimmed = name.trim()
        if (!WorkspaceFiles.validName(trimmed)) { error = "Use letters, digits, space, - _ ."; return@OcDialog }
        val root = Graph.paths.workspace
        if ((!root.isDirectory && !root.mkdirs()) || !File(root, trimmed).mkdir()) {
            error = "The project already exists or could not be created."; return@OcDialog
        }
        val dir = "$WORK_ROOT/$trimmed"
        Graph.prefs.currentDir = dir
        onDone()
    }) {
        Column {
            OcTextField(name, { name = it; error = null }, placeholder = "Folder name")
            error?.let { Txt(it, size = 14.sp, color = Oc.c.danger, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

/** Pick the working directory right from the home screen. */
@Composable
fun ProjectPicker(onDismiss: () -> Unit) {
    var create by remember { mutableStateOf(false) }
    val projects = remember(create) { knownProjects() }
    OcSheet(onDismiss, "Project", skipHalf = false) {
        LazyColumn(Modifier.padding(bottom = 24.dp)) {
            items(projects) { (dir, n) ->
                ChoiceRow(dir.removePrefix("/root/").ifBlank { "/" }, Graph.prefs.currentDir == dir, { Graph.prefs.currentDir = dir; onDismiss() }, icon = Ic.Folder, subtitle = "$n sessions")
            }
            if (!Graph.devices.isRemote) item { ChoiceRow("New project…", false, { create = true }, icon = Ic.Plus) }
        }
    }
    if (create) NewProjectDialog { create = false; onDismiss() }
}
