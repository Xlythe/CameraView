package com.xlythe.camera.compose

import android.content.Context
import androidx.startup.Initializer

/**
 * Keeps the app's context as the app starts, through androidx.startup, for what the shared API
 * makes without one: the portrait detectors, whose models are in the app's assets. A session's
 * provider keeps it too, for an app that turns androidx.startup's provider off.
 */
internal class AppContext : Initializer<Unit> {
    override fun create(context: Context) {
        remember(context)
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()

    companion object {
        /** The app's context, once known. */
        @Volatile
        var application: Context? = null
            private set

        /** Keeps [context]'s application context. */
        fun remember(context: Context) {
            application = context.applicationContext
        }
    }
}
