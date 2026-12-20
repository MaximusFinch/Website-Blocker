package app.siteblocker.adblock

import android.content.Context
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/**
 * The filter lists (categories from assets/blocklists.json) on the phone:
 * switched on/off, downloaded, stored, loaded and asked "is this host blocked?".
 *
 * Each category is stored as its own file (list_<id>.bin, see [DomainSet]) and is
 * downloaded again once a week. When a download fails, the stored list stays active.
 * Only the domain names are kept from a download – nothing in it is ever run.
 */
object Blocklists {
    const val ADS = "ads"

    private const val CONFIG = "blocklists.json"
    private const val MAX_BYTES = 30L * 1024 * 1024     // per source
    private const val WEEK = 7L * 24 * 60 * 60 * 1000
    private const val MIN_DOMAINS = 1000

    @Volatile private var config: List<Category>? = null
    /** Loaded lists of the categories that are on, in the order of the config. */
    @Volatile private var active: List<Pair<String, DomainSet>> = emptyList()
    private val loaded = ConcurrentHashMap<String, DomainSet>()
    @Volatile private var allow: Set<String>? = null
    private val busy = AtomicBoolean(false)
    private val downloadLock = Any()
    @Volatile private var lastMaintain = 0L
    @Volatile private var again = false

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("config", Context.MODE_PRIVATE)
    private fun file(ctx: Context, id: String) = File(ctx.filesDir, "list_$id.bin")

    fun categories(ctx: Context): List<Category> = config ?: synchronized(this) {
        config ?: BlocklistConfig.parse(
            ctx.applicationContext.assets.open(CONFIG).bufferedReader().use { it.readText() }
        ).also { config = it }
    }

    fun category(ctx: Context, id: String) = categories(ctx).firstOrNull { it.id == id }

    fun isOn(ctx: Context, c: Category) = prefs(ctx).getBoolean("list_${c.id}_on", c.defaultOn)

    fun setOn(ctx: Context, c: Category, on: Boolean) {
        prefs(ctx).edit().putBoolean("list_${c.id}_on", on).apply()
        updateActive(ctx)
        if (on) maintain(ctx, force = true)
    }

    /** Number of domains in the stored list of [id] (also when it isn't loaded). */
    fun count(ctx: Context, id: String) = prefs(ctx).getInt("list_${id}_count", 0)

    /** When the list of [id] was last downloaded (0 = never). */
    fun lastUpdate(ctx: Context, id: String) = prefs(ctx).getLong("list_${id}_updated", 0)

    private fun needsUpdate(ctx: Context, id: String) =
        !file(ctx, id).exists() || System.currentTimeMillis() - lastUpdate(ctx, id) > WEEK

    /** Is a list that also blocks in browsers on and loaded? */
    fun browserListsActive(ctx: Context): Boolean {
        val cats = categories(ctx)
        return active.any { (id, _) -> cats.firstOrNull { it.id == id }?.browser == true }
    }

    // ---------- Is it blocked? ----------

    /** The category that blocks [host] (DNS), or null. */
    fun match(ctx: Context, host: String): Category? {
        val id = Matcher.blockedBy(host, active, allowSet(ctx)) ?: return null
        return category(ctx, id)
    }

    /** The browser category that blocks the site in this address bar text, or null. */
    fun matchUrl(ctx: Context, url: String): Category? {
        val cats = categories(ctx)
        val lists = active.filter { (id, _) -> cats.firstOrNull { it.id == id }?.browser == true }
        if (lists.isEmpty()) return null
        var s = url.trim().lowercase()
        s = s.substringAfter("://")
        val host = s.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
        if (host.isEmpty() || ' ' in host || '.' !in host) return null
        val id = Matcher.blockedBy(host, lists, allowSet(ctx)) ?: return null
        return cats.firstOrNull { it.id == id }
    }

    // ---------- Allowlist ----------

    private fun allowSet(ctx: Context): Set<String> = allow ?: synchronized(this) {
        allow ?: readAllow(ctx).toSet().also { allow = it }
    }

    private fun readAllow(ctx: Context) =
        prefs(ctx).getString("allowlist", "").orEmpty().lines().filter { it.isNotBlank() }

    /** Domains that are never blocked (with their subdomains), sorted. */
    fun allowlist(ctx: Context): List<String> = readAllow(ctx).sorted()

    /** Adds a domain to the allowlist. Returns the cleaned domain, or null if it isn't one. */
    fun allowAdd(ctx: Context, input: String): String? {
        var s = input.trim().lowercase().substringAfter("://")
        s = s.substringBefore('/').substringBefore('?').substringBefore(':').removePrefix("www.")
        val d = ListParser.cleanDomain(s) ?: return null
        saveAllow(ctx, (readAllow(ctx) + d).toSortedSet().toList())
        return d
    }

    fun allowRemove(ctx: Context, domain: String) = saveAllow(ctx, readAllow(ctx) - domain)

    private fun saveAllow(ctx: Context, list: List<String>) {
        prefs(ctx).edit().putString("allowlist", list.joinToString("\n")).apply()
        allow = list.toSet()
    }

    // ---------- Loading and downloading ----------

    private fun updateActive(ctx: Context) {
        active = categories(ctx).filter { isOn(ctx, it) }.mapNotNull { c -> loaded[c.id]?.let { c.id to it } }
    }

    /** Loads the stored list of [id]. */
    private fun load(ctx: Context, id: String) {
        val f = file(ctx, id)
        if (!f.exists() && id == ADS) migrateOldList(ctx, f)
        if (!f.exists()) return
        try {
            loaded[id] = DataInputStream(BufferedInputStream(f.inputStream(), 65536)).use { DomainSet.read(it) }
        } catch (_: Exception) {
            f.delete()   // downloaded again next time
        }
    }

    /** Version 1.29 and older had one ad list (StevenBlack) in the same format: use it until the new one is there. */
    private fun migrateOldList(ctx: Context, target: File) {
        File(ctx.filesDir, "adblock_hosts.txt").delete()   // text format of 1.24
        val old = File(ctx.filesDir, "adblock_hashes.bin")
        if (!old.exists()) return
        if (old.renameTo(target)) {
            // Updated "never", so the new lists are downloaded right away
            prefs(ctx).edit().putInt("list_${ADS}_count", prefs(ctx).getInt("adblock_domains", 0)).apply()
        }
    }

    /**
     * Downloads all sources of [c] and replaces its stored list. Returns the number
     * of domains. Throws (and keeps the old list) when a source can't be downloaded,
     * looks broken or would block an important site ([Safety.UnsafeListException]).
     */
    fun download(ctx: Context, c: Category): Int = synchronized(downloadLock) {
        val builder = DomainSet.Builder()
        for (src in c.sources) {
            val conn = URL(src).openConnection() as HttpsURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "WebBlock")
            try {
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                ListParser.read(conn.inputStream.bufferedReader(), builder, MAX_BYTES)
            } finally {
                conn.disconnect()
            }
        }
        if (builder.added < MIN_DOMAINS) throw IOException("The list looks broken")
        for (d in c.extra) builder.add(d)
        val set = builder.build()

        val target = file(ctx, c.id)
        val tmp = File(ctx.filesDir, "list_${c.id}.tmp")
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 65536)).use { set.write(it) }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("Couldn't save the list")
        }
        loaded[c.id] = set
        prefs(ctx).edit()
            .putInt("list_${c.id}_count", set.size)
            .putLong("list_${c.id}_updated", System.currentTimeMillis())
            .apply()
        updateActive(ctx)
        set.size
    }

    /**
     * In the background: loads the lists that are on and downloads missing or
     * week-old ones. Runs at most every 6 hours unless [force]d; never twice at once.
     */
    fun maintain(ctx: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastMaintain != 0L && now - lastMaintain < 6 * 60 * 60 * 1000L) return
        if (!busy.compareAndSet(false, true)) { if (force) again = true; return }
        lastMaintain = now
        val app = ctx.applicationContext
        Thread({
            try {
                for (c in categories(app)) {
                    if (!isOn(app, c)) continue
                    if (!loaded.containsKey(c.id)) { load(app, c.id); updateActive(app) }
                    if (needsUpdate(app, c.id)) try { download(app, c) } catch (_: Exception) {}
                }
                updateActive(app)
            } catch (_: Exception) {
            } finally {
                busy.set(false)
                if (again) { again = false; maintain(app, force = true) }
            }
        }, "blocklists").start()
    }

    /** Is [maintain] working right now (loading or downloading)? */
    val isBusy get() = busy.get()
}
