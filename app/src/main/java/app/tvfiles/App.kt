package app.tvfiles

import android.app.Application
import app.tvfiles.data.Bookmarks
import app.tvfiles.data.Connections
import app.tvfiles.data.Prefs

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Prefs.init(this)
        Connections.init(this)
        Bookmarks.init(this)
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
