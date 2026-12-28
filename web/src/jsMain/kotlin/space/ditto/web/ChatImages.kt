package space.ditto.web

import space.ditto.core.ImageUrls
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.fetch.RequestInit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise
import kotlin.js.json

/**
 * Images in chat (backend chat/images.go): the picture is uploaded first (POST /api/chat/channels/{c}/images, raw
 * bytes), and the message carries a line `![image](/api/chat/images/{id})` that the stream shows as the picture.
 * Pictures over the server's 900 KB limit, or larger than 2048 px, are scaled down here first.
 */
object ChatImages {
    const val MAX = 900 * 1024
    const val MAX_GENERAL = 10 * 1024 * 1024
    private val OK = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val LINE = Regex("!\\[[^\\]\\n]*\\]\\((${ImageUrls.CHAT}|${ImageUrls.GENERAL})\\)")

    fun markdown(url: String) = "![image]($url)"

    /** Uploads [file] to the general private image store (POST /api/images, <= 10 MB) for items, comments, and wiki pages. */
    suspend fun uploadGeneral(
        file: dynamic,
        project: String? = null,
        space: String? = null,
        wikiPath: String? = null,
    ): String {
        val type = (file.type as String?).orEmpty()
        if (type !in OK && type != "image/bmp") throw Exception("Only PNG, JPEG, WebP or GIF pictures")
        val blob: dynamic = if ((file.size as Number).toInt() <= MAX_GENERAL && type in OK) file else shrink(file, MAX_GENERAL)
        if ((blob.size as Number).toInt() > MAX_GENERAL) throw Exception("Picture too big (max 10 MB)")
        val enc = js("encodeURIComponent")
        val params = buildList {
            if (!space.isNullOrBlank()) {
                add("space=${enc(space)}")
                if (!wikiPath.isNullOrBlank()) add("wiki_path=${enc(wikiPath)}")
            } else {
                val effProject = project?.takeIf { it.isNotBlank() } ?: Config.project.takeIf { it.isNotBlank() }
                if (!effProject.isNullOrBlank()) add("project=${enc(effProject)}")
            }
        }
        val query = if (params.isEmpty()) "" else "?" + params.joinToString("&")
        val init = RequestInit(method = "POST", headers = json("Content-Type" to (blob.type as String), "Accept" to "application/json"), body = blob, credentials = "same-origin".asDynamic())
        val res = window.fetch(withBasePath("/api/images$query"), init).await()
        val text = res.text().await()
        val d: dynamic = try { JSON.parse<dynamic>(text) } catch (_: Throwable) { null }
        if (!res.ok) throw Exception((d?.message as String?) ?: "HTTP ${res.status}")
        return d.url as String
    }

    /** Uploads [file] (a File or Blob) to [channel]; returns the image URL. Throws with a plain reason. */
    suspend fun upload(channel: String, file: dynamic): String {
        val type = (file.type as String?).orEmpty()
        if (type !in OK && type != "image/bmp") throw Exception("Only PNG, JPEG, WebP or GIF pictures")
        val blob: dynamic = if ((file.size as Number).toInt() <= MAX && type in OK) file else shrink(file)
        if ((blob.size as Number).toInt() > MAX) throw Exception("Picture too big even after scaling down (max 900 KB)")
        val init = RequestInit(method = "POST", headers = json("Content-Type" to (blob.type as String), "Accept" to "application/json"), body = blob, credentials = "same-origin".asDynamic())
        val res = window.fetch(withBasePath("/api/chat/channels/$channel/images"), init).await()
        val text = res.text().await()
        val d: dynamic = try { JSON.parse<dynamic>(text) } catch (_: Throwable) { null }
        if (!res.ok) throw Exception((d?.message as String?) ?: "HTTP ${res.status}")
        return d.url as String
    }

    /** Draw into a canvas at most 2048 px wide/high and re-encode as WebP, stepping quality down until it fits. */
    private suspend fun shrink(file: dynamic, maxBytes: Int = MAX): dynamic {
        val url = js("URL").createObjectURL(file) as String
        try {
            val img = document.createElement("img").asDynamic()
            suspendCancellableCoroutine<Unit> { c ->
                img.onload = { c.resume(Unit) }
                img.onerror = { c.resumeWithException(Exception("That file isn't a picture the browser can read")) }
                img.src = url
            }
            var side = 2048.0
            for (q in listOf(0.85, 0.75, 0.6, 0.5)) {
                val w = (img.naturalWidth as Number).toDouble(); val h = (img.naturalHeight as Number).toDouble()
                val k = minOf(1.0, side / maxOf(w, h))
                val cv = document.createElement("canvas").asDynamic()
                cv.width = maxOf(1, (w * k).toInt()); cv.height = maxOf(1, (h * k).toInt())
                cv.getContext("2d").drawImage(img, 0, 0, cv.width, cv.height)
                val out: dynamic = Promise<dynamic> { ok, _ -> cv.toBlob({ b: dynamic -> ok(b) }, "image/webp", q) }.await()
                if (out != null && (out.size as Number).toInt() <= maxBytes) return out
                side *= 0.8
            }
            throw Exception("Picture too big even after scaling down")
        } finally { js("URL").revokeObjectURL(url) }
    }
}
