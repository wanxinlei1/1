package com.aichat.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.aichat.app.service.FloatingChatService
import com.aichat.app.ui.NexusChatNavigation
import com.aichat.app.ui.theme.NexusChatTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val screenshotPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, FloatingChatService::class.java).apply {
                    action = FloatingChatService.ACTION_SCREENSHOT_PERMISSION_RESULT
                    putExtra(FloatingChatService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(FloatingChatService.EXTRA_RESULT_DATA, data)
                }
            )
            moveTaskToBack(true)
        } else {
            startService(
                Intent(this, FloatingChatService::class.java).apply {
                    action = FloatingChatService.ACTION_SCREENSHOT_PERMISSION_DENIED
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        setContent {
            NexusChatTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    NexusChatNavigation()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != FloatingChatService.ACTION_REQUEST_SCREENSHOT_PERMISSION) return
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenshotPermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }
}
