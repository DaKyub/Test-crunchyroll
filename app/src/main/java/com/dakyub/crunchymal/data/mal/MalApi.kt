package com.dakyub.crunchymal.data.mal

import com.dakyub.crunchymal.data.Http
import com.dakyub.crunchymal.data.Perf
import com.dakyub.crunchymal.data.HttpException
import com.dakyub.crunchymal.data.fetch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** Fiche MAL simplifiée utilisée dans l'app. */
data class MalAnime(
    val malId: Int,
    val title: String,
    val titleEnglish: String?,
    val titleJapanese: String?,
    val synonyms: List<String>,
    val score: Double?,
    val scoredBy: Int?,
    val type: String?,
    val episodes: Int?,
    val startYear: Int?,
    val genres: List<String> = emptyList(),
    val pictureUrl: String? = null,
    val synopsis: String? = null,
    /** Diffusion d'après MAL : finished_airing, currently_airing ou not_yet_aired. */
    val airing: String? = null,
    /** Durée moyenne d'un épisode en minutes (liste MAL seulement). */
    val episodeMinutes: Int? = null,
    /** Début de diffusion (« 2016-08-10 », parfois seulement « 2016-08 » ou « 2016 »). */
    val startDate: String? = null,
    /** Saison de sortie d'après MAL (« 2027 spring »), parfois connue avant la date. */
    val startSeason: String? = null,
) {
    /** « 5 avr. 2027 (printemps) », « printemps 2027 », « 2027 »… ; null si MAL n'a aucune date. */
    val release: String? get() = releaseLabel(startDate ?: startYear?.toString(), startSeason)

    val url: String get() = "https://myanimelist.net/anime/$malId"

    val allTitles: List<String>
        get() = (listOf(title, titleEnglish, titleJapanese) + synonyms)
            .filterNotNull().filter { it.isNotBlank() }.distinct()
}

@Serializable
private data class AltTitles(
    val synonyms: List<String> = emptyList(),
    val en: String? = null,
    val ja: String? = null,
)

@Serializable
private data class StartSeason(val year: Int = 0, val season: String = "")

@Serializable
private data class Genre(val name: String = "")

@Serializable
private data class Picture(val medium: String? = null, val large: String? = null)

@Serializable
private data class Node(
    val id: Int = 0,
    val title: String = "",
    @SerialName("alternative_titles") val alternativeTitles: AltTitles? = null,
    val mean: Double? = null,
    @SerialName("num_scoring_users") val numScoringUsers: Int? = null,
    @SerialName("media_type") val mediaType: String? = null,
    @SerialName("num_episodes") val numEpisodes: Int? = null,
    @SerialName("start_date") val startDate: String? = null,
    @SerialName("start_season") val startSeason: StartSeason? = null,
    val genres: List<Genre> = emptyList(),
    @SerialName("main_picture") val mainPicture: Picture? = null,
    val synopsis: String? = null,
    val status: String? = null,
    @SerialName("average_episode_duration") val averageEpisodeDuration: Int? = null,
) {
    fun toAnime() = MalAnime(
        malId = id,
        title = title,
        titleEnglish = alternativeTitles?.en?.takeIf { it.isNotBlank() },
        titleJapanese = alternativeTitles?.ja?.takeIf { it.isNotBlank() },
        synonyms = alternativeTitles?.synonyms.orEmpty(),
        score = mean,
        scoredBy = numScoringUsers,
        type = mediaType,
        episodes = numEpisodes?.takeIf { it > 0 },
        startYear = startDate?.take(4)?.toIntOrNull(),
        genres = genres.map { it.name }.filter { it.isNotBlank() },
        pictureUrl = mainPicture?.large ?: mainPicture?.medium,
        synopsis = synopsis?.takeIf { it.isNotBlank() },
        airing = status?.takeIf { it.isNotBlank() },
        episodeMinutes = averageEpisodeDuration?.takeIf { it > 0 }?.let { (it + 30) / 60 },
        startDate = startDate?.takeIf { it.isNotBlank() },
        startSeason = startSeason?.takeIf { it.year > 0 }?.let { "${it.year} ${it.season}" },
    )
}

@Serializable
private data class Wrapper(val node: Node = Node())

@Serializable
private data class SearchResponse(val data: List<Wrapper> = emptyList())

@Serializable
private data class RecommendationItem(val node: Node = Node(), @SerialName("num_recommendations") val count: Int = 0)

@Serializable
private data class RelatedItem(val node: Node = Node(), @SerialName("relation_type") val relationType: String = "")

@Serializable
private data class RelatedNode(@SerialName("related_anime") val related: List<RelatedItem> = emptyList())

@Serializable
private data class RecommendationsNode(val recommendations: List<RecommendationItem> = emptyList())

/** Statut de l'anime dans la liste MAL de l'utilisateur. */
@Serializable
data class MalListStatus(
    val status: String? = null,
    val score: Int = 0,
    @SerialName("num_episodes_watched") val episodesWatched: Int = 0,
    @SerialName("updated_at") val updatedAt: String? = null,
    /** Tags de l'entrée (dont « vu-seul », « vu-avec-Prénom »). */
    val tags: List<String> = emptyList(),
    /** Date de fin indiquée sur MAL (AAAA-MM-JJ, parfois seulement l'année). */
    @SerialName("finish_date") val finishDate: String? = null,
)

@Serializable
private data class MyStatusNode(
    @SerialName("my_list_status") val myListStatus: MalListStatus? = null,
    @SerialName("num_episodes") val numEpisodes: Int = 0,
)

/** Entrée de la liste MAL de l'utilisateur. */
data class MalListEntry(val anime: MalAnime, val status: MalListStatus)

@Serializable
private data class UserListItem(val node: Node = Node(), @SerialName("list_status") val listStatus: MalListStatus? = null)

@Serializable
private data class Paging(val next: String? = null)

@Serializable
private data class UserListResponse(val data: List<UserListItem> = emptyList(), val paging: Paging? = null)

/** Statuts MAL (valeur API → libellé). */
val MalStatuses = listOf(
    "plan_to_watch" to "À voir",
    "watching" to "En cours",
    "completed" to "Terminé",
    "on_hold" to "En pause",
    "dropped" to "Abandonné",
)

class MissingMalClientIdException : Exception("Client ID MyAnimeList manquant (Paramètres → MyAnimeList)")

/**
 * API officielle MyAnimeList v2 (https://myanimelist.net/apiconfig).
 * Lecture publique : seul l'en-tête X-MAL-CLIENT-ID est requis.
 */
class MalApi(private val clientId: () -> String) {
    /** MAL laisse parfois une requête sans réponse : abandon après 12 s (puis nouvel essai) au lieu de 30. */
    private val client = Http.client.newBuilder().callTimeout(12, java.util.concurrent.TimeUnit.SECONDS).build()
    private val gate = Mutex()
    @Volatile private var lastCall = 0L
    /** Requêtes prioritaires (fiche ouverte par l'utilisateur) en attente : les autres leur cèdent la place. */
    private val priorityWaiting = MutableStateFlow(0)

    /**
     * Exécute [block] en respectant le débit de MAL. Une requête [priority] passe devant les centaines de
     * recherches de fond (notes des cartes de Parcourir…) au lieu d'attendre la fin de la file.
     */
    private suspend fun <T> throttled(priority: Boolean, block: suspend () -> T): T {
        val queuedAt = Perf.now()
        // Sous le verrou : seulement l'attente du créneau (un départ toutes les 400 ms). La requête elle-même
        // part hors du verrou : une réponse de MAL qui traîne ne bloque plus toutes les autres pendant 30 s.
        suspend fun takeSlot() {
            val wait = lastCall + MIN_INTERVAL_MS - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            lastCall = System.currentTimeMillis()
        }
        if (priority) {
            priorityWaiting.update { it + 1 }
            try {
                gate.withLock { takeSlot() }
            } finally {
                priorityWaiting.update { it - 1 }
            }
        } else {
            while (true) {
                priorityWaiting.first { it == 0 }
                // Une requête prioritaire arrivée pendant l'attente passe d'abord.
                val taken = gate.withLock { if (priorityWaiting.value == 0) { takeSlot(); true } else false }
                if (taken) break
            }
        }
        // Attente derrière la limite de débit (et les autres requêtes MAL), hors durée de la requête.
        Perf.record("Attente débit MAL", if (priority) "prioritaire" else "fond", Perf.now() - queuedAt)
        return block()
    }

    private suspend fun get(url: String, priority: Boolean = false): String {
        val id = clientId().trim()
        if (id.isBlank()) throw MissingMalClientIdException()
        var attempt = 0
        while (true) {
            val result = throttled(priority) {
                runCatching {
                    client.fetch(Request.Builder().url(url).header("X-MAL-CLIENT-ID", id).build())
                }
            }
            val error = result.exceptionOrNull() ?: return result.getOrThrow()
            val retryable = error !is HttpException || error.code == 429 || error.code >= 500
            if (!retryable || ++attempt >= 4) throw error
            delay(2000L * attempt)
        }
    }

    suspend fun search(query: String, limit: Int = 10): List<MalAnime> {
        // L'API refuse les requêtes trop longues ou trop courtes.
        val q = query.replace(Regex("""[^\p{L}\p{N} ]+"""), " ").replace(Regex("""\s+"""), " ").trim().take(60)
        if (q.length < 3) return emptyList()
        val url = "$BASE/anime".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("nsfw", "true")
            .addQueryParameter("fields", FIELDS)
            .build().toString()
        return Http.json.decodeFromString<SearchResponse>(get(url)).data.map { it.node.toAnime() }
    }

    suspend fun anime(malId: Int): MalAnime {
        val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", FIELDS)
            .build().toString()
        return Http.json.decodeFromString<Node>(get(url)).toAnime()
    }

    /** Animes de la saison ([season] : winter, spring, summer, fall), les mieux notés d'abord. Liste d'un onglet : prioritaire. */
    suspend fun seasonal(year: Int, season: String, limit: Int = 100): List<MalAnime> {
        val url = "$BASE/anime/season/$year/$season".toHttpUrl().newBuilder()
            .addQueryParameter("sort", "anime_score")
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("fields", "$FIELDS,main_picture")
            .build().toString()
        return Http.json.decodeFromString<SearchResponse>(get(url, priority = true)).data.map { it.node.toAnime() }
    }

    /**
     * Classement MAL ([type] : all, bypopularity, airing, upcoming, tv, movie…), dans l'ordre du classement.
     * 500 animes au plus par page.
     */
    suspend fun ranking(type: String, limit: Int = 500, offset: Int = 0): List<MalAnime> {
        val url = "$BASE/anime/ranking".toHttpUrl().newBuilder()
            .addQueryParameter("ranking_type", type)
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("fields", "$FIELDS,main_picture")
            .build().toString()
        return Http.json.decodeFromString<SearchResponse>(get(url, priority = true)).data.map { it.node.toAnime() }
    }

    /** Suites directes (relation « sequel ») de l'anime [malId]. */
    suspend fun sequelIds(malId: Int, priority: Boolean = false): List<Int> {
        val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "related_anime")
            .build().toString()
        return Http.json.decodeFromString<RelatedNode>(get(url, priority)).related
            .filter { it.relationType == "sequel" }
            .map { it.node.id }
            .filter { it > 0 }
    }

    /**
     * Animes de la même histoire que [malId] : suites, préquelles, histoires parallèles, histoire principale,
     * version complète et récapitulatifs (pas les spin-off ni les liens « personnage » / « autre »).
     */
    suspend fun franchiseIds(malId: Int, priority: Boolean = false): List<Int> {
        val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "related_anime")
            .build().toString()
        return Http.json.decodeFromString<RelatedNode>(get(url, priority)).related
            .filter { it.relationType in FRANCHISE_RELATIONS }
            .map { it.node.id }
            .filter { it > 0 }
    }

    /** Animes recommandés par les membres MAL pour [malId], les plus recommandés d'abord. */
    suspend fun recommendationIds(malId: Int): List<Int> = recommendationCounts(malId).map { it.first }

    /** Recommandations des membres MAL : fiche recommandée → nombre de recommandations, les plus citées d'abord. */
    suspend fun recommendationCounts(malId: Int): List<Pair<Int, Int>> {
        val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "recommendations")
            .build().toString()
        return Http.json.decodeFromString<RecommendationsNode>(get(url)).recommendations
            .sortedByDescending { it.count }
            .map { it.node.id to it.count }
    }

    /** Fiche complète (avec affiche et résumé) pour l'écran de détail. */
    suspend fun details(malId: Int, priority: Boolean = false): MalAnime {
        val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "$FIELDS,main_picture,synopsis")
            .build().toString()
        return Http.json.decodeFromString<Node>(get(url, priority)).toAnime()
    }

    /** Statut actuel dans la liste de l'utilisateur, et nombre d'épisodes de l'anime. */
    suspend fun myStatus(malId: Int, accessToken: String): Pair<MalListStatus?, Int> {
        val body = withTagsFallback { statusFields ->
            val url = "$BASE/anime/$malId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "my_$statusFields,num_episodes")
                .build()
            client.fetch(Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build())
        }
        val node = Http.json.decodeFromString<MyStatusNode>(body)
        return node.myListStatus to node.numEpisodes
    }

    /**
     * Les tags ne sont renvoyés que s'ils sont demandés explicitement (« list_status{…,tags} ») ; si l'API
     * refuse cette syntaxe, on se rabat sur le statut sans les tags.
     */
    private suspend fun withTagsFallback(call: suspend (statusFields: String) -> String): String =
        try {
            call(LIST_STATUS_WITH_TAGS)
        } catch (e: HttpException) {
            if (e.code != 400) throw e
            call("list_status")
        }

    /** Liste MAL complète de l'utilisateur connecté (toutes pages). */
    suspend fun userList(accessToken: String): List<MalListEntry> {
        val out = mutableListOf<MalListEntry>()
        var page = Http.json.decodeFromString<UserListResponse>(withTagsFallback { statusFields ->
            val first = "$BASE/users/@me/animelist".toHttpUrl().newBuilder()
                .addQueryParameter("limit", "1000")
                .addQueryParameter("nsfw", "true")
                .addQueryParameter("fields", "$statusFields,$FIELDS,main_picture,average_episode_duration")
                .build().toString()
            client.fetch(Request.Builder().url(first).header("Authorization", "Bearer $accessToken").build())
        })
        while (true) {
            page.data.forEach { item ->
                val st = item.listStatus ?: return@forEach
                out += MalListEntry(item.node.toAnime(), st)
            }
            // Les pages suivantes reprennent les paramètres de la première (dont les champs demandés).
            val next = page.paging?.next ?: break
            val request = Request.Builder().url(next).header("Authorization", "Bearer $accessToken").build()
            page = Http.json.decodeFromString<UserListResponse>(client.fetch(request))
        }
        return out
    }

    /** Met à jour la liste de l'utilisateur (score 0 = pas de note). */
    suspend fun updateStatus(malId: Int, accessToken: String, status: String, score: Int, episodesWatched: Int?) {
        val form = okhttp3.FormBody.Builder()
            .add("status", status)
            .add("score", score.coerceIn(0, 10).toString())
            .apply { episodesWatched?.let { add("num_watched_episodes", it.toString()) } }
            .build()
        val request = Request.Builder().url("$BASE/anime/$malId/my_list_status")
            .header("Authorization", "Bearer $accessToken")
            .patch(form)
            .build()
        client.fetch(request)
    }

    /**
     * Remplace les tags d'une entrée (séparés par des virgules). [status] non nul : l'anime est ajouté à la
     * liste avec ce statut s'il n'y est pas encore ; sinon le statut et la note ne sont pas touchés.
     */
    suspend fun updateTags(malId: Int, accessToken: String, tags: List<String>, status: String?) {
        val form = okhttp3.FormBody.Builder()
            .add("tags", tags.joinToString(","))
            .apply { status?.let { add("status", it) } }
            .build()
        var attempt = 0
        while (true) {
            val request = Request.Builder().url("$BASE/anime/$malId/my_list_status")
                .header("Authorization", "Bearer $accessToken")
                .patch(form)
                .build()
            val error = runCatching { client.fetch(request) }.exceptionOrNull() ?: return
            val retryable = error !is HttpException || error.code == 429 || error.code >= 500
            if (!retryable || ++attempt >= 4) throw error
            delay(2000L * attempt)
        }
    }

    private companion object {
        const val LIST_STATUS_WITH_TAGS = "list_status{status,score,num_episodes_watched,updated_at,tags,finish_date}"
        const val BASE = "https://api.myanimelist.net/v2"
        const val FIELDS = "id,title,alternative_titles,mean,num_scoring_users,media_type,num_episodes,start_date,start_season,genres,status"
        const val MIN_INTERVAL_MS = 400L
        val FRANCHISE_RELATIONS = setOf("sequel", "prequel", "side_story", "parent_story", "full_story", "summary")
    }
}
