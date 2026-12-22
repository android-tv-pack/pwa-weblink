package app.hermes.webapps

import android.os.SystemClock
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * A tiny web page on the TV's address, so a link can be pasted from a phone or computer instead of typed with a remote.
 * It does nothing, and tells nothing, without the code shown on the TV: others on the network can open the page too, and a
 * website open on a phone could otherwise send the form by itself.
 */
class PhoneServer(private val port: Int, private val names: () -> List<String>, private val onUrl: (String) -> String) {
    @Volatile private var ss: ServerSocket? = null
    @Volatile private var stopped = false
    private val pool = Executors.newFixedThreadPool(4)
    /** new each time the page is offered */
    val code: String = "%06d".format(SecureRandom().nextInt(1_000_000))
    private var wrong = 0
    private var closedUntil = 0L

    fun start() {
        Thread {
            try {
                val s = ServerSocket(port); ss = s
                if (stopped) s.close()
                while (!s.isClosed) { val c = s.accept(); try { pool.execute { handle(c) } } catch (_: Exception) { c.close() } }
            } catch (_: Exception) { }
        }.apply { isDaemon = true }.start()
    }

    fun stop() { stopped = true; try { ss?.close() } catch (_: Exception) {}; ss = null; pool.shutdown() }

    private enum class Answer { RIGHT, WRONG, WAIT }

    /** five wrong codes, and none is looked at for a minute */
    @Synchronized private fun check(given: String): Answer {
        val now = SystemClock.elapsedRealtime()
        if (now < closedUntil) return Answer.WAIT
        if (given.filter { it.isDigit() } == code) { wrong = 0; return Answer.RIGHT }
        if (++wrong >= 5) { wrong = 0; closedUntil = now + 60_000 }
        return Answer.WRONG
    }

    private fun line(i: InputStream): String? {
        val b = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (b.isEmpty()) null else b.toString()
            if (c == 10) return b.toString().trimEnd('\r')
            if (b.length >= 4096) return null
            b.append(c.toChar())
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 5000
            val i = c.getInputStream().buffered()
            val first = line(i) ?: return
            var length = 0
            for (n in 0..60) {
                val h = line(i) ?: return
                if (h.isEmpty()) break
                if (h.startsWith("content-length:", true)) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            var msg = ""; var given = ""; var url = ""; var paired = false
            if (first.startsWith("POST ") && length in 1..8192) {
                val b = ByteArray(length); var n = 0
                while (n < length) { val r = i.read(b, n, length - n); if (r < 0) return; n += r }
                val form = String(b, Charsets.UTF_8).split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
                given = form["code"].orEmpty().take(20); url = form["url"].orEmpty()
                when (check(given)) {
                    Answer.RIGHT -> { paired = true; msg = if (url.isBlank()) "Enter a link" else onUrl(url).also { url = "" } }
                    Answer.WRONG -> { msg = "That is not the code on the TV"; given = "" }
                    Answer.WAIT -> { msg = "Too many wrong codes. Try again in a minute"; given = "" }
                }
            }
            val list = if (paired) "<h3>On the TV now</h3><ul>" + names().joinToString("") { "<li>${esc(it)}</li>" } + "</ul>" else ""
            val html = "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'><meta charset=utf-8><title>Web Apps</title>" +
                "<style>body{font-family:-apple-system,sans-serif;background:#0b1020;color:#fff;max-width:560px;margin:0 auto;padding:28px}" +
                "input{width:100%;box-sizing:border-box;font-size:18px;padding:14px;border-radius:12px;border:0;margin:6px 0 16px}" +
                "button{font-size:18px;padding:14px 22px;border:0;border-radius:12px;background:#4dd0e1;color:#06202a;font-weight:600}" +
                ".m{background:#1b2a4a;border-radius:12px;padding:12px;margin:12px 0}li{margin:4px 0}h1{font-weight:300}</style></head><body>" +
                "<h1>Web Apps on your TV</h1><form method=post action=/ autocomplete=off>" +
                "<label>Code shown on the TV<input name=code inputmode=numeric maxlength=7 value='${esc(given)}'></label>" +
                "<label>Link<input name=url placeholder='https://… or example.com' value='${esc(url)}'></label><button>Add to the TV</button></form>" +
                (if (msg.isNotEmpty()) "<div class=m>${esc(msg)}</div>" else "") + list + "</body></html>"
            val b = html.toByteArray()
            val o = c.getOutputStream()
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").toByteArray())
            o.write(b); o.flush()
        } catch (_: Exception) { } finally { try { c.close() } catch (_: Exception) {} }
    }
}
