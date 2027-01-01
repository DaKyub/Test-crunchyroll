package com.dakyub.crunchymal.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import com.dakyub.crunchymal.LocalGraph
import com.dakyub.crunchymal.data.TrailerVideos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Bouton « ▶ Bande-annonce » des fiches : bande-annonce française de TMDB si elle existe, sinon recherche
 * « <titre> bande-annonce VOSTFR » dans YouTube. Appui long : bande-annonce anglaise ou japonaise de TMDB.
 */
@Composable
fun TrailerButton(titles: List<String>, movie: Boolean = false, tmdbId: Int? = null) {
    val graph = LocalGraph.current
    if (graph.settings.tmdbKey.isBlank()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun find(then: (TrailerVideos) -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val found = try {
                graph.watchPlatforms.trailer(titles, movie, tmdbId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrailerVideos()
            } finally {
                busy = false
            }
            then(found)
        }
    }
    OutlinedButton(
        onClick = {
            find { found ->
                val title = titles.firstOrNull { it.isNotBlank() }
                when {
                    found.french != null -> openYoutube(context, found.french)
                    title != null && searchYoutube(context, "$title bande-annonce VOSTFR") -> toast(
                        "Pas de bande-annonce française connue : recherche VOSTFR sur YouTube." +
                            if (found.other != null) " Appui long sur le bouton : version anglaise ou japonaise." else ""
                    )
                    found.other != null -> openYoutube(context, found.other)
                    else -> toast("Aucune bande-annonce trouvée.")
                }
            }
        },
        onLongClick = {
            find { found -> found.other?.let { openYoutube(context, it) } ?: toast("Pas de bande-annonce anglaise ou japonaise sur TMDB.") }
        },
    ) { Text(if (busy) "Recherche…" else "▶ Bande-annonce") }
}

/** Ouvre YouTube sur les résultats de [query] ; faux si aucune app n'accepte la demande. */
private fun searchYoutube(context: Context, query: String): Boolean {
    val results = Uri.parse("https://www.youtube.com/results").buildUpon().appendQueryParameter("search_query", query).build()
    return launchFirst(
        context,
        Intent(Intent.ACTION_VIEW, results).setPackage(YOUTUBE_TV),
        Intent(Intent.ACTION_SEARCH).setPackage(YOUTUBE_TV).putExtra("query", query),
        Intent(Intent.ACTION_VIEW, results).setPackage(YOUTUBE),
        Intent(Intent.ACTION_VIEW, results),
    )
}

/** Lance la première demande acceptée par une app. */
private fun launchFirst(context: Context, vararg intents: Intent): Boolean = intents.any { intent ->
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/**
 * Ouvre la vidéo YouTube [key] : lien « watch » dans l'app YouTube pour Android TV (le lien vnd.youtube n'y
 * ouvre que l'accueil), puis l'app YouTube mobile, puis toute app qui sait lire le lien.
 */
fun openYoutube(context: Context, key: String) {
    val watch = Uri.parse("https://www.youtube.com/watch?v=$key")
    val opened = launchFirst(
        context,
        Intent(Intent.ACTION_VIEW, watch).setPackage(YOUTUBE_TV),
        Intent(Intent.ACTION_VIEW, watch).setPackage(YOUTUBE),
        Intent(Intent.ACTION_VIEW, watch),
        Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$key")),
    )
    if (!opened) Toast.makeText(context, "Aucune app ne sait lire YouTube sur cet appareil.", Toast.LENGTH_LONG).show()
}

private const val YOUTUBE_TV = "com.google.android.youtube.tv"
private const val YOUTUBE = "com.google.android.youtube"
