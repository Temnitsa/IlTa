package com.iltatrainer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.iltatrainer.app.asr.MoonshineVoiceLauncher
import com.iltatrainer.app.core.AppLanguage
import com.iltatrainer.app.data.AppContainer
import com.iltatrainer.app.data.ContentLoadResult
import com.iltatrainer.app.data.UpdateManager
import com.iltatrainer.app.data.UpdateState
import com.iltatrainer.app.data.VocabularyCard
import com.iltatrainer.app.data.VocabularyLoadResult
import com.iltatrainer.app.domain.PracticeMode
import com.iltatrainer.app.domain.SessionConfig
import com.iltatrainer.app.domain.StatsCalculator
import com.iltatrainer.app.domain.TOPIC_SESSION_SIZE
import com.iltatrainer.app.ui.components.EmptyState
import com.iltatrainer.app.ui.components.StatsBarIcon
import com.iltatrainer.app.ui.screens.CardSessionScreen
import com.iltatrainer.app.ui.screens.CardsHomeScreen
import com.iltatrainer.app.ui.screens.DictionaryScreen
import com.iltatrainer.app.ui.screens.HomeScreen
import com.iltatrainer.app.ui.screens.PracticeScreen
import com.iltatrainer.app.ui.screens.PrepositionTopicScreen
import com.iltatrainer.app.ui.screens.ResultScreen
import com.iltatrainer.app.ui.screens.RuleDetailScreen
import com.iltatrainer.app.ui.screens.SectionScreen
import com.iltatrainer.app.ui.screens.SettingsScreen
import com.iltatrainer.app.ui.screens.StatsScreen
import com.iltatrainer.app.ui.screens.TopicsScreen
import com.iltatrainer.app.ui.screens.WordDetailScreen
import com.iltatrainer.app.ui.theme.IlTaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** How many new cards a day the Cards section introduces on top of due reviews. */
private const val NEW_CARDS_PER_DAY = 10

@Composable
fun IlTaApp(container: AppContainer) {
    val progress by container.progressStore.state.collectAsState()
    val contentState by produceState<ContentLoadResult?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { container.contentRepository.load() }
    }
    val vocabularyState by produceState<VocabularyLoadResult?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { container.vocabularyRepository.load() }
    }

    // IlTa 3.0 is Russian-only: the language is pinned regardless of old saved configs.
    CompositionLocalProvider(LocalLanguage provides AppLanguage.RU) {
        IlTaTheme(themeMode = progress.settings.themeMode) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                val content = contentState
                val vocabulary = vocabularyState
                when {
                    content == null || vocabulary == null ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(strokeWidth = 2.dp)
                        }
                    content.sections.isEmpty() || content.rules.isEmpty() || content.questions.isEmpty() ->
                        EmptyState(
                            title = "Контент не загрузился",
                            message = (content.errors.firstOrNull() ?: "assets/data is empty")
                                .ifBlank { "assets/data is empty" },
                            modifier = Modifier.padding(24.dp),
                        )
                    else -> AppContent(container = container, content = content, vocabulary = vocabulary)
                }
            }
        }
    }
}

@Composable
private fun AppContent(
    container: AppContainer,
    content: ContentLoadResult,
    vocabulary: VocabularyLoadResult,
) {
    val progress by container.progressStore.state.collectAsState()
    val vocabularyProgress by container.vocabularyStore.state.collectAsState()
    LaunchedEffect(content) {
        container.progressStore.contentInfo = com.iltatrainer.app.data.ContentInfo(
            sections = content.sections.size,
            rules = content.rules.size,
            questions = content.questions.size,
        )
    }
    val navigator = remember { AppNavigator() }
    val screen = navigator.current
    val context = LocalContext.current
    val updateManager = remember { UpdateManager(context) }
    val voiceLauncher = remember(context) { MoonshineVoiceLauncher(context) }
    val updateState by updateManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        updateManager.check(force = false)
    }

    val isTab = screen is Screen.Home || screen is Screen.Stats || screen is Screen.Settings

    val startPractice: (SessionConfig, String) -> Unit = { config, title ->
        navigator.push(Screen.Practice(config, title))
    }

    val dueCards = container.vocabularyStore.dueCards(vocabulary.cards)
    val newCards = container.vocabularyStore.newCards(vocabulary.cards, limit = NEW_CARDS_PER_DAY)
    val sessionCardIds = (dueCards + newCards).map { it.id }
    val grammarProgress = StatsCalculator.learningProgress(progress, content.rules, content.questions)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (isTab) {
                AppBottomBar(
                    current = screen,
                    onSelect = { target -> navigator.resetTo(target) },
                    hasUpdate = updateState is UpdateState.Available,
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (screen) {
                Screen.Home -> HomeScreen(
                    grammarTopicCount = content.rules.size,
                    grammarQuestionCount = content.questions.size,
                    grammarProgress = grammarProgress,
                    vocabulary = vocabulary,
                    vocabularyStore = container.vocabularyStore,
                    onOpenGrammar = { navigator.push(Screen.Topics) },
                    onOpenCards = { navigator.push(Screen.CardsHome) },
                    modifier = Modifier.fillMaxSize(),
                )

                Screen.Topics -> TopicsScreen(
                    sections = content.sections,
                    rules = content.rules,
                    questions = content.questions,
                    progress = progress,
                    contentErrors = content.errors,
                    onStartQuickPractice = { ruleIds, types ->
                        startPractice(
                            SessionConfig(
                                mode = PracticeMode.QUICK,
                                size = progress.settings.sessionSize,
                                ruleIds = ruleIds,
                                types = types,
                            ),
                            "Быстрая тренировка",
                        )
                    },
                    onStartMistakes = {
                        startPractice(
                            SessionConfig(PracticeMode.MISTAKES, size = progress.settings.sessionSize),
                            "Работа над ошибками",
                        )
                    },
                    onOpenSection = { sectionId -> navigator.push(Screen.Section(sectionId)) },
                    onBack = { navigator.pop() },
                    modifier = Modifier.fillMaxSize(),
                )

                Screen.CardsHome -> CardsHomeScreen(
                    vocabulary = vocabulary,
                    dueCount = dueCards.size,
                    newCount = newCards.size,
                    knownWords = container.vocabularyStore.knownWords(),
                    reviewsToday = container.vocabularyStore.reviewedToday(),
                    onBack = { navigator.pop() },
                    onStartSession = {
                        if (sessionCardIds.isNotEmpty()) {
                            navigator.push(Screen.CardSession(sessionCardIds))
                        }
                    },
                    onOpenDictionary = { navigator.push(Screen.Dictionary) },
                    modifier = Modifier.fillMaxSize(),
                )

                Screen.Dictionary -> DictionaryScreen(
                    vocabulary = vocabulary,
                    state = vocabularyProgress,
                    onBack = { navigator.pop() },
                    onOpenWord = { wordId -> navigator.push(Screen.WordDetail(wordId)) },
                    modifier = Modifier.fillMaxSize(),
                )

                is Screen.WordDetail -> {
                    val word = vocabulary.wordsById[screen.wordId]
                    if (word == null) {
                        EmptyState(
                            title = "Слово не найдено",
                            message = "Вернитесь в словарь и выберите другое слово.",
                            modifier = Modifier.padding(24.dp),
                        )
                    } else {
                        WordDetailScreen(
                            word = word,
                            familiarity = container.vocabularyStore.familiarityFor(word.id),
                            schedules = word.senses.map { sense ->
                                container.vocabularyStore.scheduleFor(VocabularyCard(word, sense))
                            },
                            onBack = { navigator.pop() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                is Screen.CardSession -> {
                    val cards = screen.cardIds.mapNotNull { vocabulary.cardsById[it] }
                    CardSessionScreen(
                        cards = cards,
                        onReview = { review -> container.vocabularyStore.record(review) },
                        onExit = { navigator.pop() },
                        voiceLauncher = voiceLauncher,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                is Screen.Section -> {
                    val sectionId = screen.sectionId
                    val section = content.sectionsById[sectionId]
                    val sectionTitle = section?.title?.text(AppLanguage.RU).orEmpty()
                    SectionScreen(
                        section = section,
                        rules = content.rulesBySection[sectionId].orEmpty(),
                        questions = content.questions,
                        questionsByRule = content.questionsByRule,
                        progress = progress,
                        sessionSize = progress.settings.sessionSize,
                        onBack = { navigator.pop() },
                        onOpenRule = { ruleId ->
                            val target = if (sectionId == "prepositions") {
                                Screen.PrepositionTopic(ruleId)
                            } else {
                                Screen.RuleDetail(ruleId)
                            }
                            navigator.push(target)
                        },
                        onPracticeSection = {
                            if (sectionId.isNotBlank()) {
                                val ids = content.questionsForSection(sectionId)
                                    .map { it.id }
                                    .shuffled(Random.Default)
                                    .take(progress.settings.sessionSize)
                                if (ids.isNotEmpty()) {
                                    startPractice(
                                        SessionConfig(
                                            mode = PracticeMode.RETRY,
                                            size = ids.size,
                                            questionIds = ids,
                                        ),
                                        "Тренировка: $sectionTitle",
                                    )
                                }
                            }
                        },
                    )
                }

                is Screen.PrepositionTopic -> {
                    val ruleId = screen.ruleId
                    val topic = content.prepositions.topicFor(ruleId)
                    val rule = content.rulesById[ruleId]
                    PrepositionTopicScreen(
                        rule = rule,
                        topic = topic,
                        questions = content.questions.filter { it.ruleId == ruleId },
                        progress = progress,
                        onBack = { navigator.pop() },
                        onTrain = {
                            startPractice(
                                SessionConfig(
                                    mode = PracticeMode.TOPIC,
                                    ruleId = ruleId,
                                    size = TOPIC_SESSION_SIZE,
                                ),
                                rule?.title?.text(AppLanguage.RU)?.let { "Тренировка: $it" } ?: "Тренировка",
                            )
                        },
                    )
                }

                is Screen.RuleDetail -> {
                    val ruleId = screen.ruleId
                    RuleDetailScreen(
                        rule = content.rulesById[ruleId],
                        questions = content.questions.filter { it.ruleId == ruleId },
                        progress = progress,
                        onBack = { navigator.pop() },
                        onTrain = {
                            startPractice(
                                SessionConfig(
                                    mode = PracticeMode.TOPIC,
                                    ruleId = ruleId,
                                    size = TOPIC_SESSION_SIZE,
                                ),
                                "Тренировка",
                            )
                        },
                    )
                }

                Screen.Stats -> StatsScreen(
                    rules = content.rules,
                    questions = content.questions,
                    progress = progress,
                    modifier = Modifier.fillMaxSize(),
                )

                Screen.Settings -> SettingsScreen(
                    progress = progress,
                    store = container.progressStore,
                    questionCount = content.questions.size,
                    ruleCount = content.rules.size,
                    updateState = updateState,
                    onCheckUpdates = {
                        scope.launch { updateManager.check(force = true) }
                    },
                    onDownloadUpdate = {
                        val info = (updateState as? UpdateState.Available)?.info
                        if (info != null) {
                            scope.launch { updateManager.downloadAndInstall(info) }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                is Screen.Practice -> PracticeScreen(
                    config = screen.config,
                    title = screen.title,
                    allQuestions = content.questions,
                    rulesById = content.rulesById,
                    progress = progress,
                    language = AppLanguage.RU,
                    onAnswer = { question, correct, responseTimeMs ->
                        container.progressStore.recordAnswer(
                            question = question,
                            correct = correct,
                            responseTimeMs = responseTimeMs,
                        )
                    },
                    onExit = {
                        if (!navigator.pop()) navigator.resetTo(Screen.Home)
                    },
                    onFinish = { result ->
                        navigator.replace(Screen.Result(result, screen.title))
                    },
                )

                is Screen.Result -> ResultScreen(
                    result = screen.result,
                    rulesById = content.rulesById,
                    language = AppLanguage.RU,
                    onReviewMistakes = {
                        startPractice(
                            SessionConfig(PracticeMode.MISTAKES, size = progress.settings.sessionSize),
                            "Работа над ошибками",
                        )
                    },
                    onDone = {
                        if (!navigator.pop()) navigator.resetTo(Screen.Home)
                    },
                )
            }
        }
    }

    BackHandler(enabled = navigator.canGoBack && screen !is Screen.Practice) {
        navigator.pop()
    }
}

@Composable
private fun AppBottomBar(
    current: Screen,
    onSelect: (Screen) -> Unit,
    hasUpdate: Boolean,
) {
    val inGrammar = current is Screen.Topics || current is Screen.Section ||
        current is Screen.RuleDetail || current is Screen.PrepositionTopic
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
        ) {
            NavigationBarItem(
                selected = current is Screen.Home || inGrammar,
                onClick = { onSelect(Screen.Home) },
                icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                label = { Text("Главная") },
                colors = navItemColors(),
            )
            NavigationBarItem(
                selected = current is Screen.Stats,
                onClick = { onSelect(Screen.Stats) },
                icon = { StatsBarIcon() },
                label = { Text("Статистика") },
                colors = navItemColors(),
            )
            NavigationBarItem(
                selected = current is Screen.Settings,
                onClick = { onSelect(Screen.Settings) },
                icon = {
                    Box {
                        Icon(Icons.Filled.Settings, contentDescription = null)
                        if (hasUpdate) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 3.dp, y = (-3).dp)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                        }
                    }
                },
                label = { Text("Настройки") },
                colors = navItemColors(),
            )
        }
    }
}

@Composable
private fun navItemColors() = NavigationBarItemDefaults.colors(
    selectedIconColor = MaterialTheme.colorScheme.primary,
    selectedTextColor = MaterialTheme.colorScheme.primary,
    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
)
