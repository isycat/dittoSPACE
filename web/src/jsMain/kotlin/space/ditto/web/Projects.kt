package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** One project from GET /api/projects (config/projects.yaml). */
data class ProjectInfo(
    val id: String, val name: String, val hidden: Boolean = false, val shared: Boolean = false,
    /** Set by the project's coordinator (project_set_icon): an emoji, or an image as a data: URL. */
    val icon: String = "", val iconImage: String = "",
    val private: Boolean = false,
    val key: String = "",
    val status: String = "active",
    val customFields: Map<String, String> = emptyMap(),
)

val PROJECT_STATUS_PRESETS: List<Pair<String, String>> = listOf(
    "planning" to "Planning",
    "active" to "Active",
    "paused" to "Paused",
    "done" to "Done",
    "archived" to "Archived",
    "cancelled" to "Cancelled",
)

fun projectStatusLabel(raw: String): String {
    val clean = raw.trim()
    if (clean.isEmpty()) return "Active"
    PROJECT_STATUS_PRESETS.firstOrNull { it.first.equals(clean, ignoreCase = true) }?.let { return it.second }
    return clean
}

fun projectStatusTone(raw: String): String = when (raw.trim().lowercase()) {
    "planning", "idea" -> "ter"
    "active", "" -> "ok"
    "paused", "dormant", "shelved", "parked" -> "warn"
    "done" -> "pri"
    "archived", "retired" -> "line"
    "cancelled", "canceled" -> "err"
    else -> ""
}

/** The project list for the switcher. Loaded once; the open project lives in [Config.project]. */
object Projects {
    var list: List<ProjectInfo> by mutableStateOf(emptyList())
        private set

    /** The server has answered, so an empty [list] means that there are no projects. */
    var loaded: Boolean by mutableStateOf(false)
        private set
    private var started = false

    fun start() {
        if (started) return
        started = true
        if (Config.demo && !Config.demoApi) { list = listOf(ProjectInfo(Config.project, Config.projectName)); return }
        MainScope().launch { reload() }
    }

    suspend fun reload() {
        if (Config.demo && !Config.demoApi) return
        try {
            val d = api("GET", "/api/projects")
            list = (d.projects as Array<dynamic>).map { p ->
                val id = ((p.id as String?) ?: (p.key as String?) ?: "").lowercase()
                val rawImg = (p.icon_image as String?) ?: ""
                val safeImg = Sanitize.safeImageUrl(rawImg)
                val img = when {
                    safeImg == null -> ""
                    safeImg.startsWith("/api/") -> withBasePath(safeImg)
                    else -> safeImg
                }
                val rawCf = p.custom_fields
                val customFields = if (rawCf != null && rawCf != undefined) {
                    (js("Object").keys(rawCf) as Array<String>)
                        .associateWith { k -> (rawCf[k] as? String).orEmpty() }
                        .filterValues { it.isNotBlank() }
                } else {
                    emptyMap()
                }
                ProjectInfo(
                    id = id,
                    name = (p.name as String?)?.ifBlank { null } ?: id,
                    hidden = p.hidden == true || p.test == true,
                    shared = p.shared == true,
                    icon = (p.icon as String?) ?: "",
                    iconImage = img,
                    private = p.private == true,
                    key = ((p.key as String?)?.trim()?.uppercase()).orEmpty(),
                    status = ((p.status as String?)?.trim()).orEmpty().ifBlank { "active" },
                    customFields = customFields,
                )
            }.filter { it.id.isNotEmpty() }
            val current = list.firstOrNull { it.id == Config.project }
            if (current != null) Config.projectName = current.name
            else open(list.firstOrNull { !it.hidden })
            loaded = true
        } catch (_: Throwable) {
            if (list.isEmpty() && Config.project.isNotEmpty()) list = listOf(ProjectInfo(Config.project, Config.projectName))
        }
    }

    fun byId(id: String): ProjectInfo? = list.firstOrNull { it.id == id }

    fun keyOf(id: String): String =
        byId(id)?.key?.takeIf { it.isNotBlank() }
            ?: id.filter { it.isLetterOrDigit() }.take(4).uppercase().ifEmpty { "PRJ" }

    /** Switch the open project (from the URL or the switcher). */
    fun select(id: String) {
        val norm = id.trim().lowercase()
        if (norm.isBlank() || norm == Config.project) return
        open(list.firstOrNull { it.id == norm } ?: ProjectInfo(norm, id))
    }

    private fun open(project: ProjectInfo?) {
        Config.project = project?.id.orEmpty()
        Config.projectName = project?.name.orEmpty()
        kotlinx.browser.localStorage.setItem("ds-project", Config.project)
        Ui.focus = -1
    }
}

/** POST /api/projects (owner): adds a project to config/projects.yaml and ensures its #project channel. */
fun newProjectDialog(title: String = "New project", onCreated: () -> Unit = {}) = Dlg.form(title, listOf(
    Dlg.Field("name", "Name", placeholder = "e.g. Example CAD", hint = "Its slug becomes the project id and #channel name."),
    Dlg.Field("key", "Item prefix (optional)", placeholder = "e.g. CAD", hint = "Uppercase letters/digits (auto-picked from the name if blank).", required = false, mono = true),
    Dlg.Field("repos", "GitHub repos (optional)", placeholder = "owner/repo, owner/repo2", hint = "Comma-separated repositories for code permalinks and GitHub events.", required = false, mono = true),
), "Create project", okIcon = "add") { v ->
    val repos = v["repos"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray()
    val res = api("POST", "/api/projects", kotlin.js.json(
        "name" to v["name"].orEmpty().trim(),
        "key" to v["key"].orEmpty().trim(),
        "repos" to repos,
    ))
    Projects.reload()
    onCreated()
    Ui.toast("Created project ${(res.project?.name as? String) ?: v["name"]}")
}

/** Opens a menu to set a project's status (presets or custom text value) via PATCH /api/projects/{id}. */
fun openProjectStatusMenu(
    event: org.w3c.dom.events.Event,
    project: ProjectInfo,
    onSaved: () -> Unit = {},
) {
    fun saveStatus(newStatus: String) {
        MainScope().launch {
            try {
                api("PATCH", "/api/projects/${project.id}", kotlin.js.json("status" to newStatus))
                Projects.reload()
                onSaved()
                Ui.toast("${project.name} status set to ${projectStatusLabel(newStatus)}")
            } catch (e: Throwable) {
                Ui.toast("Could not update status: ${e.message}")
            }
        }
    }
    val items = PROJECT_STATUS_PRESETS.map { (code, label) ->
        space.ditto.web.ui.MenuItem(
            icon = when (code) {
                "active" -> "play_arrow"
                "paused" -> "pause"
                "done" -> "check_circle"
                "cancelled" -> "cancel"
                "planning" -> "flag"
                else -> "inbox"
            },
            label = label,
            checked = project.status.equals(code, ignoreCase = true),
        ) { saveStatus(code) }
    } + space.ditto.web.ui.MenuItem("edit", "Custom status…") {
        Dlg.form(
            title = "Custom status · ${project.name}",
            fields = listOf(
                Dlg.Field(
                    key = "status",
                    label = "Status",
                    value = project.status,
                    placeholder = "e.g. Idea, Parked, Retired, Shelved",
                    hint = "Stored directly in config/projects.yaml so custom values work natively.",
                ),
            ),
            ok = "Save status",
            okIcon = "check",
        ) { vals ->
            val st = vals["status"].orEmpty().trim()
            if (st.isEmpty()) error("Status is required")
            api("PATCH", "/api/projects/${project.id}", kotlin.js.json("status" to st))
            Projects.reload()
            onSaved()
            Ui.toast("${project.name} status set to ${projectStatusLabel(st)}")
        }
    }
    space.ditto.web.ui.openMenu(event, items)
}

/** Edit per-project custom properties (plain text, URLs, or `[label](url)` links) stored in config/projects.yaml. */
fun editProjectCustomFieldsDialog(project: ProjectInfo, onSaved: () -> Unit = {}) {
    val existingText = project.customFields.entries.joinToString("\n") { (k, v) -> "$k: $v" }
    Dlg.form(
        title = "Project properties · ${project.name}",
        fields = listOf(
            Dlg.Field(
                key = "fields",
                label = "Property: Value (one per line)",
                value = existingText,
                placeholder = "Azure DevOps: [Board](https://dev.azure.com/org/project/_boards)\nOwner note: Q1 focus",
                hint = "Supports plain text, URLs, and [label](https://...) links. Properties can be toggled as columns on Overview. Clear all lines to remove.",
                required = false,
                multiline = true,
                mono = true,
            ),
        ),
        ok = "Save properties",
        okIcon = "check",
    ) { vals ->
        val raw = vals["fields"].orEmpty()
        val obj = js("({})")
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf(':')
            if (idx <= 0) error("Each line must be 'Property: Value' (invalid: $trimmed)")
            val k = trimmed.substring(0, idx).trim()
            val v = trimmed.substring(idx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) obj[k] = v
        }
        api("PATCH", "/api/projects/${project.id}", kotlin.js.json("custom_fields" to obj))
        Projects.reload()
        onSaved()
        Ui.toast("Updated properties for ${project.name}")
    }
}

/** Pick a project and edit its custom properties (launched from the Overview Columns menu). */
fun manageCustomColumnsDialog(onSaved: () -> Unit = {}) {
    val visible = Projects.list.filter { !it.hidden }
    if (visible.isEmpty()) {
        Ui.toast("No projects yet")
        return
    }
    if (visible.size == 1) {
        editProjectCustomFieldsDialog(visible.first(), onSaved)
        return
    }
    Dlg.form(
        title = "Project properties",
        fields = listOf(
            Dlg.Field(
                key = "project",
                label = "Project",
                value = visible.first().id,
                options = visible.map { it.id to it.name },
                hint = "Choose a project to add or edit custom properties (e.g. [Azure DevOps](https://...)).",
            ),
        ),
        ok = "Edit properties",
        okIcon = "edit",
    ) { vals ->
        val picked = visible.firstOrNull { it.id == vals["project"] } ?: visible.first()
        editProjectCustomFieldsDialog(picked, onSaved)
    }
}
