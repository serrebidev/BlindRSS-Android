package org.blindrss.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import org.blindrss.android.feed.FullText
import org.blindrss.android.feed.StructuredArticle

// Wrapper so produceState can tell "still parsing" (null state) from
// "parsed and fell back to the plain reader" (parts == null). The key pins
// the inputs the parse ran for: produceState keeps its old value while a
// reparse runs after a key change, so a state whose key does not match the
// current composition must be ignored as still-parsing, never shown stale.
internal data class StructuredParseKey(
    val bodyHtml: String,
    val url: String,
    val structured: Boolean,
    val presentation: FullText.Presentation
)
internal data class StructuredParse(val key: StructuredParseKey, val parts: List<StructuredArticle.Part>?)

// Spans -> AnnotatedString with a real Url link per validated span. Pure
// (no Compose runtime state), so unit tests can assert the link ranges.
internal fun buildAnnotated(
    spans: List<StructuredArticle.Span>,
    prefix: String = "",
    suffix: String = "",
    linkColor: Color = Color.Unspecified
): AnnotatedString = buildAnnotatedString {
    append(prefix)
    for (s in spans) {
        val url = s.url
        if (url != null && s.text.isNotEmpty()) {
            withLink(LinkAnnotation.Url(url, TextLinkStyles(style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) {
                append(s.text)
            }
        } else append(s.text)
    }
    append(suffix)
}

@Composable
fun StructuredPart(part: StructuredArticle.Part, presentation: FullText.Presentation) {
    val primary = MaterialTheme.colorScheme.primary
    when (part) {
        is StructuredArticle.Heading -> Text(
            buildAnnotated(part.inline, linkColor = primary),
            style = when (part.level) {
                1 -> MaterialTheme.typography.headlineMedium
                2 -> MaterialTheme.typography.headlineSmall
                3 -> MaterialTheme.typography.titleLarge
                else -> MaterialTheme.typography.titleMedium
            },
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() }
        )
        is StructuredArticle.Paragraph -> Text(
            buildAnnotated(part.inline, prefix = if (presentation.quotes && part.quoteDepth > 0) "Quote: " else "", linkColor = primary),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(bottom = 10.dp)
        )
        is StructuredArticle.ListItem -> {
            val marker = when {
                part.continuation -> ""
                part.ordered -> "${part.number}. "
                else -> "• "
            }
            val quote = if (presentation.quotes && part.quoteDepth > 0) "Quote: " else ""
            Text(
                buildAnnotated(part.inline, prefix = quote + marker, linkColor = primary),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(start = ((part.depth - 1).coerceAtLeast(0) * 24).dp, bottom = 8.dp)
            )
        }
        is StructuredArticle.Table -> StructuredTable(part)
        is StructuredArticle.Preformatted -> Text(
            part.text,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(bottom = 10.dp)
        )
        is StructuredArticle.Image -> Text(
            "Image: ${part.alt}",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 10.dp)
        )
    }
}

@Composable
private fun StructuredTable(t: StructuredArticle.Table) {
    val primary = MaterialTheme.colorScheme.primary
    val hasCaption = StructuredArticle.inlineText(t.caption).isNotBlank()
    Column(Modifier.padding(bottom = 12.dp).semantics { collectionInfo = CollectionInfo(t.rowCount, t.columnCount) }) {
        // One intro stop names the table, its caption and its size before the
        // cells. The caption keeps any links it carries.
        Text(
            buildAnnotated(
                t.caption,
                prefix = if (hasCaption) "Table: " else "Table",
                suffix = ", ${t.rowCount} rows, ${t.columnCount} columns",
                linkColor = primary
            ),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 6.dp).semantics { heading() }
        )
        for (row in t.rows) {
            Row(Modifier.fillMaxWidth()) {
                for (cell in row.sortedBy { it.column }) {
                    // Spoken header association fallback: only where no link
                    // would be lost (a contentDescription replaces the cell
                    // text, links included). spokenCell also covers blank
                    // header cells ("blank"), which must stay spoken stops.
                    val spoken = if (cell.inline.none { it.url != null }) StructuredArticle.spokenCell(cell) else null
                    // Semantics on the cell Text itself, merged, so the
                    // contentDescription replaces the text on the one spoken
                    // node and collectionItemInfo sits on that same node
                    // (a wrapper node would double-speak wrapper + text).
                    val mod = Modifier.weight(cell.colSpan.toFloat()).padding(end = 8.dp, bottom = 6.dp)
                        .semantics(mergeDescendants = true) {
                            collectionItemInfo = CollectionItemInfo(cell.row, cell.rowSpan, cell.column, cell.colSpan)
                            if (spoken != null) contentDescription = spoken
                        }
                    val ann = buildAnnotated(cell.inline, linkColor = primary)
                    if (ann.text.isBlank()) {
                        // Keep the empty cell as a stop ("blank" via spokenCell).
                        Text(" ", modifier = mod)
                    } else if (cell.header) {
                        Text(ann, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold), modifier = mod)
                    } else {
                        Text(ann, style = MaterialTheme.typography.bodyLarge, modifier = mod)
                    }
                }
            }
        }
    }
}
