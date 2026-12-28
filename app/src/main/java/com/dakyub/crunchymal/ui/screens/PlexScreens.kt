package com.dakyub.crunchymal.ui.screens

import com.dakyub.crunchymal.ui.components.WATCHED_BADGE
import com.dakyub.crunchymal.data.ratings.firstEpisodeNumber
import com.dakyub.crunchymal.ui.components.rememberSeasonRatings
import com.dakyub.crunchymal.ui.components.TrailerButton
import androidx.compose.runtime.produceState
import com.dakyub.crunchymal.PlatformApps
import com.dakyub.crunchymal.data.Provider
import com.dakyub.crunchymal.data.MissingSeason
import com.dakyub.crunchymal.data.plex.PlexMatch
import com.dakyub.crunchymal.ui.components.nextCompanionFilter
import com.dakyub.crunchymal.ui.components.CompanionFilter
import com.dakyub.crunchymal.ui.components.CompanionsButton
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Button
import androidx.tv.material3.FilterChip
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.dakyub.crunchymal.Graph
import com.dakyub.crunchymal.LocalGraph
import com.dakyub.crunchymal.PlexApp
import com.dakyub.crunchymal.data.CardItem
import com.dakyub.crunchymal.data.SeriesRef
import com.dakyub.crunchymal.data.plex.PlexDirectory
import com.dakyub.crunchymal.data.plex.PlexItem
import com.dakyub.crunchymal.data.progress.WatchStatus
import com.dakyub.crunchymal.ui.components.CenteredMessage
import com.dakyub.crunchymal.ui.components.ExpandableSynopsis
import com.dakyub.crunchymal.ui.components.SynopsisWithFallback
import com.dakyub.crunchymal.ui.components.GenresLine
import com.dakyub.crunchymal.ui.components.GridPosterWidth
import com.dakyub.crunchymal.ui.components.MalBadge
import com.dakyub.crunchymal.ui.components.MalEntryChoice
import com.dakyub.crunchymal.ui.components.MalListDialog
import com.dakyub.crunchymal.ui.components.MalRecommendationsRow
import com.dakyub.crunchymal.ui.components.SequelsRow
import com.dakyub.crunchymal.ui.components.MediaCard
import com.dakyub.crunchymal.ui.components.PosterGrid
import com.dakyub.crunchymal.ui.components.airingLabel
import com.dakyub.crunchymal.ui.components.rememberMalRecord
import com.dakyub.crunchymal.ui.components.seasonChipColors
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

private val PlexOrange = Color(0xFFE5A00D)

/** Série Plex sous forme de référence (clé MAL « plex:<id> » pour la note et les corrections). */
private fun PlexItem.showRef(graph: Graph) = SeriesRef(
    id = "plex-$ratingKey",
    title = title,
    posterUrl = graph.plex.image(thumb, 240, 360),
    // Titres TMDB (anglais, original) avant ceux de Plex, souvent en français : la fiche MAL est mieux trouvée.
    altTitles = (graph.plexLibrary.extraTitles(ratingKey) + listOfNotNull(originalTitle)).distinct(),
    malKeyOverride = "plex:$ratingKey",
)

private fun PlexItem.status(): WatchStatus = when {
    viewedLeafCount <= 0 -> WatchStatus.NOT_STARTED
    viewedLeafCount >= leafCount -> WatchStatus.COMPLETED
    else -> WatchStatus.IN_PROGRESS
}

/** Puce « Toutes » : séries de toutes les bibliothèques de séries réunies. */
private val AllLibraries = PlexDirectory(key = "", title = "Toutes", type = "show")

data class PlexUi(
    val loading: Boolean = true,
    val error: String? = null,
    val libraries: List<PlexDirectory> = emptyList(),
    val library: PlexDirectory? = null,
    val shows: List<PlexItem> = emptyList(),
    val onDeck: List<PlexItem> = emptyList(),
    val statuses: Set<WatchStatus> = emptySet(),
    val minScore: Double? = null,
    val sort: SortMode = SortMode.TITLE,
    val companion: CompanionFilter? = null,
)

class PlexViewModel(private val graph: Graph) : ViewModel() {
    val ui = MutableStateFlow(PlexUi())

    val visible = combine(ui, graph.mal.records, graph.companions.byMalId, graph.malCompletion.state) { u, mal, marks, completion ->
        // Terminée sur MAL (vue ailleurs) : comptée comme « Tout vu », masquée si l'option est activée.
        fun malDone(show: PlexItem) = completion.isCompleted(mal["plex:${show.ratingKey}"]?.malId, show.leafCount)
        u.shows
            .filter { show -> !completion.hide || !malDone(show) }
            .filter { show -> u.statuses.accepts(if (malDone(show)) WatchStatus.COMPLETED else show.status()) }
            .filter { show -> u.companion?.accepts(mal["plex:${show.ratingKey}"]?.malId?.let { marks[it] }.orEmpty()) ?: true }
            .filter { show -> u.minScore == null || (mal["plex:${show.ratingKey}"]?.score ?: -1.0) >= u.minScore }
            .let { list ->
                when (u.sort) {
                    SortMode.MAL -> list.sortedByDescending { mal["plex:${it.ratingKey}"]?.score ?: -1.0 }
                    SortMode.TITLE -> list.sortedBy { it.title.lowercase() }
                    SortMode.RECENT -> list
                }
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        load()
    }

    fun load(library: PlexDirectory? = ui.value.library) {
        viewModelScope.launch {
            ui.value = ui.value.copy(loading = true, error = null)
            runCatching {
                val libraries = ui.value.libraries.ifEmpty { graph.plex.libraries() }
                // Par défaut, toutes les bibliothèques de séries ensemble.
                val selected = library ?: if (libraries.size > 1) AllLibraries else libraries.firstOrNull()
                val onDeck = async { runCatching { graph.plex.onDeck() }.getOrDefault(emptyList()) }
                val shows = when {
                    selected == null -> emptyList()
                    selected == AllLibraries -> libraries.flatMap { graph.plex.shows(it.key) }.distinctBy { it.ratingKey }
                    else -> graph.plex.shows(selected.key)
                }
                ui.value = ui.value.copy(loading = false, libraries = libraries, library = selected, shows = shows, onDeck = onDeck.await())
                shows.forEach { graph.mal.request("plex:${it.ratingKey}", it.showRef(graph).malTitles) }
                // Épisodes vus sur Plex reportés sur MAL (synchro auto), sans ouvrir chaque fiche.
                launch { graph.plexLibrary.syncWatched(shows.associate { it.ratingKey to it.viewedLeafCount }) }
            }.onFailure { ui.value = ui.value.copy(loading = false, error = it.message ?: "Serveur Plex injoignable") }
        }
    }

    fun toggleStatus(status: WatchStatus) { ui.value = ui.value.copy(statuses = ui.value.statuses.toggle(status)) }
    fun nextMinScore() { ui.value = ui.value.copy(minScore = MinScores[(MinScores.indexOf(ui.value.minScore) + 1) % MinScores.size]) }
    fun nextSort() { ui.value = ui.value.copy(sort = SortMode.entries[(ui.value.sort.ordinal + 1) % SortMode.entries.size]) }
    fun nextCompanion() { ui.value = ui.value.copy(companion = nextCompanionFilter(ui.value.companion, graph.companions.people.value)) }
}

/** Onglet Plex : séries de la bibliothèque choisie (note MAL, progression Plex) et « Reprendre ». */
@Composable
fun PlexScreen(onOpenPlexShow: (String) -> Unit) {
    val graph = LocalGraph.current
    val connected by graph.plex.connected.collectAsState()
    if (!connected) {
        CenteredMessage("Connecte ton serveur Plex dans Réglages → Plex.")
        return
    }
    val vm = viewModel { PlexViewModel(graph) }
    val ui by vm.ui.collectAsState()
    val shows by vm.visible.collectAsState()
    val context = LocalContext.current
    val malLoggedIn by graph.malAuth.loggedIn.collectAsState()
    // Badge « Plex 1/3 » quand des saisons manquent sur le serveur (index Plex, saisons d'après TMDB).
    val libraryShows by graph.plexLibrary.shows.collectAsState()
    val completion by graph.malCompletion.state.collectAsState()
    val malRecords by graph.mal.records.collectAsState()
    val plexLabels = remember(libraryShows) {
        libraryShows.associate { it.ratingKey to PlexMatch(it.ratingKey, it.seasons, it.totalSeasons).label }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (!ui.loading) vm.load() }

    val message = when {
        ui.loading && ui.shows.isEmpty() -> "Chargement de ${graph.plex.serverName}…"
        ui.error != null -> "Erreur : ${ui.error}"
        ui.libraries.isEmpty() -> "Aucune bibliothèque de séries sur ${graph.plex.serverName}."
        shows.isEmpty() -> "Aucune série ne correspond à ces filtres."
        else -> null
    }
    PosterGrid(
        items = shows,
        message = message,
        key = { it.ratingKey },
        actionLabel = "Réessayer".takeIf { ui.error != null },
        onAction = { vm.load() },
        header = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 2.dp)) {
                Text(graph.plex.serverName, style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(if (ui.libraries.size > 1) listOf(AllLibraries) + ui.libraries else ui.libraries) { library ->
                        FilterChip(selected = library == ui.library, onClick = { vm.load(library) }) { Text(library.title) }
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(vertical = 2.dp).horizontalScroll(rememberScrollState()),
            ) {
                CycleButton("Tri", ui.sort.label, vm::nextSort)
                CycleButton("MAL ≥", ui.minScore?.toString() ?: "toutes", vm::nextMinScore)
                if (malLoggedIn) CycleButton("Vu avec", ui.companion?.label ?: "toutes", vm::nextCompanion)
                Text(
                    "${shows.size}/${ui.shows.size} séries",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusChips(ui.statuses, vm::toggleStatus)
            if (ui.onDeck.isNotEmpty()) {
                Text("Reprendre", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(ui.onDeck, key = { it.ratingKey }) { episode ->
                        val showKey = episode.grandparentRatingKey.orEmpty()
                        MediaCard(
                            item = CardItem(
                                series = SeriesRef(
                                    id = "plex-$showKey",
                                    title = episode.grandparentTitle ?: episode.title,
                                    wideUrl = graph.plex.image(episode.thumb, 400, 225),
                                    malKeyOverride = "plex:$showKey",
                                ),
                                subtitle = "${episode.episodeLabel} · ${episode.title}",
                                progress = episode.duration.takeIf { it > 0 }?.let { (episode.viewOffset.toFloat() / it).coerceIn(0f, 1f) }?.takeIf { it > 0f },
                                wide = true,
                                badges = episode.deckBadges,
                            ),
                            onClick = { PlexApp.open(context, graph.plex.machineId, episode.ratingKey, graph.settings.plexLinkFormat) },
                            onLongClick = { if (showKey.isNotBlank()) onOpenPlexShow(showKey) },
                        )
                    }
                }
            }
        },
    ) { show ->
        MediaCard(
            item = CardItem(
                series = show.showRef(graph),
                subtitle = when {
                    show.viewedLeafCount < show.leafCount &&
                        completion.isCompleted(malRecords["plex:${show.ratingKey}"]?.malId, show.leafCount) -> "✓ Terminé (MAL)"
                    show.leafCount > 0 -> "${show.viewedLeafCount}/${show.leafCount} ép."
                    else -> show.year?.toString()
                },
                progress = show.leafCount.takeIf { it > 0 }?.let { show.viewedLeafCount.toFloat() / it }?.takeIf { it > 0f },
                badges = listOf(plexLabels[show.ratingKey] ?: "Plex"),
            ),
            width = GridPosterWidth,
            onClick = { onOpenPlexShow(show.ratingKey) },
        )
    }
}

data class PlexShowUi(
    val loading: Boolean = true,
    val error: String? = null,
    val show: PlexItem? = null,
    val episodes: List<PlexItem> = emptyList(),
    val selectedSeason: Int = 0,
    /** Épisodes avec la progression de chaque profil Plex (le compte connecté en premier) ; [episodes] : profil affiché. */
    val profiles: List<Pair<String, List<PlexItem>>> = emptyList(),
    val profile: String? = null,
) {
    /** Épisodes vus par le compte connecté : seul son visionnage est reporté sur MAL. */
    val ownWatched: Int get() = profiles.firstOrNull()?.second.orEmpty().count { it.watched }

    val seasons: List<Pair<Int, List<PlexItem>>> get() = episodes.groupBy { it.parentIndex ?: 1 }.toSortedMap().map { (k, v) -> k to v }

    /** Épisode à lancer : celui commencé, sinon le premier pas vu après le dernier vu. */
    val next: PlexItem?
        get() = episodes.firstOrNull { !it.watched && it.viewOffset > 0 }
            ?: episodes.indexOfLast { it.watched }.let { last -> episodes.getOrNull(last + 1) }
}

class PlexShowViewModel(private val graph: Graph, private val ratingKey: String) : ViewModel() {
    val state = MutableStateFlow(PlexShowUi())
    private var firstResume = true

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            state.value = state.value.copy(loading = true, error = null)
            // coroutineScope : l'échec d'une requête reste dans runCatching (sinon il remonte au viewModelScope
            // et fait planter l'app quand le serveur Plex est injoignable).
            runCatching {
                coroutineScope {
                    val show = async { graph.plex.item(ratingKey) }
                    val episodes = async { graph.plex.episodesByProfile(ratingKey) }
                    show.await() to episodes.await()
                }
            }.onSuccess { (show, profiles) ->
                val current = state.value
                // Profil déjà choisi, sinon celui qui a regardé cette série en dernier (à défaut, le compte connecté).
                val (name, episodes) = profiles.firstOrNull { it.first == current.profile }
                    ?: profiles.maxBy { (_, list) -> list.maxOfOrNull { it.lastViewedAt } ?: 0L }
                val seasons = episodes.groupBy { it.parentIndex ?: 1 }.toSortedMap().keys.toList()
                val nextSeason = PlexShowUi(episodes = episodes).next?.parentIndex
                state.value = current.copy(
                    loading = false,
                    show = show,
                    episodes = episodes,
                    profiles = profiles,
                    profile = name,
                    selectedSeason = if (current.show == null) seasons.indexOf(nextSeason).coerceAtLeast(0) else current.selectedSeason,
                )
            }.onFailure { state.value = state.value.copy(loading = false, error = it.message ?: "Erreur Plex") }
        }
    }

    /** Au retour de l'app Plex, on relit la progression. */
    fun onResume() {
        if (firstResume) firstResume = false else load()
    }

    /** Affiche la progression d'un autre profil, sur la saison de son prochain épisode. */
    fun selectProfile(name: String) {
        val current = state.value
        val episodes = current.profiles.firstOrNull { it.first == name }?.second ?: return
        val chosen = current.copy(profile = name, episodes = episodes)
        val season = chosen.next?.parentIndex?.let { n -> chosen.seasons.indexOfFirst { it.first == n } } ?: -1
        state.value = chosen.copy(selectedSeason = if (season >= 0) season else 0)
    }

    fun selectSeason(index: Int) { state.value = state.value.copy(selectedSeason = index) }
}

/** Fiche d'une série Plex : note MAL, progression Plex, épisodes à lancer dans l'app Plex. */
@Composable
fun PlexShowScreen(ratingKey: String, onOpenSeries: (SeriesRef) -> Unit, onOpenMal: (Int) -> Unit) {
    val graph = LocalGraph.current
    val vm = viewModel(key = "plex-$ratingKey") { PlexShowViewModel(graph, ratingKey) }
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onResume() }
    val malKey = "plex:$ratingKey"
    val libraryShows by graph.plexLibrary.shows.collectAsState()
    var malListOpen by remember { mutableStateOf(false) }
    var correcting by remember { mutableStateOf(false) }
    // Correction MAL d'une saison (appui long sur sa puce) : clé MAL et recherche proposée.
    var correctingSeason by remember { mutableStateOf<Pair<String, String>?>(null) }
    val malRecords by graph.mal.records.collectAsState()
    val show = state.show
    if (malListOpen) {
        // Série puis chaque saison (même clé MAL que sa puce), la saison affichée présélectionnée.
        val seasonChoices = state.seasons.mapIndexed { index, (number, _) ->
            MalEntryChoice("Saison $number", if (index == 0 && number <= 1) malKey else "plexseason:$ratingKey:$number")
        }
        MalListDialog(
            choices = listOf(MalEntryChoice("Série", malKey)) + seasonChoices,
            onDismiss = { malListOpen = false },
            initialKey = seasonChoices.getOrNull(state.selectedSeason)?.malKey,
        )
    }
    if (correcting && show != null) MalCorrectionDialog(malKey = malKey, initialQuery = show.title, onDismiss = { correcting = false })
    correctingSeason?.let { (key, query) -> MalCorrectionDialog(malKey = key, initialQuery = query, onDismiss = { correctingSeason = null }) }

    when {
        state.loading && show == null -> CenteredMessage("Chargement…")
        state.error != null && show == null -> CenteredMessage(state.error!!, "Réessayer") { vm.load() }
        show != null -> {
            val ref = show.showRef(graph)
            val record = rememberMalRecord(malKey, ref.malTitles)
            val watched = state.episodes.count { it.watched }
            val next = state.next
            val seasons = state.seasons
            val season = seasons.getOrNull(state.selectedSeason)
            val listState = rememberLazyListState()
            val scope = rememberCoroutineScope()
            // Synchro MAL : épisodes vus sur Plex reportés sur la fiche MAL (option des réglages).
            val ownWatched = state.ownWatched
            LaunchedEffect(record?.malId, ownWatched) {
                val malId = record?.malId ?: return@LaunchedEffect
                runCatching { graph.malSync.sync(malId, ownWatched) }.getOrNull()
                    ?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 48.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        AsyncImage(
                            model = graph.plex.image(show.thumb, 300, 450),
                            contentDescription = show.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.width(150.dp).aspectRatio(0.7f).clip(RoundedCornerShape(8.dp)),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(show.title, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                MalBadge(malKey, ref.malTitles, large = true)
                                Text(
                                    listOfNotNull(
                                        record?.scoredBy?.let { String.format(Locale.FRANCE, "%,d votes", it) },
                                        record?.title?.takeIf { it != show.title }?.let { "MAL : $it" },
                                        airingLabel(record?.airing),
                                        show.year?.toString(),
                                        "$watched/${state.episodes.size} vus".takeIf { state.episodes.isNotEmpty() },
                                        "Plex",
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            GenresLine(record?.genres, emptyList())
                            // Focus sur le résumé : la fiche remonte tout en haut (titre, note MAL).
                            SynopsisWithFallback(
                                show.summary,
                                titles = listOfNotNull(record?.englishTitle) + ref.malTitles,
                                malId = record?.malId,
                                onFocused = { scope.launch { delay(150); listState.animateScrollToItem(0) } },
                                service = "de Plex",
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                Button(onClick = {
                                    val episode = next ?: state.episodes.firstOrNull()
                                    if (episode != null) PlexApp.open(context, graph.plex.machineId, episode.ratingKey, graph.settings.plexLinkFormat)
                                }) {
                                    Text(
                                        when {
                                            next == null && watched > 0 -> "▶ Revoir"
                                            next != null && (watched > 0 || next.viewOffset > 0) -> "▶ Reprendre ${next.episodeLabel}"
                                            else -> "▶ Regarder"
                                        }
                                    )
                                }
                                OutlinedButton(onClick = { malListOpen = true }) { Text("Ma liste MAL") }
                                CompanionsButton(listOf(MalEntryChoice("Série", malKey)))
                                TrailerButton(ref.malTitles, tmdbId = libraryShows.firstOrNull { it.ratingKey == ratingKey }?.tmdbId)
                                OutlinedButton(onClick = { correcting = true }) { Text("Corriger MAL") }
                                OtherSourceButtons(record?.malId, onOpenSeries)
                                OutlinedButton(onClick = { vm.load() }) { Text("↻") }
                            }
                            // Plusieurs profils Plex : à qui sont les épisodes « vus » affichés.
                            if (state.profiles.size > 1) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                    state.profiles.forEach { (name, list) ->
                                        FilterChip(selected = name == state.profile, onClick = { vm.selectProfile(name) }, colors = seasonChipColors(PlexOrange)) {
                                            Text("$name · ${list.count { it.watched }}/${list.size} vus")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // Titre anglais (TMDB) pour chercher les saisons sur MAL et les notes des épisodes.
                val englishTitle = graph.plexLibrary.extraTitles(ratingKey).firstOrNull()
                if (seasons.isNotEmpty()) {
                    item {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(seasons) { index, (number, episodes) ->
                                // Saison 1 : fiche MAL de la série ; les suivantes ont leur propre fiche MAL.
                                val key = if (index == 0 && number <= 1) malKey else "plexseason:$ratingKey:$number"
                                val titles = if (key == malKey) ref.malTitles else plexSeasonMalTitles(englishTitle ?: show.title, show.title, number)
                                FilterChip(
                                    selected = index == state.selectedSeason,
                                    onClick = { vm.selectSeason(index) },
                                    onLongClick = { correctingSeason = key to (titles.firstOrNull() ?: show.title) },
                                    colors = seasonChipColors(PlexOrange),
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("Saison $number · ${episodes.count { it.watched }}/${episodes.size}")
                                        MalBadge(key, titles)
                                        // Diffusion de la saison d'après MAL (en cours, terminée, pas encore sortie).
                                        airingLabel(malRecords[key]?.airing)?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                                    }
                                }
                            }
                        }
                    }
                }
                season?.let { (seasonNumber, episodes) ->
                    item {
                        // Notes IMDb / TMDB des épisodes de la saison, comme sur les fiches Crunchyroll et ADN.
                        val ratings = rememberSeasonRatings(
                            (listOfNotNull(englishTitle) + ref.malTitles).distinct(),
                            seasonNumber,
                            episodeCount = episodes.size,
                            episodesBefore = seasons.take(state.selectedSeason).sumOf { it.second.size },
                        )
                        val firstNumber = firstEpisodeNumber(episodes.map { it.index })
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (seasons.size > 1) {
                            Text(
                                "Appui long sur une saison pour corriger sa correspondance MAL.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            itemsIndexed(episodes, key = { _, it -> it.ratingKey }) { position, episode ->
                                val rating = ratings.find(episode.index, position, firstNumber)
                                MediaCard(
                                    item = CardItem(
                                        series = SeriesRef(
                                            id = episode.ratingKey,
                                            title = "${episode.episodeLabel} · ${episode.title}",
                                            wideUrl = graph.plex.image(episode.thumb, 400, 225),
                                        ),
                                        subtitle = listOfNotNull(
                                            rating?.label,
                                            if (episode.duration > 0) "${episode.duration / 60000} min" else null,
                                        ).joinToString(" · ").ifBlank { null },
                                        progress = when {
                                            episode.watched -> 1f
                                            episode.duration > 0 && episode.viewOffset > 0 -> (episode.viewOffset.toFloat() / episode.duration).coerceIn(0f, 1f)
                                            else -> null
                                        },
                                        wide = true,
                                        badges = if (episode.watched) listOf(WATCHED_BADGE) else emptyList(),
                                    ),
                                    onClick = { PlexApp.open(context, graph.plex.machineId, episode.ratingKey, graph.settings.plexLinkFormat) },
                                    showMal = false,
                                )
                            }
                        }
                        if (ratings.info.isNotBlank()) {
                            Text(ratings.info, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        }
                    }
                }
                // Saisons qui manquent sur le serveur, et où les regarder.
                item { MissingSeasons(ratingKey, seasons.map { it.first }.toSet(), record?.malId, onOpenSeries) }
                // Recommandations des membres MAL, avec où les regarder.
                item { SequelsRow(setOfNotNull(record?.malId), null, onOpenSeries, onOpenMal) }
                item { MalRecommendationsRow(record?.malId, onOpenSeries, onOpenMal) }
            }
        }
    }
}

/** Fiches Crunchyroll / ADN de la même série, si l'app les trouve : la progression y est suivie à part. */
@Composable
private fun OtherSourceButtons(malId: Int?, onOpenSeries: (SeriesRef) -> Unit) {
    val graph = LocalGraph.current
    val availability by graph.availability.found.collectAsState()
    val selected by graph.providers.selected.collectAsState()
    val crUsable = graph.auth.loggedIn.collectAsState().value && Provider.CRUNCHYROLL in selected
    LaunchedEffect(malId) {
        val id = malId ?: return@LaunchedEffect
        if (id !in graph.availability.found.value) {
            runCatching { graph.mal.details(id) }.getOrNull()?.let { graph.availability.request(it, crunchyrollEnabled = crUsable) }
        }
    }
    val found = malId?.let { availability[it] } ?: return
    found.crunchyroll?.takeIf { crUsable }?.let { cr ->
        OutlinedButton(onClick = { onOpenSeries(SeriesRef(cr.id, cr.title, cr.slug, cr.posterUrl, provider = Provider.CRUNCHYROLL)) }) {
            Text("Fiche Crunchyroll")
        }
    }
    found.adn?.takeIf { Provider.ADN in selected }?.let { adn ->
        OutlinedButton(onClick = { onOpenSeries(SeriesRef(adn.id, adn.title, posterUrl = adn.posterUrl, provider = Provider.ADN)) }) {
            Text("Fiche ADN")
        }
    }
}

/**
 * Saisons diffusées absentes du serveur Plex (d'après TMDB) : où les regarder en France, avec les fiches
 * Crunchyroll / ADN de la série si l'app les trouve et les apps des autres plateformes.
 */
@Composable
private fun MissingSeasons(ratingKey: String, present: Set<Int>, malId: Int?, onOpenSeries: (SeriesRef) -> Unit) {
    val graph = LocalGraph.current
    val shows by graph.plexLibrary.shows.collectAsState()
    val tmdbId = shows.firstOrNull { it.ratingKey == ratingKey }?.tmdbId ?: return
    if (present.isEmpty()) return
    val missing by produceState<List<MissingSeason>?>(null, tmdbId, present) {
        value = runCatching { graph.watchPlatforms.missingSeasons(tmdbId, present) }.getOrDefault(emptyList())
    }
    val list = missing?.takeIf { it.isNotEmpty() } ?: return
    val availability by graph.availability.found.collectAsState()
    val crLoggedIn by graph.auth.loggedIn.collectAsState()
    LaunchedEffect(malId) {
        val id = malId ?: return@LaunchedEffect
        runCatching { graph.mal.details(id) }.getOrNull()?.let { graph.availability.request(it, crunchyrollEnabled = crLoggedIn) }
    }
    val found = malId?.let { availability[it] }
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Saisons absentes de ton serveur Plex", style = MaterialTheme.typography.titleMedium)
        list.forEach { season ->
            val named = season.name.takeIf { !Regex("""(?i)^(season|saison)\s*\d+$""").matches(it.trim()) }
            Text(
                "Saison ${season.number}" + (named?.let { " « $it »" } ?: "") + (season.year?.let { " · $it" } ?: "") + " — " +
                    season.platforms.joinToString(", ").ifBlank { "plateformes non renseignées sur TMDB" },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        val others = list.flatMap { it.platforms }.distinct().filter { it != "Crunchyroll" && it != "ADN" }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            found?.crunchyroll?.takeIf { crLoggedIn }?.let { cr ->
                item {
                    OutlinedButton(onClick = {
                        onOpenSeries(SeriesRef(cr.id, cr.title, cr.slug, cr.posterUrl, provider = Provider.CRUNCHYROLL))
                    }) { Text("Fiche Crunchyroll") }
                }
            }
            found?.adn?.let { adn ->
                item {
                    OutlinedButton(onClick = {
                        onOpenSeries(SeriesRef(adn.id, adn.title, posterUrl = adn.posterUrl, provider = Provider.ADN))
                    }) { Text("Fiche ADN") }
                }
            }
            items(others) { platform ->
                OutlinedButton(onClick = { PlatformApps.open(context, platform) }) { Text("▶ $platform") }
            }
        }
    }
}

/** Titres pour chercher la fiche MAL d'une saison Plex (« Titre season 2 », « Titre 2 »). */
private fun plexSeasonMalTitles(englishTitle: String, plexTitle: String, number: Int): List<String> =
    listOf(englishTitle, plexTitle).distinct().flatMap { title -> listOf("$title season $number", "$title $number") }.distinct()
