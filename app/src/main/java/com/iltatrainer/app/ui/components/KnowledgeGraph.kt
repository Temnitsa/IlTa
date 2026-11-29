package com.iltatrainer.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.VocabularyWord
import com.iltatrainer.app.data.WordFamiliarity
import com.iltatrainer.app.ui.tr
import kotlin.math.cos
import kotlin.math.sin

/**
 * Interactive map of the learner's vocabulary: every dot is a word, edges are semantic links
 * between words, colour shows how well the word is known. Tap a dot to open the word card.
 */
@Composable
fun KnowledgeGraph(
    words: List<VocabularyWord>,
    familiarity: Map<String, WordFamiliarity>,
    onOpenWord: (wordId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val known = remember(familiarity) { familiarity.values.count { it.recall >= 0.8f } }
    val learning = remember(familiarity) {
        familiarity.values.count { it.recall > 0f && it.recall < 0.8f }
    }
    val indexById = remember(words) { words.mapIndexed { index, word -> word.id to index }.toMap() }
    val edges = remember(words, indexById) {
        val seen = HashSet<Long>()
        buildList {
            words.forEachIndices { index, word ->
                word.links.forEach { otherId ->
                    val other = indexById[otherId] ?: return@forEach
                    if (other == index) return@forEach
                    val low = minOf(index, other)
                    val high = maxOf(index, other)
                    val key = low.toLong() shl 32 or high.toLong()
                    if (seen.add(key)) add(low to high)
                }
            }
        }
    }
    val positions = remember(words) { positions(words) }

    val knownColor = MaterialTheme.colorScheme.primary
    val learningColor = MaterialTheme.colorScheme.tertiary
    val newColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val edgeColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val density = LocalDensity.current

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(0.6f, 5f)
                        offset += pan
                    }
                }
                .pointerInput(edges, positions) {
                    detectTapGestures { tap ->
                        val width = size.width.toFloat()
                        val height = size.height.toFloat()
                        val center = Offset(width / 2f, height / 2f)
                        val base = (tap - center - offset) / scale + center
                        val touchRadius = with(density) { 22.dp.toPx() }
                        var best = -1
                        var bestDistance = Float.MAX_VALUE
                        words.indices.forEach { index ->
                            val point = Offset(positions[index * 2] * width, positions[index * 2 + 1] * height)
                            val distance = (point - base).getDistance()
                            if (distance < bestDistance) {
                                bestDistance = distance
                                best = index
                            }
                        }
                        if (best >= 0 && bestDistance <= touchRadius * 1.6f) {
                            onOpenWord(words[best].id)
                        }
                    }
                },
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            fun transformed(point: Offset): Offset = (point - center) * scale + center + offset
            fun basePosition(index: Int): Offset = Offset(
                positions[index * 2] * size.width,
                positions[index * 2 + 1] * size.height,
            )

            edges.forEach { (from, to) ->
                drawLine(
                    color = edgeColor,
                    start = transformed(basePosition(from)),
                    end = transformed(basePosition(to)),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            val baseRadius = with(density) { 2.4.dp.toPx() }
            words.forEachIndexed { index, word ->
                val familiarityValue = familiarity[word.id]
                val color = when {
                    familiarityValue == null -> newColor
                    familiarityValue.recall >= 0.8f -> knownColor
                    familiarityValue.recall > 0f -> learningColor
                    else -> newColor
                }
                val radius = when {
                    familiarityValue == null -> baseRadius * 0.8f
                    familiarityValue.recall >= 0.8f -> baseRadius * 1.5f
                    else -> baseRadius * 1.1f
                }
                drawCircle(
                    color = color,
                    radius = radius * scale.coerceIn(0.8f, 2.2f),
                    center = transformed(basePosition(index)),
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .background(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(8.dp),
                )
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = tr("Изучено $known · Изучаю $learning", "Known $known · Learning $learning"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Deterministic star-map layout; the pack provides graphX/graphY when available. */
private fun positions(words: List<VocabularyWord>): FloatArray {
    val result = FloatArray(words.size * 2)
    val goldenAngle = Math.PI * (3.0 - Math.sqrt(5.0))
    words.forEachIndexed { index, word ->
        if (!word.graphX.isNaN() && !word.graphY.isNaN()) {
            result[index * 2] = word.graphX.coerceIn(0.02f, 0.98f)
            result[index * 2 + 1] = word.graphY.coerceIn(0.02f, 0.98f)
        } else {
            val radius = 0.05 + 0.42 * Math.sqrt((index + 1.0) / words.size)
            val angle = index * goldenAngle
            result[index * 2] = (0.5 + radius * cos(angle)).toFloat().coerceIn(0.02f, 0.98f)
            result[index * 2 + 1] = (0.5 + radius * sin(angle)).toFloat().coerceIn(0.02f, 0.98f)
        }
    }
    return result
}

private inline fun <T> List<T>.forEachIndices(action: (Int, T) -> Unit) {
    for (index in indices) action(index, this[index])
}
