package com.iltatrainer.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.CardSchedule
import com.iltatrainer.app.data.VocabularyWord
import com.iltatrainer.app.data.WordFamiliarity
import com.iltatrainer.app.domain.RadarMetric
import com.iltatrainer.app.domain.VocabularySrs
import com.iltatrainer.app.ui.components.AppCard
import com.iltatrainer.app.ui.components.BackTopBar
import com.iltatrainer.app.ui.components.RadarChart
import com.iltatrainer.app.ui.components.SectionHeader
import com.iltatrainer.app.ui.components.rememberSpeaker
import com.iltatrainer.app.ui.tr

@Composable
fun WordDetailScreen(
    word: VocabularyWord,
    familiarity: WordFamiliarity,
    schedules: List<CardSchedule>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val speaker = rememberSpeaker()
    var showTranslations by rememberSaveable { mutableStateOf(true) }

    Column(modifier = modifier.fillMaxSize()) {
        BackTopBar(
            title = word.lemma,
            onBack = onBack,
            actions = {
                IconButton(onClick = { speaker(word.lemma) }) {
                    Text(text = "🔊", style = MaterialTheme.typography.titleLarge)
                }
            },
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "overview") {
                AppCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = word.lemma,
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = partOfSpeechLabel(word.pos),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                if (word.ipa.isNotBlank()) {
                                    Text(
                                        text = "/${word.ipa}/",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Text(
                            text = tr("№${word.rank}", "#${word.rank}"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = tr("Профиль знакомства", "Familiarity profile"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    RadarChart(
                        metrics = listOf(
                            RadarMetric(tr("Вспоминание", "Recall"), familiarity.recall),
                            RadarMetric(tr("Письмо", "Spelling"), familiarity.spelling),
                            RadarMetric(tr("Произношение", "Pronunciation"), familiarity.pronunciation),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(230.dp),
                    )
                }
            }

            item(key = "schedule") {
                val nextDue = schedules.filter { it.reps > 0 }.minByOrNull { it.dueAt }
                AppCard {
                    Text(
                        text = tr("Интервальное повторение", "Spaced repetition"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when {
                            schedules.isEmpty() || schedules.all { it.reps == 0 } ->
                                tr("Карточка ещё не повторялась", "This card has not been reviewed yet")
                            nextDue == null ->
                                tr("Скоро появится снова", "Will come back soon")
                            else -> tr(
                                "Следующее повторение через ${daysUntil(nextDue.dueAt)} дн.",
                                "Next review in ${daysUntil(nextDue.dueAt)} days",
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = tr(
                            "Повторений: ${schedules.sumOf { it.reps }} · забываний: ${schedules.sumOf { it.lapses }}",
                            "Reviews: ${schedules.sumOf { it.reps }} · lapses: ${schedules.sumOf { it.lapses }}",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item(key = "senses-header") {
                SectionHeader(tr("Значения", "Meanings"))
            }

            items(word.senses.size, key = { "sense-$it" }) { index ->
                val sense = word.senses[index]
                AppCard {
                    Text(
                        text = "${index + 1}. ${sense.definition}",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    sense.examples.forEach { example ->
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = example.en,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        if (showTranslations && example.ru.isNotBlank()) {
                            Text(
                                text = example.ru,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "translations-toggle") {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = tr("Перевод примеров", "Example translations"),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = showTranslations,
                            onCheckedChange = { showTranslations = it },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun partOfSpeechLabel(pos: String): String = when (pos) {
    "noun" -> tr("существительное", "noun")
    "verb" -> tr("глагол", "verb")
    "adjective" -> tr("прилагательное", "adjective")
    "adverb" -> tr("наречие", "adverb")
    else -> pos
}

private fun daysUntil(dueAt: Long): Int {
    val diff = dueAt - System.currentTimeMillis()
    if (diff <= 0L) return 0
    return (diff / VocabularySrs.DAY_MS).toInt().coerceAtLeast(1)
}
