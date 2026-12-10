package org.blindrss.android

import org.blindrss.android.feed.FullText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression: Android Authority preferred-source promo (tracking issue #60).
 * The saved-page fixture is app/src/test/resources/android_authority_promo.html;
 * the same markup is inlined here so the test does not depend on unit-test
 * resource packaging. Rust fixed the same page in v0.1.138 (c98d6cc).
 */
class AndroidAuthorityPromoTest {
    private val url = "https://www.androidauthority.com/oneplus-bootloader-unlocking-restriction-coloros-16-3587810/"
    private val html = """
        <html><body><article>
        <p>OnePlus is placing additional restrictions on bootloader unlocking. Applicants must request permission to unlock a device, and OnePlus limits how often they can send a request.</p>
        <div class="e_Hb e_bD"><div class="e_Hb e_hc">
        <img alt="OnePlus comparison chart" src="/comparison.png">
        <p><strong>Don’t want to miss the best from <em>Android Authority</em>?</strong></p>
        <ul><li>Set us as a <strong><a href="/x/">p</a><a href="/x/">referred</a><a href="/x/">&nbsp;source in Google Search</a></strong> to support us and make sure you never miss our latest exclusive reports, expert analysis, and much more.</li></ul>
        </div></div>
        <p>The rule applies to users in China with ColorOS 16. OnePlus also says unlocking does not void the warranty if users can restore the original firmware. Google Search is unrelated to these new rules.</p>
        </article></body></html>
    """.trimIndent()

    private fun assertClean(body: String) {
        assertFalse(body.contains("want to miss the best"))
        assertFalse(body.contains("latest exclusive reports"))
        assertTrue(body.contains("OnePlus is placing additional restrictions"))
        assertTrue(body.contains("Google Search is unrelated"))
    }

    @Test fun extractorDropsPromoHeadingAndBody() {
        assertClean(FullText.toPlain(FullText.extract(html, url)))
    }

    @Test fun readerBlocksDropPromo() {
        val text = FullText.blocks(FullText.extract(html, url)).joinToString("\n") { it.text }
        assertClean(text)
    }

    @Test fun feedBlocksDropPromo() {
        val text = FullText.blocks(html).joinToString("\n") { it.text }
        assertClean(text)
    }

    @Test fun proxyPlainTextDropsPromoLines() {
        val text = "OnePlus is placing additional restrictions.\n" +
            "Don’t want to miss the best from Android Authority?\n" +
            "- Set us as a preferred source in Google Search to support us and make sure you never miss our latest exclusive reports, expert analysis, and much more.\n" +
            "Google Search is unrelated."
        assertClean(FullText.stripAndroidAuthorityPromoText(text, url))
    }

    @Test fun documentStripKeepsChartImage() {
        // The promo container also wraps a real chart: removing the promo
        // heading/body must not take the image (or its alt text) with it.
        val doc = org.jsoup.Jsoup.parse(html)
        FullText.stripAndroidAuthorityPromo(doc)
        val img = doc.select("img").single()
        assertTrue(img.attr("alt") == "OnePlus comparison chart")
        assertTrue(img.attr("src") == "/comparison.png")
        assertClean(doc.text())
    }

    @Test fun promoTextStripIsHostScoped() {
        val text = "Don’t want to miss the best from Android Authority?"
        assertTrue(FullText.stripAndroidAuthorityPromoText(text, "https://example.com/story") == text)
    }
}
