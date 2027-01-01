package com.hopdrop.app.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hopdrop.app.Phase
import com.hopdrop.app.Session

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val state by Session.state.collectAsState()
            LaunchedEffect(state.phase) {
                val busy = state.phase == Phase.Hosting || state.phase == Phase.Receiving ||
                    state.phase == Phase.Connected
                if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            HopdropTheme { HopdropApp(state, onScreen) }
        }
    }

    /** Looking for phones only makes sense, and is only allowed to start a link, while the app is on screen. */
    private var onScreen by mutableStateOf(false)

    override fun onResume() {
        super.onResume()
        onScreen = true
    }

    override fun onStop() {
        onScreen = false
        super.onStop()
    }
}
