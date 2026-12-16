package com.helios.mobile

import android.app.Application
import com.helios.mobile.data.di.AppContainer
import com.helios.mobile.data.di.DefaultAppContainer

/**
 * Application entry point holding the process-wide [AppContainer].
 */
class HeliosApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this)
    }
}
