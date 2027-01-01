package com.dakyub.crunchymal.ui.screens

import com.dakyub.crunchymal.data.CacheLoads
import com.dakyub.crunchymal.ui.components.prepareMalAnime
import com.dakyub.crunchymal.ui.components.malCardItem
import com.dakyub.crunchymal.ui.components.ViewersButton
import androidx.tv.material3.OutlinedButton
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import com.dakyub.crunchymal.PlexApp
import com.dakyub.crunchymal.data.plexShowKey
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import com.dakyub.crunchymal.ui.components.nextCompanionFilter
import com.dakyub.crunchymal.ui.components.CompanionFilter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.dakyub.crunchymal.Graph
import com.dakyub.crunchymal.LocalGraph
import com.dakyub.crunchymal.playEpisode
import com.dakyub.crunchymal.data.adn.AdnShow
import com.dakyub.crunchymal.data.adn.AdnVideo
import com.dakyub.crunchymal.data.CardItem
import com.dakyub.crunchymal.data.Provider
import com.dakyub.crunchymal.data.SeriesRef
import com.dakyub.crunchymal.data.progress.WatchStatus
import androidx.compose.runtime.LaunchedEffect
import com.dakyub.crunchymal.data.crunchyroll.CrPanel
import com.dakyub.crunchymal.data.crunchyroll.best
import com.dakyub.crunchymal.data.crunchyroll.originalEpisodesOnly
import com.dakyub.crunchymal.ui.components.CenteredMessage
import com.dakyub.crunchymal.ui.components.MediaCard
import android.net.Uri
import com.dakyub.crunchymal.data.crunchyroll.CrFeedItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import com.dakyub.crunchymal.data.DateUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.joinAll
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** [minMal] : rangée filtrée dynamiquement sur la note MAL (ex. « Pépites non vues »). */
data class HomeRow(val key: String, val title: String, val items: List<CardItem>, val minMal: Double? = null)

/** [rowErrors] : rangées qui n'ont pas pu être chargées (titre : erreur), affichées pour le diagnostic. */
data class HomeState(
    val loading: Boolean = true,
    val rows: List<HomeRow> = emptyList(),
    val error: String? = null,
    val rowErrors: List<String> = emptyList(),
)

fun CrPanel.toSeriesCard(): CardItem = CardItem(
    series = SeriesRef(
        id = id,
        title = title,
        slug = slugTitle,
        posterUrl = images.posterTall.best(240),
        wideUrl = images.posterWide.best(400),
    ),
    subtitle = seriesMetadata?.let { m ->
        listOfNotNull(m.launchYear?.toString(), m.episodeCount.takeIf { it > 0 }?.let { "$it ép." }).joinToString(" · ")
    }?.ifBlank { null },
)

/** Carte "épisode" (historique, derniers épisodes) : vignette large + série associée. */
fun CrPanel.toEpisodeCard(playhead: Long = 0, fullyWatched: Boolean = false, fallbackSeriesId: String = ""): CardItem {
    val meta = episodeMetadata
    val duration = meta?.durationMs ?: 0
    return CardItem(
        series = SeriesRef(
            id = meta?.seriesId?.takeIf { it.isNotBlank() } ?: fallbackSeriesId,
            title = meta?.seriesTitle?.takeIf { it.isNotBlank() } ?: title,
            slug = meta?.seriesSlugTitle.orEmpty(),
            wideUrl = images.thumbnail.best(400),
        ),
        subtitle = "S${meta?.seasonNumber ?: "?"} E${meta?.episode?.ifBlank { null } ?: meta?.episodeNumber ?: "?"} · $title",
        episodeId = id,
        progress = when {
            fullyWatched -> 1f
            duration > 0 && playhead > 0 -> playhead * 1000f / duration
            else -> null
        },
        wide = true,
    )
}

fun CrPanel.toCard(): CardItem = if (type == "episode") toEpisodeCard() else toSeriesCard()

enum class HomeSort(val label: String) { DEFAULT("Par défaut"), MAL("Note MAL") }

data class HomeFilters(
    val sort: HomeSort = HomeSort.DEFAULT,
    val statuses: Set<WatchStatus> = emptySet(),
    val minScore: Double? = null,
    val companion: CompanionFilter? = null,
) {
    /** Le filtre « Vu avec » a besoin de la fiche MAL de chaque série (les marques sont des tags MAL). */
    val needsMal: Boolean get() = sort == HomeSort.MAL || minScore != null || companion != null
}

data class HomeVisible(val rows: List<HomeRow> = emptyList(), val progressKnown: Int = 0, val progressNeeded: Int = 0)

class HomeViewModel(private val graph: Graph) : ViewModel() {
    val state = MutableStateFlow(HomeState())
    val filters = MutableStateFlow(HomeFilters())
    private var progressJob: Job? = null

    /** Rangées après filtres (statut, note MAL) et tri ; les rangées vides disparaissent. */
    private val seenAndMarks = combine(graph.mal.myListSeenIds, graph.companions.byMalId, graph.malCompletion.state) { seen, marks, completion ->
        Triple(seen, marks, completion)
    }

    val visible = combine(state, filters, graph.progress.summaries, graph.mal.records, seenAndMarks) { st, f, summaries, mal, seenMarks ->
        val (malSeen, marks, completion) = seenMarks
        /** Terminée sur MAL (vue avant, ou sur l'autre service) : comptée comme « Tout vu ». */
        fun malDone(item: CardItem) = completion.isCompleted(mal[item.series.malKey]?.malId, summaries[item.series.progressKey]?.total)
        fun statusOf(item: CardItem) = if (malDone(item)) WatchStatus.COMPLETED else summaries[item.series.progressKey]?.status
        val rows = st.rows.mapNotNull { row ->
            val items = row.items
                .filter { item -> !completion.hide || !malDone(item) }
                .filter { f.statuses.accepts(statusOf(it)) }
                .filter { item -> f.minScore == null || (mal[item.series.malKey]?.score ?: -1.0) >= f.minScore }
                .filter { item -> row.minMal == null || (mal[item.series.malKey]?.score ?: -1.0) >= row.minMal }
                .filter { item -> f.companion?.accepts(mal[item.series.malKey]?.malId?.let { marks[it] }.orEmpty()) ?: true }
                // Pépites : on retire aussi ce qui est déjà commencé (progression) ou vu d'après la liste MAL.
                .filter { item ->
                    row.minMal == null || (
                        summaries[item.series.progressKey]?.started != true &&
                            mal[item.series.malKey]?.malId?.let { it in malSeen } != true
                        )
                }
                .let { list ->
                    if (f.sort == HomeSort.MAL || row.minMal != null) list.sortedByDescending { mal[it.series.malKey]?.score ?: -1.0 }
                    else list
                }
            items.takeIf { it.isNotEmpty() }?.let { row.copy(items = it) }
        }
        val refs = trackableSeries(st)
        HomeVisible(
            rows = rows,
            progressKnown = refs.count { summaries.containsKey(it.progressKey) },
            progressNeeded = if (f.statuses.isEmpty()) 0 else refs.size,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeVisible())

    /** Séries dont la progression peut être calculée (ADN : compte connecté). */
    private fun trackableSeries(st: HomeState = state.value) = st.rows.flatMap { it.items }
        .map { it.series }
        .filter { graph.progressAvailable(it) }
        .distinctBy { it.progressKey }

    fun nextSort() {
        filters.value = filters.value.copy(sort = HomeSort.entries[(filters.value.sort.ordinal + 1) % HomeSort.entries.size])
        applyFilterNeeds()
    }

    fun toggleStatus(status: WatchStatus) {
        filters.value = filters.value.copy(statuses = filters.value.statuses.toggle(status))
        applyFilterNeeds()
    }

    fun nextCompanion() {
        filters.value = filters.value.copy(companion = nextCompanionFilter(filters.value.companion, graph.companions.people.value))
        applyFilterNeeds()
    }

    fun nextMinScore() {
        filters.value = filters.value.copy(minScore = MinScores[(MinScores.indexOf(filters.value.minScore) + 1) % MinScores.size])
        applyFilterNeeds()
    }

    /** Demande les notes MAL et/ou la progression de toutes les séries quand un filtre en a besoin. */
    private fun applyFilterNeeds() {
        val f = filters.value
        // Option « masquer ce que j'ai terminé sur MAL » : il faut la fiche MAL de chaque série.
        if (f.needsMal || graph.settings.hideMalCompleted) {
            state.value.rows.flatMap { it.items }.distinctBy { it.series.malKey }
                .forEach { graph.mal.request(it.series.malKey, it.series.malTitles) }
        }
        progressJob?.cancel()
        if (f.statuses.isNotEmpty()) {
            val refs = trackableSeries()
            progressJob = viewModelScope.launch {
                refs.forEach { ref -> launch { runCatching { graph.ensureProgress(ref) } } }
            }
        }
    }
    private var job: Job? = null

    private var loadedFor: Pair<Set<Provider>, Boolean>? = null

    /** Charge (ou recharge si les services affichés ou la connexion ADN ont changé). */
    fun ensure(providers: Set<Provider>, adnLoggedIn: Boolean) {
        if (providers to adnLoggedIn != loadedFor) load()
    }

    // Rangées courantes : conservées pour pouvoir rafraîchir « Reprendre » seule au retour de Crunchyroll.
    private var loaders: List<Pair<String, suspend () -> List<CardItem>>> = emptyList()
    private var results: Array<List<CardItem>?> = emptyArray()
    private var done = BooleanArray(0)
    private var firstError: String? = null
    private var lastResumeRefresh = 0L
    /** « Reprendre » unique : Crunchyroll, ADN et Plex mêlés par date de visionnage. */
    private val continueLoader = continueWatching()
    private val newEpisodesLoader = newEpisodesRow()
    private val sequelsLoader = sequelsRow()
    private val forYouLoader = forYouRow()
    private val gemsLoader = gemsRow()
    private val adnGemsLoader = adnGemsRow()
    /** Rangées filtrées sur la note MAL (8+) : la note est demandée pour toutes leurs séries. */
    private val gemLoaders get() = listOf(gemsLoader, adnGemsLoader)
    private var errors: Array<String?> = emptyArray()

    fun load() {
        val providers = graph.providers.selected.value
        val adnLoggedIn = graph.adn.loggedIn.value
        loadedFor = providers to adnLoggedIn
        job?.cancel()
        job = viewModelScope.launch {
            state.value = HomeState(loading = true)
            val list = mutableListOf<Pair<String, suspend () -> List<CardItem>>>()
            if (Provider.CRUNCHYROLL in providers) {
                val feed = runCatching { graph.api.homeFeed() }.getOrNull()
                val official = feed?.let { feedLoaders(it) }?.takeIf { it.isNotEmpty() } ?: fallbackLoaders()
                // « Nouveaux épisodes pour toi » en tête, « Pépites non vues » après les premières rangées.
                list += "Nouveaux épisodes pour toi" to newEpisodesLoader
                list += official.take(2)
                list += "Pépites non vues (MAL 8+)" to gemsLoader
                list += official.drop(2)
            }
            if (Provider.ADN in providers) {
                if (adnLoggedIn && Provider.CRUNCHYROLL !in providers) list.add(0, "Nouveaux épisodes pour toi" to newEpisodesLoader)
                list += adnLoaders()
            }
            // « Reprendre » (tous services) : à sa place dans le fil Crunchyroll, sinon juste après les nouveaux épisodes.
            if (list.none { it.second === continueLoader }) {
                val after = list.indexOfFirst { it.second === newEpisodesLoader }
                list.add(after + 1, "Reprendre" to continueLoader)
            }
            // Suites des séries terminées sur MAL, juste après « Reprendre ».
            if (graph.malAuth.loggedIn.value) {
                list.add(list.indexOfFirst { it.second === continueLoader } + 1, "Suites de tes séries terminées" to sequelsLoader)
                list.add(list.indexOfFirst { it.second === sequelsLoader } + 1, "Recommandé pour toi (d'après tes notes MAL)" to forYouLoader)
            }

            // Les rangées s'affichent au fur et à mesure, dans l'ordre du fil officiel.
            // Tableaux locaux : une rangée d'un chargement annulé n'écrit pas dans ceux du suivant.
            loaders = list
            val res = arrayOfNulls<List<CardItem>>(list.size).also { results = it }
            val errs = arrayOfNulls<String>(list.size).also { errors = it }
            val dn = BooleanArray(list.size).also { done = it }
            firstError = null
            lastResumeRefresh = System.currentTimeMillis()
            list.mapIndexed { i, (_, loader) ->
                launch {
                    runCatching { loader() }
                        .onSuccess { items ->
                            res[i] = items
                            // Les pépites sont filtrées sur la note MAL : on la demande pour toutes.
                            if (gemLoaders.any { it === loader }) items.forEach { graph.mal.request(it.series.malKey, it.series.malTitles) }
                        }
                        .onFailure {
                            if (it is CancellationException) return@onFailure
                            if (firstError == null) firstError = it.message
                            errs[i] = it.message ?: it.javaClass.simpleName
                        }
                    dn[i] = true
                    publish()
                }
            }.joinAll()
            publish()
            applyFilterNeeds()
            // Chaîne de l'écran d'accueil Android TV : nouveaux épisodes puis reprises.
            val channelItems = listOf(newEpisodesLoader, continueLoader).flatMap { loader ->
                list.indexOfFirst { it.second === loader }.takeIf { it >= 0 }?.let { res.getOrNull(it) }.orEmpty()
            }
            if (channelItems.isNotEmpty()) launch { graph.homeChannel.publish(channelItems) }
        }
    }

    private fun publish() {
        val rows = loaders.indices.mapNotNull { i ->
            results.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let {
                HomeRow("$i", loaders[i].first, it, minMal = if (gemLoaders.any { g -> g === loaders[i].second }) 8.0 else null)
            }
        }
        val finished = done.all { it }
        state.value = HomeState(
            loading = !finished,
            rows = rows,
            error = if (finished && rows.isEmpty()) firstError ?: "Rien à afficher" else null,
            rowErrors = loaders.indices.mapNotNull { i -> errors.getOrNull(i)?.let { "${loaders[i].first} : ${it.take(120)}" } },
        )
    }

    /** Au retour dans l'app (après un épisode), seules les rangées « Reprendre » sont rechargées. */
    fun onResume() {
        if (System.currentTimeMillis() - lastResumeRefresh < 20_000) return
        lastResumeRefresh = System.currentTimeMillis()
        for (loader in listOf(continueLoader)) {
            val index = loaders.indexOfFirst { it.second === loader }
            if (index < 0) continue
            viewModelScope.launch {
                runCatching { loader() }.onSuccess { replaceRow(loader, it) }
            }
        }
    }

    /** Remplace le contenu d'une rangée déjà affichée (sans effet si l'accueil a été rechargé autrement). */
    private fun replaceRow(loader: suspend () -> List<CardItem>, items: List<CardItem>) {
        val index = loaders.indexOfFirst { it.second === loader }
        if (index < 0 || index >= results.size) return
        results[index] = items
        publish()
    }

    private fun row(block: suspend () -> List<CardItem>): suspend () -> List<CardItem> = block

    private fun continueWatching(): suspend () -> List<CardItem> = { graph.resumeCards(viewModelScope, graph.providers.selected.value) }

    private fun newEpisodesRow(): suspend () -> List<CardItem> = { graph.newEpisodeCards(graph.providers.selected.value) }

    /**
     * Suites (en cours, à venir, sorties) des séries terminées sur MAL et absentes de la liste. Rangée tirée
     * du cache, puis remplacée sur place si la mise à jour (appels MAL, en arrière-plan) y change quelque chose.
     */
    private fun sequelsRow(): suspend () -> List<CardItem> = {
        val crEnabled = Provider.CRUNCHYROLL in graph.providers.selected.value && graph.auth.loggedIn.value
        val before = graph.sequels.sequels.value
        viewModelScope.launch {
            runCatching {
                graph.sequels.refresh(crEnabled)
                if (graph.sequels.sequels.value != before) replaceRow(sequelsLoader, sequelCards())
            }
        }
        sequelCards()
    }

    private suspend fun sequelCards(): List<CardItem> {
        CacheLoads.awaitAll()
        val crUsable = graph.auth.loggedIn.value
        val sequels = graph.sequels.sequels.value
        val animes = sequels.map { it.toAnime() }
        graph.prepareMalAnime(animes)
        val found = graph.availability.found.value
        val platforms = graph.watchPlatforms.found.value
        return sequels.zip(animes).map { (info, anime) ->
            // La date en premier : sur une affiche, la fin du sous-titre est coupée.
            val status = when (info.airing) {
                "currently_airing" -> "En cours" + (anime.release?.let { " · depuis le $it".takeIf { _ -> info.startDate?.length == 10 } ?: " · $it" } ?: "")
                "not_yet_aired" -> "À venir · " + (anime.release ?: "date inconnue")
                else -> anime.release?.let { "Sorti · $it" } ?: "Déjà sorti"
            }
            malCardItem(
                anime, found[info.malId], platforms[info.malId], graph.providers.selected.value, crUsable,
                subtitle = "$status\nSuite de « ${info.prequelTitle} »",
            ).card.copy(subtitleLines = 4)
        }
    }

    /** Recommandations MAL d'après tes séries notées 8+ (calculées une fois par jour), sans celles vues depuis. */
    private fun forYouRow(): suspend () -> List<CardItem> = {
        val crUsable = graph.auth.loggedIn.value
        val items = graph.forYou.items()
        val seen = graph.mal.myListSeenIds.value
        val visible = items.filter { it.malId !in seen }
        graph.prepareMalAnime(visible.map { it.toAnime() })
        CacheLoads.awaitAll()
        val found = graph.availability.found.value
        val platforms = graph.watchPlatforms.found.value
        val statuses = graph.mal.myListStatuses.value
        visible.map { item ->
            val because = item.because.firstOrNull()?.let { first ->
                "Comme « $first »" + if (item.because.size > 1) " et ${item.because.size - 1} autre" + (if (item.because.size > 2) "s" else "") else ""
            }
            val planned = "Dans tes « À voir »".takeIf { statuses[item.malId] == "plan_to_watch" }
            malCardItem(
                item.toAnime(), found[item.malId], platforms[item.malId], graph.providers.selected.value, crUsable,
                subtitle = listOfNotNull(planned, because).joinToString(" · ").ifBlank { null },
            ).card
        }
    }

    /** Séries populaires jamais commencées ; la rangée ne garde que celles notées 8+ sur MAL. */
    private fun gemsRow(): suspend () -> List<CardItem> = {
        coroutineScope {
            val popular = async { graph.api.browse("popularity", n = 100) }
            // Historique complet (toutes les pages, en cache 12 h) + watchlist + liste MAL de l'utilisateur.
            val history = async { runCatching { graph.history.watchedSeriesIds() }.getOrDefault(emptySet()) }
            val watchlist = async { runCatching { graph.watchlist.get() }.getOrDefault(emptyList()) }
            launch { graph.mal.refreshMyListSeenIds() }
            val started = history.await() + watchlist.await().filter { !it.neverWatched }.map { it.series.id }
            popular.await().filter { it.id !in started }.map { it.toSeriesCard() }
        }
    }

    private fun watchlistRow(): suspend () -> List<CardItem> = {
        graph.watchlist.get().take(30).map { e -> CardItem(series = e.series, episodeId = e.nextEpisodeId) }
    }

    private fun feedLoaders(feed: List<CrFeedItem>): List<Pair<String, suspend () -> List<CardItem>>> {
        val api = graph.api
        return feed.mapNotNull { item ->
            val title = item.title.ifBlank { item.sourceMediaTitle }
            when (item.resourceType) {
                "dynamic_collection" -> when (item.responseType) {
                    "history" -> "Reprendre" to continueLoader
                    "watchlist" -> title.ifBlank { "Ma watchlist" } to watchlistRow()
                    "recommendations" -> title.ifBlank { "Recommandé pour vous" } to row {
                        api.recommendations().map { it.toCard() }
                    }
                    "because_you_watched" -> item.sourceMediaId.takeIf { it.isNotBlank() }?.let { id ->
                        title.ifBlank { "Parce que vous avez regardé" } to row { api.similarTo(id).map { it.toCard() } }
                    }
                    "browse", "recent_episodes" -> title to row {
                        // Les doublages étant retirés, on demande plus d'épisodes pour garder une rangée bien remplie.
                        val params = feedParams(item).let { p ->
                            if (item.responseType == "recent_episodes" || p["type"] == "episode") p + ("n" to "60") else p
                        }
                        api.browseWith(params).originalEpisodesOnly().take(30).map { it.toCard() }
                    }
                    else -> null
                }
                "curated_collection" -> if (item.responseType == "series" && item.ids.isNotEmpty()) {
                    title to row { api.objects(item.ids).map { it.toCard() } }
                } else null
                else -> null
            }
        }
    }

    /** Paramètres de browse : query_params si présents, sinon ceux du lien (sans les variables de locale). */
    private fun feedParams(item: CrFeedItem): Map<String, String> {
        val fromJson = item.queryParams?.mapValues { (_, v) ->
            (v as? JsonPrimitive)?.content ?: v.toString()
        }.orEmpty()
        val fromLink = item.link.substringAfter('?', "").split('&').mapNotNull { part ->
            val k = part.substringBefore('=', "")
            val v = Uri.decode(part.substringAfter('=', ""))
            if (k.isBlank() || v.isBlank()) null else k to v
        }.toMap()
        return (fromLink + fromJson).filter { (k, v) ->
            k !in setOf("locale", "preferred_audio_language") && !v.contains('{')
        }
    }

    private fun adnLoaders(): List<Pair<String, suspend () -> List<CardItem>>> = listOfNotNull(
        ("ADN · Ma watchlist" to adnWatchlistRow()).takeIf { graph.adn.loggedIn.value },
        "ADN · Derniers épisodes" to adnLatestRow(),
        "ADN · Simulcasts" to row { graph.adn.catalog(order = "popular", simulcastOnly = true, limit = 40).map { it.toCard() } },
        "ADN · Pépites non vues (MAL 8+)" to adnGemsLoader,
        "ADN · Populaires" to row { graph.adn.catalog(order = "popular", limit = 40).map { it.toCard() } },
    )

    /** Watchlist ADN, avec la progression déjà connue de chaque série. */
    private fun adnWatchlistRow(): suspend () -> List<CardItem> = {
        CacheLoads.awaitAll()
        val summaries = graph.progress.summaries.value
        graph.adnWatchlist.get().take(30).map { e ->
            val s = summaries[e.series.progressKey]
            CardItem(
                series = e.series,
                episodeId = s?.nextEpisodeId ?: e.nextEpisodeId,
                subtitle = when {
                    s == null -> null
                    s.status == WatchStatus.COMPLETED -> "✓ ${s.watched}/${s.total} ép."
                    s.status == WatchStatus.NOT_STARTED -> "Non commencée"
                    else -> "${s.watched}/${s.total} ép." + (s.nextLabel?.let { " · suite : $it" } ?: "")
                },
                progress = s?.takeIf { it.total > 0 && it.watched > 0 }?.let { it.watched.toFloat() / it.total },
            )
        }
    }

    /** Épisodes sortis sur ADN ces 7 derniers jours (calendrier), les plus récents d'abord. */
    private fun adnLatestRow(): suspend () -> List<CardItem> = {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val dayLabel = java.text.SimpleDateFormat("EEE d", java.util.Locale.FRANCE)
        val now = System.currentTimeMillis()
        coroutineScope {
            (0..6).map { daysAgo ->
                async {
                    val day = java.util.Date(now - daysAgo * 86_400_000L)
                    runCatching { graph.adn.calendar(format.format(day)) }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }.flatten()
            .distinctBy { it.id }
            .mapNotNull { video ->
                val time = DateUtils.parse(video.releaseDate) ?: return@mapNotNull null
                val show = video.show ?: return@mapNotNull null
                if (time.time > now) null else Triple(video, show, time)
            }
            .sortedByDescending { it.third }
            .take(30)
            .map { (video, show, time) -> adnEpisodeCard(show, video, dayLabel.format(time), null) }
    }

    /** Séries populaires d'ADN jamais commencées ; la rangée ne garde que celles notées 8+ sur MAL. */
    private fun adnGemsRow(): suspend () -> List<CardItem> = {
        coroutineScope {
            val popular = async { graph.adn.catalog(order = "popular", limit = 100) }
            val loggedIn = graph.adn.loggedIn.value
            val history = async { if (loggedIn) runCatching { graph.adn.viewingHistory() }.getOrDefault(emptyList()) else emptyList() }
            val watchlist = async { runCatching { graph.adnWatchlist.get() }.getOrDefault(emptyList()) }
            launch { graph.mal.refreshMyListSeenIds() }
            val started = history.await().mapNotNull { it.show?.id?.toString() }.toSet() +
                watchlist.await().filter { !it.neverWatched }.map { it.series.id }
            popular.await().filter { it.id.toString() !in started }.map { it.toCard() }
        }
    }

    private fun fallbackLoaders(): List<Pair<String, suspend () -> List<CardItem>>> = listOf(
        "Reprendre" to continueLoader,
        "Ma watchlist" to watchlistRow(),
        "Populaires" to row { graph.api.browse("popularity").map { it.toSeriesCard() } },
        "Nouveautés" to row { graph.api.browse("newly_added").map { it.toSeriesCard() } },
    )
}

@Composable
fun HomeScreen(
    onOpenSeries: (SeriesRef) -> Unit,
    onOpenPlexShow: (String) -> Unit = {},
    onOpenMal: (Int) -> Unit = {},
    onNavigate: (String) -> Unit = {},
) {
    val graph = LocalGraph.current
    val vm = viewModel { HomeViewModel(graph) }
    val state by vm.state.collectAsState()
    val visible by vm.visible.collectAsState()
    val filters by vm.filters.collectAsState()
    val providers by graph.providers.selected.collectAsState()
    val adnLoggedIn by graph.adn.loggedIn.collectAsState()
    val malLoggedIn by graph.malAuth.loggedIn.collectAsState()
    var tonightOpen by remember { mutableStateOf(takeTonightReopen()) }
    if (tonightOpen) {
        TonightDialog(onDismiss = { tonightOpen = false }, onOpenSeries = onOpenSeries, onOpenMal = onOpenMal, onOpenPlexShow = onOpenPlexShow)
    }
    LaunchedEffect(providers, adnLoggedIn) { vm.ensure(providers, adnLoggedIn) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onResume() }
    val context = LocalContext.current

    when {
        state.loading && state.rows.isEmpty() -> CenteredMessage("Chargement…")
        state.error != null -> CenteredMessage(state.error!!, "Réessayer") { vm.load() }
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item(key = "filters") {
                Column(Modifier.padding(horizontal = 48.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        OutlinedButton(onClick = { tonightOpen = true }) { Text("🎲 Que regarder ce soir ?") }
                        OutlinedButton(onClick = { onNavigate("history") }) { Text("🕘 Historique") }
                        if (malLoggedIn) ViewersButton()
                        CycleButton("Tri", filters.sort.label, vm::nextSort)
                        CycleButton("MAL ≥", filters.minScore?.toString() ?: "toutes", vm::nextMinScore)
                        if (malLoggedIn) CycleButton("Vu avec", filters.companion?.label ?: "toutes", vm::nextCompanion)
                        if (visible.progressNeeded > 0) {
                            Text(
                                "progression ${visible.progressKnown}/${visible.progressNeeded}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    StatusChips(filters.statuses, vm::toggleStatus)
                    state.rowErrors.forEach { message ->
                        Text(
                            "Rangée non chargée · $message",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                        )
                    }
                }
            }
            if (visible.rows.isEmpty() && !state.loading) {
                item(key = "empty") {
                    Text(
                        if (visible.progressNeeded > visible.progressKnown) "Calcul de la progression…" else "Aucune série ne correspond à ces filtres.",
                        modifier = Modifier.padding(horizontal = 48.dp),
                    )
                }
            }
            items(visible.rows, key = { it.key }) { row ->
                Column {
                    Text(
                        row.title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(start = 48.dp, bottom = 12.dp),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        items(row.items) { item ->
                            MediaCard(
                                item = item,
                                onClick = {
                                    val plexShow = item.series.plexShowKey
                                    // Carte MAL (suites) : fiche Crunchyroll / ADN si l'app l'a trouvée, sinon fiche MAL.
                                    val malOnly = item.series.id.takeIf { it.startsWith("mal-") }?.removePrefix("mal-")?.toIntOrNull()
                                    when {
                                        plexShow != null -> onOpenPlexShow(plexShow)
                                        malOnly != null -> graph.availability.found.value[malOnly]
                                            ?.refFor(graph.providers.selected.value, graph.auth.loggedIn.value)
                                            ?.let(onOpenSeries) ?: onOpenMal(malOnly)
                                        item.series.id.isNotBlank() -> onOpenSeries(item.series)
                                        item.episodeId != null -> playEpisode(context, item.series, item.episodeId)
                                    }
                                },
                                // Appui long : lecture directe (épisodes Plex dans l'app Plex).
                                onLongClick = item.plexEpisodeKey?.let { key ->
                                    { PlexApp.open(context, graph.plex.machineId, key, graph.settings.plexLinkFormat) }
                                } ?: item.episodeId?.let { id -> { playEpisode(context, item.series, id) } },
                            )
                        }
                    }
                }
            }
        }
    }
}
