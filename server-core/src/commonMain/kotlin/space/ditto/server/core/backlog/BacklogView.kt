package space.ditto.server.core.backlog

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.chat.ChatService

/**
 * The backlog as one person or robot may see it. Strangers can send in reports, so without
 * [Permission.ITEMS_READ_UNAPPROVED] an unapproved item does not exist here: it is in no list or total, and
 * reading or changing it fails as for an unknown id. Whoever sent it in still sees it.
 */
class BacklogView internal constructor(
    private val service: BacklogService,
    private val accessControl: AccessControl,
    private val actorId: String,
    private val actorRole: String,
) {
    private suspend fun canSee(item: ItemRecord): Boolean =
        item.approved || isOwn(item) || accessControl.can(actorId, actorRole, Permission.ITEMS_READ_UNAPPROVED, project = item.project)

    /** People follow what they sent in. Never robots: somebody from outside may have a robot's name. */
    private fun isOwn(item: ItemRecord): Boolean =
        actorRole != ChatService.ROBOT_ROLE && actorId.isNotBlank() && item.createdBy == actorId

    suspend fun listItemsWithTotal(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
        tag: String? = null,
    ): Pair<List<ItemRecord>, Int> {
        val readable = service.unapprovedItems(project).filter { canSee(it) }.map { it.id }.toSet()
        return service.listItemsWithTotal(project, q, state, kind, assignee, limit, tag) { it.approved || it.id in readable }
    }

    suspend fun listItems(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
        tag: String? = null,
    ): List<ItemRecord> = listItemsWithTotal(project, q, state, kind, assignee, limit, tag).first

    /** Open unapproved items of [project] that this actor may read. The live board leaves them out. */
    suspend fun listUnapproved(project: String): List<ItemRecord> {
        val ids = service.unapprovedItems(project).filter { it.state !in CLOSED && canSee(it) }.map { it.id }.toSet()
        return service.listItemsWithTotal(project, limit = 5000) { !it.approved && it.id in ids }.first
    }

    suspend fun getItem(project: String, id: String): ItemRecord =
        service.getItem(project, id).takeIf { canSee(it) }
            ?: throw BacklogException("not_found", "item $project/$id not found")

    suspend fun findItemById(id: String): ItemRecord? = service.findItemById(id)?.takeIf { canSee(it) }

    /** Whether the item exists but not for this actor. */
    suspend fun hides(project: String, id: String): Boolean = try {
        !canSee(service.getItem(project, id))
    } catch (e: BacklogException) {
        if (e.code != "not_found") throw e
        false
    }

    /** Whether the picture belongs to an item this actor may not see. */
    suspend fun hidesImage(imageId: String): Boolean {
        // `2026/name.png` and `2026-name.png` are the same picture.
        val name = imageId.substringAfterLast('/').replace(YEAR_PREFIX, "")
        return service.unapprovedItems().filterNot { canSee(it) }.chunked(8).any { batch ->
            val items = coroutineScope { batch.map { async { service.findItemById(it.id) ?: it } }.awaitAll() }
            items.any { item ->
                item.bodyMd.contains(name, ignoreCase = true) || item.comments.any { it.textMd.contains(name, ignoreCase = true) }
            }
        }
    }

    /** How many items wait for approval in each of [projects] where the actor may know that. */
    suspend fun countUnapproved(projects: List<String>): Map<String, Int> {
        val waiting = service.unapprovedItems().filter { it.state !in CLOSED }.groupingBy { it.project }.eachCount()
        return projects.filter { accessControl.can(actorId, actorRole, Permission.ITEMS_COUNT_UNAPPROVED, project = it) }
            .associateWith { waiting[it] ?: 0 }
    }

    suspend fun updateItem(
        project: String,
        id: String,
        baseSha: String? = null,
        title: String? = null,
        state: String? = null,
        kind: String? = null,
        priority: String? = null,
        assignees: List<String>? = null,
        assignAdd: List<String>? = null,
        assignRemove: List<String>? = null,
        tags: List<String>? = null,
        tagsAdd: List<String>? = null,
        tagsRemove: List<String>? = null,
        enumTags: Map<String, String>? = null,
        roadmap: String? = null,
        deadline: String? = null,
        bodyMd: String? = null,
        rankBefore: String? = null,
        rankAfter: String? = null,
        linkedProject: String? = null,
    ): ItemRecord {
        getItem(project, id)
        return service.updateItem(
            project = project,
            id = id,
            actorId = actorId,
            baseSha = baseSha,
            title = title,
            state = state,
            kind = kind,
            priority = priority,
            assignees = assignees,
            assignAdd = assignAdd,
            assignRemove = assignRemove,
            tags = tags,
            tagsAdd = tagsAdd,
            tagsRemove = tagsRemove,
            enumTags = enumTags,
            roadmap = roadmap,
            deadline = deadline,
            bodyMd = bodyMd,
            actorRole = actorRole,
            rankBefore = rankBefore,
            rankAfter = rankAfter,
            linkedProject = linkedProject,
        )
    }

    suspend fun addComment(project: String, id: String, textMd: String): ItemRecord {
        getItem(project, id)
        return service.addComment(project, id, actorId, textMd, actorRole)
    }

    suspend fun addLink(project: String, id: String, link: ItemLink): ItemRecord {
        getItem(project, id)
        return service.addLink(project, id, link)
    }

    suspend fun removeLink(project: String, id: String, url: String): ItemRecord {
        getItem(project, id)
        return service.removeLink(project, id, url)
    }

    suspend fun toggleReaction(project: String, id: String, part: String, emoji: String, on: Boolean): ItemRecord {
        getItem(project, id)
        return service.toggleReaction(project, id, actorId, part, emoji, on)
    }

    suspend fun deleteItem(project: String, id: String): ItemRecord {
        getItem(project, id)
        return service.deleteItem(project, id, actorId, actorRole)
    }

    suspend fun migrateItemId(project: String, id: String, roadmap: String?, explicitPrefix: String?): Pair<String, ItemRecord> {
        getItem(project, id)
        return service.migrateItemId(project, id, roadmap, explicitPrefix, actorId, actorRole)
    }

    private companion object {
        val YEAR_PREFIX = Regex("""^\d{4}-""")
        val CLOSED = setOf("done", "dropped", "wontfix")
    }
}
