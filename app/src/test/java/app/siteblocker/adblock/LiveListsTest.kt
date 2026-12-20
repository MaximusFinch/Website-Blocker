package app.siteblocker.adblock

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URL

/**
 * Downloads the real lists from assets/blocklists.json and checks them the way the
 * app does. Only runs in GitHub Actions (gradle testDebugUnitTest -PliveLists=1);
 * the results are written to build/live-lists.txt.
 */
class LiveListsTest {

    @Test fun realListsLoadAndBlockTheTestDomains() {
        assumeTrue(System.getProperty("liveLists") == "1")
        val report = File("build/live-lists.txt").apply { parentFile.mkdirs(); writeText("") }
        fun log(s: String) { println(s); report.appendText(s + "\n") }

        val cats = BlocklistConfig.parse(File("src/main/assets/blocklists.json").readText())
        val sets = HashMap<String, DomainSet>()
        for (c in cats) {
            val b = DomainSet.Builder()
            for (src in c.sources) {
                val conn = URL(src).openConnection()
                conn.setRequestProperty("User-Agent", "WebBlock")
                try {
                    ListParser.read(conn.getInputStream().bufferedReader(), b, 30L * 1024 * 1024)
                } catch (e: Safety.UnsafeListException) {
                    log("${c.id}: REJECTED, would block ${e.domain} ($src)")
                    throw e
                }
            }
            for (d in c.extra) b.add(d)
            val set = b.build()
            sets[c.id] = set
            log("${c.id}: ${set.size} domains")
            assertTrue("${c.id} looks broken", set.size > 1000)
        }

        val lists = cats.map { it.id to sets.getValue(it.id) }
        val checks = listOf(
            "doubleclick.net" to "ads", "ad.doubleclick.net" to "ads", "googlesyndication.com" to "ads",
            "pagead2.googlesyndication.com" to "ads",
            "nudity.testcategory.com" to "nsfw", "pornhub.com" to "nsfw",
            "wikipedia.org" to null, "github.com" to null, "www.google.com" to null, "web.de" to null,
        )
        var ok = true
        for ((host, want) in checks) {
            val got = Matcher.blockedBy(host, lists, emptySet())
            val pass = got == want
            if (!pass) ok = false
            log("${if (pass) "OK  " else "FAIL"} $host -> ${got ?: "allowed"} (expected ${want ?: "allowed"})")
        }
        assertTrue("Some checks failed, see build/live-lists.txt", ok)
    }
}
