package com.fabrice.monumentsnearby.data

/**
 * Identifiant d'entité Wikidata : « Q » suivi de 1 à 12 chiffres, sans zéro
 * initial.
 *
 * Les QID issus d'OpenStreetMap sont des tags libres : sans validation, un tag
 * `wikidata=Q1 . } UNION { … }` s'interpolait tel quel dans la requête SPARQL
 * des œuvres de musée (et dans les URLs de fiche).
 */
private val WIKIDATA_ID = Regex("^Q[1-9]\\d{0,11}$")

fun isValidWikidataId(value: String?): Boolean =
    value != null && WIKIDATA_ID.matches(value)
