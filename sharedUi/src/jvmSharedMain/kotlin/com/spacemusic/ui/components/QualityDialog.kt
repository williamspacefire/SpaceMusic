package com.spacemusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.spacemusic.data.model.AlbumQuality
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.sharedui.resources.*
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** The player's own signs, and only for what they stand for there. */
internal fun Tier.sign(): DrawableResource? = when (this) {
    Tier.DOLBY_ATMOS, Tier.DOLBY_AUDIO -> Res.drawable.ic_dolby_atmos
    Tier.HI_RES, Tier.LOSSLESS -> Res.drawable.ic_lossless
    Tier.LOSSY, Tier.MIXED -> null
}

/** What a quality is called, or for a lossy one its [codecs]. */
@Composable
internal fun Tier.label(codecs: List<String>): String = when (this) {
    Tier.DOLBY_ATMOS -> "Dolby Atmos"
    Tier.DOLBY_AUDIO -> "Dolby Audio"
    Tier.HI_RES -> stringResource(Res.string.hi_res_lossless)
    Tier.LOSSLESS -> stringResource(Res.string.lossless)
    Tier.MIXED -> stringResource(Res.string.quality_mixed)
    Tier.LOSSY -> codecs.joinToString("/")
}

/** What an album's tag means, opened by a tap on it. */
@Composable
fun AlbumQualityDialog(quality: AlbumQuality, tracks: String?, onDismiss: () -> Unit) {
    val dolby = quality.tier == Tier.DOLBY_ATMOS || quality.tier == Tier.DOLBY_AUDIO
    QualityDialog(
        tier = quality.tier,
        title = quality.tier.label(quality.codecs),
        figures = listOfNotNull(
            // The title already, for a lossy album; and Dolby's own is a string of letters that says no more.
            quality.codecs.joinToString("/").takeIf { !dolby && quality.tier != Tier.LOSSY },
            quality.bitDepths.takeIf { it.isNotEmpty() }?.let { stringResource(Res.string.bit_depth, it.joinToString("/")) },
            quality.sampleRates.takeIf { it.isNotEmpty() }?.let(::ratesLabel),
            quality.kbps?.let(::kbpsLabel),
            tracks,
        ).joinToString(" · "),
        note = stringResource(Res.string.quality_album_note),
        onDismiss = onDismiss,
    )
}

internal fun kbpsLabel(kbps: IntRange): String =
    if (kbps.first == kbps.last) "${kbps.first} kbps" else "${kbps.first}–${kbps.last} kbps"

/** "44.1/96 kHz", and DSD's in megahertz as it is known by. */
internal fun ratesLabel(hz: List<Int>): String {
    fun written(value: Int, unit: Int) =
        java.math.BigDecimal(value).divide(java.math.BigDecimal(unit)).stripTrailingZeros().toPlainString()
    val (high, low) = hz.partition { it >= 1_000_000 }
    return listOfNotNull(
        low.takeIf { it.isNotEmpty() }?.joinToString("/", postfix = " kHz") { written(it, 1_000) },
        high.takeIf { it.isNotEmpty() }?.joinToString("/", postfix = " MHz") { written(it, 1_000_000) },
    ).joinToString(" / ")
}

/**
 * A quality's sign, its figures and what it means in plain words.
 *
 * In a window of its own, drawn as the app's other alerts are: the player it
 * opens from covers the whole screen, and anything in the page's own tree
 * would be under it.
 */
@Composable
internal fun QualityDialog(tier: Tier, title: String, figures: String, note: String, onDismiss: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .width(300.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Column(
                Modifier
                    // A long language in large type on a small phone scrolls; the button stays.
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                tier.sign()?.let {
                    Icon(painterResource(it), contentDescription = null, tint = ink, modifier = Modifier.padding(bottom = 14.dp).size(68.dp, 36.dp))
                }
                Line(title, MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), 1f)
                if (figures.isNotBlank()) Line(figures, MaterialTheme.typography.labelLarge, 0.6f, 4)
                val texts = when (tier) {
                    Tier.DOLBY_ATMOS -> listOf(Res.string.quality_atmos_about, Res.string.quality_atmos_hear)
                    Tier.DOLBY_AUDIO -> listOf(Res.string.quality_dolby_about)
                    Tier.HI_RES -> listOf(Res.string.quality_hi_res_about, Res.string.quality_lossless_hear)
                    Tier.LOSSLESS -> listOf(Res.string.quality_lossless_about, Res.string.quality_lossless_hear)
                    Tier.MIXED -> listOf(Res.string.quality_mixed_about)
                    Tier.LOSSY -> listOf(Res.string.quality_lossy_about)
                }
                val body = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp)
                texts.forEachIndexed { index, text -> Line(stringResource(text), body, 0.9f, if (index == 0) 14 else 10) }
                Line(note, MaterialTheme.typography.bodySmall, 0.55f, 14)
            }
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(ink.copy(alpha = 0.14f)))
            Box(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("OK", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun Line(text: String, style: TextStyle, alpha: Float, above: Int = 0) = Text(
    text = text,
    style = style,
    color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
    textAlign = TextAlign.Center,
    modifier = Modifier.padding(top = above.dp),
)
