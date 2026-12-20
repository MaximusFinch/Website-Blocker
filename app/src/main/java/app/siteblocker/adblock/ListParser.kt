package app.siteblocker.adblock

import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

// Plain Kotlin without Android classes, so it can be tested on the computer
// (app/src/test). The Android side is in Blocklists.kt.

/** One category from assets/blocklists.json. */
data class Category(
    val id: String,
    val name: String,
    val description: String,
    val defaultOn: Boolean,
    /** Can't be turned off, and no exceptions can be added, while Alpha mode is on. */
    val alphaLock: Boolean,
    /** Also shows the block screen in browsers (works without the VPN). */
    val browser: Boolean,
    /** Counted separately and never listed under "most blocked". */
    val hideDomains: Boolean,
    val sources: List<String>,
    /** Own entries added to the downloaded list (e.g. a test domain). */
    val extra: List<String> = emptyList(),
)

object BlocklistConfig {
    private val idRegex = Regex("^[a-z0-9_]{1,32}$")

    fun parse(json: String): List<Category> {
        val arr = org.json.JSONObject(json).getJSONArray("categories")
        val list = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val src = o.getJSONArray("sources")
            Category(
                id = o.getString("id"),
                name = o.getString("name"),
                description = o.optString("description", ""),
                defaultOn = o.optBoolean("enabled_by_default", false),
                alphaLock = o.optBoolean("locked_by_alpha_mode", false),
                browser = o.optBoolean("block_in_browser", false),
                hideDomains = o.optBoolean("hide_domains_in_stats", false),
                sources = (0 until src.length()).map { src.getString(it) },
                extra = o.optJSONArray("extra_domains")?.let { e -> (0 until e.length()).map { e.getString(it) } }.orEmpty(),
            )
        }
        for (c in list) {
            require(idRegex.matches(c.id)) { "Bad category id: ${c.id}" }
            require(c.sources.isNotEmpty() && c.sources.all { it.startsWith("https://") }) {
                "Category ${c.id}: sources must be https:// addresses"
            }
            for (d in c.extra) require(ListParser.cleanDomain(d) == d && !Safety.wouldCutOff(d)) {
                "Category ${c.id}: bad extra domain $d"
            }
        }
        require(list.map { it.id }.toSet().size == list.size) { "Category ids must be unique" }
        return list
    }
}

object ListParser {
    private val domainRegex = Regex("^[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)+$")
    private val notDomains = setOf(
        "localhost", "localhost.localdomain", "local", "broadcasthost",
        "ip6-localhost", "ip6-loopback", "0.0.0.0",
    )
    /** Addresses that mean "nowhere" in hosts files; other addresses are redirects and skipped. */
    private val sinkholes = setOf("0.0.0.0", "127.0.0.1", "::", "::1", "0")

    /** A valid domain in lower case, or null (also for "com", IP addresses, localhost). */
    fun cleanDomain(raw: String): String? {
        var d = raw.trim().lowercase().trimEnd('.')
        if (d.startsWith("*.")) d = d.substring(2)
        if (d.length > 253 || d in notDomains || !domainRegex.matches(d)) return null
        // An IP address like 1.2.3.4 is not a domain
        if (d.all { it.isDigit() || it == '.' }) return null
        return d
    }

    /**
     * Calls [out] for each domain on one line of a list. Understands:
     *  - plain domains: "example.com" (also "*.example.com")
     *  - hosts files: "0.0.0.0 example.com", "127.0.0.1 a.com b.com"
     *  - adblock lines: "||example.com^" (with or without "$important")
     * Comments ("#", "!"), empty lines, headers and rules that need a browser
     * (paths, wildcards, exceptions "@@") are skipped.
     */
    fun parseLine(line: String, out: (String) -> Unit) {
        val s = line.trim()
        if (s.isEmpty() || s[0] == '#' || s[0] == '!' || s[0] == '[' || s.startsWith("@@")) return

        if (s.startsWith("||")) {
            val end = s.indexOf('^')
            if (end < 0) return
            val opts = s.substring(end + 1)
            if (opts.isNotEmpty() && opts != "\$important" && opts != "|") return
            cleanDomain(s.substring(2, end))?.let(out)
            return
        }

        val clean = s.substringBefore('#').trim()
        if (clean.isEmpty()) return
        val parts = clean.split(' ', '\t').filter { it.isNotEmpty() }
        if (parts.size == 1) {
            cleanDomain(parts[0])?.let(out)
            return
        }
        if (parts[0] !in sinkholes) return
        for (p in parts.drop(1)) cleanDomain(p)?.let(out)
    }

    /**
     * Reads a whole list into [into]. Throws when the list is larger than [maxBytes]
     * or would block an important site ([Safety.UnsafeListException]).
     */
    fun read(reader: BufferedReader, into: DomainSet.Builder, maxBytes: Long) {
        var bytes = 0L
        reader.useLines { lines ->
            for (line in lines) {
                bytes += line.length + 1
                if (bytes > maxBytes) throw IOException("List too large")
                parseLine(line) { d ->
                    if (Safety.wouldCutOff(d)) throw Safety.UnsafeListException(d)
                    into.add(d)
                }
            }
        }
    }

    /** 64-bit FNV-1a hash of host[from until host.length]. */
    fun hash(host: String, from: Int): Long {
        var h = -0x340d631b7bdddcdbL          // 0xcbf29ce484222325
        for (i in from until host.length) {
            h = h xor host[i].code.toLong()
            h *= 0x100000001b3L
        }
        return h
    }

    /**
     * Calls [check] with the start of the host and of each parent domain
     * ("a.b.example.com" -> a.b.example.com, b.example.com, example.com), never a
     * bare top-level domain like "com". Stops when [check] returns true.
     */
    inline fun anySuffix(host: String, check: (from: Int) -> Boolean): Boolean {
        var from = 0
        while (true) {
            if (check(from)) return true
            val dot = host.indexOf('.', from)
            if (dot < 0) return false
            from = dot + 1
            if (host.indexOf('.', from) < 0) return false
        }
    }

    /** "Sub.Example.com." -> "sub.example.com". */
    fun normalizeHost(host: String): String {
        val h = if (host.endsWith('.')) host.substring(0, host.length - 1) else host
        return if (h.any { it in 'A'..'Z' }) h.lowercase() else h
    }
}

/**
 * Domains of one list, each stored as a 64-bit hash in a sorted array: about 8 bytes
 * per domain (300,000 domains ≈ 2.4 MB) and a lookup is a binary search.
 */
class DomainSet private constructor(private val hashes: LongArray) {

    val size get() = hashes.size

    /** Is this host or one of its parent domains in the list? [host] must be normalized. */
    fun matches(host: String): Boolean {
        val h = hashes
        if (h.isEmpty()) return false
        return ListParser.anySuffix(host) { from -> java.util.Arrays.binarySearch(h, ListParser.hash(host, from)) >= 0 }
    }

    fun write(out: DataOutputStream) {
        out.writeInt(hashes.size)
        for (v in hashes) out.writeLong(v)
    }

    /** Collects domains while a list is read; duplicates are removed by [build]. */
    class Builder {
        private var arr = LongArray(1 shl 16)
        private var n = 0
        val added get() = n

        fun add(domain: String) {
            if (n == arr.size) {
                if (n >= MAX) throw IOException("List has too many entries")
                arr = arr.copyOf(minOf(n * 2, MAX))
            }
            arr[n++] = ListParser.hash(domain, 0)
        }

        fun build(): DomainSet {
            val a = arr.copyOf(n)
            a.sort()
            var k = 0
            for (i in a.indices) if (k == 0 || a[i] != a[k - 1]) a[k++] = a[i]
            return DomainSet(a.copyOf(k))
        }
    }

    companion object {
        const val MAX = 5_000_000
        val EMPTY = DomainSet(LongArray(0))

        fun read(input: DataInputStream): DomainSet {
            val n = input.readInt()
            if (n < 0 || n > MAX) throw IOException("Broken list")
            val a = LongArray(n) { input.readLong() }
            for (i in 1 until n) if (a[i] <= a[i - 1]) throw IOException("Broken list")
            return DomainSet(a)
        }
    }
}

/**
 * Important sites that are never blocked, whatever a list says: Android's connection
 * check and push messages, big everyday sites, and the lists' own download address
 * (so a bad list can always be replaced). A downloaded list that blocks one of them
 * (or a parent domain like gstatic.com) is treated as broken or tampered with and
 * thrown away; the old list stays active.
 */
object Safety {
    val neverBlock = setOf(
        "google.com", "www.google.com", "accounts.google.com", "play.google.com",
        "mtalk.google.com", "clients3.google.com",
        "connectivitycheck.gstatic.com", "connectivitycheck.android.com",
        "www.gstatic.com", "fonts.gstatic.com",
        "android.googleapis.com", "play.googleapis.com", "fcm.googleapis.com",
        "www.googleapis.com", "firebaseinstallations.googleapis.com",
        "youtube.com", "www.youtube.com", "m.youtube.com", "youtubei.googleapis.com", "i.ytimg.com",
        "whatsapp.com", "www.whatsapp.com", "web.whatsapp.com", "g.whatsapp.net", "mmg.whatsapp.net",
        "github.com", "raw.githubusercontent.com", "objects.githubusercontent.com",
        "wikipedia.org", "en.wikipedia.org", "de.wikipedia.org",
        "microsoft.com", "login.microsoftonline.com", "outlook.office.com", "teams.microsoft.com",
        "apple.com", "icloud.com", "amazon.com", "amazon.de", "paypal.com",
        "instagram.com", "www.instagram.com", "facebook.com", "www.facebook.com",
        "cloudflare.com", "one.one.one.one", "dns.google",
    )

    /** Every entry of [neverBlock] and its parent domains (without the bare TLD). */
    private val cutOff: Set<String> = HashSet<String>().apply {
        for (n in neverBlock) ListParser.anySuffix(n) { from -> add(n.substring(from)); false }
    }

    /** Would blocking [domain] also block an important site? */
    fun wouldCutOff(domain: String) = domain in cutOff

    class UnsafeListException(val domain: String) : IOException("The downloaded list would block $domain")
}

/** Decides which list blocks a host. */
object Matcher {
    /**
     * Id of the first list in [lists] that blocks [host], or null. Hosts on the
     * [allow]list (or below an allowed domain) and important sites are never blocked.
     */
    fun blockedBy(host: String, lists: List<Pair<String, DomainSet>>, allow: Set<String>): String? {
        if (lists.isEmpty()) return null
        val h = ListParser.normalizeHost(host)
        if (h in Safety.neverBlock) return null
        if (allow.isNotEmpty() && ListParser.anySuffix(h) { from -> h.substring(from) in allow }) return null
        for ((id, set) in lists) if (set.matches(h)) return id
        return null
    }
}
