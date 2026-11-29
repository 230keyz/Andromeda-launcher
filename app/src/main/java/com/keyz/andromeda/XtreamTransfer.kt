package com.keyz.andromeda

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.Base64

/**
 * A form on the TV for the Sports Hub's playlists, open for ten minutes or until the user leaves the QR screen: the
 * phone fills in a provider's Xtream details (server, username, password, an optional name), and each one sent is
 * added. Same shape as [TmdbKeyTransfer].
 */
internal class XtreamTransfer(address: InetAddress, private val receive: (Xtream.Provider) -> Unit) {
    private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
    private val server = ServerSocket(0, 2, address)
    private val host = "${address.hostAddress}:${server.localPort}"
    val url = "http://$host/$token"

    init {
        Thread(::serve, "xtream-transfer").start()
    }

    fun stop() = server.close()

    private fun serve() {
        val expires = System.nanoTime() + 600_000_000_000L
        server.use {
            while (!it.isClosed) {
                val remaining = (expires - System.nanoTime()) / 1_000_000
                if (remaining <= 0) return
                val client = try {
                    it.soTimeout = remaining.toInt()
                    it.accept()
                } catch (_: IOException) {
                    return
                }
                try {
                    client.use { s ->
                        s.soTimeout = minOf(5_000, remaining.toInt())
                        handle(s.getInputStream().buffered(), s.getOutputStream(), expires)
                    }
                } catch (_: IOException) {
                    // A stalled or disconnected phone does not consume the pairing session.
                }
            }
        }
    }

    private fun handle(input: InputStream, output: OutputStream, expires: Long) {
        val request = readLine(input) ?: return
        val headers = mutableMapOf<String, String>()
        var complete = false
        repeat(24) {
            if (!complete) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) complete = true
                else headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
            }
        }
        if (!complete || headers["host"] != host) return
        when (request) {
            "GET /$token HTTP/1.1" -> reply(output, "200 OK", "Add a playlist", FORM)
            "POST /$token HTTP/1.1" -> {
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                val validForm = headers["origin"] == "http://$host" && length in 1..4096 &&
                    headers["content-type"] == "application/x-www-form-urlencoded"
                val body = if (validForm) ByteArray(length) { input.read().toByte() }.decodeToString() else ""
                val form = body.split('&').associate { kv -> kv.substringBefore('=') to java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8") }
                val found = Xtream.Provider(form["server"].orEmpty().trim(), form["username"].orEmpty().trim(),
                    form["password"].orEmpty(), form["name"].orEmpty().trim().take(60))
                    .takeIf { hubXtreamServer(it.server).substringAfter("://").isNotEmpty() && it.user.isNotEmpty() && it.pass.isNotEmpty() }
                    ?: hubXtreamLink(form["server"].orEmpty())?.let { (sv, u, pw) -> Xtream.Provider(sv, u, pw, form["name"].orEmpty().trim().take(60)) }
                if (found == null || server.isClosed || System.nanoTime() >= expires) {
                    return reply(output, "400 Bad Request", "Playlist not added",
                        """<p>Fill in the server address, username and password.</p><a href="/$token">Back to the form</a>""")
                }
                receive(found)
                reply(output, "200 OK", "Playlist added",
                    """<p>It's on the TV now. <a href="/$token">Add another provider</a>, or select <strong>Done</strong> on the TV.</p>""")
            }
            else -> reply(output, "404 Not Found", "Code unavailable", "<p>Scan the code on the TV.</p>")
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        repeat(1024) {
            when (val c = input.read()) {
                -1 -> return null
                '\n'.code -> return line.toString().trimEnd('\r')
                else -> line.append(c.toChar())
            }
        }
        return null
    }

    private fun reply(out: OutputStream, status: String, title: String, body: String) {
        val bytes = """
            <!doctype html>
            <html lang="en">
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>$title · Andromeda</title>
            <style>$STYLE</style>
            <main>
              <p class="brand">Andromeda Sports Hub</p>
              <h1>$title</h1>
              $body
            </main>
            </html>
        """.encodeToByteArray()
        out.write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n" +
            "Referrer-Policy: same-origin\r\nContent-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").encodeToByteArray())
        out.write(bytes)
        out.flush()
    }

    private companion object {
        const val FORM = """
            <p>Type the same Xtream details your IPTV app uses. Add one provider at a time.</p>
            <form method="post">
              <label for="server">Server address</label>
              <input id="server" name="server" type="text" inputmode="url" required placeholder="http://example.tv:8080" autocomplete="off" autocapitalize="none" spellcheck="false">
              <label for="username" style="margin-top:12px">Username</label>
              <input id="username" name="username" type="text" required autocomplete="off" autocapitalize="none" spellcheck="false">
              <label for="password" style="margin-top:12px">Password</label>
              <input id="password" name="password" type="password" required autocomplete="off">
              <label for="name" style="margin-top:12px">Playlist name (optional)</label>
              <input id="name" name="name" type="text" maxlength="60" autocomplete="off">
              <button>Send to TV</button>
            </form>
            <p class="connection">Use trusted Wi-Fi. The connection to the TV is unencrypted.</p>
        """

        const val STYLE = """
            :root {
              color-scheme: light dark;
              font: 16px/1.5 system-ui, sans-serif;
              --ground: #e5effb;
              --halo: #bcd7f3;
              --ink: #0d2540;
              --muted: #37516a;
              --glass: rgba(250, 253, 255, .8);
              --line: #afc1d5;
              --field: #f6faff;
              --button: #0d2540;
              --button-ink: #fff;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --ground: #0f1c33;
                --halo: #304d6c;
                --ink: #f4f8ff;
                --muted: #c0cede;
                --glass: rgba(24, 40, 62, .9);
                --line: #637b96;
                --field: #192b43;
                --button: #f4f8ff;
                --button-ink: #0d2540;
              }
            }
            * { box-sizing: border-box; }
            body {
              margin: 0;
              min-height: 100vh;
              min-height: 100svh;
              padding: 24px 16px;
              display: grid;
              place-items: center;
              background: radial-gradient(ellipse at 28% 12%, var(--halo), transparent 72%), var(--ground);
              color: var(--ink);
            }
            main {
              width: min(100%, 400px);
              padding: 28px;
              border: 1px solid var(--line);
              border-radius: 26px;
              background: var(--glass);
              box-shadow: 0 22px 50px -20px rgba(8, 22, 40, .4), inset 0 1px rgba(255, 255, 255, .18);
              backdrop-filter: blur(20px);
            }
            h1 { margin: 8px 0 12px; font-size: 1.75rem; line-height: 1.12; letter-spacing: -.035em; }
            p { margin: 0 0 20px; color: var(--muted); }
            main > :last-child { margin-bottom: 0; }
            a { color: var(--ink); text-underline-offset: 3px; }
            .brand, label { color: var(--ink); font-size: .875rem; font-weight: 650; }
            .brand { margin-bottom: 18px; }
            label { display: block; margin-bottom: 6px; }
            input, button { width: 100%; min-height: 48px; padding: 10px 14px; font: inherit; }
            input { border: 1px solid var(--line); border-radius: 12px; background: var(--field); color: var(--ink); }
            button {
              margin-top: 12px;
              border: 0;
              border-radius: 999px;
              background: var(--button);
              color: var(--button-ink);
              font-weight: 650;
              cursor: pointer;
            }
            :focus-visible { outline: 2px solid var(--ink); outline-offset: 3px; }
            .connection { margin: 16px 0 0; font-size: .8125rem; }
        """
    }
}
