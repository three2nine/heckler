package dev.stefan.heckler

import android.app.Application
import dev.stefan.heckler.engine.Engine

class HecklerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Engine.onTrimMemory(level)
    }
}
