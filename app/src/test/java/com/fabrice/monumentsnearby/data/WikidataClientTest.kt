package com.fabrice.monumentsnearby.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WikidataClientTest {

    @Test
    fun `nom capitalise pour l affichage`() {
        assertEquals("Musée Louis-Vuitton", "musée Louis-Vuitton".toDisplayName())
        assertEquals("Château d'Asnières", "château d'Asnières".toDisplayName())
        assertEquals("Église Sainte-Geneviève", "église Sainte-Geneviève".toDisplayName())
        assertEquals("La Joconde", "La Joconde".toDisplayName())
    }

    @Test
    fun `annee simple`() {
        assertEquals("1889", WikidataClient.yearOf("+1889-03-31T00:00:00Z"))
    }

    @Test
    fun `annee avec zeros de tete`() {
        assertEquals("850", WikidataClient.yearOf("+0850-00-00T00:00:00Z"))
    }

    @Test
    fun `annee avant JC`() {
        assertEquals("450 av. J.-C.", WikidataClient.yearOf("-0450-00-00T00:00:00Z"))
    }

    @Test
    fun `chaine vide`() {
        assertNull(WikidataClient.yearOf(""))
    }

    private fun monument(kind: String, wikipediaTitle: String? = null) = Monument(
        id = "node/1",
        name = "Test",
        lat = 48.85,
        lon = 2.35,
        distanceM = 10.0,
        kind = kind,
        wikipediaTitle = wikipediaTitle
    )

    @Test
    fun `type wikidata compose reste majeur`() {
        // Ces libellés P31 ne figurent pas mot pour mot dans MAJOR_KINDS :
        // l'ancienne égalité exacte les rétrogradait en « autres monuments ».
        assertTrue(WikidataClient.isMajor(monument("château fort")))
        assertTrue(WikidataClient.isMajor(monument("musée d'art")))
        assertTrue(WikidataClient.isMajor(monument("église paroissiale")))
        assertTrue(WikidataClient.isMajor(monument("hôtel particulier")))
        assertTrue(WikidataClient.isMajor(monument("site archéologique classé")))
    }

    @Test
    fun `type ordinaire n est pas majeur`() {
        assertFalse(WikidataClient.isMajor(monument("mairie")))
    }

    @Test
    fun `article wikipedia rend majeur`() {
        assertTrue(WikidataClient.isMajor(monument("mairie", "Mairie de Paris")))
    }

    @Test
    fun `qid wikidata valides et invalides`() {
        assertTrue(isValidWikidataId("Q1"))
        assertTrue(isValidWikidataId("Q123456789012"))
        assertFalse(isValidWikidataId(null))
        assertFalse(isValidWikidataId(""))
        assertFalse(isValidWikidataId("Q0"))
        assertFalse(isValidWikidataId("Q01"))
        assertFalse(isValidWikidataId("Q1234567890123"))
        assertFalse(isValidWikidataId("Q1 . } UNION { ?work wdt:P18 ?image"))
    }
}
