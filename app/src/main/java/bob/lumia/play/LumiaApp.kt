package bob.lumia.play

import android.app.Application
import android.content.res.Configuration
import bob.lumia.play.library.MediaRepo

/** Application is a ComponentCallbacks2: forward memory-pressure callbacks to the thumbnail cache. */
class LumiaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
        Stores.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MediaRepo.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        MediaRepo.evictThumbnails()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}
