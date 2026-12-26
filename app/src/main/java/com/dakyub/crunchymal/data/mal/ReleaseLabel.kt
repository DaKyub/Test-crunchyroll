package com.dakyub.crunchymal.data.mal

private val Months = listOf("janv.", "févr.", "mars", "avr.", "mai", "juin", "juil.", "août", "sept.", "oct.", "nov.", "déc.")
private val FullMonths = listOf(
    "janvier", "février", "mars", "avril", "mai", "juin", "juillet", "août", "septembre", "octobre", "novembre", "décembre",
)
private val Seasons = mapOf("winter" to "hiver", "spring" to "printemps", "summer" to "été", "fall" to "automne")

/**
 * Date de sortie telle que MAL la connaît, avec la saison quand elle se déduit du mois :
 * « 5 avr. 2027 (printemps) », « avril 2027 (printemps) », « printemps 2027 », « 2027 », ou null si rien n'est connu.
 * [startSeason] : « 2027 spring ». MAL classe en hiver une date réduite à l'année : cet hiver-là n'est pas repris.
 */
fun releaseLabel(startDate: String?, startSeason: String?): String? {
    val parts = startDate?.split('-')?.map { it.toIntOrNull() }.orEmpty()
    val year = parts.getOrNull(0)
    val month = parts.getOrNull(1)?.takeIf { it in 1..12 }
    val day = parts.getOrNull(2)?.takeIf { it in 1..31 }
    if (year != null && month != null) {
        val season = listOf("hiver", "printemps", "été", "automne")[(month - 1) / 3]
        return (if (day != null) "$day ${Months[month - 1]} $year" else "${FullMonths[month - 1]} $year") + " ($season)"
    }
    val seasonYear = startSeason?.substringBefore(' ')?.toIntOrNull()
    val season = startSeason?.substringAfter(' ', "")?.takeIf { it != "winter" }?.let { Seasons[it] }
    if (seasonYear != null && season != null) return "$season $seasonYear"
    return (year ?: seasonYear)?.toString()
}
