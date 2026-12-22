package app.hermes.webapps

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The privacy shield: a list of advertising, tracking and malware domains. The list is not part of the app: the TV fetches
 * it from its publisher (StevenBlack/hosts), keeps it, and looks for a newer one once a week.
 * Requests to those hosts are cancelled before they leave the TV, pop-ups to other sites are dropped,
 * and third-party cookies are refused. A site's own host is never blocked.
 */
object Shield {
    private const val LIST = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    private const val WEEK = 7 * 24 * 3600_000L
    /** fewer than this is not the list but an error page or half a file */
    private const val LEAST = 20_000
    /** on the list, but players and human checks do not work without them */
    private val needed = setOf("licensing.bitmovin.com", "challenges.cloudflare.com")

    @Volatile private var hosts: HashSet<String>? = null
    @Volatile private var ready = CountDownLatch(1)
    private var loading = false
    val blockedTotal = AtomicInteger(0)

    @Synchronized fun load(ctx: Context) {
        if (loading) return
        val f = File(ctx.applicationContext.filesDir, "blocklist.txt")
        val old = System.currentTimeMillis() - f.lastModified() !in 0..WEEK
        if (hosts != null && !old) return
        loading = true
        if (hosts == null) ready = CountDownLatch(1)
        val done = ready
        Thread {
            try {
                if (hosts == null && f.exists()) { hosts = read(f); if (hosts != null) done.countDown() }
                if (hosts == null || old) fetch(f)
            } catch (e: Exception) { Log.w("Shield", "no new list: ${e.javaClass.simpleName}") }
            synchronized(this) { loading = false }
            done.countDown()
        }.start()
    }

    private fun fetch(f: File) {
        val t = File(f.path + ".tmp")
        val c = URL(LIST).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            c.inputStream.use { i -> t.outputStream().use { o ->
                val b = ByteArray(32768); var all = 0
                while (true) { val n = i.read(b); if (n < 0) break; all += n; if (all > 20_000_000) throw java.io.IOException("too long"); o.write(b, 0, n) }
            } }
            val new = read(t) ?: throw java.io.IOException("not a list")
            if (t.renameTo(f)) hosts = new
        } finally { c.disconnect(); t.delete() }
    }

    /** lines of "0.0.0.0 host" */
    private fun read(f: File): HashSet<String>? {
        val set = HashSet<String>(130_000)
        f.bufferedReader().useLines { ls -> for (l in ls) {
            if (!l.startsWith("0.0.0.0 ")) continue
            val h = l.substring(8).substringBefore('#').trim().lowercase()
            if (h.any { it in 'a'..'z' } && '.' in h && h !in needed) set.add(h)
        } }
        return set.takeIf { it.size >= LEAST }
    }

    /** a page's first requests wait for the list, but never for long; only for threads that may wait */
    fun await() { if (hosts == null) try { ready.await(8, TimeUnit.SECONDS) } catch (_: InterruptedException) {} }

    /** what the shield really does now */
    fun state(): String = if (hosts != null) "On" else if (synchronized(this) { loading }) "On, fetching its list" else "On, but it has no list yet: ads are not blocked"

    /** "www.a.example.com" -> "example.com" (good enough here: no public-suffix list, so co.uk-style names keep three labels) */
    fun site(host: String): String {
        val p = host.lowercase().trimEnd('.').split('.')
        if (p.size <= 2) return p.joinToString(".")
        val two = p.takeLast(2).joinToString(".")
        return if (p[p.size - 2].length <= 3 && p.last().length == 2) p.takeLast(3).joinToString(".") else two
    }

    fun sameSite(a: String?, b: String?): Boolean = a != null && b != null && site(a) == site(b)

    /** true when [host] or one of its parent domains is on the list and it isn't the page's own site */
    fun isBlocked(host: String?, pageHost: String?): Boolean {
        val set = hosts ?: return false
        if (host.isNullOrEmpty()) return false
        val h = host.lowercase().trimEnd('.')
        if (pageHost != null && sameSite(h, pageHost)) return false
        var x = h
        while (true) {
            if (set.contains(x)) return true
            val i = x.indexOf('.')
            if (i < 0 || x.indexOf('.', i + 1) < 0 && x.length - i - 1 < 2) return false
            x = x.substring(i + 1)
            if (!x.contains('.')) return false
        }
    }
}
