package app.siteblocker.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class BlocklistTest {

    private fun set(vararg lines: String): DomainSet {
        val b = DomainSet.Builder()
        ListParser.read(lines.joinToString("\n").reader().buffered(), b, 1_000_000)
        return b.build()
    }

    private val ads = set(
        "# HaGeZi style comment",
        "doubleclick.net",
        "googlesyndication.com",
        "0.0.0.0 tracker.example-ads.com",
    )
    private val nsfw = set("! adblock comment", "||nudity.testcategory.com^", "pornhub.com")
    private val lists = listOf("ads" to ads, "nsfw" to nsfw)

    @Test fun blocksAdDomainAndSubdomains() {
        assertEquals("ads", Matcher.blockedBy("doubleclick.net", lists, emptySet()))
        assertEquals("ads", Matcher.blockedBy("ad.doubleclick.net", lists, emptySet()))
        assertEquals("ads", Matcher.blockedBy("Stats.G.DoubleClick.net.", lists, emptySet()))
        assertEquals("ads", Matcher.blockedBy("tracker.example-ads.com", lists, emptySet()))
        assertNull(Matcher.blockedBy("example-ads.com", lists, emptySet()))   // only the subdomain is listed
        assertNull(Matcher.blockedBy("notdoubleclick.net", lists, emptySet()))
        assertNull(Matcher.blockedBy("example.org", lists, emptySet()))
    }

    @Test fun blocksNsfwTestDomain() {
        assertEquals("nsfw", Matcher.blockedBy("nudity.testcategory.com", lists, emptySet()))
        assertEquals("nsfw", Matcher.blockedBy("www.nudity.testcategory.com", lists, emptySet()))
        assertEquals("nsfw", Matcher.blockedBy("de.pornhub.com", lists, emptySet()))
        assertNull(Matcher.blockedBy("testcategory.com", lists, emptySet()))
        // Category switched off = not in the active lists
        assertNull(Matcher.blockedBy("nudity.testcategory.com", listOf("ads" to ads), emptySet()))
    }

    @Test fun allowlistException() {
        val allow = setOf("pagead2.googlesyndication.com")
        assertNull(Matcher.blockedBy("pagead2.googlesyndication.com", lists, allow))
        assertNull(Matcher.blockedBy("x.pagead2.googlesyndication.com", lists, allow))
        assertEquals("ads", Matcher.blockedBy("tpc.googlesyndication.com", lists, allow))
        assertEquals("ads", Matcher.blockedBy("googlesyndication.com", lists, allow))
    }

    @Test fun parsesAllFormatsAndSkipsJunk() {
        val found = ArrayList<String>()
        for (line in listOf(
            "# comment", "! comment", "", "   ", "[Adblock Plus 2.0]",
            "0.0.0.0 a.com", "127.0.0.1 b.com c.com # inline", "::1 d.com",
            "e.com", "*.f.com", "||g.com^", "||h.com^\$important",
            "||i.com^\$third-party", "@@||j.com^", "||k.com/path^", "/banner/*",
            "192.168.1.1 redirect.com", "0.0.0.0 localhost", "com", "1.2.3.4", "bad_domain-.com",
            "UPPER.Example.COM.",
        )) ListParser.parseLine(line) { found += it }
        assertEquals(
            listOf("a.com", "b.com", "c.com", "d.com", "e.com", "f.com", "g.com", "h.com", "upper.example.com"),
            found,
        )
    }

    @Test fun removesDuplicates() {
        assertEquals(2, set("a.com", "a.com", "0.0.0.0 a.com", "||a.com^", "b.com").size)
    }

    @Test fun neverBlocksTopLevelDomainsOrImportantSites() {
        val com = set("com")          // not a domain, ignored
        assertEquals(0, com.size)
        assertFalse(Safety.wouldCutOff("example.com"))
        assertTrue(Safety.wouldCutOff("gstatic.com"))
        try {
            set("ads.example.com", "googleapis.com")
            fail("A list that blocks googleapis.com must be rejected")
        } catch (e: Safety.UnsafeListException) {
            assertEquals("googleapis.com", e.domain)
        }
        // Important sites are never blocked, even by a list that slipped through
        val bad = DomainSet.Builder().apply { add("www.google.com") }.build()
        assertNull(Matcher.blockedBy("www.google.com", listOf("x" to bad), emptySet()))
    }

    @Test fun storedListReadsBack() {
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).use { ads.write(it) }
        val back = DomainSet.read(java.io.DataInputStream(out.toByteArray().inputStream()))
        assertEquals(ads.size, back.size)
        assertTrue(back.matches("ad.doubleclick.net"))
    }

    @Test fun configFileIsValid() {
        val cats = BlocklistConfig.parse(File("src/main/assets/blocklists.json").readText())
        assertEquals(listOf("ads", "nsfw"), cats.map { it.id })
        val nsfwCat = cats[1]
        assertTrue(nsfwCat.alphaLock && nsfwCat.browser && nsfwCat.hideDomains && !nsfwCat.defaultOn)
        assertTrue(cats[0].defaultOn && !cats[0].alphaLock)
        assertTrue("nudity.testcategory.com" in nsfwCat.extra)
    }
}
