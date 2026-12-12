package com.stopapps.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.stopapps.app.ui.AboutScreen
import com.stopapps.app.ui.HomeScreen
import com.stopapps.app.ui.HomeViewModel
import com.stopapps.app.ui.StopAppsTheme
import com.stopapps.app.ui.WhitelistScreen

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Optional: progress notifications only. The run works regardless.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Edge-to-edge (enforced at targetSdk 36): transparent system bars,
        // Compose Scaffold insets keep content clear of them. No orientation
        // lock, so large screens / foldables can resize freely.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            // Create the ViewModel before the theme wrapper so the saved
            // appearance choice can drive the theme.
            val vm: HomeViewModel = viewModel()
            val themeMode by vm.themeMode.collectAsState()
            val darkTheme = when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            StopAppsTheme(darkTheme = darkTheme) {
                val nav = rememberNavController()
                NavHost(navController = nav, startDestination = "home") {
                    composable("home") {
                        HomeScreen(
                            vm = vm,
                            onOpenWhitelist = { nav.navigate("whitelist") },
                            onOpenAbout = { nav.navigate("about") }
                        )
                    }
                    composable("whitelist") {
                        WhitelistScreen(vm = vm, onBack = { nav.popBackStack() })
                    }
                    composable("about") {
                        AboutScreen(onBack = { nav.popBackStack() })
                    }
                }
            }
        }
    }

}
