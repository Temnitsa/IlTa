package com.iltatrainer.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.iltatrainer.app.data.VocabularyCard
import com.iltatrainer.app.data.VocabularyReview
import com.iltatrainer.app.domain.VocabularyAnswer
import com.iltatrainer.app.domain.VocabularySrs
import com.iltatrainer.app.ui.VoiceAnswerLauncher
import com.iltatrainer.app.ui.VoiceInputState
import com.iltatrainer.app.ui.components.VoiceIcons
import com.iltatrainer.app.ui.components.rememberSpeaker
import com.iltatrainer.app.ui.tr

/**
 * A flashcard session: English definition on the front, the learner recalls the word by typing it
 * or saying it aloud. Both answer modes are always available on the same card.
 */
@Composable
fun CardSessionScreen(
    cards: List<VocabularyCard>,
    onReview: (VocabularyReview) -> Unit,
    onExit: () -> Unit,
    voiceLauncher: VoiceAnswerLauncher?,
    modifier: Modifier = Modifier,
) {
    if (cards.isEmpty()) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = tr("Нет карточек для повторения", "No cards to review"),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onExit) { Text(tr("Назад", "Back")) }
        }
        return
    }

    var index by rememberSaveable { mutableIntStateOf(0) }
    var answers by rememberSaveable { mutableIntStateOf(0) }
    var correct by rememberSaveable { mutableIntStateOf(0) }
    var finished by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf("") }
    var feedback by remember { mutableStateOf<Feedback?>(null) }
    var voiceState by remember { mutableStateOf(VoiceInputState.IDLE) }
    var liveText by remember { mutableStateOf("") }
    var micPressed by remember { mutableStateOf(false) }
    var voiceStatus by remember { mutableStateOf<String?>(null) }
    var startedAt by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var translationVisible by rememberSaveable { mutableStateOf(true) }

    val card = cards[index.coerceIn(0, cards.lastIndex)]
    val speaker = rememberSpeaker()
    val context = LocalContext.current
    val voiceActive = voiceState != VoiceInputState.IDLE
    val micAvailable = voiceLauncher?.isAvailable == true

    // Load the model while the learner reads the definition, so the first held mic press is
    // ready almost immediately instead of copying 43 MiB after the answer was spoken.
    LaunchedEffect(voiceLauncher) {
        voiceLauncher?.prewarm()
    }
    // Leaving the session while recording must not keep the microphone open.
    DisposableEffect(voiceLauncher) {
        onDispose { voiceLauncher?.cancel() }
    }

    fun applyResult(result: VocabularyAnswer.Result, spoken: Boolean, transcript: String?, responseMs: Long) {
        val rating = VocabularySrs.ratingFor(result.correct, responseMs)
        answers += 1
        if (result.correct) correct += 1
        feedback = Feedback(result = result, spoken = spoken, transcript = transcript)
        onReview(
            VocabularyReview(
                card = card,
                rating = rating,
                answeredWithVoice = spoken,
                correct = result.correct,
                almost = result.almost,
                exactSpelling = result.exactSpelling,
                responseMs = responseMs,
            ),
        )
        if (result.correct) {
            speaker(card.word.lemma)
        }
    }

    fun submitWritten() {
        if (feedback != null || input.isBlank()) return
        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        applyResult(VocabularyAnswer.checkWritten(card.word, input), spoken = false, transcript = null, responseMs = elapsed)
    }

    val micPermissionError = tr(
        "Нужен доступ к микрофону, чтобы ответить голосом.",
        "Microphone access is required for voice answers.",
    )
    val micPermissionGranted = tr(
        "Доступ к микрофону выдан.",
        "Microphone access granted.",
    )
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        voiceStatus = if (granted) micPermissionGranted else micPermissionError
    }

    fun beginVoice() {
        val launcher = voiceLauncher
        if (launcher == null || !launcher.isAvailable || feedback != null) return
        if (voiceState != VoiceInputState.IDLE) return
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceStatus = null
        liveText = ""
        launcher.startListening(
            keyterms = (listOf(card.word.lemma) + card.word.forms).distinct(),
            onState = { state -> voiceState = state },
            onPartial = { transcript -> liveText = transcript },
            onResult = { transcript ->
                liveText = ""
                val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                applyResult(
                    VocabularyAnswer.checkSpoken(card.word, transcript),
                    spoken = true,
                    transcript = transcript,
                    responseMs = elapsed,
                )
            },
            onError = { message ->
                // Keep what the recognizer already heard in the field instead of wiping it:
                // the learner can correct the transcript manually and submit it.
                if (liveText.isNotBlank() && input.isBlank()) {
                    input = liveText
                }
                liveText = ""
                voiceStatus = message
            },
        )
    }

    fun endVoice() {
        voiceLauncher?.stopListening()
    }

    fun next() {
        if (index >= cards.lastIndex) {
            finished = true
        } else {
            index += 1
            input = ""
            feedback = null
            voiceStatus = null
            voiceState = VoiceInputState.IDLE
            liveText = ""
            micPressed = false
            startedAt = SystemClock.elapsedRealtime()
        }
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        SessionTopBar(
            counter = "${index + 1}/${cards.size}",
            fraction = if (finished) 1f else (index + 1).toFloat() / cards.size,
            onClose = onExit,
        )

        if (finished) {
            SessionSummary(
                total = answers,
                correct = correct,
                onDone = onExit,
            )
            return@Column
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = tr("Вспомните английское слово", "Recall the English word"),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(
                        text = partOfSpeechLabel(card.word.pos),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = card.sense.definition,
                        style = MaterialTheme.typography.titleMedium.copy(lineHeight = 24.sp),
                    )
                }
            }

            if (feedback == null) {
                OutlinedTextField(
                    value = if (voiceActive) liveText else input,
                    onValueChange = { if (!voiceActive) input = it },
                    readOnly = voiceActive,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = {
                        Text(
                            when (voiceState) {
                                VoiceInputState.LISTENING -> tr("Слушаю и записываю…", "Listening…")
                                VoiceInputState.PREPARING -> tr("Готовлю распознавание…", "Preparing…")
                                VoiceInputState.RECOGNIZING -> tr("Распознаю речь…", "Recognizing speech…")
                                VoiceInputState.IDLE -> tr("Напишите слово", "Type the word")
                            },
                        )
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submitWritten() }),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { submitWritten() },
                        enabled = input.isNotBlank() && !voiceActive,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(tr("Проверить", "Check"))
                    }
                    val micContentDescription = tr("Ответить голосом", "Answer by voice")
                    val micColor = if (micPressed || voiceState != VoiceInputState.IDLE) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                    Surface(
                        modifier = Modifier
                            .size(48.dp)
                            .then(
                                if (micAvailable) {
                                    Modifier.pointerInput(card.id, micAvailable) {
                                        detectTapGestures(
                                            onPress = {
                                                micPressed = true
                                                beginVoice()
                                                tryAwaitRelease()
                                                micPressed = false
                                                endVoice()
                                            },
                                        )
                                    }
                                } else {
                                    Modifier
                                },
                            )
                            .semantics {
                                contentDescription = micContentDescription
                                role = Role.Button
                            },
                        shape = RoundedCornerShape(12.dp),
                        color = micColor,
                        contentColor = MaterialTheme.colorScheme.primary,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (voiceState == VoiceInputState.LISTENING) {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                                )
                            } else {
                                Icon(
                                    imageVector = VoiceIcons.Mic,
                                    contentDescription = null,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
                when (voiceState) {
                    VoiceInputState.LISTENING -> Text(
                        text = tr("Слушаю…", "Listening…"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    VoiceInputState.PREPARING -> Text(
                        text = tr("Готовлю распознавание…", "Preparing recognition…"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    VoiceInputState.RECOGNIZING -> Text(
                        text = tr("Распознаю…", "Recognizing…"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    VoiceInputState.IDLE -> when {
                        voiceStatus != null -> Text(
                            text = voiceStatus.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        !micAvailable -> Text(
                            text = tr(
                                "Голосовой ответ недоступен на этом устройстве.",
                                "Voice answers are not available on this device.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                val current = feedback ?: return@Column
                FeedbackCard(
                    card = card,
                    feedback = current,
                    showTranslation = translationVisible,
                    onToggleTranslation = { translationVisible = !translationVisible },
                    onPronounce = { speaker(card.word.lemma) },
                )
                Button(
                    onClick = { next() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = if (index >= cards.lastIndex) {
                            tr("Показать результат", "Show result")
                        } else {
                            tr("Далее", "Next")
                        },
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private data class Feedback(
    val result: VocabularyAnswer.Result,
    val spoken: Boolean,
    val transcript: String?,
)

@Composable
private fun SessionTopBar(counter: String, fraction: Float, onClose: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Close, contentDescription = tr("Выйти", "Exit"))
            }
            Text(
                text = tr("Карточки", "Cards"),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = counter,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 16.dp),
            )
        }
        LinearProgressIndicator(
            progress = { fraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .height(6.dp),
            strokeCap = StrokeCap.Round,
            drawStopIndicator = {},
        )
    }
}

@Composable
private fun FeedbackCard(
    card: VocabularyCard,
    feedback: Feedback,
    showTranslation: Boolean,
    onToggleTranslation: () -> Unit,
    onPronounce: () -> Unit,
) {
    val correct = feedback.result.correct
    val container = when {
        !correct -> MaterialTheme.colorScheme.errorContainer
        feedback.result.almost -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val content = when {
        !correct -> MaterialTheme.colorScheme.onErrorContainer
        feedback.result.almost -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = container,
        contentColor = content,
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = when {
                    !correct -> tr("✕ Неверно", "✕ Not quite")
                    feedback.result.almost -> tr("≈ Почти", "≈ Almost")
                    else -> tr("✓ Верно", "✓ Correct")
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = card.word.lemma,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (card.word.ipa.isNotBlank()) {
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = "/${card.word.ipa}/",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onPronounce) {
                    Text("🔊", style = MaterialTheme.typography.titleLarge)
                }
            }
            if (feedback.spoken && !feedback.transcript.isNullOrBlank()) {
                Text(
                    text = tr("Распознано: ${feedback.transcript}", "Recognized: ${feedback.transcript}"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val example = card.sense.examples.firstOrNull()
            if (example != null) {
                HorizontalDivider(color = content.copy(alpha = 0.2f))
                Text(example.en, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                if (example.ru.isNotBlank()) {
                    if (showTranslation) {
                        Text(example.ru, style = MaterialTheme.typography.bodySmall)
                    } else {
                        TextButton(onClick = onToggleTranslation) {
                            Text(tr("Показать перевод", "Show translation"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionSummary(total: Int, correct: Int, onDone: () -> Unit) {
    val percent = if (total == 0) 0 else correct * 100 / total
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = tr("Сессия завершена", "Session complete"),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = tr("$correct из $total верно · $percent%", "$correct of $total correct · $percent%"),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = onDone,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text(tr("Готово", "Done"))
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
