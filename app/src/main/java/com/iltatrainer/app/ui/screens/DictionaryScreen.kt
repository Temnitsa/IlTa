package com.iltatrainer.app.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.data.VocabularyLoadResult
import com.iltatrainer.app.data.VocabularyState
import com.iltatrainer.app.data.VocabularyWord
import com.iltatrainer.app.ui.components.AccuracyBar
import com.iltatrainer.app.ui.components.BackTopBar
import com.iltatrainer.app.ui.components.EmptyState
import com.iltatrainer.app.ui.tr

private enum class WordFilter(val labelRu: String) {
    ALL("Все"),
    NEW("Новые"),
    LEARNING("Учу"),
    KNOWN("Знаю"),
}

@Composable
fun DictionaryScreen(
    vocabulary: VocabularyLoadResult,
    state: VocabularyState,
    onBack: () -> Unit,
    onOpenWord: (wordId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(WordFilter.ALL.name) }
    val activeFilter = runCatching { WordFilter.valueOf(filter) }.getOrDefault(WordFilter.ALL)

    Column(modifier = modifier.fillMaxSize()) {
        BackTopBar(title = tr("Словарь", "Dictionary"), onBack = onBack)
        if (vocabulary.isEmpty) {
            EmptyState(
                title = tr("Словарь пуст", "Dictionary is empty"),
                message = vocabulary.errors.firstOrNull()
                    ?: tr("Проверьте встроенный контент приложения.", "Check the bundled app content."),
                modifier = Modifier.padding(16.dp),
            )
            return@Column
        }

        val visibleWords = vocabulary.words.filter { word ->
            val familiarity = state.familiarity[word.id]
            val matchesQuery = query.isBlank() || word.lemma.contains(query.trim(), ignoreCase = true)
            val matchesFilter = when (activeFilter) {
                WordFilter.ALL -> true
                WordFilter.NEW -> familiarity == null
                WordFilter.LEARNING -> familiarity != null && familiarity.recall < 0.8f
                WordFilter.KNOWN -> familiarity != null && familiarity.recall >= 0.8f
            }
            matchesQuery && matchesFilter
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(tr("Поиск слова", "Search a word")) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                )
            }
            item(key = "filters") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WordFilter.entries.forEach { value ->
                        FilterChip(
                            selected = activeFilter == value,
                            onClick = { filter = value.name },
                            label = { Text(value.labelRu) },
                        )
                    }
                }
            }
            item(key = "count") {
                Text(
                    text = tr("${visibleWords.size} слов", "${visibleWords.size} words"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(items = visibleWords, key = { it.id }) { word ->
                WordRow(
                    word = word,
                    familiarity = state.familiarity[word.id]?.recall ?: 0f,
                    onClick = { onOpenWord(word.id) },
                )
            }
        }
    }
}

@Composable
private fun WordRow(word: VocabularyWord, familiarity: Float, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = word.lemma,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = when {
                        word.pos == "noun" -> "n"
                        word.pos == "verb" -> "v"
                        word.pos == "adjective" -> "adj"
                        word.pos == "adverb" -> "adv"
                        else -> word.pos.take(3)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = word.primaryDefinition,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            AccuracyBar(
                accuracy = familiarity,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
            )
        }
    }
}
