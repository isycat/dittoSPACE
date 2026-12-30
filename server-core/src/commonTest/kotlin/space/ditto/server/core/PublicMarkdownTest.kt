package space.ditto.server.core

import space.ditto.server.core.publicsite.PublicEntry
import space.ditto.server.core.publicsite.PublicLinks
import space.ditto.server.core.publicsite.PublicMarkdown
import space.ditto.server.core.publicsite.PublicSection
import space.ditto.server.core.publicsite.PublicState
import space.ditto.server.core.publicsite.RoadmapPicture
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PublicMarkdownTest {
    private val links = object : PublicLinks {
        override fun link(href: String) = href.takeIf { it.startsWith("https://") }
        override fun page(name: String): String? = if (name == "public/a") "/public/x/wiki/a" else null
        override fun item(id: String): String? = if (id == "AB-1") "/public/x/items/AB-1" else null
        override fun picture(src: String): String? = null
    }

    private fun html(md: String) = PublicMarkdown.render(md, links).html

    @Test
    fun ordinaryMarkdownIsShown() {
        assertContains(html("a **b** `c` ~~d~~"), "<strong>b</strong> <code>c</code>")
        assertContains(html("| a | b |\n|---|--:|\n| 1 | 2 |"), "<table>")
        assertContains(html("- [x] done\n- [ ] open"), "<li class=\"mdtask\"><input type=\"checkbox\" disabled checked")
        assertContains(html("# One\n\n# One"), "<h1 id=\"one-1\">")
        assertContains(html("```kotlin\nval a = 1 < 2\n```"), "1 &lt; 2")
        assertContains(html("> [!NOTE]\n> Mind this"), "class=\"mdalert note\"")
    }

    @Test
    fun nothingInATextCanRun() {
        val bad = listOf(
            "<script>x</script>", "<img src=x onerror=alert(1)>", "<b onclick=alert(1)>x</b>", "[x](javascript:alert(1))", "[x](JaVaScRiPt:alert(1))",
            "[x](https://a.b/\"onmouseover=alert(1))", "![x\" onerror=\"alert(1)](https://a.b/c.png)", "<https://a.b/\"onclick=x>", "<iframe src=\"https://a.b\"></iframe>",
            "```\"><script>x</script>\na\n```", "<style>*{display:none}</style>", "<a href=\"javascript:alert(1)\">x</a>", "[x](data:text/html,<script>x</script>)",
            "<svg/onload=alert(1)>", "[a]: javascript:alert(1)\n\n[a]", "# <img src=x onerror=alert(1)>", "[[x\"><script>y</script>]]", "<details ontoggle=alert(1) open>x</details>", "<!--><script>x</script>-->",
        )
        val tag = Regex("<[a-zA-Z][^<>]*>")
        for (md in bad) {
            val out = html(md)
            for (t in tag.findAll(out).map { it.value.lowercase() }) {
                val bare = t.replace(Regex("\"[^\"]*\""), "\"\"")
                assertFalse(Regex("<(script|iframe|style|svg|object)|\\son\\w+\\s*=").containsMatchIn(bare), "$md -> $out")
                assertFalse(Regex("(href|src)=\"\\s*(javascript|data|vbscript):").containsMatchIn(t), "$md -> $out")
            }
        }
    }

    @Test
    fun referencesToWhatIsNotPublicStayAsWritten() {
        assertEquals("<p><a href=\"/public/x/items/AB-1\">AB-1</a> and AB-2, @sam, secret/plan, <a href=\"/public/x/wiki/a\">public/a</a></p>", html("AB-1 and AB-2, @sam, [[secret/plan]], [[public/a]]").trim())
        assertEquals("<p>text <code>AB-1</code></p>", html("[text](/p/other/wiki/secret) `AB-1`").trim())
    }

    @Test
    fun aPictureFromAnotherSiteIsALink() {
        val out = html("![shot](https://a.b/c.png)")
        assertFalse("<img" in out, out)
        assertContains(out, "href=\"https://a.b/c.png\"")
    }

    @Test
    fun theReadmePictureIsOneWholeFile() {
        val entries = (1..12).map { PublicEntry("Entry $it <&\"'\u0001", if (it < 3) PublicState.DONE else PublicState.PLANNED, "", "2026-01-0$it".take(10), emptyList()) }
        val svg = RoadmapPicture.draw("A <b> & c", listOf(PublicSection("Next", entries)), dark = true)
        assertContains(svg, "A &lt;b&gt; &amp; c")
        assertContains(svg, "+ 2 more")
        assertFalse(Regex("<b>|\u0001|href|<image|<script|url\\(").containsMatchIn(svg))
        assertEquals(8, Regex("<text x=\"54\"[^>]*font-size=\"15\"").findAll(svg).count())
        assertContains(svg, "height=\"408\"")
    }
}
