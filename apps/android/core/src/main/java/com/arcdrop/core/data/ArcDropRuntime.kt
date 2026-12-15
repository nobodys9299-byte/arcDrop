package com.arcdrop.core.data

import android.content.Context
import com.arcdrop.core.model.DeviceType

/**
 * Process-scoped holder so rotating the screen, backgrounding the app, or recreating
 * an Activity never stops the HTTP server or drops an active transfer.
 */
object ArcDropRuntime {
    @Volatile
    private var instance: ArcDropController? = null

    fun get(
        context: Context,
        deviceType: DeviceType,
        platformName: String,
        defaultName: String
    ): ArcDropController {
        return instance ?: synchronized(this) {
            instance ?: ArcDropController(
                context = context.applicationContext,
                deviceType = deviceType,
                platformName = platformName,
                defaultName = defaultName
            ).also {
                it.start()
                instance = it
            }
        }
    }

    fun peek(): ArcDropController? = instance
}
