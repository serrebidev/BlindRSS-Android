package org.blindrss.android.settings
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request

// The identity feeds and article pages are fetched with, mirroring desktop's
// configurable browser identity for bot-protected sites (core/user_agents.py).
// Presets only; the app's own identity stays the default.
object FetchIdentity {
    val PRESETS = listOf(
        "BLINDRSS" to "BlindRSS",
        "CHROME_WINDOWS" to "Chrome on Windows",
        "CHROME_ANDROID" to "Chrome on Android",
        "FIREFOX" to "Firefox on Windows"
    )
    fun userAgent(preset: String): String = when (preset) {
        "CHROME_WINDOWS" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        "CHROME_ANDROID" -> "Mozilla/5.0 (Linux; Android 14; SM-X820) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        "FIREFOX" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
        else -> "BlindRSS-Android/1.0"
    }
    // The headers a feed/page fetch carries. Stored site cookies belong to the
    // sites the listener saved them for, never to the Wayback Machine: archive
    // fetches (CDX index and snapshots, automatic or manual) carry the
    // user-agent only, no Cookie and no other stored credential.
    // Fail closed: an address whose host cannot be read is treated as an
    // archive host, so a stored Cookie is never sent where the check failed.
    // OkHttp's parser is used first (it accepts what OkHttp will actually
    // request, e.g. a space in the path), java.net.URI as a fallback.
    fun isArchiveHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: try { java.net.URI(url).host } catch (_: Exception) { null }
        return host.isNullOrBlank() || isArchiveHostName(host)
    }
    // archive.org or any subdomain, trailing-dot (fully qualified) forms included.
    fun isArchiveHostName(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h == "archive.org" || h.endsWith(".archive.org")
    }
    fun requestHeaders(url: String, ua: String, cookies: String, archive: Boolean = false): List<Pair<String, String>> =
        if (cookies.isBlank() || archive || isArchiveHost(url)) listOf("User-Agent" to ua) else listOf("User-Agent" to ua, "Cookie" to cookies)
    // Every request the shared feed/page client actually sends, redirects
    // included (a network interceptor sees each hop), loses Cookie and
    // Authorization when it goes to archive.org: the initial-URL check above
    // cannot see a redirect into the Wayback Machine.
    fun stripArchiveCredentials(request: Request): Request =
        if (!isArchiveHostName(request.url.host)) request
        else request.newBuilder().removeHeader("Cookie").removeHeader("Authorization").build()
    val archiveCredentialStripper = Interceptor { chain -> chain.proceed(stripArchiveCredentials(chain.request())) }
    // Provider clients: a redirect to a different host than the one the call
    // was made to never carries the account's credential headers (OkHttp
    // strips only Authorization itself). Same-host requests are untouched.
    private val CREDENTIAL_HEADERS = listOf("Authorization", "X-Auth-Token", "Cookie")
    fun stripCrossHostCredentials(original: HttpUrl, request: Request): Request =
        if (original.host.lowercase().trimEnd('.') == request.url.host.lowercase().trimEnd('.')) request
        else request.newBuilder().apply { CREDENTIAL_HEADERS.forEach { removeHeader(it) } }.build()
    val crossHostCredentialStripper = Interceptor { chain -> chain.proceed(stripCrossHostCredentials(chain.call().request().url, chain.request())) }
    // A pasted Cookie header is sent verbatim; strip anything that is not a
    // header-safe cookie string so a bad paste cannot break every fetch.
    fun sanitizeCookies(raw: String): String = raw.trim().replace(Regex("[\\r\\n]"), "").take(4096)
    // A cookies.txt (Netscape format, as browsers and the desktop export)
    // becomes a Cookie header: name=value pairs from every cookie line.
    fun netscapeToHeader(text: String): String {
        val pairs = mutableListOf<String>()
        for (line in text.lineSequence()) { val l = line.removePrefix("#HttpOnly_")
            if (l.startsWith("#") || l.isBlank()) continue
            val parts = l.split("\t"); if (parts.size < 7) continue
            val name = parts[5].trim(); val value = parts[6].trim()
            if (name.isNotEmpty()) pairs += "$name=$value" }
        return sanitizeCookies(pairs.joinToString("; "))
    }
}
