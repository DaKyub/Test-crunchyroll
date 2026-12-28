package com.dakyub.crunchymal.data.plex

import kotlinx.serialization.encodeToString
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import android.content.Context
import com.dakyub.crunchymal.data.Http
import com.dakyub.crunchymal.data.HttpException
import com.dakyub.crunchymal.data.fetch
import com.dakyub.crunchymal.server.LocalNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class PlexPin(val id: Long = 0, val code: String = "", val authToken: String? = null)

@Serializable
private data class PlexConnection(val uri: String = "", val local: Boolean = false, val relay: Boolean = false)

@Serializable
private data class PlexResource(
    val name: String = "",
    val provides: String = "",
    val clientIdentifier: String = "",
    val accessToken: String? = null,
    val owned: Boolean = false,
    val connections: List<PlexConnection> = emptyList(),
)

@Serializable
private data class PlexHomeUser(
    val id: Long = 0,
    val uuid: String = "",
    val title: String = "",
    /** Un code PIN est demandé pour passer sur ce profil. */
    val protected: Boolean = false,
)

@Serializable
private data class PlexHome(val users: List<PlexHomeUser> = emptyList())

@Serializable
private data class PlexUser(val id: Long = 0, val authToken: String? = null)

/** Profil du foyer Plex. [token] : accès au serveur en tant que ce profil ; sinon [problem] dit pourquoi il n'est pas lu. */
@Serializable
data class PlexProfile(val name: String, val own: Boolean = false, val token: String? = null, val problem: String? = null) {
    val readable: Boolean get() = own || token != null
}

/** Identifiant externe d'un élément Plex (« tmdb://1234 », « tvdb://… », « imdb://… »). */
@Serializable
data class PlexGuid(val id: String = "")

@Serializable
private data class PlexDeviceConnection(
    val protocol: String = "",
    val address: String = "",
    val port: Int = 0,
    val local: Boolean = false,
    val relay: Boolean = false,
)

/** Appareil du compte Plex (serveur ou lecteur), pour la recherche du lecteur et le diagnostic. */
@Serializable
private data class PlexDevice(
    val name: String = "",
    val product: String = "",
    val productVersion: String = "",
    val platform: String = "",
    val platformVersion: String = "",
    val device: String = "",
    val provides: String = "",
    val presence: Boolean = false,
    val owned: Boolean = false,
    val connections: List<PlexDeviceConnection> = emptyList(),
)

@Serializable
data class PlexDirectory(val key: String = "", val title: String = "", val type: String = "")

/** Série, saison ou épisode d'une bibliothèque Plex. */
@Serializable
data class PlexItem(
    val ratingKey: String = "",
    val type: String = "",
    val title: String = "",
    val originalTitle: String? = null,
    val year: Int? = null,
    val thumb: String? = null,
    val summary: String? = null,
    /** Série : épisodes au total / vus. */
    val leafCount: Int = 0,
    val viewedLeafCount: Int = 0,
    /** Série : nombre de saisons sur le serveur. */
    val childCount: Int = 0,
    @SerialName("Guid") val guids: List<PlexGuid> = emptyList(),
    /** Saison : série parente. */
    val parentRatingKey: String? = null,
    // Épisode
    val grandparentTitle: String? = null,
    val grandparentRatingKey: String? = null,
    val grandparentThumb: String? = null,
    val parentIndex: Int? = null,
    val index: Int? = null,
    val viewCount: Int = 0,
    val viewOffset: Long = 0,
    val duration: Long = 0,
    /** Dernier visionnage (secondes depuis 1970), 0 si jamais vu. */
    val lastViewedAt: Long = 0,
    // Historique de visionnage
    /** Date du visionnage (secondes depuis 1970). */
    val viewedAt: Long = 0,
    /** Série de l'épisode (« /library/metadata/<id> »), quand [grandparentRatingKey] manque. */
    val grandparentKey: String? = null,
    /** Compte qui a regardé (1 = propriétaire du serveur). */
    @SerialName("accountID") val accountId: Int? = null,
    /** « Reprendre » : profils Plex qui en sont à cet épisode (vide s'il n'y a qu'un profil). Ajouté par l'app. */
    val profiles: List<String> = emptyList(),
    /** « Reprendre » : épisodes vus / au total dans la saison de l'épisode, pour ce profil (0 = inconnu). Ajouté par l'app. */
    val seasonWatched: Int = 0,
    val seasonTotal: Int = 0,
) {
    /** Badges de la carte « Reprendre » : « Plex », ou « Plex · Prénom » avec plusieurs profils. */
    val deckBadges: List<String> get() = listOf(if (profiles.isEmpty()) "Plex" else "Plex · " + profiles.joinToString(", "))

    val watched: Boolean get() = viewCount > 0
    val episodeLabel: String get() = "S${parentIndex ?: "?"} E${index ?: "?"}"
}

@Serializable
private data class PlexContainer(
    @SerialName("Directory") val directories: List<PlexDirectory> = emptyList(),
    @SerialName("Metadata") val items: List<PlexItem> = emptyList(),
    /** Nombre total d'éléments quand le serveur renvoie la liste par pages. */
    val totalSize: Int? = null,
)

@Serializable
private data class PlexResponse(@SerialName("MediaContainer") val container: PlexContainer = PlexContainer())

/**
 * Serveur Plex de l'utilisateur : connexion par code (plex.tv/link), choix du serveur et de la meilleure
 * adresse (locale, distante puis relais), bibliothèques de séries, « Reprendre » (On Deck), épisodes.
 */
class PlexApi(context: Context) {
    private val prefs = context.getSharedPreferences("plex", Context.MODE_PRIVATE)
    private val quick = Http.client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build()

    private val _connected = MutableStateFlow(prefs.getString("server_uri", null) != null)
    val connected: StateFlow<Boolean> = _connected

    /** Connexion en cours : code à saisir, puis recherche du serveur (portée de l'app : survit au changement d'écran). */
    data class Login(val message: String, val code: String? = null, val qrUrl: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _login = MutableStateFlow<Login?>(null)
    val login: StateFlow<Login?> = _login

    fun startLogin() {
        scope.launch {
            runCatching {
                val pin = startPin()
                // Le QR code ouvre la page d'autorisation Plex avec le code déjà rempli.
                val qr = "https://app.plex.tv/auth#?clientID=$clientId&code=${pin.code}&context%5Bdevice%5D%5Bproduct%5D=CrunchyMAL"
                _login.value = Login("Sur ton téléphone, va sur plex.tv/link et saisis ce code (ou scanne le QR code)", pin.code, qr)
                var token: String? = null
                for (attempt in 0 until 150) {
                    delay(2000)
                    token = runCatching { pinToken(pin) }.getOrNull()
                    if (token != null) break
                }
                val accountToken = token ?: error("Code expiré, recommence")
                _login.value = Login("Recherche de ton serveur Plex…")
                val name = connect(accountToken)
                _login.value = Login("Connecté à $name ✓")
            }.onFailure { _login.value = Login("Erreur : ${it.message}") }
        }
    }

    val serverName: String get() = prefs.getString("server_name", "").orEmpty()
    val machineId: String get() = prefs.getString("machine_id", "").orEmpty()
    private val serverUri: String get() = prefs.getString("server_uri", "").orEmpty()
    private val serverToken: String get() = prefs.getString("server_token", "").orEmpty()
    private val accountToken: String get() = prefs.getString("account_token", "").orEmpty()

    private val clientId: String
        get() = prefs.getString("client_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("client_id", it).apply()
        }

    private fun plexTv(url: String) = Request.Builder().url(url)
        .header("Accept", "application/json")
        .header("X-Plex-Product", "CrunchyMAL")
        .header("X-Plex-Client-Identifier", clientId)
        .header("X-Plex-Device-Name", "CrunchyMAL")

    /** Demande un code à saisir sur plex.tv/link. */
    suspend fun startPin(): PlexPin =
        Http.json.decodeFromString(Http.client.fetch(plexTv("https://plex.tv/api/v2/pins").post(ByteArray(0).toRequestBody(null)).build()))

    /** Jeton du compte une fois le code validé sur plex.tv/link, sinon null. */
    suspend fun pinToken(pin: PlexPin): String? =
        Http.json.decodeFromString<PlexPin>(Http.client.fetch(plexTv("https://plex.tv/api/v2/pins/${pin.id}").build()))
            .authToken?.takeIf { it.isNotBlank() }

    /** Trouve un serveur joignable du compte et l'enregistre ; renvoie son nom, ou lève une erreur. */
    suspend fun connect(accountToken: String): String = withContext(Dispatchers.IO) {
        val resources = Http.json.decodeFromString<List<PlexResource>>(
            Http.client.fetch(
                plexTv("https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1").header("X-Plex-Token", accountToken).build()
            )
        )
        val servers = resources.filter { "server" in it.provides.split(',') }.sortedByDescending { it.owned }
        if (servers.isEmpty()) error("Aucun serveur Plex sur ce compte")
        for (server in servers) {
            val token = server.accessToken ?: accountToken
            // Adresse locale d'abord (plus rapide), puis distante, puis relais Plex.
            val ordered = server.connections.sortedBy { if (it.relay) 2 else if (it.local) 0 else 1 }
            for (connection in ordered) {
                val ok = runCatching {
                    quick.newCall(Request.Builder().url("${connection.uri}/identity").header("X-Plex-Token", token).build())
                        .execute().use { it.isSuccessful }
                }.getOrDefault(false)
                if (ok) {
                    prefs.edit()
                        .putString("account_token", accountToken)
                        .putString("server_uri", connection.uri.trimEnd('/'))
                        .putString("server_token", token)
                        .putString("server_name", server.name)
                        .putString("machine_id", server.clientIdentifier)
                        .apply()
                    _connected.value = true
                    return@withContext server.name
                }
            }
        }
        error("Serveur Plex injoignable (ni en local, ni à distance)")
    }

    fun logout() {
        val keep = clientId
        prefs.edit().clear().putString("client_id", keep).apply()
        _connected.value = false
        _login.value = null
        _profiles.value = emptyList()
        profilesAt = 0
    }

    /** Lire « Reprendre » de tous les profils du foyer (sinon seulement celui du compte connecté). */
    var allProfiles: Boolean
        get() = prefs.getBoolean("all_profiles", true)
        set(value) = prefs.edit().putBoolean("all_profiles", value).apply()

    private val _profiles = MutableStateFlow(
        runCatching { Http.json.decodeFromString<List<PlexProfile>>(prefs.getString("profiles", null).orEmpty()) }.getOrDefault(emptyList())
    )
    /** Profils du foyer Plex connus (vide : compte sans foyer, ou pas encore lus). */
    val profiles: StateFlow<List<PlexProfile>> = _profiles
    @Volatile private var profilesAt = 0L
    @Volatile private var profilesError: String? = null
    private val profilesLock = Mutex()

    /**
     * Relit les profils du foyer et l'accès de chacun au serveur, comme le fait l'app Plex pour changer de
     * profil (au plus une fois par jour, ou toutes les 10 min après un échec). Un profil protégé par un code
     * PIN n'est pas lu. Les profils déjà connus sont gardés si plex.tv ne répond pas.
     */
    suspend fun refreshProfiles() = profilesLock.withLock {
        if (accountToken.isBlank() || System.currentTimeMillis() < profilesAt) return@withLock
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val me = Http.json.decodeFromString<PlexUser>(
                    Http.client.fetch(plexTv("https://plex.tv/api/v2/user").header("X-Plex-Token", accountToken).build())
                )
                val home = Http.json.decodeFromString<PlexHome>(
                    Http.client.fetch(plexTv("https://plex.tv/api/v2/home/users").header("X-Plex-Token", accountToken).build())
                )
                coroutineScope { home.users.map { user -> async { profile(user, own = user.id == me.id) } }.awaitAll() }
            }
        }
        profilesError = result.exceptionOrNull()?.let { "${it.javaClass.simpleName} ${it.message?.take(100)}" }
        val list = result.getOrNull()
        // Un échec passager (réseau) garde l'accès déjà obtenu pour ce profil.
        val known = _profiles.value.associateBy { it.name }
        val merged = list?.map { p -> if (p.readable || p.problem != UNREACHABLE) p else known[p.name]?.takeIf { it.readable } ?: p }
        val complete = list != null && list.none { it.problem == UNREACHABLE }
        profilesAt = System.currentTimeMillis() + if (complete) 24L * 3600_000 else 10L * 60_000
        if (merged != null && prefs.contains("server_uri")) {
            _profiles.value = merged
            prefs.edit().putString("profiles", Http.json.encodeToString(merged)).apply()
        }
    }

    private suspend fun profile(user: PlexHomeUser, own: Boolean): PlexProfile {
        if (own) return PlexProfile(user.title, own = true)
        if (user.protected) return PlexProfile(user.title, problem = "protégé par un code PIN")
        return try {
            val token = Http.json.decodeFromString<PlexUser>(
                Http.client.fetch(
                    plexTv("https://plex.tv/api/v2/home/users/${user.uuid}/switch").header("X-Plex-Token", accountToken)
                        .post(ByteArray(0).toRequestBody(null)).build()
                )
            ).authToken ?: return PlexProfile(user.title, problem = "accès refusé par Plex")
            val access = Http.json.decodeFromString<List<PlexResource>>(
                Http.client.fetch(plexTv("https://plex.tv/api/v2/resources?includeHttps=1").header("X-Plex-Token", token).build())
            ).firstOrNull { it.clientIdentifier == machineId }?.accessToken
            if (access == null) PlexProfile(user.title, problem = "pas d'accès à ce serveur") else PlexProfile(user.title, token = access)
        } catch (e: HttpException) {
            PlexProfile(user.title, problem = if (e.code in 400..499 && e.code != 429) "accès refusé par Plex (${e.code})" else UNREACHABLE)
        } catch (e: IOException) {
            PlexProfile(user.title, problem = UNREACHABLE)
        }
    }

    /** Serveur : connexion abandonnée après 4 s (et non 20) ; la lecture d'une grande bibliothèque peut être longue. */
    private val server = Http.client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).build()

    /** Serveur injoignable jusqu'à cette heure : les requêtes échouent tout de suite au lieu d'attendre. */
    @Volatile private var unreachableUntil = 0L
    @Volatile private var lastRediscovery = 0L

    /** [token] : accès d'un autre profil ; null = compte connecté. */
    private suspend fun get(path: String, token: String? = null): PlexContainer {
        if (System.currentTimeMillis() < unreachableUntil) throw IOException("Serveur Plex injoignable (nouvel essai dans quelques minutes)")
        return try {
            request(path, token).also { unreachableUntil = 0 }
        } catch (e: IOException) {
            if (e is HttpException) throw e
            // Adresse changée sur le réseau (nouvelle IP…) : on cherche à nouveau le serveur, au plus une fois
            // toutes les 5 min, puis on réessaie une fois.
            val now = System.currentTimeMillis()
            if (accountToken.isNotBlank() && now - lastRediscovery > PAUSE_MS) {
                lastRediscovery = now
                if (runCatching { connect(accountToken) }.isSuccess) {
                    runCatching { return request(path, token) }
                }
            }
            unreachableUntil = System.currentTimeMillis() + PAUSE_MS
            throw IOException("Serveur Plex injoignable", e)
        }
    }

    private suspend fun request(path: String, token: String?): PlexContainer {
        val url = (serverUri + path).toHttpUrl()
        val body = server.fetch(
            Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("X-Plex-Token", token ?: serverToken)
                .header("X-Plex-Client-Identifier", clientId)
                .build()
        )
        return Http.json.decodeFromString<PlexResponse>(body).container
    }

    /** Bibliothèques de séries. */
    suspend fun libraries(): List<PlexDirectory> = get("/library/sections").directories.filter { it.type == "show" }

    suspend fun shows(sectionKey: String): List<PlexItem> = getAll("/library/sections/$sectionKey/all?type=2")

    /**
     * Liste complète, lue par pages de [PAGE] : certains serveurs n'envoient qu'une partie des éléments
     * d'une grande bibliothèque si on ne demande pas explicitement la suite.
     */
    private suspend fun getAll(path: String, token: String? = null): List<PlexItem> {
        val out = mutableListOf<PlexItem>()
        var start = 0
        while (true) {
            val separator = if ('?' in path) '&' else '?'
            val page = get("$path${separator}X-Plex-Container-Start=$start&X-Plex-Container-Size=$PAGE", token)
            out += page.items
            start += page.items.size
            val total = page.totalSize ?: break
            if (page.items.isEmpty() || start >= total) break
        }
        return out.distinctBy { it.ratingKey }
    }

    /** Séries d'une bibliothèque avec leurs identifiants externes (TMDB…). */
    suspend fun showsWithGuids(sectionKey: String): List<PlexItem> =
        getAll("/library/sections/$sectionKey/all?type=2&includeGuids=1")

    /** Toutes les saisons d'une bibliothèque de séries. */
    suspend fun seasons(sectionKey: String): List<PlexItem> = getAll("/library/sections/$sectionKey/all?type=3")

    /** Historique de visionnage du propriétaire du serveur : épisodes, les plus récents d'abord. */
    suspend fun history(size: Int = 300): List<PlexItem> =
        get("/status/sessions/history/all?sort=viewedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=$size").items
            .filter { it.type == "episode" && (it.accountId == null || it.accountId == 1) }

    /**
     * « Reprendre » : épisodes en cours ou suivants (On Deck) de tous les profils du foyer, du plus récemment
     * regardé au plus ancien. Un même épisode en cours sur plusieurs profils donne une seule carte. Un profil
     * illisible n'empêche pas d'afficher les autres.
     */
    suspend fun onDeck(): List<PlexItem> = coroutineScope {
        val own = async { deck(null) }
        if (allProfiles) {
            // Première fois : on laisse 8 s à la lecture des profils ; ensuite elle se fait en arrière-plan.
            val refresh = scope.launch { runCatching { refreshProfiles() } }
            if (_profiles.value.isEmpty()) withTimeoutOrNull(8_000) { refresh.join() }
        }
        val others = if (allProfiles) _profiles.value.filter { it.token != null } else emptyList()
        val decks = others.map { p ->
            async {
                p.name to try {
                    deck(p.token)
                } catch (e: IOException) {
                    // Accès expiré : profils relus au prochain chargement.
                    if (e is HttpException && e.code == 401) profilesAt = 0
                    emptyList()
                }
            }
        }
        if (others.isEmpty()) return@coroutineScope own.await()
        (listOf(ownProfileName to own.await()) + decks.awaitAll())
            .flatMap { (name, items) -> items.map { name to it } }
            .groupBy { it.second.ratingKey }.values
            .map { same -> same.maxBy { it.second.lastViewedAt }.second.copy(profiles = same.map { it.first }.distinct()) }
            // Le compteur de vus n'a de sens que pour un seul profil.
            .map { if (it.profiles.size > 1) it.copy(seasonWatched = 0, seasonTotal = 0) else it }
            .sortedByDescending { it.lastViewedAt }
    }

    /** On Deck d'un profil. Un épisode suivant jamais lu n'a pas de date : il prend celle de l'épisode qui le précède. */
    private suspend fun deck(token: String?): List<PlexItem> {
        var last = 0L
        val items = get("/library/onDeck", token).items.filter { it.type == "episode" }.map { item ->
            if (item.lastViewedAt > 0) item.also { last = it.lastViewedAt } else item.copy(lastViewedAt = last)
        }
        // Épisodes déjà vus de chaque saison, en une seule requête ; sans réponse, les cartes n'ont pas de compteur.
        val seasonKeys = items.mapNotNull { it.parentRatingKey }.distinct().ifEmpty { return items }
        val seasons = try {
            get("/library/metadata/" + seasonKeys.joinToString(","), token).items.associateBy { it.ratingKey }
        } catch (e: IOException) {
            emptyMap()
        }
        return items.map { item ->
            seasons[item.parentRatingKey]?.let { item.copy(seasonWatched = it.viewedLeafCount, seasonTotal = it.leafCount) } ?: item
        }
    }

    suspend fun item(ratingKey: String): PlexItem? = get("/library/metadata/$ratingKey").items.firstOrNull()

    /** Tous les épisodes d'une série, dans l'ordre. */
    suspend fun episodes(ratingKey: String, token: String? = null): List<PlexItem> =
        getAll("/library/metadata/$ratingKey/allLeaves", token)

    /**
     * Épisodes d'une série avec la progression de chaque profil lisible : le compte connecté d'abord, puis les
     * autres. Un profil illisible est laissé de côté ; seule l'erreur du compte connecté est levée.
     */
    suspend fun episodesByProfile(ratingKey: String): List<Pair<String, List<PlexItem>>> = coroutineScope {
        val own = async { episodes(ratingKey) }
        val others = if (allProfiles) _profiles.value.filter { it.token != null } else emptyList()
        val lists = others.map { p ->
            async {
                try {
                    p.name to episodes(ratingKey, p.token)
                } catch (e: IOException) {
                    if (e is HttpException && e.code == 401) profilesAt = 0
                    null
                }
            }
        }
        listOf(ownProfileName to own.await()) + lists.awaitAll().filterNotNull().filter { it.second.isNotEmpty() }
    }

    /** Nom du profil du compte connecté. */
    val ownProfileName: String get() = _profiles.value.firstOrNull { it.own }?.name ?: "moi"

    /** En-têtes du contrôle à distance Plex (« Plex Companion ») : sondage du diagnostic. */
    private fun companionRequest(url: String) = Request.Builder().url(url)
        .header("X-Plex-Client-Identifier", clientId)
        .header("X-Plex-Product", "CrunchyMAL")
        .header("X-Plex-Device-Name", "CrunchyMAL")
        .apply { accountToken.takeIf { it.isNotBlank() }?.let { header("X-Plex-Token", it) } }

    /** Appareils du compte plex.tv (serveurs et lecteurs). */
    private suspend fun devices(): List<PlexDevice> {
        val token = accountToken.ifBlank { return emptyList() }
        return Http.json.decodeFromString(
            Http.client.fetch(plexTv("https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1").header("X-Plex-Token", token).build())
        )
    }

    /**
     * Diagnostic du contrôle à distance (envoyé sur GitHub, dépôt public) : aucun jeton, aucun identifiant,
     * adresses masquées.
     */
    suspend fun diagnostic(context: Context): List<String> = withContext(Dispatchers.IO) {
        val lan = LocalNetwork.ipv4()
        fun where(address: String): String = when {
            address == "127.0.0.1" || address == lan -> "cet appareil"
            address.startsWith("10.") || address.startsWith("192.168.") || Regex("""^172\.(1[6-9]|2\d|3[01])\.""").containsMatchIn(address) ->
                "réseau local (" + address.substringBeforeLast('.') + ".x)"
            address.isBlank() -> "?"
            else -> "adresse publique"
        }
        fun probe(base: String): String = runCatching {
            quick.newCall(companionRequest("$base/resources").build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val fields = listOf("product", "platform", "platformVersion", "version", "protocolCapabilities").mapNotNull { key ->
                    Regex("""\b$key"?\s*[=:]\s*"([^"]*)"""").find(body)?.groupValues?.get(1)?.let { "$key=$it" }
                }
                "HTTP ${response.code}" + if (fields.isNotEmpty()) " · " + fields.joinToString(", ")
                else " · " + body.replace(Regex("""(machineIdentifier|clientIdentifier|token|title|name)"?\s*[=:]\s*"[^"]*""""), "$1=…").take(160).replace('\n', ' ')
            }
        }.getOrElse { e ->
            when (e) {
                is java.net.ConnectException -> "connexion refusée (rien n'écoute)"
                is java.net.SocketTimeoutException -> "pas de réponse (délai dépassé)"
                else -> "${e.javaClass.simpleName} : ${e.message.orEmpty().take(120)}"
            }
        }

        val lines = mutableListOf("Diagnostic Plex (sans jetons, noms d'appareils, identifiants ni adresses publiques)")
        val pm = context.packageManager
        listOf("com.plexapp.android" to "App Plex", "com.plexapp.mediaserver.smb" to "Plex Media Server").forEach { (pkg, label) ->
            val info = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
            lines += "$label ($pkg) : " + (info?.let { "version ${it.versionName}" } ?: "non installé / non visible")
        }
        lines += "Adresse de la Shield : " + (lan?.let { "réseau local (" + it.substringBeforeLast('.') + ".x)" } ?: "inconnue")
        lines += "Compte Plex : jeton du compte " + (if (accountToken.isNotBlank()) "présent" else "absent (reconnecte Plex)")
        lines += ""
        lines += "Contrôle à distance sur le port habituel (32500) :"
        listOfNotNull("127.0.0.1", lan).distinct().forEach { host -> lines += "- ${where(host)} : ${probe("http://$host:32500")}" }

        lines += ""
        runCatching { refreshProfiles() }
        lines += "Profils du foyer Plex : ${_profiles.value.size}" + (profilesError?.let { " · erreur $it" } ?: "") + if (allProfiles) "" else " · option désactivée"
        _profiles.value.forEachIndexed { i, p ->
            // Noms omis (dépôt public).
            val deck = if (p.readable) runCatching { deck(p.token).size }.fold({ "$it épisode(s) à reprendre" }, { "erreur ${it.message?.take(100)}" }) else p.problem
            lines += "- profil ${i + 1}${if (p.own) " (compte connecté)" else ""} : $deck"
        }

        lines += ""
        val gdm = discoverPlexPlayers()
        lines += "Découverte réseau GDM (UDP 32412) : ${gdm.size} réponse(s)"
        gdm.forEach { p ->
            lines += "- ${p.product ?: "?"} ${p.version.orEmpty()} · ${p.contentType ?: "?"} · port ${p.port ?: "?"} · ${where(p.address)}"
            if (p.port != null && where(p.address) == "cet appareil") lines += "  → ${probe("http://${p.address}:${p.port}")}"
        }

        lines += ""
        val sections = runCatching { get("/library/sections").directories }
        sections.exceptionOrNull()?.let { lines += "Bibliothèques : erreur ${it.message?.take(120)}" }
        sections.getOrDefault(emptyList()).forEach { section ->
            val count = if (section.type == "show") runCatching { getAll("/library/sections/${section.key}/all?type=2").size }.getOrNull() else null
            lines += "Bibliothèque « ${section.title} » · type ${section.type}" + (count?.let { " · $it séries lues" } ?: "")
        }

        lines += ""
        val accountDevices = runCatching { devices() }
        accountDevices.exceptionOrNull()?.let { lines += "plex.tv : erreur ${it.message?.take(120)}" }
        val list = accountDevices.getOrDefault(emptyList())
        lines += "Appareils du compte plex.tv : ${list.size}"
        list.forEach { d ->
            // Noms des appareils omis (dépôt public) : produit, plateforme et modèle suffisent.
            lines += "- ${d.product} ${d.productVersion} · ${d.platform} ${d.platformVersion} · ${d.device} · " +
                "provides=${d.provides} · ${if (d.presence) "en ligne" else "hors ligne"}${if (d.owned) "" else " · partagé"}"
            d.connections.forEach { c ->
                val kind = if (c.relay) "relais" else if (c.local) "local" else "distant"
                lines += "  · $kind ${c.protocol} ${where(c.address)} port ${c.port}"
                if ("player" in d.provides && where(c.address) == "cet appareil") lines += "    → ${probe("http://${c.address}:${c.port}")}"
            }
        }
        lines
    }

    /** Image redimensionnée par le serveur (affiche, vignette d'épisode). */
    fun image(path: String?, width: Int, height: Int): String? {
        if (path.isNullOrBlank() || serverUri.isBlank()) return null
        val encoded = URLEncoder.encode(path, "UTF-8")
        return "$serverUri/photo/:/transcode?width=$width&height=$height&minSize=1&upscale=1&url=$encoded&X-Plex-Token=$serverToken"
    }

    private companion object {
        const val PAGE = 300
        const val UNREACHABLE = "plex.tv ne répond pas"
        /** Pause après un échec de connexion au serveur, et délai entre deux recherches de son adresse. */
        const val PAUSE_MS = 5L * 60 * 1000
    }
}
