package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.server.routing.Routing
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.CachedMembersProvider
import space.ditto.server.core.auth.FirebaseSessionVerifier
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberStore
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.firstOwner
import space.ditto.server.core.auth.mergeMembers
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.core.ProjectDto
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.FirestoreMemberStore
import space.ditto.server.core.gcp.FirestoreProfileStore
import space.ditto.server.core.gcp.GcpTokenProvider
import space.ditto.server.core.git.DataRepoSetupRoutes
import space.ditto.server.core.git.GitHubAppTokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubEventsAppStore
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.git.GitHubWikiStore
import space.ditto.server.core.git.ResyncReport
import space.ditto.server.core.git.StoredGitHubAppTokens
import space.ditto.server.core.git.loadMembers
import space.ditto.server.core.git.parseCoreSecretsYaml
import space.ditto.server.core.images.GcsImageStore
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.subscriptions.FirestoreSubscriptionStore
import space.ditto.server.core.subscriptions.InMemorySubscriptionStore
import space.ditto.server.core.subscriptions.SubscriptionRoutes
import space.ditto.server.core.subscriptions.SubscriptionService
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService

/**
 * Self-contained core application wiring (auth, profile, chat, backlog, wiki).
 * Shared identically by :server-app-core (no AI) and :server-app (with :server-ai).
 */
class CoreRuntime(
    val config: CoreServerConfig,
    val http: HttpClient,
    val members: List<Member>,
    val verifier: SessionVerifier,
    val sessionHandler: SessionHandler?,
    val profileRoutes: ProfileRoutes,
    val chat: ChatService,
    val chatExtensions: ChatExtensions,
    val backlog: BacklogService,
    val roadmap: RoadmapService,
    val wiki: WikiService,
    val imagesRoutes: ImagesRoutes,
    val bugReportRoutes: BugReportRoutes,
    val githubSyncRoutes: GitHubSyncRoutes,
    val dataRepoSetupRoutes: DataRepoSetupRoutes? = null,
    val overviewRoutes: OverviewRoutes,
    val firestoreClient: FirestoreClient? = null,
    val gcpTokenProvider: GcpTokenProvider? = null,
    val githubClient: GitHubClient? = null,
    val accessControl: AccessControl = AccessControl(),
    val imageStore: ImageStore = InMemoryImageStore(),
    val phaseTimeRoutes: PhaseTimeRoutes = PhaseTimeRoutes(verifier, backlog, accessControl),
    val subscriptions: SubscriptionService,
    private val publicOrigin: String = "",
) {
    fun installCoreRoutes(routing: Routing) {
        sessionHandler?.install(routing)
        accessControl.install(routing, verifier)
        profileRoutes.install(routing)
        ChatRoutes(verifier, chat, chatExtensions, accessControl).install(routing)
        SubscriptionRoutes(verifier, subscriptions, publicOrigin).install(routing)
        BacklogRoutes(verifier, backlog, accessControl).install(routing)
        RoadmapRoutes(verifier, roadmap, backlog, accessControl).install(routing)
        WikiRoutes(verifier, wiki, accessControl, backlog).install(routing)
        imagesRoutes.install(routing)
        bugReportRoutes.install(routing)
        githubSyncRoutes.install(routing)
        dataRepoSetupRoutes?.install(routing)
        overviewRoutes.install(routing)
        phaseTimeRoutes.install(routing)
    }

    companion object {
        fun resolveImagesBucket(
            imagesBucketEnv: String,
            stateGcsEnv: String,
            chatIndexGcsEnv: String,
        ): String = imagesBucketEnv.trim().ifBlank {
            stateGcsEnv.trim().removePrefix("gs://").substringBefore('/').trim().ifBlank {
                chatIndexGcsEnv.trim().removePrefix("gs://").substringBefore('/').trim()
            }
        }

        fun fromEnv(defaultVersion: String): CoreRuntime {
            fun env(name: String, fallback: String = ""): String =
                getEnv(name)?.takeIf { it.isNotBlank() } ?: fallback

            val host = env("HOST", "0.0.0.0")
            val port = env("PORT", "8080").toIntOrNull() ?: 8080
            val webDir = env("DS_WEB_DIR").ifBlank { null }
            val publicUrl = env("DS_PUBLIC_URL").trimEnd('/')
            val firebaseProject = env("DS_FIREBASE_PROJECT_ID", env("DS_FIREBASE_PROJECT", env("DS_FIRESTORE_PROJECT", env("GOOGLE_CLOUD_PROJECT"))))
            val firestoreProject = env("DS_FIRESTORE_PROJECT", firebaseProject)
            val firebaseApiKey = env("DS_FIREBASE_API_KEY")
            val firebaseAuthDomain = env(
                "DS_FIREBASE_AUTH_DOMAIN",
                if (firebaseProject.isNotBlank()) "$firebaseProject.firebaseapp.com"
                else publicUrl.removePrefix("https://").removePrefix("http://").substringBefore('/'),
            )
            val firestoreDb = env("DS_FIRESTORE_DB", "(default)")
            val gcpTokenOverride = env("DS_GCP_TOKEN").ifBlank { null }
            val membersFile = env("DS_MEMBERS_FILE")
            val ownerGoogle = env("DS_OWNER_GOOGLE")
            val ownerGithubId = env("DS_OWNER_GITHUB_ID").toLongOrNull() ?: 0L

            val http = createHttpClient()
            val tokenProvider = GcpTokenProvider(http = http, staticToken = gcpTokenOverride)
            val useFirestore = firestoreProject.isNotBlank() &&
                (env("DS_FIRESTORE_PROJECT").isNotBlank() || env("DS_USE_FIRESTORE", "false").equals("true", ignoreCase = true))
            val fs = if (useFirestore) {
                FirestoreClient(
                    http = http,
                    tokenProvider = tokenProvider,
                    projectId = firestoreProject,
                    databaseId = firestoreDb,
                )
            } else {
                null
            }

            val ghRepo = env("DS_DATA_REPO")
            val ghBranch = env("DS_DATA_BRANCH", "main")
            val secretsFile = env("DS_SECRETS_FILE")
            val coreSecrets = if (secretsFile.isNotBlank()) {
                readFileBytes(secretsFile)?.decodeToString()?.let(::parseCoreSecretsYaml)
            } else {
                null
            }
            // The App that the owner connects at /github/setup, unless the deployment brings its own credentials.
            val dataAppSecret = env("DS_DATA_APP_SECRET")
            val dataAppStore = if (ghRepo.contains('/') && dataAppSecret.isNotBlank() && env("DS_GITHUB_TOKEN").isBlank() && (coreSecrets == null || coreSecrets.dataAppId == 0L)) {
                GitHubEventsAppStore(http = http, secretResource = dataAppSecret, tokenProvider = tokenProvider)
            } else {
                null
            }
            val firstOwner = firstOwner(id = env("DS_OWNER_ID"), name = env("DS_OWNER_NAME"), google = ownerGoogle)
            val ghClient = if (ghRepo.contains('/')) {
                val (owner, repo) = ghRepo.split('/', limit = 2)
                val staticGhToken = env("DS_GITHUB_TOKEN")
                when {
                    coreSecrets != null && coreSecrets.dataAppId > 0L && coreSecrets.dataAppKeyPem.isNotBlank() -> {
                        val appAuth = GitHubAppTokenProvider(
                            http = http,
                            appId = coreSecrets.dataAppId,
                            privateKeyPem = coreSecrets.dataAppKeyPem,
                            owner = owner,
                            repo = repo,
                        )
                        GitHubClient(http = http, owner = owner, repo = repo, branch = ghBranch, tokenProvider = { appAuth.accessToken() })
                    }
                    staticGhToken.isNotBlank() ->
                        GitHubClient(http = http, owner = owner, repo = repo, branch = ghBranch, tokenProvider = { staticGhToken })
                    dataAppStore != null -> {
                        val appAuth = StoredGitHubAppTokens(http = http, store = dataAppStore, owner = owner, repo = repo)
                        GitHubClient(http = http, owner = owner, repo = repo, branch = ghBranch, tokenProvider = { appAuth.accessToken() })
                    }
                    else -> null
                }
            } else {
                null
            }

            val staticMembers = if (membersFile.isNotBlank()) {
                readFileBytes(membersFile)?.decodeToString()?.let(::parseMembersYaml) ?: emptyList()
            } else {
                emptyList()
            }
            val memberStore: MemberStore = if (fs != null) FirestoreMemberStore(fs) else InMemoryMemberStore()
            val cachedMembers = CachedMembersProvider(
                loader = {
                    val base = when {
                        membersFile.isNotBlank() ->
                            readFileBytes(membersFile)?.decodeToString()?.let(::parseMembersYaml).orEmpty()
                        ghClient != null ->
                            loadMembers(ghClient, dataAppStore, firstOwner).orEmpty()
                        else -> staticMembers.ifEmpty { listOfNotNull(firstOwner) }
                    }
                    val stored = runCatching { memberStore.listMembers() }.getOrDefault(emptyList())
                    mergeMembers(base, stored)
                },
                ownerGoogle = ownerGoogle,
                ownerGithubId = ownerGithubId,
            )
            val membersProvider: suspend () -> List<Member> = { cachedMembers.getMembers() }

            val verifier: SessionVerifier = if (firebaseProject.isNotBlank()) {
                FirebaseSessionVerifier(
                    http = http,
                    projectId = firebaseProject,
                    membersProvider = membersProvider,
                )
            } else {
                SessionVerifier { null }
            }

            val sessionHandler = if (firebaseProject.isNotBlank() && firebaseApiKey.isNotBlank()) {
                SessionHandler(
                    http = http,
                    projectId = firebaseProject,
                    apiKey = firebaseApiKey,
                    membersProvider = membersProvider,
                    tokenProvider = tokenProvider,
                )
            } else {
                null
            }

            val profileStore = if (fs != null) FirestoreProfileStore(fs) else InMemoryProfileStore()
            val accessControl = AccessControl(github = ghClient, membersProvider = membersProvider)
            val roadmapService = RoadmapService(github = ghClient)
            val backlogStore = if (ghClient != null) GitHubBacklogStore(ghClient, firestore = fs, accessControl = accessControl) else InMemoryBacklogStore()
            val backlogService = BacklogService(
                backlogStore,
                accessControl = accessControl,
                roadmapSubPrefixResolver = { project, slug -> roadmapService.subPrefixFor(project, slug) },
            )
            val projectPrivateResolver: suspend (String) -> Boolean = { projId ->
                val dtoPriv = runCatching { backlogService.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true }
                    .getOrDefault(true) // not known yet: treat it as private
                accessControl.isProjectPrivate(projId, dtoPriv)
            }
            val chatStore = if (fs != null) {
                FirestoreChatStore(
                    fs,
                    projectAccessResolver = { projId ->
                        val isPriv = projectPrivateResolver(projId)
                        isPriv to if (isPriv) accessControl.allowedMembersForProject(projId) else emptyList()
                    },
                    accessControl = accessControl,
                )
            } else {
                InMemoryChatStore()
            }
            if (fs != null) {
                accessControl.addOnConfigChangedListener { cfg ->
                    val (roles, actors) = AccessControl.firestoreAccessSummary(cfg)
                    val rolesObj = kotlinx.serialization.json.buildJsonObject {
                        for ((k, flags) in roles) {
                            put(k, kotlinx.serialization.json.buildJsonObject {
                                for ((fk, fv) in flags) put(fk, kotlinx.serialization.json.JsonPrimitive(fv))
                            })
                        }
                    }
                    val actorsObj = kotlinx.serialization.json.buildJsonObject {
                        for ((k, flags) in actors) {
                            put(k, kotlinx.serialization.json.buildJsonObject {
                                for ((fk, fv) in flags) put(fk, kotlinx.serialization.json.JsonPrimitive(fv))
                            })
                        }
                    }
                    val fields = kotlinx.serialization.json.buildJsonObject {
                        put("roles", FirestoreClient.encodeValue(rolesObj))
                        put("actors", FirestoreClient.encodeValue(actorsObj))
                    }
                    fs.patchDocument("sys/access", fields)
                }
            }
            val wikiStore = if (ghClient != null) GitHubWikiStore(ghClient) else InMemoryWikiStore()
            val chatService = ChatService(
                chatStore,
                accessControl = accessControl,
                projectPrivateResolver = projectPrivateResolver,
            ).apply {
                setProjectsProvider { backlogService.listProjects().map { it.id } }
            }
            backlogService.addProjectListener { proj -> chatService.syncProjectChannel(proj.id) }
            val chatExtensions = ChatExtensions(chatService, chatStore, accessControl = accessControl).apply {
                addGroupResolver { g ->
                    when (g.lowercase()) {
                        // Robots find people through this too, so it names nobody they are kept apart from.
                        "all-people", "everyone" -> membersProvider().filter { accessControl.isTrusted(it.id, it.role) }.map { it.id }
                        else -> emptyList()
                    }
                }
            }

            val cfg = CoreServerConfig(
                host = host,
                port = port,
                version = env("DS_VERSION", defaultVersion),
                webDir = webDir,
                searchEngines = envFlag("DS_SEARCH_ENGINES"),
                clientConfig = ClientConfig(
                    projectId = firebaseProject,
                    apiKey = firebaseApiKey,
                    authDomain = firebaseAuthDomain,
                    database = firestoreDb,
                    providers = env("DS_AUTH_PROVIDERS", "google")
                        .split(Regex("[,;\\s]+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() },
                    board = env("DS_BOARD", "dittospace"),
                    boardName = env("DS_BOARD_NAME", "dittoSPACE"),
                ),
            )

            val imagesBucket = resolveImagesBucket(
                imagesBucketEnv = env("DS_IMAGES_BUCKET"),
                stateGcsEnv = env("DS_STATE_GCS"),
                chatIndexGcsEnv = env("DS_CHAT_INDEX_GCS"),
            )
            val imageStore: ImageStore = if (imagesBucket.isNotBlank()) {
                GcsImageStore(http = http, bucket = imagesBucket, tokenProvider = tokenProvider)
            } else {
                InMemoryImageStore()
            }
            val wikiService = WikiService(wikiStore)
            val imagesRoutes = ImagesRoutes(verifier, imageStore, accessControl = accessControl, chat = chatService, backlog = backlogService, wiki = wikiService)
            val bugReportRoutes = BugReportRoutes(
                verifier = verifier,
                backlog = backlogService,
                imageStore = imageStore,
                accessControl = accessControl,
                publicOrigin = publicUrl,
            )
            val eventsAppSecret = env("DS_EVENTS_APP_SECRET")
            val eventsAppStore = if (eventsAppSecret.isNotBlank()) {
                GitHubEventsAppStore(http = http, secretResource = eventsAppSecret, tokenProvider = tokenProvider)
            } else {
                null
            }
            val githubSyncRoutes = GitHubSyncRoutes(
                verifier = verifier,
                webhookSecret = coreSecrets?.eventsWebhookSecret.orEmpty(),
                dataWebhookSecret = coreSecrets?.dataWebhookSecret.orEmpty(),
                backlog = backlogService,
                chat = chatService,
                dataRepo = ghRepo,
                dataBranch = ghBranch,
                dataAppConfigured = ghClient != null && dataAppStore == null,
                eventsAppConfigured = coreSecrets != null && coreSecrets.eventsAppId > 0L && coreSecrets.eventsAppKeyPem.isNotBlank(),
                publicOrigin = publicUrl,
                onResync = { projectFilter ->
                    (backlogStore as? GitHubBacklogStore)?.resyncAll(projectFilter) ?: ResyncReport()
                },
                onDataPush = { paths ->
                    (backlogStore as? GitHubBacklogStore)?.resyncPaths(paths) ?: ResyncReport()
                },
                accessControl = accessControl,
                http = http,
                eventsAppStore = eventsAppStore,
                dataAppStore = dataAppStore,
            )
            val board = env("DS_BOARD")
            val dataRepoSetupRoutes = if (dataAppStore != null && ghClient != null) {
                DataRepoSetupRoutes(
                    verifier = verifier,
                    accessControl = accessControl,
                    http = http,
                    store = dataAppStore,
                    gh = ghClient,
                    dataRepo = ghRepo,
                    publicOrigin = publicUrl,
                    firstOwner = firstOwner,
                    firstProject = if (board.isBlank()) null else ProjectDto(
                        id = board,
                        key = board.filter { it.isLetterOrDigit() }.take(4).uppercase().ifEmpty { "PRJ" },
                        name = env("DS_BOARD_NAME", board),
                    ),
                )
            } else {
                null
            }
            val overviewRoutes = OverviewRoutes(verifier, backlogService, accessControl = accessControl, firestore = fs)

            return CoreRuntime(
                config = cfg,
                http = http,
                members = staticMembers,
                verifier = verifier,
                sessionHandler = sessionHandler,
                profileRoutes = ProfileRoutes(
                    verifier = verifier,
                    membersProvider = membersProvider,
                    store = profileStore,
                    images = imageStore,
                    accessControl = accessControl,
                    addMemberHandler = { newMember, _ ->
                        memberStore.saveMember(newMember)
                        val current = cachedMembers.getMembers()
                        cachedMembers.updateCache(mergeMembers(current, listOf(newMember)))
                        newMember
                    },
                ),
                chat = chatService,
                chatExtensions = chatExtensions,
                backlog = backlogService,
                roadmap = roadmapService,
                wiki = wikiService,
                imagesRoutes = imagesRoutes,
                bugReportRoutes = bugReportRoutes,
                githubSyncRoutes = githubSyncRoutes,
                dataRepoSetupRoutes = dataRepoSetupRoutes,
                overviewRoutes = overviewRoutes,
                firestoreClient = fs,
                gcpTokenProvider = tokenProvider,
                githubClient = ghClient,
                accessControl = accessControl,
                imageStore = imageStore,
                subscriptions = SubscriptionService(
                    store = if (fs != null) FirestoreSubscriptionStore(fs) else InMemorySubscriptionStore(),
                    chat = chatService,
                    accessControl = accessControl,
                    members = membersProvider,
                    configured = SubscriptionService.parseConfigured(getEnv("DS_EVENT_SOURCES").orEmpty()),
                ),
                publicOrigin = publicUrl,
            )
        }
    }
}
