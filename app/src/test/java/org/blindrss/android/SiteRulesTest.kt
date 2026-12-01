package org.blindrss.android
import kotlinx.coroutines.runBlocking
import org.blindrss.android.feed.ForumText
import org.blindrss.android.feed.FullText
import org.junit.Assert.*
import org.junit.Test

class SiteRulesTest {
    private val body1 = "The city council voted on Tuesday to approve the new transit plan after a long and detailed public debate about costs, routes and timelines for riders."
    private val body2 = "Residents who spoke at the meeting said the changes would shorten their commutes and make it easier to reach schools, hospitals and workplaces across the region."
    private val body3 = "Officials said construction could begin next spring, with the first new lines opening to passengers within three years if funding stays on schedule this year."
    private fun page(vararg paras: String) = "<html><head><title>T</title></head><body><article>" + paras.joinToString("") { "<p>$it</p>" } + "</article></body></html>"
    private fun plain(html: String, url: String) = FullText.strip(FullText.extract(html, url))

    // ---- 1a quiz removal ----
    @Test fun quizWithThreeRadioGroupsRemoved() {
        val quiz = "<div class=\"vq\"><p>Quiz question: which of these is the right answer for this week?</p>" +
            "<input type=\"radio\" name=\"q1\" value=\"a\"><input type=\"radio\" name=\"q2\" value=\"b\"><input type=\"radio\" name=\"q3\" value=\"c\"></div>"
        val html = "<html><body><article><p>$body1</p>$quiz<p>$body2</p><p>$body3</p></article></body></html>"
        val out = plain(html, "https://www.howtogeek.com/story")
        assertFalse(out.contains("Quiz question")); assertTrue(out.contains("city council")); assertTrue(out.contains("Residents"))
    }
    @Test fun singlePollKept() {
        val poll = "<div class=\"poll\"><p>Poll: do you agree with the plan? Vote yes or no below today.</p>" +
            "<input type=\"radio\" name=\"poll1\" value=\"y\"><input type=\"radio\" name=\"poll1\" value=\"n\"></div>"
        val html = "<html><body><article><p>$body1</p>$poll<p>$body2</p><p>$body3</p></article></body></html>"
        val out = plain(html, "https://www.howtogeek.com/story")
        assertTrue(out.contains("Poll: do you agree"))
    }

    // ---- 1b site section removal ----
    @Test fun rebelNewsProfileSectionRemoved() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p><p>$body3</p>" +
            "<section class=\"posts-profile\"><p>Author profile boilerplate that should never appear in the extracted article text at all.</p></section></article></body></html>"
        val out = plain(html, "https://www.rebelnews.com/story")
        assertFalse(out.contains("Author profile boilerplate")); assertTrue(out.contains("city council"))
    }
    @Test fun postMillennialContributionsRemoved() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p><p>$body3</p>" +
            "<section class=\"contributions-container\"><p>Contributions widget boilerplate that should never appear in the extracted article text.</p></section></article></body></html>"
        val out = plain(html, "https://thepostmillennial.com/story")
        assertFalse(out.contains("Contributions widget boilerplate")); assertTrue(out.contains("city council"))
    }

    // ---- 1c The Register ----
    @Test fun registerPicksBiggestArticleAndDropsKicker() {
        val small = "<article><p>A short sidebar item with barely any text in it at all today.</p></article>"
        val big = "<article><p>Security</p><p>$body1</p><p>$body2</p><p>$body3</p></article>"
        val out = plain("<html><body>$small$big</body></html>", "https://www.theregister.com/story")
        assertTrue(out.contains("city council")); assertFalse(out.contains("short sidebar"))
        assertFalse(FullText.blocks(FullText.extract("<html><body>$small$big</body></html>", "https://www.theregister.com/story")).any { it.text == "Security" })
    }
    @Test fun registerShortArticleFallsBackToScorer() {
        val out = plain(page("Short register item with a modest amount of text in it, enough to be extracted as a paragraph on its own today."), "https://www.theregister.co.uk/story")
        assertTrue(out.contains("Short register item"))
    }

    // ---- 1d 9to5Mac ----
    @Test fun macFtcDisclosureDropped() {
        val out = plain(page(body1, "FTC: We use income earning auto affiliate links. More.", body2, body3), "https://9to5mac.com/story")
        assertFalse(out.contains("FTC:")); assertTrue(out.contains("Residents"))
    }
    @Test fun macYoureReadingDropped() {
        val out = plain(page(body1, "You’re reading 9to5Mac — experts who break news about Apple and its surrounding ecosystem, day after day. Be sure to check out our homepage for all the latest news, and follow 9to5Mac on the loop.", body2, body3), "https://9to5mac.com/story")
        assertFalse(out.contains("reading 9to5Mac")); assertTrue(out.contains("Residents"))
    }
    @Test fun macExclusiveStoriesDropped() {
        val out = plain(page(body1, "Check out our exclusive stories, reviews, how-tos, and subscribe to our YouTube channel", body2, body3), "https://9to5mac.com/story")
        assertFalse(out.contains("exclusive stories")); assertTrue(out.contains("Residents"))
    }
    @Test fun macWorthCheckingOutTruncates() {
        val out = plain(page(body1, body2, "Worth checking out on Amazon: these deals on accessories and chargers", body3), "https://9to5mac.com/story")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("Worth checking out")); assertFalse(out.contains("construction could begin"))
    }
    @Test fun macFollowTruncates() {
        val out = plain(page(body1, body2, "Follow Chance: Threads, Bluesky and Instagram for more updates", body3), "https://9to5mac.com/story")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("Follow Chance")); assertFalse(out.contains("construction could begin"))
    }

    // ---- 1d other 9to5 / Post Millennial truncations ----
    @Test fun googleJoinProTruncates() {
        val out = plain(page(body1, body2, "Join 9to5Google Pro to get more analysis and members-only benefits every week", body3), "https://9to5google.com/story")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("9to5Google Pro")); assertFalse(out.contains("construction could begin"))
    }
    @Test fun toysYoureReadingTruncates() {
        val out = plain(page(body1, body2, "You’re reading 9to5Toys — the best deals coverage on the web, updated daily", body3), "https://9to5toys.com/story")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("9to5Toys")); assertFalse(out.contains("construction could begin"))
    }
    @Test fun postMillennialJoinTruncates() {
        val out = plain(page(body1, body2, "Join and support independent free thinkers! Sign up for the newsletter today", body3), "https://thepostmillennial.com/story")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("free thinkers")); assertFalse(out.contains("construction could begin"))
    }

    // ---- 1d Sky News ----
    @Test fun skyInlineWidgetDroppedMidBody() {
        val out = plain(page(body1, "More from Sky News: Celebrity headline one and another headline two", body2, body3), "https://news.sky.com/story/x-1")
        assertTrue(out.contains("city council")); assertTrue(out.contains("Residents")); assertTrue(out.contains("construction could begin"))
        assertFalse(out.contains("Celebrity headline"))
    }
    @Test fun skyFooterTruncates() {
        val out = plain(page(body1, body2, "More from Sky News", body3), "https://news.sky.com/story/x-1")
        assertTrue(out.contains("Residents")); assertFalse(out.contains("construction could begin")); assertFalse(out.contains("More from Sky News"))
    }
    @Test fun skyProseMentionKept() {
        val prose = "The presenter said More from Sky News would be available later in the programme for anyone who wanted the full extended interview and analysis."
        val out = plain(page(body1, prose, body3), "https://news.sky.com/story/x-1")
        assertTrue(out.contains("presenter said More from Sky News"))
    }
    @Test fun stripsNeverEmptyTheArticle() {
        val out = plain(page("More from Sky News: Only headline here in this widget line with plenty of extra words to make it long enough to survive extraction today"), "https://news.sky.com/story/x-1")
        assertTrue(out.contains("Only headline"))
    }
    @Test fun otherHostsUntouchedBySkyRule() {
        val out = plain(page(body1, "More from Sky News: Celebrity headline one and another headline two", body2), "https://example.com/story")
        assertTrue(out.contains("Celebrity headline"))
    }
    @Test fun oneArgExtractStillWorks() {
        assertTrue(FullText.strip(FullText.extract(page(body1, body2, body3))).contains("city council"))
    }

    // ---- Part 2 Reddit whole thread ----
    @Test fun redditTargetRequestsLimit500() {
        val t = ForumText.targetFor("https://www.reddit.com/r/x/comments/post1/title/", "https://www.reddit.com/r/x/.rss")
        assertTrue(t!!.jsonUrl.contains("limit=500")); assertTrue(t.jsonUrl.contains("raw_json=1"))
    }
    @Test fun redditExpandsMoreChildrenInOrder() = runBlocking {
        val first = """[{"data":{"children":[{"data":{"id":"post1","subreddit":"x","selftext":"Post body here.","url":"https://www.reddit.com/r/x/comments/post1"}}]}},
            {"data":{"children":[
              {"kind":"t1","data":{"id":"c1","parent_id":"t3_post1","author":"amy","body":"Top comment","replies":""}},
              {"kind":"more","data":{"id":"m1","parent_id":"t1_c1","count":2,"depth":1,"children":["c2","c3"]}}]}}]"""
        val more = """{"data":{"things":[
              {"kind":"t1","data":{"id":"c2","parent_id":"t1_c1","author":"ben","body":"Reply two","replies":""}},
              {"kind":"t1","data":{"id":"c3","parent_id":"t1_c2","author":"cid","body":"Nested three","replies":""}}]}}"""
        val asked = mutableListOf<String>()
        val html = ForumText.redditHtmlExpanded(first) { url -> asked += url; if (url.contains("morechildren")) more else "" }
        assertEquals(1, asked.size); assertTrue(asked[0].contains("children=c2,c3")); assertTrue(asked[0].contains("link_id=t3_post1"))
        assertTrue(html.contains("amy: Top comment"))
        assertTrue(html.contains("Reply by ben: Reply two"))
        assertTrue(html.contains("Reply by cid: Nested three"))
        assertTrue(html.indexOf("Top comment") < html.indexOf("Reply two"))
        assertTrue(html.indexOf("Reply two") < html.indexOf("Nested three"))
    }
    @Test fun redditExpandedKeepsRemovedPlaceholder() = runBlocking {
        val first = """[{"data":{"children":[{"data":{"id":"post1","subreddit":"x","selftext":"Post body here.","url":"https://www.reddit.com/r/x/comments/post1"}}]}},
            {"data":{"children":[{"kind":"t1","data":{"id":"c1","parent_id":"t3_post1","author":"gone","body":"[removed]","replies":""}}]}}]"""
        val html = ForumText.redditHtmlExpanded(first) { "" }
        assertTrue(html.contains("[removed]"))
    }
}
