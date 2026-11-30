package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import smallthingz.ui.graphics.NoiseTexture

/** AllDoc's process-hidden forwarding; the shared UI owns every graphics resource and recovery. */
internal class NativeGraphicsMemory private constructor(private val retire: () -> Unit) :
    ComponentCallbacks2, Application.ActivityLifecycleCallbacks {
    private val active = mutableListOf<WeakReference<Activity>>()
    private var retiredWhileHidden = false

    private fun remember(activity: Activity) {
        requireMainThread()
        active.removeAll { it.get() == null }
        if (active.none { it.get() === activity }) active.add(WeakReference(activity))
        retiredWhileHidden = false
    }

    private fun forget(activity: Activity) {
        requireMainThread()
        active.removeAll { it.get() == null || it.get() === activity }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        requireMainThread()
        // UI_HIDDEN is the OS process-wide signal, not an individual Activity pause/stop.
        // Trim delivery is queued; reject an old signal if any Activity has returned meanwhile.
        active.removeAll { it.get() == null }
        if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || active.isNotEmpty() || retiredWhileHidden) return
        retire()
        retiredWhileHidden = true
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = remember(activity)
    override fun onActivityStarted(activity: Activity) = remember(activity)
    override fun onActivityResumed(activity: Activity) = remember(activity)
    override fun onActivityPaused(activity: Activity) = Unit // A paused/floating Activity can remain visible.
    override fun onActivityStopped(activity: Activity) = forget(activity)
    override fun onActivityDestroyed(activity: Activity) = forget(activity)
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onConfigurationChanged(configuration: Configuration) = Unit
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() = Unit // Memory pressure alone does not establish all windows hidden.

    companion object {
        private val owners = WeakHashMap<Application, NativeGraphicsMemory>()

        /** Called immediately after super.onCreate in every production UI entry point. */
        fun install(application: Application, entering: Activity,
            retire: () -> Unit = { NoiseTexture.releaseUiResources() }): NativeGraphicsMemory {
            requireMainThread()
            owners[application]?.let { it.remember(entering); return it }
            val owner = NativeGraphicsMemory(retire)
            // Seed before registration: the first Activity's CREATED callback may already have run.
            owner.remember(entering)
            try {
                application.registerActivityLifecycleCallbacks(owner)
                application.registerComponentCallbacks(owner)
            } catch (failure: RuntimeException) {
                application.unregisterComponentCallbacks(owner)
                application.unregisterActivityLifecycleCallbacks(owner)
                throw failure
            }
            owners[application] = owner
            return owner
        }

        private fun requireMainThread() {
            check(Looper.myLooper() === Looper.getMainLooper()) { "Graphics lifecycle requires the UI thread" }
        }
    }
}
