package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.camera.CameraDeviceScreen
import com.example.camera.CameraDeviceViewModel
import com.example.core.OfficeCamRepository
import com.example.core.PreferencesStore
import com.example.ui.AuthScreen
import com.example.ui.DashboardScreen
import com.example.ui.DashboardViewModel
import com.example.ui.theme.OfficeCamTheme
import com.example.viewer.RemoteViewerScreen
import com.example.viewer.RemoteViewerViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

object OfficeCamRoutes {
    const val DASHBOARD = "dashboard"
    const val CAMERA_DEVICE = "camera_device"
    const val REMOTE_VIEWER = "remote_viewer/{deviceId}"

    fun viewerRoute(deviceId: String): String = "remote_viewer/$deviceId"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OfficeCamTheme {
                OfficeCamRoot()
            }
        }
    }
}

@Composable
private fun OfficeCamRoot() {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose { Firebase.auth.removeAuthStateListener(listener) }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = { currentUser = Firebase.auth.currentUser })
    } else {
        key(user.uid) {
            OfficeCamNavHost(
                currentUserId = user.uid,
                userDisplayName = user.displayName?.takeIf { it.isNotBlank() }
                    ?: user.email?.substringBefore("@")
                    ?: "Operator",
                onSignedOut = { currentUser = null },
            )
        }
    }
}

@Composable
private fun OfficeCamNavHost(
    currentUserId: String,
    userDisplayName: String,
    onSignedOut: () -> Unit,
) {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = OfficeCamRoutes.DASHBOARD,
    ) {
        composable(OfficeCamRoutes.DASHBOARD) {
            val dashboardVm: DashboardViewModel = viewModel(
                key = "dashboard_$currentUserId",
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY])
                        val db = FirebaseFirestore.getInstance(app.getString(R.string.firestore_database_id))
                        DashboardViewModel(
                            appContext = app,
                            repository = OfficeCamRepository(db),
                            currentUserId = currentUserId,
                        )
                    }
                },
            )
            DashboardScreen(
                viewModel = dashboardVm,
                userDisplayName = userDisplayName,
                onOpenCameraMode = {
                    navController.navigate(OfficeCamRoutes.CAMERA_DEVICE) {
                        launchSingleTop = true
                    }
                },
                onOpenViewerMode = { deviceId ->
                    navController.navigate(OfficeCamRoutes.viewerRoute(deviceId)) {
                        launchSingleTop = true
                    }
                },
                onSignedOut = onSignedOut,
            )
        }

        composable(OfficeCamRoutes.CAMERA_DEVICE) {
            val cameraVm: CameraDeviceViewModel = viewModel(
                key = "camera_$currentUserId",
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY])
                        val db = FirebaseFirestore.getInstance(app.getString(R.string.firestore_database_id))
                        CameraDeviceViewModel(
                            repository = OfficeCamRepository(db),
                            preferencesStore = PreferencesStore(app),
                            currentUserId = currentUserId,
                        )
                    }
                },
            )
            CameraDeviceScreen(
                viewModel = cameraVm,
                onNavigateBack = { navController.popBackStack() },
            )
        }

        composable(
            route = OfficeCamRoutes.REMOTE_VIEWER,
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { backStackEntry ->
            val deviceId = backStackEntry.arguments?.getString("deviceId").orEmpty()
            val viewerVm: RemoteViewerViewModel = viewModel(
                key = "viewer_${currentUserId}_$deviceId",
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY])
                        val db = FirebaseFirestore.getInstance(app.getString(R.string.firestore_database_id))
                        RemoteViewerViewModel(
                            appContext = app,
                            repository = OfficeCamRepository(db),
                            preferencesStore = PreferencesStore(app),
                            deviceId = deviceId,
                            currentUserId = currentUserId,
                        )
                    }
                },
            )
            RemoteViewerScreen(
                viewModel = viewerVm,
                onNavigateBack = { navController.popBackStack() },
            )
        }
    }
}
