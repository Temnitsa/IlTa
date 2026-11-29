package com.iltatrainer.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.VocabularyLoadResult
import com.iltatrainer.app.data.VocabularyProgressStore
import com.iltatrainer.app.ui.components.AccuracyBar
import com.iltatrainer.app.ui.components.AppCard
import com.iltatrainer.app.ui.tr

/**
 * Central entry screen: two large blocks — Grammar and Cards. More blocks (Listening, Speaking)
 * will be added here later.
 */
@Composable
fun HomeScreen(
    grammarTopicCount: Int,
    grammarQuestionCount: Int,
    grammarProgress: Int,
    vocabulary: VocabularyLoadResult,
    vocabularyStore: VocabularyProgressStore,
    onOpenGrammar: () -> Unit,
    onOpenCards: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dueCount = vocabularyStore.dueCards(vocabulary.cards).size
    val newCardsLeft = vocabularyStore.newCards(vocabulary.cards, limit = 20).size
    val knownWords = vocabularyStore.knownWords()
    val totalWords = vocabulary.words.size

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("IlTa", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = tr("Учите английский по-своему", "Learn English your way"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item(key = "grammar-block") {
            HubBlock(
                emoji = "📘",
                title = tr("Грамматика", "Grammar"),
                subtitle = tr(
                    "$grammarTopicCount тем · $grammarQuestionCount упражнений",
                    "$grammarTopicCount topics · $grammarQuestionCount exercises",
                ),
                onClick = onOpenGrammar,
            ) {
                AccuracyBar(accuracy = grammarProgress / 100f)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = tr("Изучено $grammarProgress%", "$grammarProgress% learned"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item(key = "cards-block") {
            HubBlock(
                emoji = "🗂️",
                title = tr("Карточки", "Cards"),
                subtitle = tr(
                    "$totalWords слов · English–English",
                    "$totalWords words · English–English",
                ),
                onClick = onOpenCards,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (dueCount > 0) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    ) {
                        Text(
                            text = if (dueCount > 0) {
                                tr("К повторению: $dueCount", "To review: $dueCount")
                            } else {
                                tr("Все повторения сделаны", "No reviews due")
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (dueCount > 0) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                    if (newCardsLeft > 0) {
                        Text(
                            text = tr("+$newCardsLeft новых", "+$newCardsLeft new"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (knownWords > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = tr(
                            "Уверенно знаю: $knownWords слов",
                            "Confident: $knownWords words",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item(key = "coming-soon") {
            AppCard {
                Text(
                    text = tr("Скоро", "Coming soon"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = tr(
                        "Listening, Speaking и карта мышления — следующие блоки на этом экране.",
                        "Listening, Speaking and the thinking map are the next blocks for this screen.",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun HubBlock(
    emoji: String,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    AppCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(text = emoji, style = MaterialTheme.typography.headlineSmall)
                }
            }
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "›",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(12.dp))
        content()
    }
}
