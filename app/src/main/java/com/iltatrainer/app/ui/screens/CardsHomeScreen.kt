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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.VocabularyLoadResult
import com.iltatrainer.app.data.VocabularyState
import com.iltatrainer.app.ui.components.AppCard
import com.iltatrainer.app.ui.components.BackTopBar
import com.iltatrainer.app.ui.components.EmptyState
import com.iltatrainer.app.ui.components.KnowledgeGraph
import com.iltatrainer.app.ui.components.SectionHeader
import com.iltatrainer.app.ui.tr

/**
 * The Cards section: knowledge graph, daily review, dictionary entry point and word-band settings.
 */
@Composable
fun CardsHomeScreen(
    vocabulary: VocabularyLoadResult,
    state: VocabularyState,
    dueCount: Int,
    newCount: Int,
    onBack: () -> Unit,
    onStartSession: () -> Unit,
    onOpenDictionary: () -> Unit,
    onOpenWord: (wordId: String) -> Unit,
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

        val familiarity = remember(state.familiarity) { state.familiarity }
        val sessionCards = dueCount + newCount

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "graph") {
                AppCard {
                    KnowledgeGraph(
                        words = vocabulary.words,
                        familiarity = familiarity,
                        onOpenWord = onOpenWord,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp),
                    )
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
        }
    }
}
