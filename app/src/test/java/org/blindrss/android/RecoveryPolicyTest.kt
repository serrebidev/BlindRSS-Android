package org.blindrss.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.blindrss.android.feed.FetchFallbacks
import org.blindrss.android.feed.RecoveryPolicy
import org.junit.Assert.*
import org.junit.Test

// BlindRSS#63 parity with the Python recovery policy tests: third-party
// recovery services may only ever see a public article address, and one
// deadline bounds the whole recovery chain.
class RecoveryPolicyTest {

    @Test fun recoveryUrlStripsCredentialsTrackingQueryAndFragment() {
        assertEquals("https://example.com/story",
            RecoveryPolicy.recoveryUrl("https://user:secret@example.com/story?utm_source=rss#comments"))
        assertEquals("https://example.com/story", RecoveryPolicy.recoveryUrl("https://Example.COM./story"))
        assertEquals("https://example.com:8443/story",
            RecoveryPolicy.recoveryUrl("https://example.com:8443/story?fbclid=1&utm_medium=feed"))
        assertEquals("https://example.com/", RecoveryPolicy.recoveryUrl("https://example.com"))
    }

    @Test fun recoveryUrlRefusesPrivateOrTokenizedAddresses() {
        val refused = listOf(
            "https://example.com/story?token=abc123",
            "https://example.com/view.php?id=42",
            "http://localhost/story",
            "http://app.localhost/story",
            "https://printer.local/story",
            "https://wiki.corp/story",
            "https://nas.home.arpa/story",
            "https://intranet/story",
            "http://127.0.0.1/story",
            "http://127.1/story",
            "http://0x7f.0.0.1/story",
            "http://10.0.0.5/story",
            "http://192.168.1.10/story",
            "http://169.254.169.254/latest/meta-data",
            "http://[::1]/story",
            "http://[fe80::1]/story",
            "ftp://example.com/story",
            "file:///etc/passwd",
            "https://example.com:notaport/story")
        for (u in refused) assertNull("expected refusal: $u", RecoveryPolicy.recoveryUrl(u))
    }

    @Test fun recoveryHelpersRefusePrivateAndTokenizedWithoutBuilding() {
        for (raw in listOf("http://192.168.1.20/wiki", "https://example.com/s?session=SECRET",
                           "http://localhost/x", "https://news.sky.com/story/x-1?token=abc")) {
            assertNull(FetchFallbacks.jinaUrl(raw))
            assertNull(FetchFallbacks.smryUrl(raw))
            assertNull(FetchFallbacks.waybackLookupUrl(raw))
            assertNull(FetchFallbacks.skyTranslateUrl(raw))
        }
    }

    @Test fun recoveryHelpersSanitizeCredentialedAddresses() {
        val raw = "https://reader:hunter2@example.com/story?utm_source=rss#frag"
        for (built in listOf(FetchFallbacks.jinaUrl(raw), FetchFallbacks.smryUrl(raw), FetchFallbacks.waybackLookupUrl(raw))) {
            assertNotNull(built)
            assertFalse(built!!, built.contains("hunter2") || built.contains("reader") ||
                built.contains("utm_source") || built.contains("frag"))
        }
        assertEquals("https://r.jina.ai/http://example.com/story", FetchFallbacks.jinaUrl(raw))
    }

    private fun fakeClient(handler: (String) -> String): Pair<OkHttpClient, MutableList<String>> {
        val recorded = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            recorded += url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(handler(url).toResponseBody("text/plain".toMediaType())).build()
        }.build()
        return client to recorded
    }

    @Test fun recoverSendsOnlyTheSanitizedAddress() {
        val (client, recorded) = fakeClient { url ->
            if ("r.jina.ai" in url) "Title: Story\nMarkdown Content:\n" + "Recovered body text. ".repeat(40) else "no"
        }
        val html = FetchFallbacks.recover(client, "https://reader:hunter2@example.com/story?utm_source=rss#top", "UA")
        assertNotNull(html)
        assertTrue(html!!.contains("Recovered body text"))
        assertTrue(recorded.isNotEmpty())
        for (call in recorded) {
            assertFalse(call, call.contains("hunter2") || call.contains("reader@") || call.contains("utm_source"))
        }
    }

    @Test fun expiredDeadlineSkipsEveryFallback() {
        val (client, recorded) = fakeClient { "whatever" }
        val html = FetchFallbacks.recover(client, "https://example.com/story", "UA", deadlineMs = -1)
        assertNull(html)
        assertTrue("no request may leave once the budget is gone", recorded.isEmpty())
    }

    @Test fun awsWafChallengeFormsAreGates() {
        val jsChallenge = "<html><head><script src=\"https://a0.awsstatic.com/s_code/js/3.0/awswaf.js\"></script>" +
            "<script>window.awsWafCookieDomainList = [];AwsWafIntegration.saveReferrer();" +
            "AwsWafIntegration.getToken().then(function(t){});" + "var pad = 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx';".repeat(3000) +
            "</script></head><body><div id=\"challenge-container\"></div>" +
            "<noscript>JavaScript is disabled</noscript></body></html>"
        assertTrue(FetchFallbacks.looksGated(jsChallenge))
        val captcha = "<html><head><script src=\"https://b.captcha.awswaf.com/b/captcha.js\"></script>" +
            "<script>window.gokuProps = {\"key\":\"abc\",\"iv\":\"def\"};</script></head>" +
            "<body><div id=\"captcha-container\"></div></body></html>"
        assertTrue(FetchFallbacks.looksGated(captcha))
    }

    @Test fun articleCarryingTheAwsWafSdkIsNotAGate() {
        val story = ("Council members approved the new library budget on Tuesday evening. ".repeat(30))
        val page = "<html><head><title>Story</title></head><body>" +
            "<script src=\"https://b.captcha.awswaf.com/b/captcha.js\"></script>" +
            "<script>AwsWafIntegration.getToken();</script>" +
            "<article><p>$story</p></article></body></html>"
        assertFalse(FetchFallbacks.looksGated(page))
        assertFalse(FetchFallbacks.looksGated(
            "<article><p>Amazon announced new AWS WAF rules on Tuesday for customers.</p></article>"))
    }
}
