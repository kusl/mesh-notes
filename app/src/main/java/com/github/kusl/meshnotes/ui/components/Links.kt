package com.github.kusl.meshnotes.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.LinkText
import com.github.kusl.meshnotes.core.PreviewContent
import com.github.kusl.meshnotes.ui.Format

/**
 * [text] with every `http://` and `https://` URL made tappable. Only the display changes: the
 * string itself, as stored and signed, is untouched. No markdown, no HTML.
 */
fun linkify(text: String, linkColor: Color = Color.Unspecified): AnnotatedString = buildAnnotatedString {
    append(text)
    val styles = TextLinkStyles(style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    for (span in LinkText.find(text)) addLink(LinkAnnotation.Url(openable(span.url), styles), span.start, span.end)
}

/** Android matches intent schemes case-sensitively, and browsers register lowercase ones. */
private fun openable(url: String): String {
    val colon = url.indexOf(':')
    return url.substring(0, colon).lowercase() + url.substring(colon)
}

/** Note text with tappable links. Taps elsewhere fall through to whatever holds the text. */
@Composable
fun LinkedText(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyLarge, maxLines: Int = Int.MAX_VALUE) {
    val color = MaterialTheme.colorScheme.primary
    Text(linkify(text, color), modifier = modifier, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** Loads a cached thumbnail by its SHA-256, off the main thread; null when it isn't here. */
fun interface ThumbnailLoader {
    suspend fun load(sha256: String): ImageBitmap?
}

val LocalThumbnailLoader = staticCompositionLocalOf { ThumbnailLoader { null } }

/**
 * One compact card for one link: thumbnail (if cached here), domain of where the fetch ended,
 * title, a short description and when it was fetched. Tapping it opens the link. No web views,
 * no players: a picture and plain text.
 */
@Composable
fun LinkPreviewCard(
    content: PreviewContent,
    modifier: Modifier = Modifier,
    thumbnail: ImageBitmap? = null,
    onRemove: (() -> Unit)? = null,
) {
    val uriHandler = LocalUriHandler.current
    val loader = LocalThumbnailLoader.current
    val sha = content.image?.sha256
    val image by produceState(thumbnail, thumbnail, sha) {
        if (thumbnail == null && sha != null) value = loader.load(sha)
    }
    OutlinedCard(
        onClick = {
            try {
                uriHandler.openUri(openable(content.url))
            } catch (e: Exception) {
                // No app can open it (ActivityNotFoundException); nothing else to do from a card.
            }
        },
        modifier = modifier.fillMaxWidth().semantics { contentDescription = "Link preview: ${content.domain}" },
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
            val bitmap = image
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(width = 88.dp, height = 64.dp).clip(RoundedCornerShape(10.dp)),
                )
            } else if (sha != null) {
                Box(Modifier.size(width = 88.dp, height = 64.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    content.domain,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                content.title?.let { Text(it, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                content.description?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    "Fetched ${Format.short(content.fetchedAtMs)}" + (content.siteName?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onRemove != null) {
                IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = "Remove preview for ${content.domain}", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** A placeholder row in the composer: a preview loading, or not available, with its dismiss button. */
@Composable
fun PreviewStatusRow(url: String, message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(LinkText.domain(url) ?: url, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onDismiss) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = "Remove preview for ${LinkText.domain(url) ?: url}", modifier = Modifier.size(18.dp))
        }
    }
}
