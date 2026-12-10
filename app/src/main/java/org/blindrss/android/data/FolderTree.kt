package org.blindrss.android.data

import java.io.IOException

// Nested folders (issue #8). Design: no Room schema change in this wave.
// FeedEntity.category and ArticleEntity.folder store a CANONICAL ESCAPED PATH:
// segments joined with " / ", where a literal backslash or slash inside a
// segment is escaped ("\\" and "\/"). Legacy strings ("News / Canada", no
// escapes) decode as nested segments, so existing libraries migrate at
// runtime: Repository.ensureFolderTree() rewrites each stored string to the
// canonical escaped form exactly once (canonical() is a fixed point, hence
// idempotent), and repairs folder rows. A folder literally named
// "News / Canada" encodes as "News \/ Canada" and never collides with the
// nested path "News / Canada". Duplicate leaf names under different parents
// are distinct segment lists, which is the TalkBack tree identity.
//
// The pre-existing dead CategoryEntity(id, title, parentId) table becomes the
// folder registry: title is the LEAF segment name (raw, unescaped), parentId
// links upward, so a row chain reconstructs the segment list. It stores empty
// folders (which have no feeds to carry a path). Feed assignment stays on the
// canonical string, so folders that exist only as feed paths need no rows and
// flat providers are untouched; Repository is the only writer and keeps the
// two in step (ensurePath on every feed write, branch ops remap both).
// The single segment "Uncategorized" is the root bucket (feeds with no
// folder), matching legacy behaviour; "News / Uncategorized" is a real folder.
object FolderPath {
    const val ROOT = "Uncategorized"
    const val MAX_DEPTH = 16

    fun cleanSegment(raw: String): String =
        raw.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }.joinToString("").trim()

    fun clean(segments: List<String>): List<String> =
        segments.map { cleanSegment(it) }.filter { it.isNotEmpty() }.take(MAX_DEPTH)

    // Parse a stored (legacy or escaped) path into segments. The separator is
    // an unescaped " / "; a backslash quotes the next character literally.
    fun decode(path: String?): List<String> {
        if (path.isNullOrBlank()) return listOf(ROOT)
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < path.length) {
            val c = path[i]
            if (c == '\\' && i + 1 < path.length) { cur.append(path[i + 1]); i += 2; continue }
            if (c == '/' && cur.lastOrNull() == ' ' && path.getOrNull(i + 1) == ' ') {
                cur.setLength(cur.length - 1); out += cur.toString(); cur.clear(); i += 2; continue
            }
            cur.append(c); i++
        }
        out += cur.toString()
        val segs = clean(out)
        return segs.ifEmpty { listOf(ROOT) }
    }

    fun encode(segments: List<String>): String {
        val segs = clean(segments)
        if (segs.isEmpty()) return ROOT
        return segs.joinToString(" / ") { s -> s.replace("\\", "\\\\").replace("/", "\\/") }
    }

    fun canonical(path: String?): String = encode(decode(path))

    // Human/TalkBack display form: decoded segments joined plainly.
    fun display(path: String?): String = decode(path).joinToString(" / ")
    fun display(segments: List<String>): String = clean(segments).joinToString(" / ")

    fun leafOf(path: String?): String = decode(path).last()
    fun isRoot(segments: List<String>): Boolean = clean(segments) == listOf(ROOT)

    fun isAtOrUnder(segments: List<String>, prefix: List<String>): Boolean {
        val s = clean(segments); val p = clean(prefix)
        return p.isNotEmpty() && s.size >= p.size && s.subList(0, p.size) == p
    }

    fun remap(segments: List<String>, old: List<String>, newSegments: List<String>): List<String>? {
        val s = clean(segments); val o = clean(old)
        if (!isAtOrUnder(s, o)) return null
        return clean(newSegments) + s.drop(o.size)
    }

    // A user-typed folder name: one segment. Unlike the Python reference
    // (which replaces " / " with " - " because its encoding is unescaped),
    // the escaped model keeps a literal slash intact and distinct.
    fun sanitizeLeaf(raw: String): String = cleanSegment(raw)
}

// One tree node for the Home and Categories screens. `segments` is the full
// identity (duplicate leaf names under different parents stay distinct);
// branchFeeds covers the whole subtree, directFeeds only this folder.
data class FolderNode(
    val segments: List<String>,
    val directFeeds: List<FeedEntity>,
    val branchFeeds: List<FeedEntity>,
    val children: List<FolderNode>
) {
    val title: String get() = segments.lastOrNull() ?: ""
    val encoded: String get() = FolderPath.encode(segments)
    val level: Int get() = segments.size
    val isRootBucket: Boolean get() = FolderPath.isRoot(segments)
}

object FolderTree {
    fun build(feeds: List<FeedEntity>, categoryPaths: List<List<String>>): List<FolderNode> {
        val feedSegs: List<Pair<FeedEntity, List<String>>> = feeds.map { it to FolderPath.decode(it.category) }
        val allPaths: List<List<String>> = feedSegs.map { it.second } + categoryPaths.map { FolderPath.clean(it) }
        fun childrenOf(prefix: List<String>): List<FolderNode> {
            val next = allPaths.filter { it.size > prefix.size && it.subList(0, prefix.size) == prefix }
                .map { it[prefix.size] }.distinct().sortedBy { it.lowercase() }
            return next.map { seg ->
                val segs = prefix + seg
                FolderNode(
                    segs,
                    feedSegs.filter { it.second == segs }.map { it.first },
                    feedSegs.filter { FolderPath.isAtOrUnder(it.second, segs) }.map { it.first },
                    childrenOf(segs)
                )
            }
        }
        return childrenOf(emptyList())
    }

    fun flattenAll(nodes: List<FolderNode>): List<FolderNode> =
        nodes.flatMap { listOf(it) + flattenAll(it.children) }

    // Visible Home rows: a FolderNode, then its feeds and expanded child
    // folders in reading order. Keys are the encoded path / "feed-<id>".
    fun flattenVisible(nodes: List<FolderNode>, expanded: Set<String>): List<Any> {
        val out = mutableListOf<Any>()
        fun walk(node: FolderNode, ancestorOpen: Boolean) {
            out += node
            val open = ancestorOpen || node.encoded in expanded
            if (open) {
                node.directFeeds.forEach { out += it }
                node.children.forEach { walk(it, open) }
            }
        }
        nodes.forEach { walk(it, false) }
        return out
    }
}

// DAO-backed branch operations. Semantics mirror the Python desktop
// (add/rename/move/delete category): rename changes the leaf in place, move
// keeps the leaf under a new parent, delete reparents children one level up
// and sends directly-held feeds to Uncategorized (whole-subtree fallback on
// a name collision). Every operation cascades to descendant feed paths,
// article folder overrides and filter-rule move targets, and to the
// CategoryEntity rows of the subtree.
class FolderStore(
    private val feeds: FeedDao,
    private val articles: ArticleDao,
    private val misc: MiscDao
) {
    fun pathOf(row: CategoryEntity, byId: Map<Long, CategoryEntity>): List<String> {
        val out = mutableListOf<String>()
        var cur: CategoryEntity? = row
        val seen = mutableSetOf<Long>()
        while (cur != null && cur.id !in seen) {
            seen += cur.id; out.add(0, cur.title); cur = cur.parentId?.let { byId[it] }
        }
        return FolderPath.clean(out)
    }

    fun pathsFromRows(rows: List<CategoryEntity>): List<List<String>> {
        val byId = rows.associateBy { it.id }
        return rows.map { pathOf(it, byId) }.filter { it.isNotEmpty() && !FolderPath.isRoot(it) }
    }

    suspend fun allRowPaths(): List<List<String>> = pathsFromRows(misc.allCategories())

    suspend fun ensurePath(segments: List<String>) {
        val segs = FolderPath.clean(segments)
        if (segs.isEmpty() || FolderPath.isRoot(segs)) return
        var parentId: Long? = null
        for (seg in segs) {
            val existing = misc.categoryByTitleParent(seg, parentId)
            parentId = existing?.id ?: misc.insertCategory(CategoryEntity(title = seg, parentId = parentId))
        }
    }

    suspend fun ensurePaths(paths: List<List<String>>) { for (p in paths) ensurePath(p) }

    // Every folder path known anywhere: row chains, feed paths and article
    // folder overrides, expanded to all prefixes (a feed at A/B/C makes A
    // and A/B real folders).
    private suspend fun knownFolderPaths(feedSegs: List<List<String>>? = null): Set<List<String>> {
        val out = mutableSetOf<List<String>>()
        fun addAll(segs: List<String>) { for (i in 1..segs.size) out += segs.subList(0, i) }
        allRowPaths().forEach { addAll(it) }
        (feedSegs ?: feeds.all().map { FolderPath.decode(it.category) }).forEach { addAll(it) }
        articles.distinctFolders().forEach { v -> if (v.isNotBlank()) addAll(FolderPath.decode(v)) }
        return out
    }

    // Runtime migration, idempotent: canonicalize stored feed/article/rule
    // path strings, repair dangling or duplicate category rows, then make
    // sure a row chain exists for every folder a feed or article names.
    suspend fun ensureTree() {
        val allFeeds = feeds.all()
        for (f in allFeeds) {
            val canon = FolderPath.canonical(f.category)
            if (canon != f.category) feeds.update(f.copy(category = canon))
        }
        for (v in articles.distinctFolders()) {
            if (v.isBlank()) { articles.renameFolder(v, null); continue }
            val canon = FolderPath.canonical(v)
            if (canon != v) articles.renameFolder(v, canon)
        }
        for (t in misc.ruleTargets()) {
            if (t.isBlank()) continue
            val canon = FolderPath.canonical(t)
            if (canon != t) misc.renameRuleTarget(t, canon)
        }
        repairRows()
        val paths = mutableListOf<List<String>>()
        allFeeds.forEach { paths += FolderPath.decode(it.category) }
        articles.distinctFolders().forEach { v -> if (v.isNotBlank()) paths += FolderPath.decode(v) }
        misc.ruleTargets().forEach { t -> if (t.isNotBlank()) paths += FolderPath.decode(t) }
        ensurePaths(paths)
    }

    private suspend fun repairRows() {
        var rows = misc.allCategories()
        val ids = rows.map { it.id }.toSet()
        for (r in rows) if (r.parentId != null && r.parentId !in ids) misc.updateCategory(r.copy(parentId = null))
        rows = misc.allCategories()
        val dupGroups = rows.groupBy { it.parentId to it.title }.values.filter { it.size > 1 }
        for (group in dupGroups) {
            val keeper = group.minByOrNull { it.id } ?: continue
            for (dup in group) {
                if (dup.id == keeper.id) continue
                rows.filter { it.parentId == dup.id }.forEach { misc.updateCategory(it.copy(parentId = keeper.id)) }
                misc.deleteCategoryById(dup.id)
            }
        }
    }

    private suspend fun remapFeeds(old: List<String>, newSegments: List<String>) {
        for (f in feeds.all()) {
            FolderPath.remap(FolderPath.decode(f.category), old, newSegments)
                ?.let { feeds.update(f.copy(category = FolderPath.encode(it))) }
        }
    }

    private suspend fun remapArticleFolders(old: List<String>, newSegments: List<String>) {
        for (v in articles.distinctFolders()) {
            if (v.isBlank()) { articles.renameFolder(v, null); continue }
            FolderPath.remap(FolderPath.decode(v), old, newSegments)
                ?.let { articles.renameFolder(v, FolderPath.encode(it)) }
        }
    }

    private suspend fun remapRuleTargets(old: List<String>, newSegments: List<String>) {
        for (t in misc.ruleTargets()) {
            if (t.isBlank()) continue
            FolderPath.remap(FolderPath.decode(t), old, newSegments)
                ?.let { misc.renameRuleTarget(t, FolderPath.encode(it)) }
        }
    }

    private suspend fun subtreeRowPaths(old: List<String>): List<List<String>> {
        val rows = misc.allCategories(); val byId = rows.associateBy { it.id }
        return rows.map { pathOf(it, byId) }.filter { FolderPath.isAtOrUnder(it, old) }
    }

    private suspend fun deleteSubtreeRows(old: List<String>) {
        val rows = misc.allCategories(); val byId = rows.associateBy { it.id }
        rows.filter { FolderPath.isAtOrUnder(pathOf(it, byId), old) }.forEach { misc.deleteCategoryById(it.id) }
    }

    private suspend fun remapBranch(old: List<String>, newSegments: List<String>) {
        val rowPaths = subtreeRowPaths(old).mapNotNull { FolderPath.remap(it, old, newSegments) }
        remapFeeds(old, newSegments); remapArticleFolders(old, newSegments); remapRuleTargets(old, newSegments)
        deleteSubtreeRows(old); ensurePaths(rowPaths)
    }

    private fun checkedOld(raw: List<String>, action: String): List<String> {
        val old = FolderPath.clean(raw)
        if (old.isEmpty() || FolderPath.isRoot(old))
            throw IOException("The Uncategorized folder cannot be $action.")
        return old
    }

    suspend fun createFolder(parentRaw: List<String>, leafRaw: String): List<String> {
        val leaf = FolderPath.sanitizeLeaf(leafRaw)
        if (leaf.isEmpty()) throw IOException("Folder name is required.")
        var parent = FolderPath.clean(parentRaw)
        if (FolderPath.isRoot(parent)) parent = emptyList()
        val segs = parent + leaf
        if (segs.size > FolderPath.MAX_DEPTH) throw IOException("Folders can be nested at most ${FolderPath.MAX_DEPTH} levels deep.")
        if (FolderPath.isRoot(segs)) throw IOException("Uncategorized is the top-level folder for feeds with no folder.")
        ensureTree()
        if (parent.isNotEmpty() && parent !in knownFolderPaths())
            throw IOException("The parent folder ${FolderPath.display(parent)} does not exist.")
        if (segs in knownFolderPaths()) throw IOException("A folder named $leaf already exists there.")
        ensurePath(segs)
        return segs
    }

    suspend fun renameBranch(oldRaw: List<String>, newLeafRaw: String): List<String> {
        val old = checkedOld(oldRaw, "renamed")
        val leaf = FolderPath.sanitizeLeaf(newLeafRaw)
        if (leaf.isEmpty()) throw IOException("Folder name is required.")
        ensureTree()
        if (old !in knownFolderPaths()) throw IOException("Folder ${FolderPath.display(old)} does not exist.")
        val newSegs = old.dropLast(1) + leaf
        if (newSegs == old) return old
        if (newSegs in knownFolderPaths()) throw IOException("A folder named $leaf already exists there.")
        remapBranch(old, newSegs)
        return newSegs
    }

    // newParentRaw empty means top level. The root bucket is not a parent.
    suspend fun moveBranch(oldRaw: List<String>, newParentRaw: List<String>): List<String> {
        val old = checkedOld(oldRaw, "moved")
        var parent = FolderPath.clean(newParentRaw)
        if (FolderPath.isRoot(parent)) throw IOException("A folder cannot be moved into Uncategorized.")
        ensureTree()
        val known = knownFolderPaths()
        if (old !in known) throw IOException("Folder ${FolderPath.display(old)} does not exist.")
        if (parent == old.dropLast(1)) return old
        if (FolderPath.isAtOrUnder(parent, old)) throw IOException("A folder cannot be moved into itself or its own subfolders.")
        if (parent.isNotEmpty() && parent !in known) throw IOException("The parent folder ${FolderPath.display(parent)} does not exist.")
        val newSegs = parent + old.last()
        if (newSegs.size > FolderPath.MAX_DEPTH) throw IOException("Folders can be nested at most ${FolderPath.MAX_DEPTH} levels deep.")
        if (newSegs == old) return old
        if (newSegs in known) throw IOException("A folder named ${old.last()} already exists there.")
        remapBranch(old, newSegs)
        return newSegs
    }

    // Delete one branch (Python semantics): children reparent to the deleted
    // folder's parent; feeds directly in it go to Uncategorized; article
    // overrides directly in it clear to inherit their feed. On a name
    // collision the whole subtree falls back to Uncategorized. Returns the
    // old-to-new path mapping for caller settings (delete-move target).
    suspend fun deleteBranch(oldRaw: List<String>): Map<List<String>, List<String>> {
        val old = checkedOld(oldRaw, "deleted")
        ensureTree()
        val known = knownFolderPaths()
        if (old !in known) throw IOException("Folder ${FolderPath.display(old)} does not exist.")
        val parent = old.dropLast(1)
        val strict = known.filter { it.size > old.size && FolderPath.isAtOrUnder(it, old) }
        val reparented = strict.associateWith { parent + it.drop(old.size) }
        val outside = known.filter { !FolderPath.isAtOrUnder(it, old) }.toSet()
        val collision = reparented.values.any { it in outside }
        val mapping = mutableMapOf<List<String>, List<String>>()
        if (collision) {
            for (f in feeds.all()) if (FolderPath.isAtOrUnder(FolderPath.decode(f.category), old))
                feeds.update(f.copy(category = FolderPath.ROOT))
            for (v in articles.distinctFolders()) if (v.isNotBlank() && FolderPath.isAtOrUnder(FolderPath.decode(v), old))
                articles.renameFolder(v, null)
            for (t in misc.ruleTargets()) if (t.isNotBlank() && FolderPath.isAtOrUnder(FolderPath.decode(t), old))
                misc.renameRuleTarget(t, FolderPath.ROOT)
            deleteSubtreeRows(old)
            known.filter { FolderPath.isAtOrUnder(it, old) }.forEach { mapping[it] = listOf(FolderPath.ROOT) }
        } else {
            for (f in feeds.all()) {
                val segs = FolderPath.decode(f.category)
                val next = when {
                    segs == old -> listOf(FolderPath.ROOT)
                    segs in reparented -> reparented.getValue(segs)
                    else -> FolderPath.remap(segs, old, parent) // safety net, same result
                }
                if (next != null && next != segs) feeds.update(f.copy(category = FolderPath.encode(next)))
            }
            for (v in articles.distinctFolders()) {
                if (v.isBlank()) { articles.renameFolder(v, null); continue }
                val segs = FolderPath.decode(v)
                when {
                    segs == old -> articles.renameFolder(v, null)
                    segs in reparented -> articles.renameFolder(v, FolderPath.encode(reparented.getValue(segs)))
                    else -> FolderPath.remap(segs, old, parent)?.let { articles.renameFolder(v, FolderPath.encode(it)) }
                }
            }
            for (t in misc.ruleTargets()) {
                if (t.isBlank()) continue
                val segs = FolderPath.decode(t)
                when {
                    segs == old -> misc.renameRuleTarget(t, FolderPath.ROOT)
                    segs in reparented -> misc.renameRuleTarget(t, FolderPath.encode(reparented.getValue(segs)))
                    else -> FolderPath.remap(segs, old, parent)?.let { misc.renameRuleTarget(t, FolderPath.encode(it)) }
                }
            }
            deleteSubtreeRows(old)
            ensurePaths(reparented.values.toList())
            mapping[old] = listOf(FolderPath.ROOT)
            mapping.putAll(reparented)
        }
        return mapping
    }
}

