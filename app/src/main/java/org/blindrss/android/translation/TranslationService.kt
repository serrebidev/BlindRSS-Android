package org.blindrss.android.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.blindrss.android.feed.FullText
import org.blindrss.android.settings.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Article translation, matching the desktop app's approach
// (core/translation.py in BlindRSS): opt-in, the user's own API key for the
// service they pick, a target language, temperature 0, chunked requests and
// fallback model candidates when the configured/default model is unavailable.
// Two deliberate differences from desktop, both for the audit's reasons: the
// API key is sent only in a header (never a URL query parameter, so it cannot
// leak into a spoken error or the crash log), and translation runs per reader
// block over the unstyled text, so presentation markers and link URLs are
// never sent to the service.

enum class TranslationProvider(
    val key: String,
    val label: String,
    val chatEndpoint: String?,
    val defaultModels: List<String>,
) {
    GROK("grok", "Grok (xAI)", "https://api.x.ai/v1/chat/completions",
        listOf("grok-4-1-fast-non-reasoning", "grok-4-fast-non-reasoning", "grok-3-mini", "grok-4-1-fast-reasoning", "grok-4-fast-reasoning", "grok-4-0709", "grok-3-fast", "grok-3", "grok-4", "grok-beta")),
    GROQ("groq", "Groq (LLaMA, Mistral)", "https://api.groq.com/openai/v1/chat/completions",
        listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "mixtral-8x7b-32768")),
    OPENAI("openai", "OpenAI (GPT)", "https://api.openai.com/v1/chat/completions",
        listOf("gpt-5-mini", "gpt-4.1-mini", "gpt-4o-mini", "gpt-4.1-nano")),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1/chat/completions",
        listOf("openrouter/free", "openrouter/auto")),
    GEMINI("gemini", "Gemini (Google)", null,
        listOf("gemini-3-flash-preview", "gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.0-flash-lite")),
    QWEN("qwen", "Qwen (Alibaba)", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
        listOf("qwen-mt-plus", "qwen-mt-flash", "qwen-mt-lite", "qwen-plus", "qwen-plus-latest", "qwen3.5-plus", "qwen-turbo"));

    companion object {
        fun fromKey(key: String): TranslationProvider =
            entries.firstOrNull { it.key == key.trim().lowercase() } ?: GROK

        // Qwen is OpenAI-compatible but region-locked; the desktop app tries
        // these endpoints in order.
        val QWEN_ENDPOINTS = listOf(
            "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            "https://dashscope-us.aliyuncs.com/compatible-mode/v1/chat/completions")
    }
}

// Holds a decrypted provider key. A plain class (not a data class) so a stray
// log of the config can never print the key through a generated toString.
class TranslationConfig(
    val provider: TranslationProvider,
    val targetLanguage: String,
    val model: String,
    val apiKey: String,
) {
    // Cache identity: provider plus the model actually used (blank = the
    // provider's default candidate list).
    val serviceId: String get() = "${provider.key}:${model.ifBlank { "default" }}"
    override fun toString(): String =
        "TranslationConfig(provider=${provider.key}, target=$targetLanguage, model=$model, apiKey=[redacted])"
}

class TranslationException(message: String) : Exception(message)

// One blocking POST, split out so tests can fake the network entirely.
fun interface TranslationTransport {
    fun post(url: String, headers: Map<String, String>, jsonBody: String): Pair<Int, String>
}

interface ChunkTranslator {
    suspend fun translateChunk(text: String, config: TranslationConfig): String
}

// Production transport: its own client, deliberately NOT the shared feed
// client. No HTTP cache (a translation POST must never be served from or
// written to the feed cache), no cookie jar (article-fetch cookies must never
// reach a translation service), bounded timeouts and a bounded response read.
object OkHttpTranslationTransport : TranslationTransport {
    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    override fun post(url: String, headers: Map<String, String>, jsonBody: String): Pair<Int, String> {
        val req = Request.Builder().url(url).post(jsonBody.toRequestBody("application/json".toMediaType())).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        return client.newCall(req).execute().use { r ->
            val src = r.body?.source()
            val body = if (src == null) "" else {
                val buf = okio.Buffer()
                src.read(buf, MAX_RESPONSE_BYTES.toLong())
                buf.readUtf8()
            }
            r.code to body
        }
    }
}

class ChatTranslationService(
    private val transport: TranslationTransport = OkHttpTranslationTransport,
) : ChunkTranslator {
    override suspend fun translateChunk(text: String, config: TranslationConfig): String {
        if (text.isBlank()) return ""
        return withContext(Dispatchers.IO) { translateChunkBlocking(text, config) }
    }

    // The code the service actually receives: a preset name or display
    // label stored by an older version resolves to its preset code here,
    // and a free-text value with no preset passes through unchanged.
    private fun cleanTarget(config: TranslationConfig): String =
        TranslationLanguages.codeFromUiText(config.targetLanguage)

    private fun modelsFor(config: TranslationConfig): List<String> =
        if (config.model.isNotBlank()) listOf(config.model.trim())
        else config.provider.defaultModels

    internal fun translateChunkBlocking(text: String, config: TranslationConfig): String {
        val apiKey = config.apiKey.trim()
        if (apiKey.isEmpty()) throw TranslationException(
            "No API key configured for ${config.provider.label}. Add one in Settings, Reading, Article translation.")
        val target = cleanTarget(config)
        val models = modelsFor(config)
        if (models.isEmpty()) throw TranslationException("No ${config.provider.label} translation models configured.")
        return when (config.provider) {
            TranslationProvider.GEMINI -> translateGemini(text, target, models, apiKey)
            TranslationProvider.QWEN -> translateQwen(text, target, models, apiKey, config)
            else -> translateChat(text, target, models, apiKey, config, config.provider.chatEndpoint!!)
        }
    }

    private fun scrub(msg: String, apiKey: String): String =
        if (apiKey.isEmpty()) msg else msg.replace(apiKey, "[redacted]")

    // Provider error text, trimmed and scrubbed: safe to announce and to land
    // in the crash log, unlike a raw body or a URL carrying a key.
    private fun errorDetail(code: Int, body: String, apiKey: String): String {
        var msg = ""
        try {
            val root = JSONObject(body)
            msg = root.optJSONObject("error")?.optString("message")?.ifBlank { null }
                ?: root.optString("message").ifBlank { root.optString("error") }
        } catch (_: Exception) { }
        if (msg.isBlank()) msg = body.replace(Regex("\\s+"), " ").trim()
        msg = scrub(msg, apiKey)
        if (msg.length > 200) msg = msg.take(197).trimEnd() + "..."
        return if (msg.isEmpty()) "HTTP $code" else "HTTP $code: $msg"
    }

    // Mirrors the desktop retry rule: only a model-shaped failure (HTTP
    // 400/403/404 whose message talks about the model) falls through to the
    // next candidate; auth and network failures stop at once.
    private fun retryableModelError(code: Int, body: String): Boolean {
        if (code !in setOf(400, 403, 404)) return false
        val text = try {
            val root = JSONObject(body)
            (root.optJSONObject("error")?.optString("message") ?: "") + " " +
                root.optString("message") + " " + root.optString("error")
        } catch (_: Exception) { body }.lowercase()
        if (!text.contains("model")) return false
        return listOf("not found", "unknown", "invalid", "unavailable", "not available",
            "unsupported", "not allowed", "not permitted", "permission", "access",
            "entitled", "tier", "region").any { it in text }
    }

    private fun chatBody(model: String, target: String, text: String): String {
        val req = JSONObject()
        req.put("model", model)
        req.put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                "You are a translation engine. Translate the user's text into the requested target language. " +
                    "Preserve line breaks, headings, and overall formatting. Return only the translated text with no commentary."))
            .put(JSONObject().put("role", "user").put("content", "Target language: $target\n\nText to translate:\n$text")))
        req.put("temperature", 0)
        req.put("stream", false)
        return req.toString()
    }

    private fun parseChat(body: String): String {
        val root = JSONObject(body)
        val content = root.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.opt("content") ?: return ""
        if (content is String) return content.trim()
        if (content is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until content.length()) sb.append(content.optJSONObject(i)?.optString("text") ?: "")
            return sb.toString().trim()
        }
        return ""
    }

    private fun translateChat(
        text: String, target: String, models: List<String>, apiKey: String,
        config: TranslationConfig, endpoint: String,
    ): String {
        val headers = mutableMapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "Accept" to "application/json")
        if (config.provider == TranslationProvider.OPENROUTER) {
            headers["HTTP-Referer"] = "https://git.serrebiradio.com/serrebi/BlindRSS-Android"
            headers["X-Title"] = "BlindRSS"
        }
        var lastError: TranslationException? = null
        for (model in models) {
            val (code, body) = try {
                transport.post(endpoint, headers, chatBody(model, target, text))
            } catch (e: Exception) {
                throw TranslationException("${config.provider.label} request failed: ${scrub(e.message ?: "network error", apiKey)}")
            }
            if (code !in 200..299) {
                if (retryableModelError(code, body)) {
                    lastError = TranslationException("${config.provider.label} model '$model' unavailable")
                    continue
                }
                throw TranslationException("${config.provider.label} request failed (${errorDetail(code, body, apiKey)})")
            }
            val translated = try { parseChat(body) } catch (_: Exception) { "" }
            if (translated.isNotEmpty()) return translated
            throw TranslationException("${config.provider.label} returned an empty translation response.")
        }
        throw lastError ?: TranslationException("${config.provider.label} translation failed")
    }

    private fun translateQwen(
        text: String, target: String, models: List<String>, apiKey: String, config: TranslationConfig,
    ): String {
        var lastError: TranslationException? = null
        for (endpoint in TranslationProvider.QWEN_ENDPOINTS) {
            try {
                return translateChat(text, target, models, apiKey, config, endpoint)
            } catch (e: TranslationException) {
                lastError = e
                // Only a region/model-shaped failure is worth another region;
                // auth and network failures are final.
                val retryNext = e.message?.contains("unavailable") == true ||
                    e.message?.contains("region") == true
                if (!retryNext) throw e
            }
        }
        throw lastError ?: TranslationException("Qwen translation failed")
    }

    private fun translateGemini(text: String, target: String, models: List<String>, apiKey: String): String {
        val headers = mapOf(
            "x-goog-api-key" to apiKey,
            "Content-Type" to "application/json",
            "Accept" to "application/json")
        val prompt = "Translate this text into the target language.\n" +
            "Preserve line breaks, headings, and overall formatting.\n" +
            "Return only translated text with no commentary.\n\n" +
            "Target language: $target\n\nText to translate:\n$text"
        var lastError: TranslationException? = null
        for (model in models) {
            // The model name goes into the URL path, so it must be a plain
            // model id, never caller-controlled path segments.
            if (!Regex("^[A-Za-z0-9._-]+$").matches(model)) {
                throw TranslationException("Invalid Gemini model name.")
            }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("temperature", 0))
                .toString()
            val (code, respBody) = try {
                transport.post(url, headers, body)
            } catch (e: Exception) {
                throw TranslationException("Gemini request failed: ${scrub(e.message ?: "network error", apiKey)}")
            }
            if (code !in 200..299) {
                if (retryableModelError(code, respBody)) {
                    lastError = TranslationException("Gemini model '$model' unavailable")
                    continue
                }
                throw TranslationException("Gemini request failed (${errorDetail(code, respBody, apiKey)})")
            }
            val translated = try { parseGemini(respBody) } catch (_: Exception) { "" }
            if (translated.isNotEmpty()) return translated
            throw TranslationException("Gemini returned an empty translation response.")
        }
        throw lastError ?: TranslationException("Gemini translation failed")
    }

    private fun parseGemini(body: String): String {
        val parts = JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) sb.append(parts.optJSONObject(i)?.optString("text") ?: "")
        return sb.toString().trim()
    }
}

// Desktop-parity bounds (core/translation.py): 3,500 characters per request,
// 50,000 characters per article action.
object TranslationChunking {
    const val DEFAULT_CHUNK_CHARS = 3500
    const val MAX_TOTAL_CHARS = 50000

    // Splits at paragraph, line, then word boundaries where possible. The
    // pieces always concatenate back to the exact input, so joining the
    // translated pieces restores the block.
    fun chunkText(text: String, maxChars: Int = DEFAULT_CHUNK_CHARS): List<String> {
        if (text.isEmpty()) return emptyList()
        val limit = maxChars.coerceAtLeast(200)
        if (text.length <= limit) return listOf(text)
        val out = mutableListOf<String>()
        var start = 0
        val n = text.length
        while (start < n) {
            var end = minOf(n, start + limit)
            if (end < n) {
                var split = text.lastIndexOf("\n\n", end - 1)
                if (split < start) split = text.lastIndexOf("\n", end - 1)
                if (split < start) split = text.lastIndexOf(" ", end - 1)
                // Only accept a split well inside this chunk.
                if (split > start + 200) end = split
            }
            if (end <= start) end = minOf(n, start + limit)
            out += text.substring(start, end)
            start = end
        }
        return out.filter { it.isNotEmpty() }
    }
}

data class TranslatedArticle(val title: String, val blocks: List<FullText.Block>)

// Translates the reader's unstyled blocks (FullText.blocks, never
// blocksStyled: its toggles bake "• ", "Quote: ", image markers and link
// URLs into the strings, and none of that belongs in a service request or in
// a cache key). Heading flags and kinds are preserved so TalkBack stops and
// the paragraph position readout still line up; the title is translated too,
// as the desktop app translates the whole rendered article. The result is
// all-or-nothing: any chunk failure throws and the caller keeps showing the
// original, never a half-translated article.
class ArticleTranslator(
    private val service: ChunkTranslator,
    private val cache: TranslationCache? = null,
) {
    suspend fun translate(title: String, blocks: List<FullText.Block>, config: TranslationConfig): TranslatedArticle {
        val sourceJoined = buildString {
            append(title); append('\u0001')
            blocks.forEach { append(it.text); append('\u0001') }
        }
        if (sourceJoined.length > TranslationChunking.MAX_TOTAL_CHARS) {
            throw TranslationException("This article is too long to translate at once (over 50,000 characters).")
        }
        val cacheRef = cache
        val key = cacheRef?.keyFor(config, sourceJoined)
        if (cacheRef != null && key != null) {
            val cached = cacheRef.load(key)
            if (cached != null && cached.size == blocks.size + 1) {
                return TranslatedArticle(
                    cached[0],
                    blocks.mapIndexed { i, b -> b.copy(text = cached[i + 1]) })
            }
        }
        val translatedTitle = if (title.isBlank()) title
            else translateLong(title, config).trim()
        val translatedBlocks = blocks.map { b ->
            b.copy(text = translateLong(b.text, config).trim())
        }
        if (cacheRef != null && key != null) {
            cacheRef.store(key, listOf(translatedTitle) + translatedBlocks.map { it.text })
        }
        return TranslatedArticle(translatedTitle, translatedBlocks)
    }

    private suspend fun translateLong(text: String, config: TranslationConfig): String {
        if (text.isBlank()) return text
        val sb = StringBuilder()
        for (chunk in TranslationChunking.chunkText(text)) {
            val out = service.translateChunk(chunk, config)
            if (out.isBlank()) throw TranslationException("The translation service returned an empty translation.")
            sb.append(out)
        }
        return sb.toString()
    }
}

// The opt-in gate: translation is configured only when the user enabled it
// AND a key decrypts for the chosen provider. An empty decrypt (missing or
// damaged stored key) reads as "not configured", never as a service error.
object TranslationConfigResolver {
    suspend fun resolve(settings: SettingsStore): TranslationConfig? {
        if (!settings.translationEnabled.first()) return null
        val provider = TranslationProvider.fromKey(settings.translationProvider.first())
        val apiKey = settings.translationApiKey(provider.key)
        if (apiKey.isBlank()) return null
        val target = TranslationLanguages.codeFromUiText(settings.translationTarget.first())
        val model = settings.translationModel(provider.key).first().trim()
        return TranslationConfig(provider, target, model, apiKey)
    }
}
