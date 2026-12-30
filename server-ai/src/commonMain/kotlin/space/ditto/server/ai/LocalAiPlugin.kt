package space.ditto.server.ai

import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.local.LocalDocumentStore

/**
 * The AI module for a local vault server. It keeps its data in `<vaultDir>/ai`, which is left as it is while the
 * module is off. [origin] is the server's own address, such as `http://127.0.0.1:18470`.
 */
fun createLocalAiPlugin(
    runtime: CoreRuntime,
    vaultDir: String,
    origin: String,
    aiManagementEnabled: Boolean = true,
    mcpEnabled: Boolean = true,
): AiServerPlugin {
    val aiDir = "${vaultDir.trimEnd('/', '\\')}/ai"
    return AiServerPlugin(
        verifier = runtime.verifier,
        chat = runtime.chat,
        chatExtensions = runtime.chatExtensions,
        backlog = runtime.backlog,
        roadmap = runtime.roadmap,
        wiki = runtime.wiki,
        imageStore = runtime.imageStore,
        overview = runtime.overviewRoutes,
        publicOrigin = origin,
        selfOrigin = origin,
        firestore = LocalDocumentStore(aiDir),
        http = runtime.http,
        accessControl = runtime.accessControl,
        subscriptions = runtime.subscriptions,
        lawbook = LawbookService(accessControl = runtime.accessControl, localFile = "$aiDir/lawbook.md"),
        aiManagementEnabled = aiManagementEnabled,
        mcpEnabled = mcpEnabled,
    )
}
