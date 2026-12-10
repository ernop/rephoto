package local.rephoto

import android.app.Application

class RephotoApp : Application() {
    lateinit var model: Model
        private set

    override fun onCreate() {
        super.onCreate()
        Journal.start(this)
        model = Model(this)
    }
}
