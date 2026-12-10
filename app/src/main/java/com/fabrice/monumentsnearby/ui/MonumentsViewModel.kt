package com.fabrice.monumentsnearby.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.fabrice.monumentsnearby.ui.theme.ThemeMode
import com.fabrice.monumentsnearby.DailyDiscoveryWorker
import com.fabrice.monumentsnearby.data.GeocoderClient
import com.fabrice.monumentsnearby.data.Monument
import com.fabrice.monumentsnearby.data.MonumentCache
import com.fabrice.monumentsnearby.data.OverpassClient
import com.fabrice.monumentsnearby.data.RouteClient
import com.fabrice.monumentsnearby.data.VisitRepository
import com.fabrice.monumentsnearby.data.WalkQuiz
import com.fabrice.monumentsnearby.data.category
import com.fabrice.monumentsnearby.data.WikidataClient
import com.fabrice.monumentsnearby.data.WikidataNearby
import org.json.JSONArray
import org.json.JSONObject
import com.fabrice.monumentsnearby.data.WikipediaClient
import com.fabrice.monumentsnearby.location.GeofenceHelper
import com.fabrice.monumentsnearby.location.WalkTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.concurrent.TimeUnit

/** Mode d'affichage principal de l'application. */
enum class AppMode { MONUMENTS, MUSEUM, CITY }

sealed interface UiState {
    data object Idle : UiState
    data object Loading : UiState
    data class Success(
        val monuments: List<Monument>,
        val lat: Double,
        val lon: Double,
        val mode: AppMode = AppMode.MONUMENTS,
        val title: String = "Monuments à proximité",
        /** Horodatage du cache quand ces résultats viennent du hors-ligne (null = réseau). */
        val cachedAt: Long? = null
    ) : UiState
    data class Error(val message: String) : UiState
}

/** Résultat du sélecteur « musées par ville ». */
data class CityMuseums(
    val cityName: String,
    val lat: Double,
    val lon: Double,
    val museums: List<WikidataClient.Museum>
)

class MonumentsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = VisitRepository(application)
    private val geofenceHelper = GeofenceHelper(application)
    private val settingsPrefs = application.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Rayon de recherche « Autour de moi » en mètres (réglable, persisté). */
    private val _searchRadiusM = MutableStateFlow(settingsPrefs.getInt("searchRadiusM", 3000))
    val searchRadiusM: StateFlow<Int> = _searchRadiusM

    fun setSearchRadius(radiusM: Int) {
        _searchRadiusM.value = radiusM
        settingsPrefs.edit().putInt("searchRadiusM", radiusM).apply()
    }

    /** Apparence : sombre (défaut), clair ou système (persisté). */
    private val _themeMode = MutableStateFlow(ThemeMode.fromKey(settingsPrefs.getString("themeMode", null)))
    val themeMode: StateFlow<ThemeMode> = _themeMode

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        settingsPrefs.edit().putString("themeMode", mode.key).apply()
    }

    /** Découverte Wikidata : complète « Autour de moi » avec les lieux absents d'OSM. */
    private val _wikidataDiscovery = MutableStateFlow(settingsPrefs.getBoolean("wikidataDiscovery", true))
    val wikidataDiscovery: StateFlow<Boolean> = _wikidataDiscovery

    fun setWikidataDiscovery(enabled: Boolean) {
        _wikidataDiscovery.value = enabled
        settingsPrefs.edit().putBoolean("wikidataDiscovery", enabled).apply()
    }

    /** Visite guidée : lecture audio automatique à l'approche d'un monument. */
    private val _guidedVisit = MutableStateFlow(settingsPrefs.getBoolean("guidedVisit", false))
    val guidedVisit: StateFlow<Boolean> = _guidedVisit

    fun setGuidedVisit(enabled: Boolean) {
        _guidedVisit.value = enabled
        settingsPrefs.edit().putBoolean("guidedVisit", enabled).apply()
    }

    /** Monument du jour : notification quotidienne (10h) depuis le cache. */
    private val _dailyDiscovery = MutableStateFlow(settingsPrefs.getBoolean("dailyDiscovery", false))
    val dailyDiscovery: StateFlow<Boolean> = _dailyDiscovery

    fun setDailyDiscovery(enabled: Boolean) {
        _dailyDiscovery.value = enabled
        settingsPrefs.edit().putBoolean("dailyDiscovery", enabled).apply()
        val workManager = WorkManager.getInstance(getApplication<Application>())
        if (enabled) {
            val request = PeriodicWorkRequestBuilder<DailyDiscoveryWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(millisUntilHour(10), TimeUnit.MILLISECONDS)
                .build()
            workManager.enqueueUniquePeriodicWork(
                "daily-monument", ExistingPeriodicWorkPolicy.UPDATE, request
            )
        } else {
            workManager.cancelUniqueWork("daily-monument")
        }
    }

    /** Millisecondes jusqu'à la prochaine occurrence de [hour]:00. */
    private fun millisUntilHour(hour: Int): Long {
        val now = Calendar.getInstance()
        val next = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
        }
        return next.timeInMillis - now.timeInMillis
    }

    /** Alerte géofencing active ? */
    private val _geofencesActive = MutableStateFlow(false)
    val geofencesActive: StateFlow<Boolean> = _geofencesActive

    /** Raison affichée à l'utilisateur quand l'alerte n'a pas pu être activée. */
    private val _geofenceMessage = MutableStateFlow<String?>(null)
    val geofenceMessage: StateFlow<String?> = _geofenceMessage

    fun clearGeofenceMessage() {
        _geofenceMessage.value = null
    }

    /** Active/désactive l'alerte quand on s'approche d'un monument majeur. */
    fun toggleGeofences() {
        if (_geofencesActive.value) {
            geofenceHelper.stop()
            _geofencesActive.value = false
            return
        }
        val current = _state.value as? UiState.Success
        // Seuls les résultats « Autour de moi » décrivent la position courante :
        // activer la cloche depuis « Ville : Lyon » posait 20 geofences à Lyon
        // alors que l'utilisateur était à Paris, et l'état restait « actif ».
        if (current == null || current.mode != AppMode.MONUMENTS) {
            _geofenceMessage.value = "Cherche d'abord les monuments autour de toi."
            return
        }
        val monuments = GeofenceHelper.selectMonuments(current.monuments)
        if (monuments.isEmpty()) return
        if (!geofenceHelper.hasPermission()) {
            // COARSE seule suffit à se localiser, pas à enregistrer des geofences.
            _geofenceMessage.value =
                "L'alerte de proximité exige la localisation précise : autorise-la dans les réglages."
            return
        }
        viewModelScope.launch {
            val started = geofenceHelper.start(monuments)
            _geofencesActive.value = started
            if (!started) {
                _geofenceMessage.value =
                    "Alerte de proximité impossible : le système a refusé l'enregistrement."
            }
        }
    }

    /** Favoris du carnet. */
    private val _favorites = MutableStateFlow(repository.favorites())
    val favorites: StateFlow<List<com.fabrice.monumentsnearby.data.FavoriteEntry>> = _favorites

    /** Monuments marqués visités : id → (nom, date). */
    private val _visited = MutableStateFlow(repository.visited())
    val visited: StateFlow<Map<String, VisitRepository.VisitedEntry>> = _visited

    /** Notes personnelles : id → note. */
    private val _notes = MutableStateFlow(repository.notes())
    val notes: StateFlow<Map<String, String>> = _notes

    fun setNote(id: String, note: String?) {
        _notes.value = repository.setNote(id, note)
    }

    fun toggleFavorite(monument: Monument) {
        _favorites.value = repository.toggleFavorite(
            com.fabrice.monumentsnearby.data.FavoriteEntry(
                id = monument.id,
                name = monument.name,
                lat = monument.lat,
                lon = monument.lon,
                kind = monument.kind,
                imageUrl = monument.imageUrl,
                description = monument.description,
                wikidataId = monument.wikidataId
            )
        )
    }

    fun isFavorite(id: String): Boolean = repository.isFavorite(id)

    fun toggleVisited(monument: Monument) {
        _visited.value = repository.toggleVisited(monument.id, monument.name)
    }

    fun isVisited(id: String): Boolean = repository.isVisited(id)

    private val _state = MutableStateFlow<UiState>(UiState.Idle)
    val state: StateFlow<UiState> = _state

    /** Résultats de la recherche de musée par nom (barre de recherche). */
    private val _museumResults = MutableStateFlow<List<WikidataClient.Museum>>(emptyList())
    val museumResults: StateFlow<List<WikidataClient.Museum>> = _museumResults

    /** Musées trouvés pour une ville (sélecteur « musées par ville »). */
    private val _cityMuseums = MutableStateFlow<CityMuseums?>(null)
    val cityMuseums: StateFlow<CityMuseums?> = _cityMuseums

    /** Recherche en cours (sélecteurs musée/ville). */
    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching

    /** Images de la galerie Commons du monument sélectionné. */
    private val _monumentImages = MutableStateFlow<List<String>>(emptyList())
    val monumentImages: StateFlow<List<String>> = _monumentImages

    private val _loadingImages = MutableStateFlow(false)
    val loadingImages: StateFlow<Boolean> = _loadingImages

    /** Dernier résultat « autour de moi » (monuments GPS) — conservé quand on
     *  passe en mode musée/ville, pour ne pas perdre la vue position. */
    private val _lastMonuments = MutableStateFlow<UiState.Success?>(null)
    val lastMonuments: StateFlow<UiState.Success?> = _lastMonuments

    /**
     * Retrouve un monument par son id dans les résultats connus — sert au
     * pop-up de proximité, qui ne reçoit du geofence que l'identifiant.
     */
    fun findMonument(id: String): Monument? {
        val fromState = (_state.value as? UiState.Success)?.monuments
            ?.firstOrNull { it.id == id }
        return fromState ?: _lastMonuments.value?.monuments?.firstOrNull { it.id == id }
    }

    /** Monuments autour de la position GPS (mode MONUMENTS). */
    /** Instant de la dernière détection de position (« mis à jour il y a… »). */
    private val _lastLocatedAt = MutableStateFlow<Long?>(null)
    val lastLocatedAt: StateFlow<Long?> = _lastLocatedAt

    fun load(lat: Double, lon: Double) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            val result = try {
                val raw = OverpassClient.fetchMonuments(lat, lon, radiusM = _searchRadiusM.value)
                // OSM + Wikidata (ontologie, types, photos) suffisent à afficher :
                // les résumés Wikipédia, beaucoup plus lents, arrivent après.
                val enriched = WikidataClient.enrich(raw)
                UiState.Success(enriched, lat, lon, AppMode.MONUMENTS, "Monuments à proximité")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Réseau KO → derniers résultats « Autour de moi » en cache
                cachedFallback(MonumentCache.Kind.AROUND, AppMode.MONUMENTS, "Monuments à proximité")
                    ?: UiState.Error(e.message ?: "Erreur inconnue")
            }
            if (result is UiState.Success) {
                _lastMonuments.value = result
                // Horodaté seulement en cas de succès : marquer l'heure de la
                // tentative faisait afficher « à l'instant » sur un cache ancien.
                if (result.cachedAt == null) _lastLocatedAt.value = System.currentTimeMillis()
            }
            _state.value = result
            if (result is UiState.Success && result.cachedAt == null) {
                if (_wikidataDiscovery.value) discoverMore(result)
                enrichSummaries(result, MonumentCache.Kind.AROUND)
            }
        }
    }

    /**
     * Second temps non bloquant : la liste est déjà publiée, on complète les
     * résumés Wikipédia en tâche de fond puis on republie. Avant, l'écran
     * restait sur « Recherche… » le temps de 40 à 80 requêtes HTTP.
     */
    private fun enrichSummaries(base: UiState.Success, kind: MonumentCache.Kind) {
        viewModelScope.launch {
            val withSummaries = try {
                WikipediaClient.enrich(base.monuments)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                base.monuments
            }
            val summariesById = withSummaries.associateBy { it.id }
            fun applyTo(list: List<Monument>): List<Monument> = list.map { m ->
                summariesById[m.id]?.let { e ->
                    m.copy(description = e.description ?: m.description)
                } ?: m
            }
            // On repart de l'état courant : la découverte Wikidata a pu ajouter
            // des lieux pendant l'enrichissement, il ne faut pas les écraser.
            val current = _state.value as? UiState.Success
            if (current != null && current.mode == base.mode &&
                current.lat == base.lat && current.lon == base.lon
            ) {
                val updated = current.copy(monuments = applyTo(current.monuments))
                if (base.mode == AppMode.MONUMENTS) _lastMonuments.value = updated
                if (_state.value === current) _state.value = updated
                MonumentCache.save(
                    getApplication<Application>(), kind,
                    updated.monuments, updated.lat, updated.lon, updated.title
                )
            } else {
                val updated = base.copy(monuments = applyTo(base.monuments))
                if (base.mode == AppMode.MONUMENTS) _lastMonuments.value = updated
                MonumentCache.save(
                    getApplication<Application>(), kind,
                    updated.monuments, updated.lat, updated.lon, updated.title
                )
            }
        }
    }

    /**
     * Second temps : lieux patrimoniaux connus de Wikidata mais absents
     * d'OpenStreetMap (art public, plaques, sites…). Les résultats Overpass
     * sont affichés tout de suite ; les découvertes s'y ajoutent ensuite, si
     * l'écran montre toujours la même recherche.
     */
    private fun discoverMore(base: UiState.Success) {
        viewModelScope.launch {
            val extra = try {
                val known = base.monuments.mapNotNull { it.wikidataId }.toSet()
                val found = WikidataNearby.discover(base.lat, base.lon, _searchRadiusM.value, known)
                if (found.isEmpty()) emptyList() else WikipediaClient.enrich(WikidataClient.enrich(found))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            if (extra.isEmpty()) return@launch
            val current = _state.value as? UiState.Success ?: return@launch
            if (current.mode != AppMode.MONUMENTS ||
                current.lat != base.lat || current.lon != base.lon
            ) return@launch
            val ids = current.monuments.map { it.id }.toSet()
            val merged = (current.monuments + extra.filter { it.id !in ids }).sortedBy { it.distanceM }
            val updated = current.copy(monuments = merged)
            MonumentCache.save(
                getApplication<Application>(), MonumentCache.Kind.AROUND,
                merged, updated.lat, updated.lon, updated.title
            )
            _lastMonuments.value = updated
            _state.value = updated
        }
    }

    /** Derniers résultats en cache pour un mode, présentés comme état hors-ligne. */
    private suspend fun cachedFallback(
        kind: MonumentCache.Kind,
        mode: AppMode,
        title: String
    ): UiState.Success? =
        MonumentCache.load(getApplication<Application>(), kind)?.let {
            UiState.Success(
                monuments = it.monuments,
                lat = it.lat,
                lon = it.lon,
                mode = mode,
                title = "$title (hors-ligne)",
                cachedAt = it.savedAt
            )
        }

    private var searchJob: Job? = null

    /**
     * Recherche un musée par nom (barre de recherche du mode Musée).
     * Debounce 300 ms + annulation de la recherche précédente : sans cela,
     * chaque frappe part en requête et les réponses arrivées dans le désordre
     * peuvent écraser les résultats de la requête la plus récente.
     */
    fun searchMuseums(query: String) {
        searchJob?.cancel()
        if (query.isBlank()) {
            _museumResults.value = emptyList()
            _searching.value = false
            return
        }
        searchJob = viewModelScope.launch {
            delay(300)
            _searching.value = true
            try {
                _museumResults.value = WikidataClient.searchMuseums(query)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _museumResults.value = emptyList()
            } finally {
                _searching.value = false
            }
        }
    }

    fun clearMuseumResults() {
        _museumResults.value = emptyList()
    }

    /** Charge les œuvres d'un musée (mode MUSEUM). */
    fun loadMuseumArtworks(museum: WikidataClient.Museum) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            _state.value = try {
                var works = WikidataClient.fetchMuseumArtworks(museum.qid)
                works = WikipediaClient.enrich(works)
                val lat = museum.lat ?: 0.0
                val lon = museum.lon ?: 0.0
                val placed = works.map { it.copy(lat = lat, lon = lon, distanceM = 0.0) }
                UiState.Success(placed, lat, lon, AppMode.MUSEUM, museum.name)
            } catch (e: Exception) {
                UiState.Error(e.message ?: "Erreur inconnue")
            }
        }
    }

    /** Musées d'une ville (géocodage + Overpass) — sélecteur avant le choix. */
    fun loadMuseumsInCity(cityName: String) {
        _searching.value = true
        viewModelScope.launch {
            try {
                val city = GeocoderClient.geocodeCity(cityName)
                if (city == null) {
                    _cityMuseums.value = CityMuseums(cityName, 0.0, 0.0, emptyList())
                } else {
                    val raw = OverpassClient.fetchMuseums(city.lat, city.lon)
                    val enriched = WikidataClient.enrich(raw)
                    val museums = enriched
                        .filter { !it.wikidataId.isNullOrBlank() }
                        .map {
                            WikidataClient.Museum(
                                qid = it.wikidataId!!,
                                name = it.name,
                                description = it.description,
                                imageUrl = it.imageUrl,
                                lat = it.lat,
                                lon = it.lon
                            )
                        }
                    _cityMuseums.value = CityMuseums(city.name, city.lat, city.lon, museums)
                }
            } catch (e: Exception) {
                _cityMuseums.value = CityMuseums(cityName, 0.0, 0.0, emptyList())
            }
            _searching.value = false
        }
    }

    /** Monuments d'une ville (mode CITY) : géocodage + Overpass rayon élargi. */
    fun loadCity(cityName: String) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            val city = try {
                GeocoderClient.geocodeCity(cityName)
            } catch (e: Exception) {
                null
            }
            if (city == null) {
                _state.value = UiState.Error(
                    "Ville introuvable — vérifie le nom (ex: Paris, Asnières-sur-Seine)."
                )
            } else {
                loadCityAt(city)
            }
        }
    }

    /** Villes récemment consultées (la plus récente en premier, 6 au plus). */
    private val _recentCities = MutableStateFlow(loadRecentCities())
    val recentCities: StateFlow<List<GeocoderClient.City>> = _recentCities

    private fun loadRecentCities(): List<GeocoderClient.City> = try {
        val arr = JSONArray(settingsPrefs.getString("recentCities", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            GeocoderClient.City(o.getString("name"), o.getDouble("lat"), o.getDouble("lon"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun rememberCity(city: GeocoderClient.City) {
        val list = (listOf(city) + _recentCities.value.filter { it.name != city.name }).take(6)
        _recentCities.value = list
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().put("name", c.name).put("lat", c.lat).put("lon", c.lon))
        }
        settingsPrefs.edit().putString("recentCities", arr.toString()).apply()
    }

    /** Monuments d'une ville déjà géolocalisée (suggestion ou historique). */
    fun loadCityAt(city: GeocoderClient.City) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            val result = try {
                val raw = OverpassClient.fetchMonuments(city.lat, city.lon, radiusM = 6000)
                // Liste publiée dès OSM+Wikidata ; résumés et guide ensuite.
                val enriched = WikidataClient.enrich(raw)
                UiState.Success(enriched, city.lat, city.lon, AppMode.CITY, "Ville : ${city.name}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Le cache « Ville » est distinct de celui d'« Autour de moi » :
                // un échec ici ne doit jamais réafficher la position courante.
                cachedFallback(MonumentCache.Kind.CITY, AppMode.CITY, "Ville : ${city.name}")
                    ?: UiState.Error(e.message ?: "Erreur inconnue")
            }
            _state.value = result
            if (result is UiState.Success && result.cachedAt == null) {
                rememberCity(city)
                // Guide Wikivoyage dans sa propre coroutine : un guide lent ne
                // doit pas retarder l'affichage des monuments de la ville.
                launch {
                    _cityGuide.value = try {
                        WikipediaClient.fetchWikivoyageSummary(city.name)?.let { city.name to it }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
                enrichSummaries(result, MonumentCache.Kind.CITY)
            }
        }
    }

    /** Guide Wikivoyage de la dernière ville chargée : (ville, extrait). */
    private val _cityGuide = MutableStateFlow<Pair<String, String>?>(null)
    val cityGuide: StateFlow<Pair<String, String>?> = _cityGuide

    /** Musées visibles autour du centre de la carte (bouton « musées de la zone »). */
    fun loadMuseumsInZone(lat: Double, lon: Double, radiusM: Int = 3000) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            _state.value = try {
                val raw = OverpassClient.fetchMuseums(lat, lon, radiusM)
                var enriched = WikidataClient.enrich(raw)
                enriched = WikipediaClient.enrich(enriched)
                UiState.Success(enriched, lat, lon, AppMode.MUSEUM, "Musées dans la zone")
            } catch (e: Exception) {
                UiState.Error(e.message ?: "Erreur inconnue")
            }
        }
    }

    private var imagesJob: Job? = null

    /**
     * Charge la galerie Commons du monument sélectionné (P373 → catégorie).
     * Annule le chargement précédent : si on ferme la fiche A et ouvre la
     * fiche B pendant le chargement, B n'affichera pas les photos de A.
     */
    fun loadMonumentImages(monument: Monument) {
        imagesJob?.cancel()
        _monumentImages.value = emptyList()
        _loadingImages.value = true
        imagesJob = viewModelScope.launch {
            val images = try {
                // 1) Images directes de la catégorie Commons (P373)
                val category = monument.commonsCategory
                val fromCategory = category?.let { WikidataClient.fetchCommonsCategoryImages(it) }
                    ?: emptyList()
                // 2) Plan B : recherche d'images par titre (Wikipédia ou nom)
                if (fromCategory.isNotEmpty()) {
                    fromCategory
                } else {
                    val query = monument.wikipediaTitle ?: monument.name
                    WikidataClient.fetchCommonsSearchImages(query)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            _monumentImages.value = images
            _loadingImages.value = false
        }
    }

    fun clearMonumentImages() {
        imagesJob?.cancel()
        _monumentImages.value = emptyList()
        _loadingImages.value = false
    }

    fun onPermissionDenied() {
        _state.value = UiState.Error("Permission de localisation refusée — active-la dans les réglages.")
    }

    fun onLocationUnavailable() {
        // Sans position, montrer au moins les derniers résultats « Autour de moi ».
        viewModelScope.launch {
            val fallback = cachedFallback(
                MonumentCache.Kind.AROUND, AppMode.MONUMENTS, "Monuments à proximité"
            )
            if (fallback != null) {
                _lastMonuments.value = fallback
                _state.value = fallback
            } else {
                _state.value = UiState.Error(
                    "Position introuvable. Vérifie que le GPS est activé et dehors/à la fenêtre."
                )
            }
        }
    }

    // ---------------------------------------------------------------
    // Balade guidée — suivi GPS actif, lecture audio à chaque étape
    // ---------------------------------------------------------------

    /** Balade guidée en cours : étapes, prochaine étape, distance restante. */
    data class GuidedWalk(
        val stops: List<WalkStop>,
        val nextIndex: Int,
        val distanceToNextM: Double? = null,
        /** Dernière position connue du marcheur (suivi GPS). */
        val lat: Double? = null,
        val lon: Double? = null,
        /** Titre de la balade (pour le carnet). */
        val title: String = "Balade",
        val startedAt: Long = System.currentTimeMillis(),
        /** Distance parcourue depuis le départ (m), cumulée sur les relevés GPS. */
        val distanceM: Double = 0.0,
        /** Étapes atteintes. */
        val reached: Int = 0
    ) {
        val elapsedMin: Long get() = ((System.currentTimeMillis() - startedAt) / 60_000L).coerceAtLeast(0)
    }

    /** Étape atteinte — consommée par l'UI qui lance la lecture audio. */
    data class WalkArrival(
        val monument: Monument,
        val stepIndex: Int,
        val totalSteps: Int,
        val lastStep: Boolean
    )

    private val walkTracker = WalkTracker(application)

    private val _guidedWalk = MutableStateFlow<GuidedWalk?>(null)
    val guidedWalk: StateFlow<GuidedWalk?> = _guidedWalk

    private val _walkArrival = MutableStateFlow<WalkArrival?>(null)
    val walkArrival: StateFlow<WalkArrival?> = _walkArrival

    /** Quiz de fin de balade — non nul quand la balade guidée est terminée. */
    private val _walkQuiz = MutableStateFlow<List<WalkQuiz.Question>?>(null)
    val walkQuiz: StateFlow<List<WalkQuiz.Question>?> = _walkQuiz

    fun consumeWalkQuiz() {
        _walkQuiz.value = null
    }

    fun consumeWalkArrival() {
        _walkArrival.value = null
    }

    /**
     * Démarre la balade guidée : la position est suivie en continu et
     * l'arrivée à moins de [WALK_ARRIVAL_M] d'une étape émet [walkArrival].
     * Retourne false si la localisation précise n'est pas disponible.
     */
    fun startGuidedWalk(stops: List<WalkStop>, title: String = "Balade"): Boolean {
        if (stops.isEmpty()) return false
        val started = walkTracker.start { lat, lon -> onWalkLocation(lat, lon) }
        if (started) {
            _walkArrival.value = null
            _guidedWalk.value = GuidedWalk(stops, nextIndex = 0, title = title)
        }
        return started
    }

    /** Arrêt manuel : la balade est consignée au carnet si elle a réellement commencé. */
    fun stopGuidedWalk() {
        walkTracker.stop()
        _guidedWalk.value?.let { recordWalk(it) }
        _guidedWalk.value = null
        _walkArrival.value = null
    }

    /** Balades consignées (la plus récente en premier). */
    private val _walks = MutableStateFlow(repository.walks())
    val walks: StateFlow<List<VisitRepository.WalkRecord>> = _walks

    private fun recordWalk(walk: GuidedWalk) {
        if (walk.reached == 0 && walk.distanceM < 100.0) return // pas vraiment partie
        _walks.value = repository.addWalk(
            VisitRepository.WalkRecord(
                title = walk.title,
                startedAt = walk.startedAt,
                endedAt = System.currentTimeMillis(),
                distanceM = walk.distanceM,
                stops = walk.stops.size,
                stopsReached = walk.reached
            )
        )
    }

    /** Score du quiz de fin, attaché à la dernière balade consignée. */
    fun recordQuizScore(score: Int, total: Int) {
        if (total <= 0) return
        _walks.value = repository.setLastWalkQuiz(score, total)
    }

    private fun onWalkLocation(lat: Double, lon: Double) {
        val walk0 = _guidedWalk.value ?: return
        // Distance parcourue : pas entre deux relevés, en ignorant les sauts
        // GPS aberrants (> 300 m entre deux relevés rapprochés)
        val step = if (walk0.lat != null && walk0.lon != null) {
            haversineM(walk0.lat, walk0.lon, lat, lon).takeIf { it < 300.0 } ?: 0.0
        } else {
            0.0
        }
        val walk = walk0.copy(distanceM = walk0.distanceM + step)
        val stop = walk.stops.getOrNull(walk.nextIndex) ?: return
        val distance = haversineM(lat, lon, stop.monument.lat, stop.monument.lon)
        walkTracker.setDistanceHint(distance)
        if (distance <= WALK_ARRIVAL_M) {
            val last = walk.nextIndex == walk.stops.lastIndex
            val reached = walk.copy(reached = walk.reached + 1, lat = lat, lon = lon)
            if (last) {
                // Fin de balade : on coupe le suivi, l'UI lit la dernière étape
                // puis propose le quiz (posé AVANT walkArrival pour que la
                // lecture de fin puisse l'annoncer)
                _walkQuiz.value = WalkQuiz.build(walk.stops.map { it.monument })
                    .takeIf { it.isNotEmpty() }
                walkTracker.stop()
                recordWalk(reached)
                _guidedWalk.value = null
            } else {
                _guidedWalk.value = reached.copy(
                    nextIndex = walk.nextIndex + 1,
                    distanceToNextM = null
                )
            }
            _walkArrival.value = WalkArrival(
                monument = stop.monument,
                stepIndex = walk.nextIndex,
                totalSteps = walk.stops.size,
                lastStep = last
            )
        } else {
            _guidedWalk.value = walk.copy(distanceToNextM = distance, lat = lat, lon = lon)
        }
    }

    // ---------------------------------------------------------------
    // Itinéraire piéton réel (Valhalla) — mis en cache par balade
    // ---------------------------------------------------------------

    private val walkPathCache = HashMap<String, List<Pair<Double, Double>>>()

    /**
     * Géométrie piétonne position → étapes. Null si le service est
     * indisponible (l'appelant trace alors des lignes droites).
     */
    suspend fun walkPath(
        startLat: Double,
        startLon: Double,
        stops: List<WalkStop>
    ): List<Pair<Double, Double>>? {
        if (stops.isEmpty()) return null
        val key = "%.5f,%.5f|".format(startLat, startLon) + stops.joinToString("|") { it.monument.id }
        walkPathCache[key]?.let { return it }
        val points = listOf(startLat to startLon) + stops.map { it.monument.lat to it.monument.lon }
        val path = RouteClient.pedestrianRoute(points) ?: return null
        walkPathCache[key] = path
        return path
    }

    // ---------------------------------------------------------------
    // Carte hors ligne — tuiles de la dernière zone « Autour de moi »
    // ---------------------------------------------------------------

    private val _offlineStatus = MutableStateFlow<String?>(null)
    val offlineStatus: StateFlow<String?> = _offlineStatus

    /** Lance le téléchargement des tuiles (thread principal). */
    fun downloadOfflineTiles(darkTiles: Boolean) {
        val zone = lastMonuments.value
        if (zone == null) {
            _offlineStatus.value = "Lance d'abord une recherche « Autour de moi »."
            return
        }
        _offlineStatus.value = "⏳ Préparation…"
        downloadOfflineTiles(
            context = getApplication(),
            dark = darkTiles,
            lat = zone.lat,
            lon = zone.lon,
            radiusM = _searchRadiusM.value
        ) { event ->
            _offlineStatus.value = when (event) {
                is OfflineTilesEvent.Progress ->
                    if (event.total > 0) "⏳ ${event.done} / ${event.total} tuiles" else "⏳ Téléchargement…"
                is OfflineTilesEvent.Done -> "✅ Zone disponible hors ligne (${event.total} tuiles)."
                is OfflineTilesEvent.Failed -> "⚠️ Terminé avec ${event.errors} tuile(s) en échec."
            }
        }
    }

    override fun onCleared() {
        walkTracker.stop()
        super.onCleared()
    }

    private companion object {
        /** Rayon d'arrivée à une étape — sous 40 m, le GPS urbain divague. */
        const val WALK_ARRIVAL_M = 40.0
    }

    // ---------------------------------------------------------------
    // Itinéraire de balade — chaîne des monuments les plus proches
    // ---------------------------------------------------------------

    /** Une étape de la balade. */
    data class WalkStop(
        val monument: Monument,
        val stepM: Double,
        val cumulativeM: Double
    )

    /**
     * Construit un itinéraire en chaîne (plus proche voisin) depuis une position.
     * Priorité aux monuments majeurs, plafonné à [maxStops] étapes.
     */
    fun buildWalk(
        monuments: List<Monument>,
        startLat: Double,
        startLon: Double,
        maxStops: Int = 8
    ): List<WalkStop> {
        val pool = (
            monuments.filter { it.important } + monuments.filter { !it.important }
            ).distinctBy { it.id }.take(24)
        if (pool.isEmpty()) return emptyList()

        val remaining = pool.toMutableList()
        var curLat = startLat
        var curLon = startLon
        var total = 0.0
        val stops = mutableListOf<WalkStop>()
        while (remaining.isNotEmpty() && stops.size < maxStops) {
            val next = remaining.minByOrNull { haversineM(curLat, curLon, it.lat, it.lon) }!!
            remaining.remove(next)
            val step = haversineM(curLat, curLon, next.lat, next.lon)
            total += step
            stops.add(WalkStop(next, step, total))
            curLat = next.lat
            curLon = next.lon
        }
        return stops
    }

    /** Une balade proposée : titre thématique + itinéraire. */
    data class ThemedWalk(val title: String, val stops: List<WalkStop>)

    /**
     * Compose plusieurs balades à partir des résultats : la grande balade,
     * l'essentiel (majeurs), puis par catégorie et par époque quand au moins
     * trois monuments s'y prêtent. Les doublons d'itinéraire sont écartés.
     */
    fun buildThemedWalks(
        monuments: List<Monument>,
        startLat: Double,
        startLon: Double
    ): List<ThemedWalk> {
        val walks = mutableListOf<ThemedWalk>()
        val seenRoutes = mutableSetOf<Set<String>>()

        fun propose(title: String, subset: List<Monument>, maxStops: Int = 8) {
            if (subset.size < 3) return
            val stops = buildWalk(subset, startLat, startLon, maxStops)
            if (stops.size < 3) return
            val route = stops.map { it.monument.id }.toSet()
            if (!seenRoutes.add(route)) return // même itinéraire qu'une balade déjà proposée
            walks.add(ThemedWalk(title, stops))
        }

        // La grande balade d'abord (2 étapes suffisent pour elle)
        val grande = buildWalk(monuments, startLat, startLon)
        if (grande.size >= 2) {
            seenRoutes.add(grande.map { it.monument.id }.toSet())
            walks.add(ThemedWalk("🥾 La grande balade", grande))
        }
        propose("⭐ L'essentiel", monuments.filter { it.important }, maxStops = 6)

        propose("⛪ Patrimoine religieux", monuments.filter { it.category() == "religieux" })
        propose("🏰 Châteaux et palais", monuments.filter { it.category() == "château" })
        propose("🏛 D'un musée à l'autre", monuments.filter { it.category() == "musée" })
        propose("🗿 Monuments et mémoriaux", monuments.filter { it.category() == "monument" })
        propose("🏚 Ruines et vestiges", monuments.filter { it.category() == "ruines" })

        fun year(m: Monument): Int? = m.inception?.toIntOrNull()
        propose("🏺 Balade médiévale (avant 1500)", monuments.filter { (year(it) ?: 9999) < 1500 })
        propose(
            "👑 Balade classique (XVIᵉ-XVIIIᵉ)",
            monuments.filter { (year(it) ?: 0) in 1500..1799 }
        )
        propose("🏙 Balade moderne (XIXᵉ-XXᵉ)", monuments.filter { (year(it) ?: 0) >= 1800 })

        return walks
    }

    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.asin(Math.sqrt(a))
    }
}
