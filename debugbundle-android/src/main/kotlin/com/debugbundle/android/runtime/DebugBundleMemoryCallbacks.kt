package com.debugbundle.android.runtime

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import com.debugbundle.android.DebugBundleBreadcrumbTypes
import com.debugbundle.android.DebugBundleClient

internal class DebugBundleMemoryCallbacks(
    private val client: DebugBundleClient,
) : ComponentCallbacks2 {
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val levelName = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "running_low"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "running_critical"
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "complete"
            else -> return
        }
        client.captureBreadcrumb(
            breadcrumbType = DebugBundleBreadcrumbTypes.MEMORY_WARNING,
            data = mapOf(
                "level" to levelName,
                "trim_level" to level,
            ),
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in Android API 34")
    override fun onLowMemory() {
        client.captureBreadcrumb(
            breadcrumbType = DebugBundleBreadcrumbTypes.MEMORY_WARNING,
            data = mapOf("level" to "low_memory"),
        )
    }
}

internal class DebugBundleMemoryCallbacksInstaller(
    application: Application,
    client: DebugBundleClient,
) : AutoCloseable {
    private val appRef = application
    private val callbacks = DebugBundleMemoryCallbacks(client)

    init {
        application.registerComponentCallbacks(callbacks)
    }

    override fun close() {
        appRef.unregisterComponentCallbacks(callbacks)
    }
}
