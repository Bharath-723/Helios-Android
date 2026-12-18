package com.helios.mobile.data.system

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference

/**
 * Provides the currently active foreground [Activity], or `null` when HELIOS is not active
 * in the foreground. Prevents background activity-launch workarounds.
 */
fun interface ForegroundActivityProvider {
    fun currentForegroundActivity(): Activity?
}

/**
 * Tracks a [ComponentActivity] only while its lifecycle is at least [Lifecycle.State.STARTED]
 * and the window is neither finishing nor destroyed.
 */
class LifecycleForegroundActivityHost : ForegroundActivityProvider {

    @Volatile
    private var activeActivityRef: WeakReference<ComponentActivity>? = null

    fun attach(activity: ComponentActivity) {
        activeActivityRef = WeakReference(activity)
        activity.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    activeActivityRef = WeakReference(activity)
                }

                override fun onResume(owner: LifecycleOwner) {
                    activeActivityRef = WeakReference(activity)
                }

                override fun onStop(owner: LifecycleOwner) {
                    if (activeActivityRef?.get() === activity) {
                        activeActivityRef = null
                    }
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    if (activeActivityRef?.get() === activity) {
                        activeActivityRef = null
                    }
                }
            }
        )
    }

    override fun currentForegroundActivity(): Activity? {
        val candidate = activeActivityRef?.get() ?: return null
        if (candidate.isFinishing || candidate.isDestroyed) {
            return null
        }
        return if (candidate.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            candidate
        } else {
            null
        }
    }
}
