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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.VocabularyLoadResult
import com.iltatrainer.app.ui.components.AppCard
import com.iltatrainer.app.ui.components.BackTopBar
import com.iltatrainer.app.ui.components.EmptyState
import com.iltatrainer.app.ui.components.SectionHeader
import com.iltatrainer.app.ui.tr

/**
 * The Cards section: daily review, dictionary entry point and word-band settings.
 */
@Composable
fun CardsHomeScreen(
    vocabulary: VocabularyLoadResult,
    dueCount: Int,
    newCount: Int,
    knownWords: Int,
    reviewsToday: Int,
    onBack: () -> Unit,
    onStartSession: () -> Unit,
    onOpenDictionary: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        BackTopBar(title = tr("Карточки", "Cards"), onBack = onBack)
        if (vocabulary.isEmpty) {
            EmptyState(
                title = tr("Словарь не загружен", "Vocabulary is not loaded"),
                message = vocabulary.errors.firstOrNull()
                    ?: tr("Проверьте встроенный контент приложения.", "Check the bundled app content."),
                modifier = Modifier.padding(16.dp),
            )
            return@Column
        }

        val sessionCards = dueCount + newCount
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "stats") {
                AppCard {
                    Text(
                        text = tr("Словарный запас", "Vocabulary"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatPill(
                            value = "${vocabulary.words.size}",
                            label = tr("слов в базе", "words in pack"),
                            modifier = Modifier.weight(1f),
                        )
                        StatPill(
                            value = "$knownWords",
                            label = tr("уверенно знаю", "confident"),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatPill(
                            value = "$dueCount",
                            label = tr("к повторению", "due"),
                            modifier = Modifier.weight(1f),
                        )
                        StatPill(
                            value = "$reviewsToday",
                            label = tr("повторено сегодня", "reviewed today"),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            item(key = "start") {
                Button(
                    onClick = onStartSession,
                    enabled = sessionCards > 0,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    Text(
                        text = if (sessionCards > 0) {
                            tr("Повторить · $sessionCards карточек", "Review · $sessionCards cards")
                        } else {
                            tr("Пока всё повторено", "Nothing due right now")
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (sessionCards == 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = tr(
                            "Заходите позже — интервальное повторение вернёт карточки в нужный момент.",
                            "Come back later — spaced repetition will bring the cards back at the right time.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item(key = "dictionary") {
                OutlinedButton(
                    onClick = onOpenDictionary,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Text(tr("Словарь · ${vocabulary.words.size} слов", "Dictionary · ${vocabulary.words.size} words"))
                }
            }

            item(key = "settings-header") {
                SectionHeader(tr("Настройки карточек", "Card settings"))
            }

            item(key = "band") {
                AppCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tr("Только частотные слова", "Frequent words only"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = tr(
                                    "Первые 4000 слов. Пока в приложении первые 1000 — редкие слова не попадутся.",
                                    "The first 4000 words. The app currently bundles the first 1000, so rare words are excluded.",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = true, enabled = false, onCheckedChange = {})
                    }
                }
            }

            item(key = "licences") {
                AppCard {
                    Text(
                        text = tr("Источники данных", "Data sources"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = tr(
                            "Частотность: FrequencyWords (CC BY-SA 4.0). Определения: Open English WordNet " +
                                "(CC BY 4.0). Примеры: Tatoeba (CC BY 2.0 FR).",
                            "Frequency: FrequencyWords (CC BY-SA 4.0). Definitions: Open English WordNet " +
                                "(CC BY 4.0). Examples: Tatoeba (CC BY 2.0 FR).",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item(key = "about") {
                AppCard {
                    Text(
                        text = tr("Как это работает", "How it works"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = tr(
                            "Английское определение → вспомните слово. Можно написать или сказать вслух: " +
                                "после каждого ответа планировщик решает, когда показать карточку снова.",
                            "English definition → recall the word. Type it or say it aloud: after every answer " +
                                "the scheduler decides when the card comes back.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatPill(value: String, label: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
