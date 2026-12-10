package dev.amautomix.diagnostics

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class SettingsActivity : ComponentActivity() {
    private lateinit var controller: AutoMixUiController

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        controller = AutoMixUiController(applicationContext)
        controller.start()
        setContent {
            AutoMixCouiRoot(
                controller = controller,
                onExit = { finish() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        controller.reloadSavedSnapshot()
        controller.requestRuntimeStatus()
    }

    override fun onDestroy() {
        controller.stop()
        super.onDestroy()
    }
}
