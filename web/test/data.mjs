// Example answers of the API for pages.mjs. Names and items are illustrative.
const ago = (minutes) => new Date(Date.now() - minutes * 60_000).toISOString();
const day = (days) => new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10);

export const project = "examplecad";
export const reportToken = "0".repeat(32);

/** Values that a file edited by hand can hold where the app expects one short word. */
const ODD_VALUES = { list: "[ui, app]", empty: "", words: "in review, later" };
const ONE_WORD = ["kind", "state", "status", "priority", "phase", "runtime_kind", "route", "role", "type", "vibe", "wake_state"];
/** Values the server itself always writes. */
const FIXED = ["channels", "messages"];

/** Adds a copy of its first entry to every list of objects, once for each odd value. */
export function withOddValues(value, key) {
  if (Array.isArray(value)) {
    const list = value.map((v) => withOddValues(v));
    const first = value[0];
    if (!first || typeof first !== "object" || FIXED.includes(key)) return list;
    return list.concat(Object.entries(ODD_VALUES).map(([name, odd]) => {
      const copy = { ...first, ...(first.id && { id: `${first.id}-${name}` }) };
      for (const field of ONE_WORD) if (typeof first[field] === "string") copy[field] = odd;
      return copy;
    }));
  }
  if (!value || typeof value !== "object") return value;
  return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, withOddValues(v, k)]));
}

const item = (id, title, fields = {}) => ({
  id, project, title, kind: "feature", state: "ready", priority: "P2", assignees: [], updated: ago(200), updated_at: ago(200), ...fields,
});
const items = [
  item("CAD-151", "Snap to the midpoint of an arc", { state: "inbox", tags: ["sketch"], enum_tags: { risk: ["low", "med"], waiting: "human" } }),
  item("CAD-150", "STEP export drops part names", { kind: "bug", priority: "P1", state: "inbox", created_by: "corin" }),
  item("CAD-146", "One picker for every reference", {
    kind: "task", priority: "P1", deadline: day(9), days_until: 9, assignees: ["cad-coord"], tags: ["ui", "two words"],
    // How the server sends a list in an item's file.
    enum_tags: { risk: "[ui, app]", model: "opus", difficulty: "D3", "own key": "own value", delivery: "" },
  }),
  item("CAD-142", "Panels fold to their header", {
    priority: "P0", state: "in_progress", assignees: ["alex", "cad-coord"], deadline: day(-3), comments: 2, approvals: 1, pr: 318,
    tags: ["ui"], enum_tags: { risk: "high", waiting: "[human, external]", cheap: "yes" },
  }),
  item("CAD-139", "Draft angle on a shell", { state: "in_review", deadline: "next week", enum_tags: { risk: "[]" } }),
  item("CAD-131", "Port the regression tests", { state: "blocked", deadline: day(0) }),
  item("CAD-117", "Measure between two faces", { state: "backlog" }),
  item("CAD-130", "Holes keep their thread", { state: "done", completed_at: ago(3000) }),
];

/** What the server adds for someone who may read unapproved items: they are not in the board document. */
export const waiting = [
  item("CAD-152", "The app closes on a large file", { kind: "bug", state: "backlog", approved: false, created_by: "anonymous" }),
  item("CAD-153", "Longer names in the parts list", { state: "inbox", approved: false, created_by: "corin" }),
];

const markdown = [
  "A panel folds to its header. See CAD-142.", "## What stays visible", "- [x] The plus still works\n- [ ] A gap where it lands",
  "| Key | What it does |\n|---|---|\n| `F` | Folds |", "> Not decided yet.", "```kotlin\nfun fold(panel: Panel) = panel.copy(open = false)\n```",
].join("\n\n");

const detail = (row) => ({
  front: { ...row, reporter: "alex", created: ago(9000), roadmap: "panels", links: [
    { type: "pr", url: "https://example.org/pull/318", label: "Fold panels", status: "open" },
    { type: "blocks", id: "CAD-139" },
  ] },
  body_md: markdown,
  log: [
    { id: "c0", at: ago(9000), actor: "alex", what: "created" },
    { id: "c1", at: ago(30), actor: "cad-coord", coordinator: true, actor_id: "cad-coord", what: "comment", text_md: "Ready to look at.", reactions: { "+1": ["alex"] } },
  ],
  reactions: { body: { rocket: ["cad-coord"] } },
});

const coordinator = (id, own, fields = {}) => ({
  id, project: own, runtime: "claude-1", runtime_kind: "claude", runtime_label: "claude-1", route: "wake_task", where: "cloud", enabled: true,
  status: "idle", wake_task_set: true, last_wake: ago(90), last_read: ago(88), last_seen: ago(88), inbox_pending: 0, subscriptions: ["design"],
  changes_last_hour: 12, changes_per_hour: 300, posts_last_hour: 3, posts_per_hour: 60, wakes_last_hour: 4, wakes_last_day: 19, wake_state: "ok", wake_confirmed: ago(90), ...fields,
});
const coordinators = [
  coordinator("cad-coord", project, { status: "working" }),
  coordinator("ide-coord", "exampleide", { runtime: "codex-1", runtime_kind: "codex", runtime_label: "codex-1", route: "app_server",
    posts_last_hour: 60, limit_stop: "stopped by the loop limit: ide-coord already made 60 chat posts in the last hour", limit_stop_at: ago(5) }),
  coordinator("web-coord", "exampleweb", { status: "paused", enabled: false, pause_reason: "Loop guard" }),
];
const projects = [["examplecad", "Example CAD", "CAD"], ["exampleide", "Example IDE", "IDE"], ["exampleweb", "Example Web", "WEB"]]
  .map(([id, name, key], i) => ({ id, name, key, status: ["active", "planning", "paused"][i], private: i === 2, repos: i ? [] : ["example/cad", "example/cad-parts"], tracked_branches: i ? [] : ["dev"], custom_fields: { Website: "https://example.org" } }));
const counts = { inbox: 2, ready: 5, in_progress: 3, in_review: 1, blocked: 1, backlog: 6 };

const pages = [["guides/numbers", "Numbers and units", "guide"], ["design/panels", "Panels fold", "design"]].map(([path, title, kind]) => ({ space: project, path, title, kind, updated: ago(300) }));
const tree = [
  { path: "", title: "Home", kind: "guide", children: 2 },
  { path: "guides", title: "Guides", folder: true, children: 1 }, pages[0],
  { path: "design", title: "Design", folder: true, children: 1 }, pages[1],
];
const wikiPage = (path) => ({
  space: project, path, title: tree.find((p) => p.path === path)?.title ?? path, sha: "abc123", kind: "design", status: "current", updated: ago(120), created: ago(9000),
  body_md: markdown, tags: ["panels"], items: ["CAD-142"], children: path ? [] : tree.filter((p) => p.folder), breadcrumbs: [],
  backlinks: [pages[0]], item_backlinks: [items[3]],
});

export const channels = [
  { id: "design", name: "design", kind: "channel", topic: "How it looks", members: ["alex", "corin"], coordinators: ["cad-coord"], project, public_visible: true, seq: 3, last_read_seq: 1, unread_mentions: 1 },
  { id: "dm1", name: "corin", kind: "dm", members: ["alex", "corin"], seq: 1, last_read_seq: 1 },
];
export const messages = [
  { seq: 1, author: "alex", text: "Round for buttons, square for values?", at: ago(90), reply_count: 1, last_reply_at: ago(30), reactions: { "+1": ["corin"] } },
  { seq: 2, author: "cad-coord", kind: "coordinator", text: "@alex the panel is ready, see CAD-142.\n\n```\nok\n```", at: ago(40) },
  { seq: 3, author: "corin", text: "Thanks", at: ago(30), edited_at: ago(20) },
];
export const people = [
  { id: "alex", name: "Alex", kind: "member", role: "owner" }, { id: "corin", name: "Corin", kind: "member", role: "contributor", can_edit: true, can_remove: true },
  { id: "cad-coord", name: "cad-coord", kind: "coordinator", role: "" },
];
export const board = withOddValues({ rows: items, counts: { open: 7, done: 1 } });

const buttons = { sha: "b1", buttons: [
  { name: "Handbook", url: "https://example.org/handbook", icon: "menu_book" }, { name: "Team calendar", url: "https://calendar.example.org", icon: "" },
  { name: "Support inbox", url: "mailto:help@example.org", icon: "inbox" }, { name: "Time in phase", url: "/activity", icon: "no_such_icon" },
] };

const announcements = [
  { id: "a1", author: "alex", kind: "alert", text: "Stop pushing until the check is green.", item: "CAD-142", ack_required: true, recipients: ["corin", "cad-coord"], groups: [], counts: { sent: 2, read: 1, acked: 1, skipped: 0 }, at: ago(120) },
  { id: "a2", author: "alex", kind: "message", text: "The number field has a new name.", recipients: ["corin"], counts: { sent: 1, read: 1 }, at: ago(5000) },
];
const wake = (id, state, fields = {}) => ({
  wake_id: id, coordinator: "cad-coord", runtime: "claude-1", route: "wake_task", state, attempts: 1, created: ago(60), sent_at: ago(59),
  events: [{ channel: "design", seq: 2, kind: "mention", author: "alex", at: ago(60), text: "Look at this" }], ...fields,
});
const phases = ["inbox", "ready", "in_progress", "in_review", "blocked"].map((phase, i) => ({
  phase, count: 9 - i, currently_in: i, avg_hours: 4 + i, median_hours: 3 + i, p90_hours: 9 + i, max_hours: 20, total_hours: 40,
}));
const series = Array.from({ length: 30 }, (_, i) => ({
  date: day(i - 29), end_date: day(i - 29), label: day(i - 29).slice(8), full_label: day(i - 29), created: i % 5, closed: i % 4, open: 20 + (i % 6),
  created_items: [], closed_items: [], open_items: [],
}));
const everything = [
  "ADMIN",
  "OVERVIEW_READ",
  "PROJECTS_READ",
  "PROJECTS_WRITE",
  "PROJECTS_VISIBILITY",
  "PROJECTS_DELETE",
  "PROJECT_ICON_WRITE",
  "BACKLOG_READ",
  "ITEMS_CREATE",
  "ITEMS_CREATE_APPROVED",
  "ITEMS_APPROVE",
  "ITEMS_COUNT_UNAPPROVED",
  "ITEMS_READ_UNAPPROVED",
  "ITEMS_WRITE",
  "ITEMS_DELETE",
  "ITEMS_PREFIX_WRITE",
  "ITEMS_PUBLISH",
  "ROADMAP_WRITE",
  "WIKI_READ_PUBLIC",
  "WIKI_READ_PRIVATE",
  "WIKI_WRITE",
  "WIKI_MOVE",
  "WIKI_DELETE",
  "CHANNELS_READ_PUBLIC",
  "CHANNELS_POST_PUBLIC",
  "CHANNELS_POST_PRIVATE",
  "CHANNELS_CREATE_PUBLIC",
  "CHANNELS_CREATE_PRIVATE",
  "CHANNELS_TOPIC_WRITE",
  "CHANNELS_PIN",
  "CHANNELS_DELETE",
  "CHANNELS_OWNERS_WRITE",
  "MESSAGES_DELETE_OTHERS",
  "REACTIONS_WRITE",
  "ANNOUNCEMENTS_SEND",
  "SUBSCRIPTIONS_MANAGE",
  "SOURCES_WRITE",
  "CHAT_DM_HUMAN",
  "CHAT_DM_ROBOT",
  "ROBOTS_READ",
  "ROBOTS_TALK",
  "ROBOTS_MANAGE",
  "ROBOTS_WAKE_WRITE",
  "LAWBOOK_WRITE",
  "DELIVERIES_READ",
  "APPS_APPROVE",
  "GITHUB_ADMIN",
  "MEMBERS_WRITE",
  "MEMBERS_REMOVE",
  "ACCESS_WRITE",
];

/** Paths under /api/ (a pattern, or the exact path) and what they answer. The first match counts. */
const ANSWERS = [
  ["health", () => ({ status: "ok", plugins: ["ai", "activitywatch"] })],
  ["me", () => ({ id: "alex", name: "Alex", role: "owner" })],
  ["members", () => ({ members: people.slice(0, 2) })],
  ["projects", () => ({ projects })],
  ["deleted-projects", () => ({ projects: [] })],
  ["removed-members", () => ({ members: [] })],
  [/^members\/([^/]+)$/, (id) => ({ id, name: "Corin", google: "corin@example.com", github_id: "" })],
  ["coordinators", () => ({ coordinators })],
  ["runtimes", () => ({ runtimes: [
    { id: "claude-1", kind: "claude", label: "Claude (cloud)", coordinators: ["cad-coord"], last_seen: ago(1), state: "connected" },
    { id: "codex-1", kind: "codex", label: "Codex", device: "EXAMPLE-PC", coordinators: ["ide-coord"], last_seen: ago(3000), state: "offline" },
  ] })],
  ["devices", () => ({ devices: [{ id: "d1", name: "EXAMPLE-PC", online: true, last_seen: ago(1), companion_version: "1.0.0" }] })],
  ["access", () => ({
    actor: "alex", role: "owner", permissions: everything, all_permissions: everything,
    config: { roles: { owner: ["ADMIN"], contributor: ["PROJECTS_READ", "BACKLOG_READ", "ITEMS_CREATE", "ITEMS_WRITE"], visitor: ["PROJECTS_READ", "BACKLOG_READ", "OVERVIEW_READ", "ITEMS_CREATE", "WIKI_READ_PUBLIC"] }, actors: { alex: ["owner"], corin: ["contributor"] }, projects: { exampleweb: { corin: ["contributor"] } }, private_projects: ["exampleweb"] },
  })],
  ["overview", () => ({
    coordinators: { total: 3, by_status: { working: 1, idle: 1, paused: 1 } }, deliveries_last_24h: { acked: 18, failed: 1 },
    items: { open: 62, by_project: { examplecad: 16, exampleide: 15 }, by_state: { ready: 20 } }, by_project_state: Object.fromEntries(projects.map((p) => [p.id, counts])),
    high_priority_feed: items.slice(1, 4), coming_up: [items[2]], completed_14d: [items[7]], completed_14d_total: 1,
    project_priority_items: { examplecad: items.slice(1, 4) }, today: day(0), waiting_approval: [items[1]], waiting_approval_total: 1, workspace_buttons: buttons,
  })],
  ["overview/buttons", () => buttons],
  ["items", () => ({ items })],
  [/^items\/[^/]+\/[^/]+\/review$/, () => ({ version: "v7", item: { ...items[1], body_md: markdown } })],
  [/^items\/[^/]+\/([^/]+)$/, (id) => detail(board.rows.find((row) => row.id === id) ?? items[3])],
  [/^roadmap\//, () => ({
    project, sections: ["Now", "Next"], unlinked: {}, no_entry: 3,
    entries: [["panels", "Panels fold and dock", "Now", "active"], ["touch", "Touch and pen", "Next", "planned"]].map(([slug, title, section, state]) => ({
      slug, title, section, state, body_md: slug === "panels" ? "Every panel can **fold**.\n\n## Log\n- c0 · 2026-01-02T03:04:05Z · alex · created" : "", progress: { done: 4, open: 3, total: 7, by_state: { in_progress: 1, ready: 2, "[ui, app]": 1 } }, items: items.slice(2, 5),
    })),
  })],
  ["wiki/spaces", () => ({ spaces: [{ id: project, name: "Example CAD", pages: 5 }, { id: "_shared", name: "Shared", shared: true, pages: 4 }] })],
  ["wiki/recent", () => ({ pages })],
  ["wiki/search", () => ({ hits: pages.map((p) => ({ ...p, snippet: "… folds …" })), pages: [] })],
  [/^wiki\/[^/]+\/tree/, () => ({ pages: tree })],
  [/^wiki\/[^/]+\/pages\/?(.*)$/, (path) => wikiPage(decodeURIComponent(path))],
  [/^wiki\/[^/]+\/history/, () => ({ commits: [{ sha: "abc1234567", author: "alex", date: ago(100), message: "wiki: Say what stays visible" }] })],
  [/^announcements\/.+/, () => ({ receipts: [{ user: "cad-coord", kind: "coordinator", state: "acked", wake_id: "w_8f31" }, { user: "ide-coord", kind: "coordinator", state: "skipped", wake_id: "w_8f33", skip_reason: "paused" }] })],
  ["announcements", () => ({ announcements, groups: [] })],
  ["chat/channels", () => ({ channels })],
  ["chat/mentions", () => ({ hits: [{ channel: "design", seq: 2, author: "cad-coord", at: ago(40), snippet: "@alex the panel is ready" }] })],
  ["chat/threads", () => ({ threads: [{ channel: "design", seq: 1, author: "alex", at: ago(90), last_reply_at: ago(30), snippet: "Round for buttons?", replies: 1, last_author: "corin" }] })],
  [/^chat\/channels\/[^/]+\/messages$/, () => ({ messages })],
  [/\/subscriptions$/, () => ({ subscriptions: [{ source: "packages", package: "org.example:lib", snapshots: false, mention: "cad-coord" }] })],
  ["sources", () => ({ sources: [{ name: "packages", description: "Packages", last_event_at: ago(60), channels: 2, configured: true, packages: [{ id: "org.example:lib", latest: "1.8.0" }] }] })],
  ["lawbook", () => ({ text: "1. Green check before main.\n2. One task, one branch.", version: "v1", updated: ago(4000), updated_by: "alex", can_edit: true })],
  ["deliveries", () => ({ deliveries: [
    wake("w_8f31", "acked", { acked_at: ago(58) }), wake("w_8f32", "sent"), wake("w_8f33", "skipped", { skip_reason: "paused" }), wake("w_8f34", "failed", { last_error: "HTTP 500" }),
  ] })],
  ["github/status", () => ({
    data_repo: "example/data", data_branch: "main", data_app_configured: true, data_webhook_configured: true, events_app_configured: true, events_webhook_configured: false,
    webhook_url: "https://example.org/api/github/webhook", repos: [{ project, name: "Example CAD", repos: ["example/cad"] }], last_data_push_at: ago(8), last_event_at: ago(30), last_event_summary: "push to example/cad",
  })],
  [/^reports\/stage\/[^/]+$/, () => ({
    token: reportToken, type: "bug", vibe: "happy", project, app: project, app_name: "Example CAD", version: "2.4.0", system: "Example OS", title: "Fillet disappears after undo",
    description: "I pressed undo twice.", window_size: "1920 x 1080", attachments: [{ id: "f1", name: "example.log", content_type: "text/plain", size: 48200, text: "INFO start" }],
    signed_in: true, actor: "alex", actor_name: "alex", can_submit: true, can_read_backlog: true, projects, limits: { file_bytes: 2e7 },
  })],
  ["local/activity", () => ({
    enabled: true, series: [{ key: "CAD-142", label: "CAD-142", is_task_id: true, total_seconds: 7200, total_hours: 2 }],
    buckets: [{ date: day(0), end_date: day(0), label: day(0).slice(8), hours: { "CAD-142": 2 } }],
  })],
  [/^metrics\//, () => ({
    range: "30d", project: "", assignee: "", item_count: 24, assignees: ["alex", "cad-coord"], phases, series,
    items: items.map((x, i) => ({ ...x, current_phase_hours: 5 + i, total_hours: 20 + i, phases: { ready: 8, in_progress: 6, "[ui, app]": 2 } })),
  })],
];

/** The answer for a path under /api/, or undefined when this file has none. */
export function answer(path) {
  for (const [match, make] of ANSWERS) {
    const found = typeof match === "string" ? (match === path ? [] : null) : path.match(match);
    if (found) return withOddValues(make(found[1] ?? ""));
  }
}
