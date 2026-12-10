package com.fabrice.monumentsnearby
import com.fabrice.monumentsnearby.update.UpdateManager

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.fabrice.monumentsnearby.location.LocationHelper
import com.fabrice.monumentsnearby.ui.MonumentsScreen
import com.fabrice.monumentsnearby.ui.MonumentsViewModel
import com.fabrice.monumentsnearby.ui.UiState
import com.fabrice.monumentsnearby.ui.theme.MonumentsNearbyTheme
import com.fabrice.monumentsnearby.ui.theme.ThemeMode
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MonumentsViewModel by viewModels()
    private lateinit var locationHelper: LocationHelper

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants.values.any { it }) {
                locateAndLoad()
            } else {
                viewModel.onPermissionDenied()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val backgroundLocationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // Le résultat était ignoré : l'alerte s'affichait « active » sans
            // que l'utilisateur sache qu'elle ne se déclenche qu'app ouverte.
            Toast.makeText(
                this,
                if (granted) {
                    "Alerte de proximité : elle fonctionne aussi app fermée."
                } else {
                    "Localisation en arrière-plan refusée : l'alerte ne fonctionnera qu'app ouverte."
                },
                Toast.LENGTH_LONG
            ).show()
            viewModel.toggleGeofences()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UpdateManager.start(this)
        locationHelper = LocationHelper(this)

        // Android 13+ : demander la permission de notifications pour le géofencing
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            val darkTheme = when (themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            // Icônes de la barre d'état claires sur fond sombre, et inversement
            val view = LocalView.current
            SideEffect {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            MonumentsNearbyTheme(darkTheme = darkTheme) {
                val state by viewModel.state.collectAsStateWithLifecycle()
                MonumentsScreen(
                    state = state,
                    viewModel = viewModel,
                    onLocate = { locateAndLoad() },
                    onToggleGeofences = { toggleGeofences() }
                )
            }
        }

        // Ne pas re-localiser à chaque rotation : seulement si on n'a pas déjà des résultats
        if (viewModel.state.value is UiState.Idle || viewModel.state.value is UiState.Error) {
            if (hasLocationPermission()) {
                locateAndLoad()
            } else {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }
    }

    // FINE ou COARSE : sur Android 12+, l'utilisateur peut n'accorder que la
    // position approximative — la refuser relancerait la demande en boucle.
    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Active/désactive l'alerte de proximité. Les geofences ne se déclenchent
     * en arrière-plan qu'avec ACCESS_BACKGROUND_LOCATION : on la demande à
     * l'activation, et on n'active qu'après la réponse (l'alerte fonctionne
     * quand même app ouverte si elle est refusée).
     */
    private fun toggleGeofences() {
        val enabling = !viewModel.geofencesActive.value
        if (enabling &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            return
        }
        viewModel.toggleGeofences()
    }

    private fun locateAndLoad() {
        if (!hasLocationPermission()) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
            return
        }
        lifecycleScope.launch {
            val location = locationHelper.currentLocation()
            if (location != null) {
                viewModel.load(location.latitude, location.longitude)
            } else {
                viewModel.onLocationUnavailable()
            }
        }
    }
}
