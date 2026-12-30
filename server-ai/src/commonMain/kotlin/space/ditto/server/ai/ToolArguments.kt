package space.ditto.server.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class Arg(val name: String, val about: String, val type: String = "string", val required: Boolean = false)

private fun must(name: String, about: String, type: String = "string") = Arg(name, about, type, required = true)
private fun may(name: String, about: String, type: String = "string") = Arg(name, about, type)

private val PROJECT = must("project", "Project id.")
private val ITEM = listOf(must("id", "Task id, such as CAD-12."), may("project", "Project id. Only needed when the task id is not unique."))
private val BASE_SHA = may("base_sha", "The sha you last read. The change is refused when someone else changed it since.")
private val SPACE = must("space", "Wiki space, which is a project id. wiki_spaces lists them.")
private val PATH = must("path", "Page path in the space.")

private const val STATES = "inbox, backlog, ready, in_progress, review, blocked, done, dropped or wontfix."
private const val LIST = "array"

/** What each tool accepts, for robots: a tool that does not say so makes them guess. */
private val TOOL_ARGUMENTS: Map<String, List<Arg>> = mapOf(
    "wake_relay" to listOf(must("wake_id", "The wake that was passed on."), may("session", "Where it was passed on to.")),
    "wake_error" to listOf(must("error", "What went wrong."), may("wake_id", "The wake it is about.")),
    "agent_status" to listOf(
        may("status", "Your new status. Only a label: to stop wakes, call pause. Leave status, task and note out to only read statuses."),
        may("task", "The task you are working on."),
        may("note", "A short note, up to 140 characters."),
        may("project", "Only show this project."),
    ),
    "lawbook_set" to listOf(must("body_md", "Full markdown content of the workspace lawbook.")),
    "pause" to listOf(
        may("reason", "Why, up to 140 characters. People see it on the website."),
        may("target", "Another coordinator id to pause. Omit to pause yourself. Requires ROBOTS_MANAGE permission."),
    ),
    "unpause" to listOf(
        may("owner_asked", "Required (true) when unpausing yourself: true only if your owner asked you, in their own words, to unpause.", "boolean"),
        may("target", "Another coordinator id to unpause. Omit to unpause yourself. Requires ROBOTS_MANAGE permission."),
    ),
    "robot_remove" to listOf(
        must("robot", "The robot to take off."),
        must("channel", "Channel id."),
        may("deregister", "Required (true) when the robot is registered for this project itself: it is deregistered, and nothing wakes it any more.", "boolean"),
    ),
    "channel_set_robots" to listOf(
        must("channel", "Channel id."),
        must("robots", "All robots that own it. Empty: the robots of the channel's project and those that joined.", LIST),
    ),
    "project_set_icon" to listOf(
        PROJECT,
        may("icon", "An emoji or an https image URL."),
        may("image_base64", "A png, jpeg, webp or gif image of up to 32 KB."),
        may("clear", "Remove the icon.", "boolean"),
    ),
    "chat_read" to listOf(
        must("channel", "Channel id."),
        may("unread_only", "Only messages you have not read.", "boolean"),
        may("seq", "Read this one message.", "integer"),
        may("context", "With seq: how many messages around it to include.", "integer"),
        may("since", "Only messages after this number.", "integer"),
        may("before", "Only messages before this number.", "integer"),
        may("limit", "Most messages to return.", "integer"),
        may("mark_read", "Mark what is returned as read. True unless given.", "boolean"),
    ),
    "chat_search" to listOf(must("q", "Text to find."), may("limit", "1 to 15, 8 unless given.", "integer")),
    "reaction_add" to reaction(),
    "reaction_remove" to reaction(),
    "announcement_ack" to listOf(must("id", "Announcement id.")),
    "task_list" to listOf(
        may("project", "Project id. All your projects when left out."),
        may("q", "Text to find. roadmap:<slug> gives an entry's items, roadmap:none those without one."),
        may("state", STATES),
        may("kind", "Such as task, bug, feature or project. tag_schema lists them."),
        may("assignee", "Person or coordinator id."),
        may("tag", "Only items with this tag (includes linked project tags for project items)."),
        may("limit", "1 to 100, 25 unless given.", "integer"),
    ),
    "task_count_unapproved" to listOf(may("project", "Project id. All your projects when left out. Only the number of tasks waiting for approval is given.")),
    "task_get" to ITEM,
    "task_assign" to ITEM + listOf(
        may("assignees", "Replaces everyone assigned.", LIST),
        may("assign_add", "Ids to add.", LIST),
        may("assign_remove", "Ids to remove.", LIST),
        BASE_SHA,
    ),
    "task_comment" to ITEM + must("text_md", "The comment, in Markdown."),
    "task_set_state" to ITEM + listOf(must("state", STATES), BASE_SHA),
    "task_set_body" to ITEM + listOf(must("body_md", "The whole new description, in Markdown."), BASE_SHA),
    "task_set_fields" to ITEM + listOf(
        may("title", "New title."),
        may("priority", "P0 to P4."),
        may("kind", "Such as task, bug, feature or project. tag_schema lists them."),
        may("linked_project", "Target project id when kind is 'project'."),
        may("tags", "Replaces all tags.", LIST),
        may("tags_add", "Tags to add.", LIST),
        may("tags_remove", "Tags to remove.", LIST),
        may("enum_tags", "Tag names and their values. tag_schema lists them.", "object"),
        may("roadmap", "Roadmap slug."),
        may("deadline", "YYYY-MM-DD."),
        BASE_SHA,
    ),
    "link_add" to ITEM + listOf(
        may("type", "url unless given. wiki, depends_on and blocks take link_id instead of url."),
        may("url", "Address to link to."),
        may("link_id", "Task id or wiki page to link to."),
        may("label", "Text to show."),
        may("status", "Status to show."),
    ),
    "link_remove" to ITEM + listOf(
        may("url", "Address of the link to remove. Give url or index."),
        may("index", "Position of the link, from 0.", "integer"),
    ),
    "claim_acquire" to ITEM + ttl(),
    "claim_renew" to ITEM + ttl(),
    "claim_release" to ITEM,
    "roadmap_list" to listOf(
        PROJECT,
        may("state", "Only entries in this state."),
        may("items", "Include each entry's tasks.", "boolean"),
    ),
    "roadmap_get" to listOf(PROJECT, must("slug", "Roadmap slug.")),
    "roadmap_set_state" to listOf(
        PROJECT,
        must("slug", "Roadmap slug."),
        must("state", "New state."),
        may("note", "Why it changed."),
        BASE_SHA,
    ),
    "wiki_list" to listOf(SPACE, may("prefix", "Only paths that start with this."), may("kind", "Only this kind."), may("tag", "Only this tag.")),
    "wiki_get" to listOf(SPACE, PATH, may("version", "An older version: a sha from wiki_history. To go back to it, save its text with wiki_set.")),
    "wiki_set" to listOf(
        SPACE,
        PATH,
        may("body_md", "The whole page, in Markdown. Unchanged when left out."),
        may("title", "Page title."),
        may("kind", "Page kind."),
        may("status", "Page status."),
        may("tags", "Replaces all tags.", LIST),
        BASE_SHA,
    ),
    "wiki_move" to listOf(SPACE, must("from", "Current path."), must("to", "New path."), BASE_SHA),
    "wiki_delete" to listOf(SPACE, PATH, BASE_SHA),
    "wiki_history" to listOf(SPACE, PATH),
    "wiki_search" to listOf(
        must("q", "Text to find."),
        may("space", "Only search this wiki space."),
        may("limit", "1 to 50, 20 unless given.", "integer"),
    ),
    "image_get" to listOf(must("id", "Image id.")),
    "image_upload" to listOf(must("data_base64", "The image."), may("filename", "File name.")),
    "image_upload_url" to listOf(must("url", "Public https address of an image of up to 10 MB."), may("filename", "File name.")),
)

private fun reaction() = listOf(
    must("channel", "Channel id."),
    must("seq", "Message number.", "integer"),
    must("emoji", "The emoji."),
)

private fun ttl() = may("ttl_minutes", "How long the claim lasts.", "integer")

/** The input schema of a tool that is described in [TOOL_ARGUMENTS]; an empty one for tools that take nothing. */
internal fun toolArguments(tool: String): JsonObject = buildJsonObject {
    val args = TOOL_ARGUMENTS[tool].orEmpty()
    put("type", "object")
    if (args.isEmpty()) return@buildJsonObject
    put(
        "properties",
        buildJsonObject {
            for (arg in args) {
                put(
                    arg.name,
                    buildJsonObject {
                        put("type", arg.type)
                        put("description", arg.about)
                        if (arg.type == LIST) put("items", buildJsonObject { put("type", "string") })
                    },
                )
            }
        },
    )
    val required = args.filter { it.required }
    if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it.name)) } })
}
