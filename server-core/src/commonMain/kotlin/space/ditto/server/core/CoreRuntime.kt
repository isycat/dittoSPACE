package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.server.routing.Routing
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.CachedMembersProvider
import space.ditto.server.core.auth.FirebaseSessionVerifier
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberAdmin
import space.ditto.server.core.auth.MemberStore
import space.ditto.server.core.auth.SelfSignUp
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.firstOwner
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
import space.ditto.server.core.git.EventsAppCredentials
import space.ditto.server.core.git.GitHubAppTokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubEventsAppStore
import space.ditto.server.core.git.GitHubRepoWriters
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
import space.ditto.server.core.profile.DataAction
import space.ditto.server.core.profile.FirestorePersonalDataLogStore
import space.ditto.server.core.profile.InMemoryPersonalDataLogStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.PersonalDataLog
import space.ditto.server.core.profile.PrivacyFacts
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.publicsite.PublicRoutes
import space.ditto.server.core.publicsite.PublicSite
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.reports.FeedbackSites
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
    private val outsideLimits: OutsideLimits = OutsideLimits(),
    /** The privacy page names somebody to write to, so the public site links to it. */
    private val publicPrivacy: Boolean = false,
) {
    fun installCoreRoutes(routing: Routing) {
        sessionHandler?.install(routing)
        accessControl.install(routing, verifier)
        profileRoutes.install(routing)
        ChatRoutes(verifier, chat, chatExtensions, accessControl).install(routing)
        SubscriptionRoutes(verifier, subscriptions, publicOrigin).install(routing)
        BacklogRoutes(verifier, backlog, accessControl, limits = outsideLimits).install(routing)
        RoadmapRoutes(verifier, roadmap, backlog, accessControl).install(routing)
        WikiRoutes(verifier, wiki, accessControl, backlog, outsideLimits).install(routing)
        imagesRoutes.install(routing)
        bugReportRoutes.install(routing)
        githubSyncRoutes.install(routing)
        dataRepoSetupRoutes?.install(routing)
        overviewRoutes.install(routing)
        phaseTimeRoutes.install(routing)
        // A server on somebody's own computer has no strangers to show anything to.
        if (!config.localhostOnly) {
            val site = PublicSite(backlog, roadmap, wiki, accessControl, config.mainAddress?.url ?: publicOrigin, config.mainAddress?.programs)
            PublicRoutes(site, verifier, accessControl, backlog, imageStore, outsideLimits, privacy = publicPrivacy).install(routing)
        }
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
            val signInDomains = env("DS_SIGN_IN_DOMAINS").split(Regex("[,;\\s]+")).filter { it.isNotEmpty() }
            val mainAddress = MainAddress.of(env("DS_MAIN_URL"), publicUrl)
            val webUrl = mainAddress?.url ?: publicUrl // for people; publicUrl is for programs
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
            /** The people in the config. They cannot be deleted through the website. */
            val configMembers: suspend () -> List<Member> = {
                when {
                    membersFile.isNotBlank() ->
                        readFileBytes(membersFile)?.decodeToString()?.let(::parseMembersYaml).orEmpty()
                    ghClient != null ->
                        loadMembers(ghClient, dataAppStore, firstOwner).orEmpty()
                    else -> staticMembers.ifEmpty { listOfNotNull(firstOwner) }
                }
            }
            lateinit var memberAdmin: MemberAdmin
            var oldData: DailyWork? = null
            val cachedMembers = CachedMembersProvider(
                // The people were just read, so finding who was removed long ago costs no further read, and no schedule is needed.
                loader = { memberAdmin.load().also { oldData?.runIfDue() } },
                ownerGoogle = ownerGoogle,
                ownerGithubId = ownerGithubId,
            )
            val membersProvider: suspend () -> List<Member> = { cachedMembers.getMembers() }

            val accessControl = AccessControl(github = ghClient, membersProvider = membersProvider)
            val outsideLimits = OutsideLimits(usage = if (fs != null) FirestoreOutsideUsage(fs) else InMemoryOutsideUsage())
            val verifier: SessionVerifier = if (firebaseProject.isNotBlank()) {
                OutsideLimitedVerifier(
                    FirebaseSessionVerifier(
                        http = http,
                        projectId = firebaseProject,
                        membersProvider = membersProvider,
                    ),
                    outsideLimits,
                    accessControl,
                )
            } else {
                SessionVerifier { null }
            }

            val dataLog = PersonalDataLog(if (fs != null) FirestorePersonalDataLogStore(fs) else InMemoryPersonalDataLogStore())
            val sessionHandler = if (firebaseProject.isNotBlank() && firebaseApiKey.isNotBlank()) {
                SessionHandler(
                    http = http,
                    projectId = firebaseProject,
                    apiKey = firebaseApiKey,
                    membersProvider = membersProvider,
                    tokenProvider = tokenProvider,
                    // While the saved roles are unread, nobody is taken for a guest by mistake.
                    isOutsider = {
                        val outsider = accessControl.isSavedConfigRead() && !accessControl.isTrusted(it.id, it.role)
                        if (outsider) outsideLimits.request(it.id)
                        outsider
                    },
                    selfSignUp = SelfSignUp(
                        accessControl,
                        admin = { memberAdmin },
                        membersProvider = membersProvider,
                        limits = outsideLimits,
                        onJoined = { dataLog.addDone(it.id, DataAction.JOINED, it.id) },
                    ),
                )
            } else {
                null
            }

            val profileStore = if (fs != null) FirestoreProfileStore(fs) else InMemoryProfileStore()
            memberAdmin = MemberAdmin(memberStore, configMembers, accessControl, forget = { sessionHandler?.forget(it) })
            memberAdmin.keepCurrent(cachedMembers)
            val roadmapService = RoadmapService(github = ghClient)
            val backlogStore = if (ghClient != null) GitHubBacklogStore(ghClient, firestore = fs, accessControl = accessControl) else InMemoryBacklogStore()
            val backlogService = BacklogService(
                backlogStore,
                accessControl = accessControl,
                roadmapSubPrefixResolver = { project, slug -> roadmapService.subPrefixFor(project, slug) },
            )
            accessControl.addOnProjectAccessChangedListener { changed ->
                // So that it does not come back to the public site when it stops being private one day.
                for (proj in backlogService.listProjects()) {
                    if (proj.publicSite && proj.id.lowercase() in changed && accessControl.isProjectPrivate(proj.id, proj.private)) backlogService.updateProject(proj.id, publicSite = false)
                }
            }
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
                    fs.patchDocument("sys/access", accessControl.liveAccessFields(cfg))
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

            val privacyContact = env("DS_PRIVACY_CONTACT").trim()
            val cfg = CoreServerConfig(
                host = host,
                port = port,
                version = env("DS_VERSION", defaultVersion),
                webDir = webDir,
                searchEngines = envFlag("DS_SEARCH_ENGINES"),
                mainAddress = mainAddress,
                trustedProxies = TrustedProxies.of(env("DS_TRUSTED_PROXIES")),
                clientConfig = ClientConfig(
                    projectId = firebaseProject,
                    apiKey = firebaseApiKey,
                    authDomain = firebaseAuthDomain,
                    database = firestoreDb,
                    providers = env("DS_AUTH_PROVIDERS", "google")
                        .split(Regex("[,;\\s]+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() },
                    authDomains = signInDomains,
                    board = env("DS_BOARD"),
                    boardName = env("DS_BOARD_NAME"),
                    privacy = privacyContact.isNotEmpty(),
                    openSignIn = accessControl::isSignInOpen,
                    mainAddress = mainAddress,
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
            val imagesRoutes = ImagesRoutes(verifier, imageStore, accessControl = accessControl, chat = chatService, backlog = backlogService, wiki = wikiService, limits = outsideLimits)
            val bugReportRoutes = BugReportRoutes(
                verifier = verifier,
                backlog = backlogService,
                imageStore = imageStore,
                accessControl = accessControl,
                publicOrigin = webUrl,
                limits = outsideLimits,
                // This installation's own addresses, and the ones that were added.
                sites = FeedbackSites(listOf(publicUrl, webUrl) + signInDomains + env("DS_FEEDBACK_SITES").split(Regex("[,;\\s]+"))),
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
                webOrigin = webUrl,
                onResync = { projectFilter ->
                    val wiki = runCatching { (wikiStore as? GitHubWikiStore)?.reload() }
                    val report = (backlogStore as? GitHubBacklogStore)?.resyncAll(projectFilter) ?: ResyncReport()
                    wiki.exceptionOrNull()?.let { report.copy(errors = report.errors + "load wiki: ${it.message ?: "unknown error"}") } ?: report
                },
                onDataPush = { paths ->
                    runCatching { (wikiStore as? GitHubWikiStore)?.refreshPaths(paths) }
                    (backlogStore as? GitHubBacklogStore)?.resyncPaths(paths) ?: ResyncReport()
                },
                accessControl = accessControl,
                http = http,
                eventsAppStore = eventsAppStore,
                writers = GitHubRepoWriters(http) {
                    coreSecrets?.let { EventsAppCredentials(appId = it.eventsAppId, privateKeyPem = it.eventsAppKeyPem) }?.takeIf { it.isValid }
                        ?: eventsAppStore?.current()
                },
                dataAppStore = dataAppStore,
            )
            val dataRepoSetupRoutes = if (dataAppStore != null && ghClient != null) {
                DataRepoSetupRoutes(
                    verifier = verifier,
                    accessControl = accessControl,
                    http = http,
                    store = dataAppStore,
                    gh = ghClient,
                    dataRepo = ghRepo,
                    publicOrigin = publicUrl,
                    webOrigin = webUrl,
                    firstOwner = firstOwner,
                )
            } else {
                null
            }
            val overviewRoutes = OverviewRoutes(
                verifier,
                backlogService,
                accessControl = accessControl,
                firestore = fs,
                buttons = WorkspaceButtonsService(github = ghClient, accessControl = accessControl),
            )

            val profileRoutes = ProfileRoutes(
                verifier = verifier,
                membersProvider = membersProvider,
                store = profileStore,
                images = imageStore,
                accessControl = accessControl,
                addMemberHandler = { newMember, _ -> memberAdmin.add(newMember) },
                deleteMemberHandler = { memberId, _ -> memberAdmin.erase(memberId) },
                isHandleRetired = memberAdmin::isHandleRetired,
                memberAdmin = memberAdmin,
                chat = chatService,
                backlog = backlogService,
                dataLog = dataLog,
                privacy = PrivacyFacts(
                    contact = privacyContact,
                    googleCloud = fs != null,
                    github = ghClient != null,
                    robots = envFlag("DS_AI_ENABLED"),
                ),
            )
            oldData = DailyWork { profileRoutes.deleteOldData() }

            return CoreRuntime(
                config = cfg,
                http = http,
                members = staticMembers,
                verifier = verifier,
                sessionHandler = sessionHandler,
                profileRoutes = profileRoutes,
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
                outsideLimits = outsideLimits,
                publicPrivacy = privacyContact.isNotBlank(),
            )
        }
    }
}
