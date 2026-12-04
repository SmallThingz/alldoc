package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.InputDevice
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class OwnedSettledReaderWindow<T : Any>(val frame: T, val bitmap: Bitmap)

// Readiness may lapse before the committing pre-draw. The strict helper still requires
// its committed candidate to equal both PixelCopy boundary samples; it never retries them.
internal fun <T : Any> copyOwnedSettledReaderWindow(
    scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long = SystemClock.uptimeMillis() + 3_000,
    stamp: (ReaderTestActivity) -> T?,
): OwnedSettledReaderWindow<T> {
    lateinit var accepted: T
    val bitmap = copyOwnedCommittedReaderWindow(scenario, root, phase, bounds, deadline) { activity ->
        stamp(activity)?.also { accepted = it }
    }
    // On successful return the final sample equals the committed candidate.
    return OwnedSettledReaderWindow(accepted, bitmap)
}

