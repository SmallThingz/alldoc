package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.editing.MarkdownEditResultActivity
import app.smallthingz.alldoc.oacp.DocumentCapabilityActivity
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

@RunWith(AndroidJUnit4::class)
@Suppress("DEPRECATION")
class NativeGraphicsMemoryTest {
    private class RecordingApplication : Application() {
        val components = mutableListOf<ComponentCallbacks>()
        val lifecycle = mutableListOf<ActivityLifecycleCallbacks>()
        var failComponentRegistration = false
        override fun registerComponentCallbacks(callback: ComponentCallbacks) {
            if (failComponentRegistration) throw IllegalStateException("Registration failed")
            components.add(callback)
        }
        override fun unregisterComponentCallbacks(callback: ComponentCallbacks) { components.remove(callback) }
        override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) { lifecycle.add(callback) }
        override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) { lifecycle.remove(callback) }
        fun trim(level: Int) = components.toList().forEach { (it as ComponentCallbacks2).onTrimMemory(level) }
    }

    @Test fun registrationSeedsEachEntryTypeBeforeStartAndDeduplicatesOwners() = main {
        // Real production Activity types; onCreate wiring is separately bound by the source guard.
        for (entry in listOf(MainActivity(), MarkdownEditResultActivity(), DocumentCapabilityActivity())) {
            val application = RecordingApplication()
            var retired = 0
            val owner = NativeGraphicsMemory.install(application, entry) { retired++ }
            repeat(3) { assertSame(owner, NativeGraphicsMemory.install(application, entry) { fail("Duplicate owner") }) }
            assertEquals(listOf(owner), application.components)
            assertEquals(listOf(owner), application.lifecycle)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals("First onCreate is seeded before STARTED is dispatched", 0, retired)
            application.lifecycle.single().onActivityStarted(entry)
            application.lifecycle.single().onActivityResumed(entry)
            application.lifecycle.single().onActivityPaused(entry)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals("Paused UI can still be visible", 0, retired)
            application.lifecycle.single().onActivityStopped(entry)
            assertEquals("Stopping alone does not establish process-hidden", 0, retired)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(1, retired)
            application.lifecycle.single().onActivityDestroyed(entry)
        }
    }

    @Test fun anotherPausedWindowAndLateHiddenAfterForegroundReturnPreventRetirement() = main {
        val application = RecordingApplication()
        val first = Activity()
        val second = Activity()
        var retired = 0
        NativeGraphicsMemory.install(application, first) { retired++ }
        val events = application.lifecycle.single()
        events.onActivityStarted(first)
        events.onActivityCreated(second, null)
        events.onActivityStarted(second)
        events.onActivityPaused(second)
        events.onActivityStopped(first)
        application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals("Second paused/floating Activity still owns visible UI", 0, retired)
        events.onActivityStopped(second)
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) application.trim(level)
        application.components.single().onLowMemory()
        assertEquals("Pressure callbacks are not an all-windows-hidden signal", 0, retired)
        application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(1, retired)
        events.onActivityStarted(first)
        events.onActivityResumed(first)
        // Model a previously queued OS trim delivered after the return to foreground.
        application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(1, retired)
        events.onActivityStopped(first)
        assertEquals(1, retired)
        application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals("A new hidden period can retire again", 2, retired)
    }

    @Test fun failedRegistrationDoesNotLeaveCallbacksOrPoisonRetry() = main {
        val application = RecordingApplication().apply { failComponentRegistration = true }
        val entry = Activity()
        try {
            NativeGraphicsMemory.install(application, entry) { fail("Not registered") }
            fail("Expected registration failure")
        } catch (_: IllegalStateException) { }
        assertTrue(application.components.isEmpty())
        assertTrue(application.lifecycle.isEmpty())
        application.failComponentRegistration = false
        var retired = 0
        NativeGraphicsMemory.install(application, entry) { retired++ }
        assertEquals(1, application.lifecycle.size)
        application.lifecycle.single().onActivityDestroyed(entry) // Finish before STARTED.
        application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(1, retired)
    }

    @Test fun workerThreadCannotRegisterOrRetireAndNoDelayedWorkIsPosted() {
        lateinit var application: RecordingApplication
        lateinit var entry: Activity
        var retired = 0
        main {
            application = RecordingApplication(); entry = Activity()
            NativeGraphicsMemory.install(application, entry) { retired++ }
            application.lifecycle.single().onActivityStopped(entry)
        }
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try { application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
            catch (error: Throwable) { failure.set(error) }
        }
        worker.start(); worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(failure.get() is IllegalStateException)
        failure.set(null)
        val installer = Thread {
            try { NativeGraphicsMemory.install(application, entry) { fail("Worker registration") } }
            catch (error: Throwable) { failure.set(error) }
        }
        installer.start(); installer.join(5_000)
        assertFalse(installer.isAlive)
        assertTrue(failure.get() is IllegalStateException)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        main {
            assertEquals(0, retired)
            assertEquals(1, application.components.size)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(1, retired)
        }
    }

    @Test fun hiddenRetirementAndRecoveryKeepExactPixelsAndRetainedShaderAlive() {
        // This material test opens no Activity/window. Do not retire resources while another test owns visible UI.
        NoiseTexture.prepare() // Initial warm-up only. Recovery waits below must not start a generation.
        awaitTexture()
        lateinit var application: RecordingApplication
        lateinit var entry: Activity
        lateinit var drawables: List<NoiseDrawable>
        lateinit var expected: List<IntArray>
        lateinit var oldShader: Shader
        lateinit var shaderPixels: IntArray
        main {
            assertNoVisibleUi()
            application = RecordingApplication(); entry = Activity()
            NativeGraphicsMemory.install(application, entry) // Actual public2157 retirement, no spy.
            drawables = listOf(NoiseDrawable(0xff467384.toInt()),
                NoiseDrawable(0xff467384.toInt(), 17).apply { setNoiseIntensity(.25f) },
                NoiseDrawable(0xff467384.toInt()).apply { setNoiseIntensity(0f) },
                NoiseDrawable(0xff467384.toInt(), null))
            expected = drawables.map(::paint)
            oldShader = requireNotNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            shaderPixels = paintShader(oldShader)
            application.lifecycle.single().onActivityStopped(entry)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertArrayEquals("Old display-list resource remains usable", shaderPixels, paintShader(oldShader))
            drawables.forEach(::paint) // Real draws start a new generation through the shared recovery path.
        }
        awaitTexture()
        main {
            drawables.indices.forEach { assertArrayEquals(expected[it], paint(drawables[it])) }
            val recovered = requireNotNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            assertNotSame(oldShader, recovered)
            application.lifecycle.single().onActivityStarted(entry)
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertSame("Late hidden signal cannot drop the recovered foreground generation", recovered,
                NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            application.lifecycle.single().onActivityStopped(entry)
            assertNoVisibleUi()
            application.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            drawables.forEach(::paint)
        }
        awaitTexture()
        main { drawables.indices.forEach { assertArrayEquals(expected[it], paint(drawables[it])) } }
    }

    private fun assertNoVisibleUi() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        for (stage in listOf(Stage.PRE_ON_CREATE, Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED))
            assertTrue("Material recovery requires no active Activity: $stage", monitor.getActivitiesInStage(stage).isEmpty())
        if (Build.VERSION.SDK_INT >= 29) assertTrue("Material recovery requires no visible window",
            android.view.inspector.WindowInspector.getGlobalWindowViews().none {
                it.isAttachedToWindow && it.windowVisibility == View.VISIBLE && it.visibility == View.VISIBLE
            })
    }

    private fun paint(drawable: NoiseDrawable): IntArray {
        val old = Rect(drawable.bounds)
        return pixels { canvas ->
            try { drawable.setBounds(0, 0, 64, 64); drawable.draw(canvas) }
            finally { drawable.bounds = old }
        }
    }
    private fun paintShader(shader: Shader): IntArray = pixels {
        it.drawRect(0f, 0f, 64f, 64f, Paint().apply { this.shader = shader })
    }
    private fun pixels(draw: (Canvas) -> Unit): IntArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try { draw(Canvas(bitmap)); return IntArray(64 * 64).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) } }
        finally { bitmap.recycle() }
    }
    private fun awaitTexture() {
        // Observe readiness only: recovery must be started by the real drawable draw, not this helper.
        val end = SystemClock.uptimeMillis() + 5_000
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null && SystemClock.uptimeMillis() < end)
            SystemClock.sleep(10)
        assertNotNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
    }
    private fun main(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
}
