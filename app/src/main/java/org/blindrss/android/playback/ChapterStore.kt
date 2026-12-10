package org.blindrss.android.playback

import android.content.Context

// Per-episode chapter source/freshness metadata in app-private preferences
// (no Room schema change this wave): which source won (linked/youtube/
// embedded/none), the source key it was fetched from, and when it was
// checked. The chapter rows themselves stay in the chapters table.
object ChapterStore {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("chapter_meta", Context.MODE_PRIVATE)
    private fun key(articleId: String) = "a_$articleId"

    data class Meta(val source: String, val sourceKey: String, val checkedAtMs: Long)

    fun load(ctx: Context, articleId: String): Meta? {
        val raw = prefs(ctx).getString(key(articleId), null) ?: return null
        val parts = raw.split("|", limit = 3)
        val at = parts.getOrNull(2)?.toLongOrNull() ?: return null
        return Meta(parts[0], parts.getOrNull(1).orEmpty(), at)
    }
    fun save(ctx: Context, articleId: String, source: String, sourceKey: String, checkedAtMs: Long) {
        prefs(ctx).edit().putString(key(articleId), "$source|$sourceKey|$checkedAtMs").apply()
    }
    fun clear(ctx: Context, articleId: String) { prefs(ctx).edit().remove(key(articleId)).apply() }
}
