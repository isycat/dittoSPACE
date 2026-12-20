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
)

/** The project list for the switcher. Loaded once; the open project lives in [Config.project]. */
object Projects {
    var list: List<ProjectInfo> by mutableStateOf(emptyList())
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
                ProjectInfo(
                    id = id,
                    name = (p.name as String?)?.ifBlank { null } ?: id,
                    hidden = p.hidden == true || p.test == true,
                    shared = p.shared == true,
                    icon = (p.icon as String?) ?: "",
                    iconImage = img,
                    private = p.private == true,
                    key = ((p.key as String?)?.trim()?.uppercase()).orEmpty(),
                )
            }.filter { it.id.isNotEmpty() }
            list.firstOrNull { it.id == Config.project }?.let { Config.projectName = it.name }
        } catch (_: Throwable) {
            if (list.isEmpty()) list = listOf(ProjectInfo(Config.project, Config.projectName))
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
        Config.project = norm
        Config.projectName = list.firstOrNull { it.id == norm }?.name ?: id
        Ui.focus = -1
    }
}

/** POST /api/projects (owner): adds a project to config/projects.yaml and ensures its #project channel. */
fun newProjectDialog(onCreated: () -> Unit = {}) = Dlg.form("New project", listOf(
    Dlg.Field("name", "Name", placeholder = "e.g. exampleCAD", hint = "Its slug becomes the project id and #channel name."),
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
