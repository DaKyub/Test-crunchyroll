package com.dakyub.crunchymal.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Button
import androidx.tv.material3.FilterChip
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import com.dakyub.crunchymal.Graph
import com.dakyub.crunchymal.LocalGraph
import com.dakyub.crunchymal.data.CardItem
import com.dakyub.crunchymal.data.CompanionTags
import com.dakyub.crunchymal.data.SeriesRef
import com.dakyub.crunchymal.data.mal.MalAnime
import com.dakyub.crunchymal.data.mal.MalRecord
import com.dakyub.crunchymal.data.plexShowKey
import com.dakyub.crunchymal.data.progress.WatchStatus
import com.dakyub.crunchymal.ui.components.CompanionFilter
import com.dakyub.crunchymal.ui.components.MediaCard
import com.dakyub.crunchymal.ui.components.malCardItem
import com.dakyub.crunchymal.ui.components.malGenreLabel
import com.dakyub.crunchymal.ui.components.nextCompanionFilter
import com.dakyub.crunchymal.ui.components.prepareMalAnime
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Série candidate : en cours (Crunchyroll, ADN, Plex) ou dans la liste MAL « À voir » ([anime]). */
private data class TonightCandidate(val card: CardItem, val inProgress: Boolean, val anime: MalAnime? = null)

private data class TonightInfo(val malId: Int?, val genres: List<String>, val score: Double?)

private fun TonightCandidate.info(records: Map<String, MalRecord>): TonightInfo =
    anime?.let { TonightInfo(it.malId, it.genres, it.score) }
        ?: records[card.series.malKey].let { TonightInfo(it?.malId, it?.genres.orEmpty(), it?.score) }

/** Un tirage. [fromFilter] : fait par un changement de filtre et non par « Relancer ». */
private class TonightRoll(val picks: List<TonightCandidate>, val possible: Int, val fromFilter: Boolean)

/**
 * Tirages et filtres de la soirée, gardés hors de la fenêtre : ouvrir une fiche puis revenir ne perd rien.
 * En mémoire seulement ; remis à zéro après [EXPIRY_MS] sans tirage.
 */
private object TonightSession {
    private const val EXPIRY_MS = 12L * 3600 * 1000
    private const val MAX_ROLLS = 50

    /** Une fiche a été ouverte depuis la fenêtre : l'accueil la rouvre au retour. */
    var reopen = false
    private var lastRollAt = 0L
    /** « Qui regarde ? » au moment où le filtre « Avec » a été réglé. */
    private var viewer: String? = null

    var includeInProgress by mutableStateOf(true)
    var includeToWatch by mutableStateOf(true)
    var availableOnly by mutableStateOf(true)
    var companion by mutableStateOf<CompanionFilter?>(null)
    var genre by mutableStateOf<String?>(null)
    var minScore by mutableStateOf<Double?>(null)
    private var rolls by mutableStateOf<List<TonightRoll>>(emptyList())
    /** Tirage affiché. */
    var index by mutableStateOf(0)

    private val current: TonightRoll? get() = rolls.getOrNull(index)
    val count: Int get() = rolls.size
    val possible: Int get() = current?.possible ?: 0

    /** Séries du tirage affiché, avec la progression de [candidates] (un épisode a pu être vu depuis). */
    fun shown(candidates: List<TonightCandidate>): List<TonightCandidate> {
        val fresh = candidates.filter { it.inProgress }.associateBy { it.card.series.id }
        return current?.picks.orEmpty().map { if (it.inProgress) fresh[it.card.series.id] ?: it else it }
    }

    /**
     * Ajoute un tirage et l'affiche. Il remplace le précédent seulement si celui-ci était vide, ou si les deux
     * viennent des filtres : faire défiler un filtre ne remplit pas l'historique.
     */
    fun add(eligible: List<TonightCandidate>, fromFilter: Boolean) {
        val last = rolls.lastOrNull()
        val replace = last != null && (last.picks.isEmpty() || fromFilter && last.fromFilter && index == rolls.lastIndex)
        rolls = ((if (replace) rolls.dropLast(1) else rolls) + TonightRoll(eligible.shuffled().take(3), eligible.size, fromFilter)).takeLast(MAX_ROLLS)
        index = rolls.lastIndex
        lastRollAt = System.currentTimeMillis()
    }

    fun start(currentViewer: String?) {
        if (System.currentTimeMillis() - lastRollAt > EXPIRY_MS) {
            rolls = emptyList()
            index = 0
            includeInProgress = true
            includeToWatch = true
            availableOnly = true
            genre = null
            minScore = null
            companion = currentViewer?.let { CompanionFilter(it, true) }
        } else if (currentViewer != viewer) {
            companion = currentViewer?.let { CompanionFilter(it, true) }
        }
        viewer = currentViewer
    }
}

/** Vrai une seule fois après une fiche ouverte depuis « Que regarder ce soir ? » : la fenêtre se rouvre au retour. */
internal fun takeTonightReopen(): Boolean = TonightSession.reopen.also { TonightSession.reopen = false }

/** Séries en cours (pas finies, pas « à jour ») et liste MAL « À voir ». */
private suspend fun Graph.tonightCandidates(): List<TonightCandidate> = coroutineScope {
    val selected = providers.selected.value
    val startedPart = async {
        runCatching { started.get(selected, crunchyrollUsable = auth.loggedIn.value) }.getOrDefault(emptyList())
    }
    val plexPart = async { if (plex.connected.value) runCatching { plexResumeCards() }.getOrDefault(emptyList()) else emptyList() }
    val toWatchPart = async {
        if (!malAuth.loggedIn.value) emptyList()
        else runCatching { mal.myListCached(maxAgeMs = 30 * 60_000) }.getOrDefault(emptyList())
            .filter { it.status.status == "plan_to_watch" }.map { it.anime }
    }
    val summaries = progress.summaries.value
    val inProgress = startedPart.await()
        .filter { e -> summaries[e.series.progressKey]?.status.let { it != WatchStatus.COMPLETED && it != WatchStatus.UP_TO_DATE } }
        .map { e ->
            mal.request(e.series.malKey, e.series.malTitles)
            val summary = summaries[e.series.progressKey]
            TonightCandidate(
                CardItem(
                    series = e.series,
                    episodeId = summary?.nextEpisodeId ?: e.nextEpisodeId,
                    subtitle = summary?.nextLabel?.let { "Suite : $it" } ?: "En cours",
                ),
                inProgress = true,
            )
        }
    val plexItems = plexPart.await().map { (card, _) -> TonightCandidate(card.copy(wide = false), inProgress = true) }
    val toWatch = toWatchPart.await()
    // Plateformes des « À voir » : vérifiées en arrière-plan, prises en compte aux tirages suivants.
    prepareMalAnime(toWatch)
    (inProgress + plexItems).distinctBy { it.card.series.malKey } +
        toWatch.map { TonightCandidate(CardItem(series = SeriesRef(id = "mal-${it.malId}", title = it.title)), inProgress = false, anime = it) }
}

/**
 * « Que regarder ce soir ? » : 3 séries tirées au hasard parmi celles en cours et la liste « À voir »,
 * selon avec qui on regarde, le genre et la note MAL. « Relancer » pour d'autres propositions ;
 * les tirages précédents restent accessibles (voir [TonightSession]).
 */
@Composable
fun TonightDialog(
    onDismiss: () -> Unit,
    onOpenSeries: (SeriesRef) -> Unit,
    onOpenMal: (Int) -> Unit,
    onOpenPlexShow: (String) -> Unit,
) {
    val graph = LocalGraph.current
    val malLoggedIn by graph.malAuth.loggedIn.collectAsState()
    var candidates by remember { mutableStateOf<List<TonightCandidate>?>(null) }
    // « Qui regarde ? » choisi ce soir : filtre « Avec » réglé sur la première personne (sinon toutes).
    val session = remember {
        TonightSession.apply { start(graph.companions.currentViewers().minByOrNull { it == CompanionTags.ALONE }) }
    }
    // Filtre changé avant la fin du chargement : le tirage se fera une fois les séries connues.
    var rollWhenLoaded by remember { mutableStateOf(false) }

    /** Candidats qui passent les filtres, avec la carte « À voir » à jour (plateformes trouvées depuis). */
    fun eligible(): List<TonightCandidate> {
        val records = graph.mal.records.value
        val marks = graph.companions.byMalId.value
        val plannedMarks = graph.companions.plannedByMalId.value
        val found = graph.availability.found.value
        val platforms = graph.watchPlatforms.found.value
        val providers = graph.providers.selected.value
        val crUsable = graph.auth.loggedIn.value
        val completion = graph.malCompletion.state.value
        val summaries = graph.progress.summaries.value
        return candidates.orEmpty().mapNotNull { candidate ->
            if (candidate.inProgress && !session.includeInProgress || !candidate.inProgress && !session.includeToWatch) return@mapNotNull null
            val resolved = candidate.anime?.let { anime ->
                val item = malCardItem(anime, found[anime.malId], platforms[anime.malId], providers, crUsable, subtitle = "À voir")
                if (session.availableOnly && item.card.badges.isEmpty()) return@mapNotNull null
                candidate.copy(card = item.card)
            } ?: candidate
            val info = resolved.info(records)
            // En cours sur Crunchyroll / ADN mais terminée sur MAL (vue ailleurs) : rien à regarder.
            val total = summaries[resolved.card.series.progressKey]?.total
            if (candidate.inProgress && total != null && completion.isCompleted(info.malId, total)) return@mapNotNull null
            // « À voir » : séries prévues avec la personne (« À voir avec… ») ; en cours : vues avec elle.
            val who = info.malId?.let { if (candidate.inProgress) marks[it] else plannedMarks[it].orEmpty() + marks[it].orEmpty() }.orEmpty()
            val ok = (session.companion?.accepts(who) ?: true) &&
                (session.genre == null || session.genre in info.genres) &&
                (session.minScore == null || (info.score ?: 0.0) >= session.minScore!!)
            resolved.takeIf { ok }
        }
    }

    fun roll(fromFilter: Boolean = true) {
        if (candidates == null) rollWhenLoaded = true else session.add(eligible(), fromFilter)
    }

    LaunchedEffect(Unit) {
        candidates = runCatching { graph.tonightCandidates() }.getOrDefault(emptyList())
        // Au retour d'une fiche, on retrouve le dernier tirage affiché.
        if (session.count == 0) roll(fromFilter = false) else if (rollWhenLoaded) roll()
    }

    fun open(candidate: TonightCandidate) {
        session.reopen = true
        onDismiss()
        val anime = candidate.anime
        val plexShow = candidate.card.series.plexShowKey
        when {
            plexShow != null -> onOpenPlexShow(plexShow)
            anime != null -> {
                val target = graph.availability.found.value[anime.malId]
                    ?.refFor(graph.providers.selected.value, graph.auth.loggedIn.value)
                if (target != null) onOpenSeries(target) else onOpenMal(anime.malId)
            }
            else -> onOpenSeries(candidate.card.series)
        }
    }

    // Genres proposés : les plus fréquents parmi les candidats.
    val genres = remember(candidates) {
        val records = graph.mal.records.value
        candidates.orEmpty().flatMap { it.info(records).genres }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(14).map { it.key }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .width(900.dp)
                .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.medium)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Que regarder ce soir ?", style = MaterialTheme.typography.titleLarge)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                FilterChip(selected = session.includeInProgress, onClick = { session.includeInProgress = !session.includeInProgress; roll() }) {
                    Text(if (session.includeInProgress) "✓ En cours" else "En cours")
                }
                FilterChip(selected = session.includeToWatch, onClick = { session.includeToWatch = !session.includeToWatch; roll() }) {
                    Text(if (session.includeToWatch) "✓ À voir" else "À voir")
                }
                if (session.includeToWatch) {
                    FilterChip(selected = session.availableOnly, onClick = { session.availableOnly = !session.availableOnly; roll() }) {
                        Text(if (session.availableOnly) "✓ « À voir » disponibles" else "« À voir » disponibles")
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                if (malLoggedIn) {
                    CycleButton("Avec", session.companion?.label ?: "toutes") {
                        session.companion = nextCompanionFilter(session.companion, graph.companions.people.value)
                        roll()
                    }
                }
                CycleButton("Genre", session.genre?.let(::malGenreLabel) ?: "tous") {
                    val options = listOf<String?>(null) + genres
                    session.genre = options[(options.indexOf(session.genre) + 1) % options.size]
                    roll()
                }
                CycleButton("MAL ≥", session.minScore?.toString() ?: "toutes") {
                    session.minScore = MinScores[(MinScores.indexOf(session.minScore) + 1) % MinScores.size]
                    roll()
                }
            }
            val picks = session.shown(candidates.orEmpty())
            when {
                candidates == null && picks.isEmpty() -> Text("Préparation des propositions…", style = MaterialTheme.typography.bodyMedium)
                picks.isEmpty() -> Text("Aucune série ne correspond : change les filtres.", style = MaterialTheme.typography.bodyMedium)
                else -> Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    picks.forEach { pick ->
                        MediaCard(item = pick.card, width = 150.dp, showProviderBadge = false, onClick = { open(pick) })
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { roll(fromFilter = false) }, enabled = candidates != null) { Text("🎲 Relancer") }
                if (session.count > 1) {
                    // Jamais désactivés : un bouton désactivé sous la sélection la ferait sauter ailleurs.
                    OutlinedButton(onClick = { session.index = (session.index - 1).coerceAtLeast(0) }) { Text("◀ Précédent") }
                    Text("Tirage ${session.index + 1}/${session.count}", style = MaterialTheme.typography.labelLarge)
                    OutlinedButton(onClick = { session.index = (session.index + 1).coerceAtMost(session.count - 1) }) { Text("Suivant ▶") }
                }
                OutlinedButton(onClick = onDismiss) { Text("Fermer") }
                if (candidates != null) {
                    Text("${session.possible} séries possibles", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
