package com.baraabar.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baraabar.app.debug.DebugSyncScreen
import com.baraabar.app.debug.DebugSyncViewModel
import com.baraabar.app.ui.BaraabarTheme

/**
 * Phase 3 shows only the developer sync screen. It keeps the screen on, because
 * without the foreground service (Phase 5) Android may pause sync in the background.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val container = (application as BaraabarApplication).container
        setContent {
            BaraabarTheme {
                DebugSyncScreen(viewModel(factory = DebugSyncViewModel.factory(application, container)))
            }
        }
    }
}
