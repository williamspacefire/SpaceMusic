package com.spacemusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.spacemusic.data.model.AlbumQuality
import com.spacemusic.sharedui.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

private val TAG_SHAPE = RoundedCornerShape(6.dp)

/**
 * What an album's files are, in the words and the order of the player's own
 * badge: "Hi-Res Lossless · 24-bit · 2846 kbps". [tracks] is the wording of
 * [AlbumQuality.tracks], where it is not true of the whole album. A tap is for
 * [AlbumQualityDialog].
 */
@Composable
fun AlbumQualityTag(
    quality: AlbumQuality,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tracks: String? = null,
) {
    val sign = quality.tier.sign()
    val text = listOfNotNull(
        quality.tier.label(quality.codecs),
        quality.bitDepths.takeIf { it.isNotEmpty() }?.let { stringResource(Res.string.bit_depth, it.joinToString("/")) },
        quality.kbps?.let(::kbpsLabel),
        tracks,
    ).joinToString(" · ")
    Row(
        modifier = modifier
            .clip(TAG_SHAPE)
            .clickable(role = Role.Button, onClick = onClick)
            .background(color.copy(alpha = 0.10f), TAG_SHAPE)
            .border(0.5.dp, color.copy(alpha = 0.35f), TAG_SHAPE)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (sign != null) Icon(painterResource(sign), contentDescription = null, tint = color)
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            // The longer languages take two lines on a narrow phone; cut short,
            // the figures would be the part to go.
            maxLines = 2,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
