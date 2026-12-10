package dev.amautomix.diagnostics

import android.app.Application
import com.itos.coui.material3.CouiMaterial3Style
import com.itos.coui.theme.Coui

/** And-Mix Application entry point initializing COUI Material 3 defaults. */
class AutoMixApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { Coui.initialize(defaultStyle = CouiMaterial3Style()) }
    }
}
