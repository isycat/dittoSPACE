package space.ditto.core

/** Regex sources for the private image URLs the server hands out, shared by everything that shows them. */
object ImageUrls {
    /** Chat pictures: `/api/chat/images/{year}-{hash}.{ext}`; older messages hold a bare `{hash}`. */
    const val CHAT = "/api/chat/images/(?:\\d{4}-)?[0-9a-f]{32}(?:\\.(?:png|jpg|jpeg|webp|gif))?"

    /** Pictures in items, comments and wiki pages: `/img/{year}-{hash}.{ext}`. */
    const val GENERAL = "/img/\\d{4}-[0-9a-f]{32}\\.(?:png|jpg|jpeg|webp|gif)"
}
