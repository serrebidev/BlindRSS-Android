package org.blindrss.android

import kotlinx.coroutines.runBlocking
import org.blindrss.android.feed.FullText
import org.blindrss.android.translation.ArticleTranslator
import org.blindrss.android.translation.ChatTranslationService
import org.blindrss.android.translation.ChunkTranslator
import org.blindrss.android.translation.TranslationCache
import org.blindrss.android.translation.TranslationChunking
import org.blindrss.android.translation.TranslationConfig
import org.blindrss.android.translation.TranslationException
import org.blindrss.android.translation.TranslationProvider
import org.blindrss.android.translation.TranslationTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

// Issue #5: article translation. Every test uses a fake ChunkTranslator or a
// fake transport; no network. The fake service mimics the desktop contract:
// it translates chunk text and can fail part-way through an article.
class TranslationTest {

    private class FakeService(
        var failOnCall: Int = -1,
        var transform: (String) -> String = { "T:$it" },
    ) : ChunkTranslator {
        var calls = 0
        val seen = mutableListOf<String>()
        override suspend fun translateChunk(text: String, config: TranslationConfig): String {
            calls++
            seen += text
            if (calls == failOnCall) throw TranslationException("boom")
            return transform(text)
        }
    }

    private class FakeTransport(
        var handler: (String, Map<String, String>, String) -> Pair<Int, String>,
    ) : TranslationTransport {
        data class Call(val url: String, val headers: Map<String, String>, val body: String)
        val calls = mutableListOf<Call>()
        override fun post(url: String, headers: Map<String, String>, jsonBody: String): Pair<Int, String> {
            calls += Call(url, headers, jsonBody)
            return handler(url, headers, jsonBody)
        }
    }

    private fun config(
        provider: TranslationProvider = TranslationProvider.OPENAI,
        target: String = "fr",
        model: String = "gpt-test",
        key: String = "test-key",
    ) = TranslationConfig(provider, target, model, key)

    private fun tempDir(): File = Files.createTempDirectory("translation-test").toFile()

    private fun sourceJoined(title: String, blocks: List<FullText.Block>): String = buildString {
        append(title); append('\u0001')
        blocks.forEach { append(it.text); append('\u0001') }
    }

    @Test
    fun chunkTextPreservesExactTextAndBounds() {
        val text = "word ".repeat(2000) + "\n\n" + "x".repeat(5000) + "\n" + "tail ".repeat(500)
        val chunks = TranslationChunking.chunkText(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= TranslationChunking.DEFAULT_CHUNK_CHARS })
        assertTrue(chunks.size > 1)
        assertEquals(listOf("short"), TranslationChunking.chunkText("short"))
        assertEquals(emptyList<String>(), TranslationChunking.chunkText(""))
    }

    @Test
    fun blocksKeepHeadingAndKindAndTitleIsTranslated() = runBlocking {
        val fake = FakeService()
        val blocks = listOf(
            FullText.Block(true, "Heading one", "p"),
            FullText.Block(false, "First paragraph.", "p"),
            FullText.Block(false, "An item.", "li"),
            FullText.Block(false, "Quoted words.", "quote"))
        val out = ArticleTranslator(fake).translate("Hello title", blocks, config())
        assertEquals("T:Hello title", out.title)
        assertEquals(blocks.map { it.heading }, out.blocks.map { it.heading })
        assertEquals(blocks.map { it.kind }, out.blocks.map { it.kind })
        assertEquals(blocks.map { "T:" + it.text }, out.blocks.map { it.text })
    }

    @Test
    fun partialFailureThrowsAndCachesNothing() {
        val dir = tempDir()
        val cache = TranslationCache(dir)
        val cfg = config()
        val blocks = listOf(FullText.Block(false, "Para one."), FullText.Block(false, "Para two."))
        // Call 1 translates the title, call 2 (first block) fails: the caller
        // gets an exception and keeps the original; nothing half-done is cached.
        val fake = FakeService(failOnCall = 2)
        assertThrows(TranslationException::class.java) {
            runBlocking { ArticleTranslator(fake, cache).translate("Title", blocks, cfg) }
        }
        assertNull(cache.load(cache.keyFor(cfg, sourceJoined("Title", blocks))))
        assertTrue(dir.listFiles().orEmpty().filter { it.name.endsWith(".json") }.isEmpty())
    }

    @Test
    fun cacheHitAvoidsServiceAndKeyVariesByTextTargetAndService() = runBlocking {
        val dir = tempDir()
        val cache = TranslationCache(dir)
        val fake = FakeService()
        val translator = ArticleTranslator(fake, cache)
        val blocks = listOf(FullText.Block(false, "Some text."))
        translator.translate("Title", blocks, config())
        val afterFirst = fake.calls
        translator.translate("Title", blocks, config())
        assertEquals("cache hit must not call the service", afterFirst, fake.calls)
        translator.translate("Title", blocks, config(target = "es"))
        assertTrue("new target must retransate", fake.calls > afterFirst)
        val afterTarget = fake.calls
        translator.translate("Title", listOf(FullText.Block(false, "Different text.")), config())
        assertTrue("new exact text must retranslate", fake.calls > afterTarget)
        val afterText = fake.calls
        translator.translate("Title", blocks, config(provider = TranslationProvider.GROQ, model = "llama-test"))
        assertTrue("new service must retranslate", fake.calls > afterText)
    }

    @Test
    fun cacheEvictsOldestBeyondBound() {
        val dir = tempDir()
        val cache = TranslationCache(dir, maxBytes = 10_000_000, maxFiles = 2, maxEntryBytes = 1_000_000)
        val base = System.currentTimeMillis() - 100_000
        fun stamp(key: String, ageMs: Long) {
            dir.listFiles().orEmpty().first { it.name == "$key.json" }.setLastModified(base + ageMs)
        }
        cache.store("aa".repeat(32), listOf("one")); stamp("aa".repeat(32), 0)
        cache.store("bb".repeat(32), listOf("two")); stamp("bb".repeat(32), 10_000)
        cache.store("cc".repeat(32), listOf("three"))
        assertNull(cache.load("aa".repeat(32)))
        assertNotNull(cache.load("bb".repeat(32)))
        assertNotNull(cache.load("cc".repeat(32)))
    }

    @Test
    fun corruptCacheEntryReadsAsMissAndIsDropped() {
        val dir = tempDir()
        val cache = TranslationCache(dir)
        val key = "dd".repeat(32)
        cache.store(key, listOf("x"))
        File(dir, "$key.json").writeText("not json at all {{{")
        assertNull(cache.load(key))
        assertFalse(File(dir, "$key.json").exists())
    }

    @Test
    fun oversizeArticleRejectedBeforeAnyServiceCall() {
        val fake = FakeService()
        val blocks = listOf(FullText.Block(false, "x".repeat(TranslationChunking.MAX_TOTAL_CHARS + 1)))
        assertThrows(TranslationException::class.java) {
            runBlocking { ArticleTranslator(fake).translate("Title", blocks, config()) }
        }
        assertEquals(0, fake.calls)
    }

    @Test
    fun configToStringNeverContainsKey() {
        assertFalse(config(key = "super-secret-key").toString().contains("super-secret-key"))
    }

    @Test
    fun chatServiceFallsBackOnModelErrorAndSendsKeyInHeaderOnly() = runBlocking {
        var n = 0
        val transport = FakeTransport { _, _, _ ->
            n++
            if (n == 1) 400 to """{"error":{"message":"model not found"}}"""
            else 200 to """{"choices":[{"message":{"content":"Bonjour"}}]}"""
        }
        val service = ChatTranslationService(transport)
        val out = service.translateChunk("Hello", config(model = ""))
        assertEquals("Bonjour", out)
        assertEquals(2, transport.calls.size)
        val first = transport.calls[0]
        assertEquals("Bearer test-key", first.headers["Authorization"])
        assertFalse("key must never be in the URL", first.url.contains("test-key"))
        assertTrue(first.body.contains("Target language: fr"))
        assertTrue(first.body.contains("\"temperature\":0"))
        assertTrue(transport.calls[1].url.startsWith("https://api.openai.com/v1/chat/completions"))
    }

    @Test
    fun chatServiceErrorMessageIsScrubbedOfKey() {
        val transport = FakeTransport { _, _, _ -> 401 to """{"error":{"message":"bad API key test-key rejected"}}""" }
        val service = ChatTranslationService(transport)
        val e = assertThrows(TranslationException::class.java) {
            runBlocking { service.translateChunk("Hello", config()) }
        }
        assertFalse(e.message.orEmpty().contains("test-key"))
        assertTrue(e.message.orEmpty().contains("401"))
        assertEquals(1, transport.calls.size)
    }

    @Test
    fun chatServiceAuthFailureDoesNotRetryModels() {
        val transport = FakeTransport { _, _, _ -> 401 to """{"error":{"message":"invalid api key"}}""" }
        val service = ChatTranslationService(transport)
        assertThrows(TranslationException::class.java) {
            runBlocking { service.translateChunk("Hello", config(model = "")) }
        }
        assertEquals(1, transport.calls.size)
    }

    @Test
    fun geminiSendsHeaderKeyAndNeverAQueryKey() = runBlocking {
        val transport = FakeTransport { _, _, _ ->
            200 to """{"candidates":[{"content":{"parts":[{"text":"Hola"}]}}]}"""
        }
        val service = ChatTranslationService(transport)
        val out = service.translateChunk("Hello", config(provider = TranslationProvider.GEMINI, target = "es", model = "gemini-2.0-flash"))
        assertEquals("Hola", out)
        val call = transport.calls.single()
        assertEquals("test-key", call.headers["x-goog-api-key"])
        assertTrue(call.url.contains("/models/gemini-2.0-flash:generateContent"))
        assertFalse(call.url.contains("key="))
        assertFalse(call.url.contains("test-key"))
    }

    @Test
    fun blankChunkShortCircuits() = runBlocking {
        val transport = FakeTransport { _, _, _ -> 200 to "{}" }
        val service = ChatTranslationService(transport)
        assertEquals("", service.translateChunk("", config()))
        assertEquals("", service.translateChunk("   ", config()).ifBlank { "" })
        assertEquals(0, transport.calls.size)
    }
}
