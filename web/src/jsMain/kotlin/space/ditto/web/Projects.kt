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
        MainScope().launch {
            try {
                val d = api("GET", "/api/projects")
                list = (d.projects as Array<dynamic>).map { p ->
                    val id = ((p.id as String?) ?: (p.key as String?) ?: "").lowercase()
                    ProjectInfo(id, (p.name as String?)?.ifBlank { null } ?: id, p.hidden == true || p.test == true, p.shared == true,
                        (p.icon as String?) ?: "", ((p.icon_image as String?) ?: "").takeIf { it.startsWith("data:image/") } ?: "")
                }.filter { it.id.isNotEmpty() }
                list.firstOrNull { it.id == Config.project }?.let { Config.projectName = it.name }
            } catch (_: Throwable) { list = listOf(ProjectInfo(Config.project, Config.projectName)) }
        }
    }

    fun byId(id: String): ProjectInfo? = list.firstOrNull { it.id == id }

    /** Switch the open project (from the URL or the switcher). */
    fun select(id: String) {
        if (id.isBlank() || id == Config.project) return
        Config.project = id
        Config.projectName = list.firstOrNull { it.id == id }?.name ?: id
        Ui.focus = -1
    }
}
