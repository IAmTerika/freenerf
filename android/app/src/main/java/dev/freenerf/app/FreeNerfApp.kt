package dev.freenerf.app

import android.app.Application
import dev.freenerf.app.update.UpdateManager

class FreeNerfApp : Application() {
    lateinit var container: AppContainer
        private set
    lateinit var updateManager: UpdateManager
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        updateManager = UpdateManager(this)
    }
}
