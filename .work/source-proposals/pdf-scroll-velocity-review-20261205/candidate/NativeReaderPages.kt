package app.smallthingz.alldoc.ui

import android.content.Context
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextDirectionHeuristics
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.OverScroller
import android.widget.FrameLayout
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import app.smallthingz.alldoc.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocHomeGroupGrain
import smallthingz.ui.alldoc.AllDocPageStatusTextPainter
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter
import smallthingz.ui.alldoc.AllDocFlingCarry
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Status ink is chosen against resolved page paper, independently of the app chrome theme. */
internal fun nativePagePlaceholderInk(paper: Int): Int =
    if (DocumentColors.contrast(Color.BLACK, paper) >= DocumentColors.contrast(Color.WHITE, paper)) Color.BLACK else Color.WHITE

/** Keep the wrapping status inside the visible page, retaining some inset even on narrow panes. */
internal fun nativePagePlaceholderWidth(visibleWidth: Int, density: Float): Int {
    val width = visibleWidth.coerceAtLeast(1)
    val inset = min((16f * density).roundToInt().coerceAtLeast(0), width / 4)
    return width - inset * 2
}

/** Reserve only Retry's intersection with this visible vertical interval, including translated bounds. */
internal fun nativePagePlaceholderTop(visibleTop: Int, visibleBottom: Int,
    retryTop: Float?, retryBottom: Float?, gap: Int): Int {
    if (visibleBottom <= visibleTop) return visibleTop
    if (retryTop == null || retryBottom == null || !retryTop.isFinite() || !retryBottom.isFinite() ||
        retryBottom <= retryTop || retryBottom <= visibleTop || retryTop >= visibleBottom) return visibleTop
    return ceil(retryBottom.toDouble() + gap.coerceAtLeast(0)).toInt().coerceIn(visibleTop, visibleBottom)
}

/** No partially clipped line is admitted when the remaining physical pane is shorter than one line. */
internal fun nativePagePlaceholderLineLimit(height: Int, lineHeight: Int): Int =
    if (height <= 0 || lineHeight <= 0) 0 else height / lineHeight

/** Page-local control position inside the inset viewport; discard margin before clipping a control. */
internal fun nativePageRetryPosition(pageStart: Int, pageSize: Int, viewportStart: Int, viewportEnd: Int,
    controlSize: Int, margin: Float, alignEnd: Boolean): Float {
    val extent = pageSize.coerceAtLeast(0)
    val start = (viewportStart - pageStart).coerceIn(0, extent).toFloat()
    val end = (viewportEnd - pageStart).coerceIn(start.toInt(), extent).toFloat()
    val size = controlSize.coerceAtLeast(0)
    val inset = min(margin.coerceAtLeast(0f), ((end - start - size) / 2f).coerceAtLeast(0f))
    // If the intersection is smaller than the control, retain maximal visible coverage without
    // moving it outside its page. Existing page clipping and hit testing remain authoritative.
    val position = if (alignEnd) end - size - inset else start + inset
    return position.coerceIn(0f, (extent - size).coerceAtLeast(0).toFloat())
}

/** Native, virtualized page surface. The host keeps one instance for a document owner. */
internal const val NATIVE_READER_COPY_TEST_MARKER = "app.smallthingz.alldoc.test.selectionCopyWrite"

internal class NativeReaderPages(context: Context, private val callbacks: NativeReaderPagesCallbacks) : RecyclerView(context) {
    private var state: NativeReaderPagesState? = null
    private data class ColdDetachedBinding(
        val snapshot: NativeReaderPagesState,
        val palette: NativeReaderPalette,
        val appearance: app.smallthingz.alldoc.theme.ThemeSettings,
    )
    private var coldDetachedBinding: ColdDetachedBinding? = null
    // One-way: a view with real attachment/input history never uses the cold shortcut.
    private var coldReuseRetired = false
    private var coldBindTail: Runnable? = null
    private var coldBindTailGeneration = 0L

    private fun coldDetached(next: NativeReaderPagesState): Boolean =
        !disposed && !coldReuseRetired && !next.active && !next.retainInactiveRegions &&
            parent == null && !isAttachedToWindow && width == 0 && height == 0 && childCount == 0

    /** Route-only reuse after the first complete inactive bind. A dormant zero-size placement
     * stays pending; attachment/re-entry always uses the original full bind. */
    internal fun bindFromRoute(next: NativeReaderPagesState, palette: NativeReaderPalette,
        appearance: app.smallthingz.alldoc.theme.ThemeSettings, allowDetachedReuse: Boolean) {
        val prior = coldDetachedBinding
        if (allowDetachedReuse && coldDetached(next) && prior != null && state === prior.snapshot &&
            prior.snapshot == next && prior.palette == palette && prior.appearance == appearance &&
            prior.snapshot.images === next.images && prior.snapshot.details === next.details &&
            prior.snapshot.text === next.text &&
            prior.snapshot.slideGeometryRevisions === next.slideGeometryRevisions) {
            // This is a synchronous demand wake, not optional cleanup: in sheet mode it can
            // enter startSheetRender even when the visible-regions value is already empty.
            callbacks.visibleRegions(next.identity, emptyMap())
            return
        }
        bind(next, ownedColdTail = allowDetachedReuse && coldDetached(next))
        coldDetachedBinding = if (allowDetachedReuse && coldDetached(next) && state === next)
            ColdDetachedBinding(next, palette, appearance) else null
    }

    private fun replaceColdBindTail() {
        coldDetachedBinding = null
        coldBindTailGeneration++
        coldBindTail?.let { removeCallbacks(it) }
        coldBindTail = null
    }

    private fun postBindTail(next: NativeReaderPagesState, ownedColdTail: Boolean) {
        if (!ownedColdTail || !coldDetached(next) || state !== next) {
            // Ordinary attached/previously active bindings retain their existing callback.
            post {
                if (!disposed && state?.identity == next.identity) {
                    publishVisible()
                    updateSelectionActions()
                }
            }
            return
        }
        val generation = coldBindTailGeneration
        val tail = Runnable {
            if (generation == coldBindTailGeneration && !disposed && state?.identity == next.identity) {
                coldBindTail = null
                coldDetachedBinding = null
                publishVisible()
                if (generation == coldBindTailGeneration && !disposed && state?.identity == next.identity)
                    updateSelectionActions()
            }
        }
        coldBindTail = tail
        post(tail)
    }
    private var diagnosticPublicationEpoch = 0L
    private var pose = ViewportState()
    private var requestedFitTop = 0
    private var requestedFitBottom = 0
    internal var presentationFitTop = 0
        private set
    internal var presentationFitBottom = 0
        private set
    private var routeMeasuresFit = false

    /** The parent supplies F before measuring D. Keep the placed frame intact until layout. */
    internal fun setPresentationFitInsets(top: Int, bottom: Int) {
        routeMeasuresFit = true
        if (requestedFitTop == top && requestedFitBottom == bottom) return
        requestedFitTop = top
        requestedFitBottom = bottom
        requestLayout()
    }

    private fun fitHeight(displayHeight: Int) =
        (displayHeight - presentationFitTop - presentationFitBottom).coerceAtLeast(1)

    private fun cameraCenterY() = if (state?.horizontal == true)
        presentationFitTop + fitHeight(height) / 2f else height / 2f
    private var pageOutlineColor = Color.TRANSPARENT
    private val normalPageSurfaceStyle = NativeSurfaceStyle(
        fillColor = Color.TRANSPARENT, cornerRadiusDp = 0f, outlineColor = null,
        elevationDp = 2f, noise = false, rippleColor = null, cornerRadii = null,
    )
    private val presentationPageSurfaceStyle = normalPageSurfaceStyle.copy(elevationDp = 0f)
    private var revision = Long.MIN_VALUE
    private data class PlacementGeometry(val width: Int, val height: Int, val padding: ReaderSelectionToolbarInsets,
        val count: Int, val horizontal: Boolean, val direction: Int, val reversed: Boolean,
        val aspect: Float?, val pose: ViewportState, val extent: Float, val offset: Int)
    private var pendingPlacementCommit: PlacementGeometry? = null
    private var pendingPlacement: NativeReaderPagesState? = null
        set(value) {
            field = value
            pendingPlacementCommit = null
        }
    private var jumpPage: Int? = null
    private var restoredFocus: Int? = null
    private var settledJumpPosition: Pair<Int, Float>? = null
    private var preservePlacedAnchor = false
    private var disposed = false
    private var keyboardRevealOwner: Long? = null
    private var selectionFocusReturnOwner: Long? = null
    private val revealKeyboardControls = Runnable {
        val owner = keyboardRevealOwner ?: return@Runnable
        keyboardRevealOwner = null
        if (ownsKeyboardFocus(owner)) callbacks.revealControls(owner)
    }
    private val touchModeListener = ViewTreeObserver.OnTouchModeChangeListener { touchMode ->
        if (touchMode) cancelKeyboardReveal() else {
            retireWordReveal()
            scheduleKeyboardReveal()
        }
    }
    private var gesture = false
    private var zoomNotificationEpoch = 0L

    private fun notifyZoomAnimation(owner: Long, active: Boolean): Long {
        val epoch = ++zoomNotificationEpoch
        callbacks.zoomAnimation(owner, active)
        return epoch
    }
    private var lastX = 0f
    private var lastY = 0f
    private var accumulatedX = 0f
    private var accumulatedY = 0f
    private var uninterruptedFitDrag = false
    private val viewConfiguration = ViewConfiguration.get(context)
    private val touchSlop = viewConfiguration.scaledTouchSlop.toFloat()
    private var fractionalScroll = 0f
    private class PageZoom(val owner: Long, val pivot: PointF, val animator: ValueAnimator)
    private var activeZoom: PageZoom? = null
    private val zoomAnimator get() = activeZoom?.animator
    private var pinchPageFrame: ((NativeReaderPagesState, Int) -> Boolean)? = null
    private var gestureAxisPage = RecyclerView.NO_POSITION
    private var gestureAxisOrigin = 0.0
    private var navigationPage = RecyclerView.NO_POSITION
    private var navigationMoved = false
    private class PresentationStep(val identity: Long, val revision: Long, val page: Int) {
        var targetFound = false
    }
    private var presentationStep: PresentationStep? = null
    private var stoppingPresentationStep = false
    private var pendingModeSettlement: Long? = null
    private var pendingSourceAnchor: SourceAnchor? = null
    private var overviewReturn: NativeReaderPageCheckpoint? = null
    private var pendingOverviewReturn: NativeReaderPageCheckpoint? = null
    private var sourceCheckpoint: NativeReaderPageCheckpoint? = null
    private var checkpointPlacementPending = false
    private var tapRevealed = false
    private data class PresentationTap(val owner: Long, val revision: Long, val window: android.os.IBinder,
        val device: Int, val page: PageView, val index: Int, val left: Int, val top: Int,
        val windowX: Int, val windowY: Int, val geometry: NativePageGeometry)
    private val tapWindowLocation = IntArray(2)
    private var presentationTapDown: PresentationTap? = null
    private var pendingPresentationTap: PresentationTap? = null
    private var acceptedBandTapAnchor: PointF? = null
    private var presentationBandsExposed = false
    private var paintBehindPresentationDock = false
    private var presentationWindowOcclusion: Insets? = null
    private val hasPresentationBands get() = state?.horizontal == true && routeMeasuresFit &&
        (presentationFitTop > 0 || presentationFitBottom > 0)
    private val clippedPresentation get() = hasPresentationBands && !presentationBandsExposed
    private val displayTop get() = if (clippedPresentation) presentationFitTop else 0
    private val displayBottom get() = height - if (clippedPresentation) presentationFitBottom else 0

    private fun inPresentationBand(y: Float) = hasPresentationBands && isLaidOut &&
        (y < presentationFitTop || y >= height - presentationFitBottom)

    internal fun setPresentationBandsExposed(exposed: Boolean, behindDock: Boolean = false, dockLayoutChanged: Boolean = false) {
        if (presentationBandsExposed == exposed && paintBehindPresentationDock == behindDock) {
            if (dockLayoutChanged) refreshPresentationLowerExposure()
            return
        }
        presentationBandsExposed = exposed
        paintBehindPresentationDock = behindDock
        val value = state ?: return
        if (!value.horizontal || disposed) return
        if (exposed) cancelPendingPresentationBandTap()
        invalidate()
        refreshPresentationProjections(value)
        removeCallbacks(requestDetails)
        if (value.active) post(requestDetails)
    }

    internal fun updatePresentationWindowInsets(insets: WindowInsetsCompat) {
        val occlusion = presentationOcclusion(insets)
        if (presentationWindowOcclusion == occlusion) return
        presentationWindowOcclusion = occlusion
        refreshPresentationLowerExposure()
    }

    private fun refreshPresentationLowerExposure() {
        val value = state ?: return
        if (disposed || !clippedPresentation || !paintBehindPresentationDock) return
        // The new inset or dock layout can occlude the entire band. Revoke any earlier
        // excerpt and handle bounds even when there is no region to project now.
        refreshPresentationProjections(value)
    }

    private fun refreshPresentationProjections(value: NativeReaderPagesState) {
        cancelAccessibilityProjection()
        for (i in 0 until childCount) {
            val page = getChildAt(i) as? PageView ?: continue
            page.refreshAccessibleExcerpt(value)
            page.refreshSelectionAccessibilityBounds()
            page.positionRetry()
            page.invalidate()
        }
        updateSelectionActions()
        val first = pageLayout.findFirstVisibleItemPosition()
        val last = pageLayout.findLastVisibleItemPosition()
        if (first >= 0 && last >= first) projectAccessibleText(value, first..last)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!clippedPresentation) {
            super.dispatchDraw(canvas)
            return
        }
        val save = canvas.save()
        try {
            canvas.clipRect(0, displayTop, width, paintedBottom)
            super.dispatchDraw(canvas)
        } finally { canvas.restoreToCount(save) }
    }

    private val paintedBottom get() = if (paintBehindPresentationDock) height else displayBottom

    private data class PresentationLowerExposure(val band: RectF, val dock: RectF) {
        fun accepts(x: Float, y: Float) = band.contains(x, y) && !dock.contains(x, y)

        fun regions(): List<RectF> {
            val covered = RectF(dock)
            if (!covered.intersect(band)) return listOf(band)
            return listOf(
                RectF(band.left, band.top, band.right, covered.top),
                RectF(band.left, covered.top, covered.left, covered.bottom),
                RectF(covered.right, covered.top, band.right, covered.bottom),
                RectF(band.left, covered.bottom, band.right, band.bottom),
            ).filterNot { it.isEmpty }
        }
    }

    private fun presentationOcclusion(insets: WindowInsetsCompat) = Insets.max(
        insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()),
        insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout()),
    )

    /** Keep the fit and the hidden-chrome tap owner separate from the free area around a shown dock. */
    private fun presentationLowerExposure(): PresentationLowerExposure? {
        if (!clippedPresentation || !paintBehindPresentationDock) return null
        val occlusion = presentationWindowOcclusion
            ?: ViewCompat.getRootWindowInsets(this)?.let(::presentationOcclusion) ?: return null
        val visible = Rect()
        val origin = Point()
        val dock = Rect()
        if (!getGlobalVisibleRect(visible, origin) || !callbacks.visibleDockBounds(dock)) return null
        val left = maxOf(visible.left - origin.x, occlusion.left - origin.x)
        val top = maxOf(displayBottom, visible.top - origin.y, occlusion.top - origin.y)
        val right = minOf(visible.right - origin.x, rootView.width - origin.x - occlusion.right)
        val bottom = minOf(height, visible.bottom - origin.y, rootView.height - origin.y - occlusion.bottom)
        if (left >= right || top >= bottom) return null
        val band = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        dock.offset(-origin.x, -origin.y)
        return PresentationLowerExposure(band, RectF(dock))
    }

    private fun inFreePresentationBottom(x: Float, y: Float): Boolean =
        y >= displayBottom && presentationLowerExposure()?.accepts(x, y) == true

    private fun lowerPresentationPoint(page: Int, source: PointF): PointF? {
        if (!clippedPresentation || !paintBehindPresentationDock) return null
        val row = (pageLayout.findViewByPosition(page) as? PageView)?.takeIf { it.index == page } ?: return null
        val geometry = row.geometry() ?: return null
        return geometry.itemAt(source.x, source.y * geometry.fullHeight)
            .apply { offset(row.left.toFloat(), row.top.toFloat()) }
            .takeIf { it.y >= displayBottom }
    }

    private val requestDetails = Runnable { publishRegions() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var selection: NativePageSelectionController? = null
    private val fontTouchOwner = Any()
    private data class FontTouch(val identity: Long, val downTime: Long, val deviceId: Int)
    private var fontTouch: FontTouch? = null
    private class RetryTouch(val identity: Long, val page: PageView, val index: Int, val down: MotionEvent,
        val bounds: RectF) { var cancelled = false }
    private var retryTouch: RetryTouch? = null
    private var retryHandoff: RetryTouch? = null
    private var retryStarting: RetryTouch? = null
    private var retryPageTouch: FontTouch? = null
    private var retiredRetryTouch: FontTouch? = null
    private var selectionActions: NativePageSelectionActions? = null
    private var selectionPage: Int? = null
    private var lastSelectionTarget: PagePoint? = null
    private var selectionPointerRetired = false
    private val selectionGrabOffset = PointF()
    private var selectionNotice: String? = null
    private var appPalette = NativeReaderTheme.palette(context, AppTheme.SYSTEM)
    private var pageControlPalette = NativeControlStyle(appPalette).palette
    private val selectionNoticeText = NativeText(context, pageControlPalette, NativeTextStyle(sizeSp = 14f)).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.readerDp(16), context.readerDp(12), context.readerDp(16), context.readerDp(12))
        minimumHeight = context.readerDp(48)
        maxLines = 3
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    /** Mounted by the document host above this RecyclerView, with its own app-colored foreground. */
    internal val selectionNoticeView = NativeSurface(context, selectionNoticeStyle(),
        onPaintedSurfaceChanged = { surface ->
            AllDocAppearance.bindSurfaceLabel(selectionNoticeText, surface as NativeSurface, pageControlPalette)
        }).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(selectionNoticeText, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        AllDocAppearance.bindSurface(this, pageControlPalette, selectionNoticeStyle())
        visibility = View.GONE
    }

    private fun selectionNoticeStyle() = NativeSurfaceStyle(pageControlPalette.raised,
        cornerRadiusDp = 12f, outlineColor = pageControlPalette.outline, elevationDp = 4f)

    /** App foregrounds rebind independently of raster/document paper and retained page identity. */
    fun applyPalette(value: NativeReaderPalette) {
        if (disposed || appPalette == value) return
        appPalette = value
        pageControlPalette = NativeControlStyle(value).palette
        selectionNoticeText.applyPalette(pageControlPalette)
        AllDocAppearance.bindSurface(selectionNoticeView, pageControlPalette, selectionNoticeStyle())
        // A changed ink target can leave the surface paint unchanged, so bind once explicitly too.
        AllDocAppearance.bindSurfaceLabel(selectionNoticeText, selectionNoticeView, pageControlPalette)
        for (i in 0 until childCount) (getChildAt(i) as? PageView)?.applyControlPalette()
        updateSelectionActions()
    }
    private var accessibilityJob: Job? = null
    private var accessibilityProjection: Any? = null
    private val projectAfterLayout = Runnable {
        val value = state ?: return@Runnable
        if (pendingPlacement != null || checkpointPlacementPending) return@Runnable
        val first = pageLayout.findFirstVisibleItemPosition()
        val last = pageLayout.findLastVisibleItemPosition()
        if (first >= 0 && last >= first) projectAccessibleText(value, first..last)
    }
    private data class AccessiblePageExcerptKey(val identity: Long, val textGeneration: Long,
        val index: Int, val slideRevision: Long, val geometry: NativePageGeometry, val regions: List<RectF>)
    // One bounded spoken description per attached row, never a selection-text cache.
    private class AccessiblePageExcerpt(val key: AccessiblePageExcerptKey) {
        var projected = false // A processed source with no excerpt is also a completed projection.
        var description: String? = null
        var source: WeakReference<PageText>? = null
    }
    private data class AccessiblePageProjection(val view: PageView, val excerpt: AccessiblePageExcerpt,
        val text: PageText)
    private class SearchPlacement(val identity: Long, val positionRevision: Long,
        val match: ReaderPageSearchHighlight) {
        var queued = false
    }
    private var handledSearch: ReaderPageSearchHighlight? = null
    private var pendingSearchPlacement: SearchPlacement? = null
    private val requestSearchPlacement = Runnable {
        pendingSearchPlacement?.let { request ->
            request.queued = false
            placeSearch(request)
        }
    }
    private var velocity: VelocityTracker? = null
    private var velocityPointerId = MotionEvent.INVALID_POINTER_ID
    private var velocitySamples = 0
    private val scroller = OverScroller(context)
    private var coasting = false
    private var recordedMotionNeedsDiagnosticDraw = false
    private val accessibilityManager = context.getSystemService(AccessibilityManager::class.java)
    private var coastX = 0
    private var coastY = 0
    private data class CoastAxes(
        val owner: Long, val revision: Long, val horizontal: Boolean,
        val zoom: Float, val rotation: Int, val device: Int, val cross: OverScroller?,
    ) { var carryEligible = true }
    private var coastAxes: CoastAxes? = null
    private var coastRetirement = 0L
    private data class InterruptedFling(
        val owner: Long, val revision: Long, val horizontal: Boolean,
        val zoom: Float, val rotation: Int, val device: Int,
        val x: AllDocFlingCarry?, val y: AllDocFlingCarry?,
    )
    private var interruptedFling: InterruptedFling? = null

    private fun hasAxisRunway(value: NativeReaderPagesState, horizontal: Boolean, velocity: Float): Boolean {
        if (!velocity.isFinite() || velocity == 0f) return false
        val direction = if (velocity > 0f) 1 else -1
        if (horizontal == value.horizontal && !(horizontal && pose.zoom > 1f))
            return if (horizontal) canScrollHorizontally(-direction) else canScrollVertically(-direction)
        val row = gesturePageChild(if (value.horizontal) width / 2f else cameraCenterY()) ?: return false
        val index = getChildAdapterPosition(row)
        if (index == RecyclerView.NO_POSITION) return false
        if (horizontal == value.horizontal) {
            // A zoomed presentation pans inside its current page, not into the next slot.
            return if (direction > 0) row.left < 0 else row.right > width
        }
        // Use exactly the cross-axis clamp applied by transform; do not move the view to probe it.
        val axis = if (value.horizontal) fitHeight(height).toFloat() else width.toFloat()
        val ratio = value.aspects[index]?.takeIf { it.isFinite() && it > 0f } ?: 1.4142135f
        val rotated = if (pose.rotation % 2 == 0) ratio else 1f / ratio
        val baseCross = if (value.horizontal)
            min((axis - 32f * resources.displayMetrics.density).coerceAtLeast(1f), width * rotated) else axis
        return nativePagePan(pose, axis, axis / 2f, direction.toFloat(), pose.zoom,
            value.horizontal, baseCross) != pose
    }

    private fun captureInterruptedFling(value: NativeReaderPagesState, event: MotionEvent): InterruptedFling? {
        val axes = coastAxes ?: return null
        if (!coasting || !axes.carryEligible || event.pointerCount != 1 || selection?.selection != null ||
            axes.owner != value.identity || axes.revision != value.positionRevision ||
            axes.horizontal != value.horizontal || axes.zoom != pose.zoom || axes.rotation != pose.rotation ||
            axes.device != event.deviceId) return null
        fun carry(horizontal: Boolean): AllDocFlingCarry? {
            val axis = if (horizontal == axes.horizontal) scroller else axes.cross ?: return null
            if (axis.isFinished) return null
            val remaining = if (horizontal) axis.finalX - axis.currX else axis.finalY - axis.currY
            if (remaining == 0) return null
            // Each actual trajectory has exactly one nonzero axis, so currVelocity is that axis's speed.
            val velocity = (if (remaining > 0) 1 else -1) * axis.currVelocity
            return if (hasAxisRunway(value, horizontal, velocity)) AllDocFlingCarry(event.downTime, velocity) else null
        }
        val x = carry(true)
        val y = carry(false)
        if (x == null && y == null) return null
        return InterruptedFling(value.identity, value.positionRevision, value.horizontal,
            pose.zoom, pose.rotation, event.deviceId, x, y)
    }

    private val coast = object : Runnable {
        override fun run() {
            if (!coasting) return
            val value = state
            if (disposed || value == null || !value.active || !callbacks.allowed(value.identity)) { stopCoast(); return }
            if ((value.horizontal || pose.zoom != 1f || pendingSourceAnchor != null) && hasPendingAdapterUpdates()) {
                val focus = if (value.horizontal) width / 2f else cameraCenterY()
                val row = gesturePageChild(focus)
                if (row == null || getChildAdapterPosition(row) == RecyclerView.NO_POSITION) {
                    // Keep the last applied position and defer even the final scroller step.
                    postOnAnimation(this)
                    return
                }
            }
            val cross = coastAxes?.cross
            val readingAdvanced = scroller.computeScrollOffset()
            val crossAdvanced = cross?.computeScrollOffset() == true
            if (!readingAdvanced && !crossAdvanced) { stopCoast(); finishMotion(); return }
            val x = scroller.currX + (cross?.currX ?: 0)
            val y = scroller.currY + (cross?.currY ?: 0)
            val dx = x - coastX
            val dy = y - coastY
            coastX = x; coastY = y
            if (dy != 0 && fitVerticalLayoutPending(value)) {
                scrollBy(0, -dy)
            } else if (dx != 0 || dy != 0) {
                transform(width / 2f, cameraCenterY(), dx.toFloat(), dy.toFloat(), 1f)
            }
            if (!coasting) return
            if ((scroller.isFinished && cross?.isFinished != false) || reachedFitVerticalCoastEdge(dy)) {
                stopCoast()
                finishMotion()
            } else postOnAnimation(this)
        }
    }

    // Fit-vertical movement only translates rows. scrollBy consumes a pending
    // geometry update even when a bound child's adapter position is invalid.
    private fun fitVerticalLayoutPending(value: NativeReaderPagesState): Boolean =
        !value.horizontal && pose.zoom == 1f && hasPendingAdapterUpdates() &&
            pendingPlacement == null && pendingSourceAnchor == null && pendingSearchPlacement == null &&
            sourceCheckpoint == null

    private fun reachedFitVerticalCoastEdge(deltaY: Int): Boolean {
        val value = state ?: return false
        if (deltaY == 0 || value.horizontal || pose.zoom != 1f || value.count == 0 ||
            height <= paddingTop + paddingBottom || isLayoutRequested || hasPendingAdapterUpdates()) return false
        // The scroller has synthetic coordinate bounds. Only laid-out terminal rows prove
        // that the reading direction has no more runway.
        return if (deltaY > 0) pageLayout.findViewByPosition(0)?.let { it.top >= paddingTop } == true
        else pageLayout.findViewByPosition(value.count - 1)?.let { it.bottom <= height - paddingBottom } == true
    }

    private fun stopCoast() {
        coastRetirement++
        coastAxes?.cross?.abortAnimation()
        coastAxes = null
        interruptedFling = null
        removeCallbacks(coast)
        scroller.abortAnimation()
        val wasCoasting = coasting
        coasting = false
        refreshSettledDrawDiagnostic()
        if (wasCoasting) state?.let { notifyZoomAnimation(it.identity, false) }
    }

    private fun refreshSettledDrawDiagnostic() {
        if (recordedMotionNeedsDiagnosticDraw) {
            recordedMotionNeedsDiagnosticDraw = false
            // A cached drawing can move without changing the last CPU draw stamp.
            // Record settled bounds once, while keeping mid-motion evidence historical.
            if (isAttachedToWindow && state?.active == true) {
                for (i in 0 until childCount) getChildAt(i).invalidate()
            }
        }
    }
    private fun resetVelocity() {
        velocity?.recycle()
        velocity = null
        velocityPointerId = MotionEvent.INVALID_POINTER_ID
        velocitySamples = 0
    }
    private fun trackVelocity(event: MotionEvent) {
        if (event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            resetVelocity()
            return
        }
        val pointer = event.getPointerId(0)
        if (velocity == null || velocityPointerId != pointer) {
            resetVelocity()
            velocity = VelocityTracker.obtain()
            velocityPointerId = pointer
        }
        velocity?.addMovement(event)
        velocitySamples++
    }
    private fun finishMotion() {
        if (disposed || stoppingPresentationStep) return
        if (presentationStep != null) { finishPresentationStep(); return }
        gestureAxisPage = RecyclerView.NO_POSITION
        val value = state ?: return
        removeCallbacks(requestDetails)
        postDelayed(requestDetails, 100)
        publishVisible()
        if (value.horizontal) {
            val index = pageLayout.findFirstVisibleItemPosition()
            val child = pageLayout.findViewByPosition(index)
            if (child != null) {
                val offset = -child.left
                val maxOffset = (child.width - width).coerceAtLeast(0)
                if (maxOffset == 0 && offset > 0) {
                    val distance = if (index + 1 < value.count && offset > (child.width + gap) / 2) child.width + gap - offset else -offset
                    if (distance != 0) { smoothScrollBy(distance, 0); return }
                }
            }
        }
        publishPosition(true)
        finishNavigation()
    }
    private fun cancelZoom() {
        val zoom = activeZoom ?: return
        // The start notification can synchronously resize the pane before Animator.start().
        if (zoom.animator.isStarted) zoom.animator.cancel() else finishZoom(zoom)
    }

    private fun finishZoom(zoom: PageZoom) {
        if (activeZoom !== zoom) return
        activeZoom = null
        gesture = false
        notifyZoomAnimation(zoom.owner, false)
        if (activeZoom == null && !gesture && state?.identity == zoom.owner) finishMotion()
    }

    private inline fun withoutMotionSettlement(action: () -> Unit) {
        val previous = stoppingPresentationStep
        stoppingPresentationStep = true
        try { action() } finally { stoppingPresentationStep = previous }
    }

    private fun cancelPresentationStep() {
        if (presentationStep == null) return
        presentationStep = null
        // stopScroll dispatches IDLE synchronously; it must not restart the old slot snap.
        withoutMotionSettlement { stopScroll() }
        navigationPage = RecyclerView.NO_POSITION
        navigationMoved = false
    }

    private fun stepPresentation(direction: Int): Boolean {
        val value = state ?: return false
        if (disposed || !value.horizontal || !value.active || !callbacks.allowed(value.identity)) return false
        cancelSearchPlacement()
        val previous = presentationStep
        val current = previous?.page ?: currentReadingPage()
        val target = current + direction
        if (current == RecyclerView.NO_POSITION || target !in 0 until value.count) return false
        clearCheckpoint(forInput = true)
        val start = navigationPage.takeIf { previous != null && it != RecyclerView.NO_POSITION } ?: currentReadingPage()
        val moved = previous != null && navigationMoved
        withoutMotionSettlement {
            cancelPresentationStep()
            cancelZoom()
            stopCoast()
            stopScroll()
        }
        // Cancellation callbacks can replace the document or an explicit navigation request.
        val owner = state ?: return false
        if (disposed || owner.identity != value.identity || owner.positionRevision != value.positionRevision ||
            !owner.horizontal || target !in 0 until owner.count) return false
        pendingPlacement = null
        pendingSourceAnchor = null
        pendingModeSettlement = null
        preservePlacedAnchor = false
        gestureAxisPage = RecyclerView.NO_POSITION
        navigationPage = start
        navigationMoved = moved
        val step = PresentationStep(owner.identity, owner.positionRevision, target)
        presentationStep = step
        startPresentationScroller(step)
        return true
    }

    private fun startPresentationScroller(step: PresentationStep) {
        step.targetFound = false
        pageLayout.startSmoothScroll(object : LinearSmoothScroller(context) {
            override fun getHorizontalSnapPreference() = SNAP_TO_START
            override fun calculateDxToMakeVisible(view: View, snapPreference: Int) = this@NativeReaderPages.paddingLeft - view.left
            override fun calculateDyToMakeVisible(view: View, snapPreference: Int) = 0
            override fun onTargetFound(targetView: View, state: RecyclerView.State, action: RecyclerView.SmoothScroller.Action) {
                if (presentationStep !== step) return
                step.targetFound = true
                super.onTargetFound(targetView, state, action)
                // SmoothScroller stops before its final deceleration; wait for placed, idle pixels.
                post { if (presentationStep === step) finishPresentationStep() }
            }
        }.apply { targetPosition = step.page })
    }

    private fun finishPresentationStep() {
        val step = presentationStep ?: return
        val value = state ?: return
        if (disposed || value.identity != step.identity || value.positionRevision != step.revision || !value.horizontal) {
            cancelPresentationStep()
            return
        }
        if (!step.targetFound || scrollState != SCROLL_STATE_IDLE || isLayoutRequested || isComputingLayout) return
        val target = pageLayout.findViewByPosition(step.page)
        if (target == null) { startPresentationScroller(step); return }
        val distance = target.left - paddingLeft
        if (distance != 0 && canScrollHorizontally(if (distance > 0) 1 else -1)) {
            smoothScrollBy(distance, 0)
            return
        }
        presentationStep = null
        preservePlacedAnchor = false
        publishVisible()
        publishPosition(true)
        finishNavigation()
        removeCallbacks(requestDetails)
        postDelayed(requestDetails, 100)
    }

    private fun canZoomByStep(inward: Boolean): Boolean =
        if (inward) pose.zoom < ViewportState.MAX_ZOOM else pose.zoom > ViewportState.MIN_ZOOM

    internal fun zoomByStep(owner: Long, inward: Boolean): Boolean {
        if (disposed || !isAttachedToWindow || !isShown ||
            state?.let { it.identity == owner && it.active && callbacks.allowed(owner) } != true) return false
        // Reject a retained endpoint action before animateZoom can retire live work.
        if (!canZoomByStep(inward)) return false
        val target = pose.zoom * if (inward) 1.5f else 1f / 1.5f
        animateZoom(width / 2f, cameraCenterY(), target)
        return true
    }

    private fun animateZoom(x: Float, y: Float, target: Float) {
        pinchPageFrame = null
        cancelSearchPlacement()
        val owner = state ?: return
        if (!owner.active || !callbacks.allowed(owner.identity)) return
        val frameWidth = width
        val frameHeight = height
        val frameFitTop = presentationFitTop
        val frameFitBottom = presentationFitBottom
        val leadingInset = paddingTop
        val trailingInset = paddingBottom
        fun ownsInput(current: NativeReaderPagesState) = current.identity == owner.identity &&
            current.positionRevision == owner.positionRevision && current.horizontal == owner.horizontal &&
            current.active && callbacks.allowed(owner.identity)
        fun sameViewportFrame(current: NativeReaderPagesState) = width == frameWidth && height == frameHeight &&
            (!current.horizontal || presentationFitTop == frameFitTop && presentationFitBottom == frameFitBottom) &&
            paddingTop == leadingInset && paddingBottom == trailingInset &&
            pose.rotation == owner.viewport.normalized().rotation
        fun samePageFrame(current: NativeReaderPagesState, page: Int) = page in 0 until current.count &&
            current.count == owner.count && sameViewportFrame(current) &&
            current.aspects[page] == owner.aspects[page] && current.images[page]?.crop == owner.images[page]?.crop
        cancelPresentationStep()
        cancelZoom()
        stopCoast()
        stopScroll()
        val current = state ?: return
        if (disposed || activeZoom != null || !ownsInput(current) || !sameViewportFrame(current)) return
        gestureAxisPage = RecyclerView.NO_POSITION
        val start = pose.zoom
        val end = target.coerceIn(ViewportState.MIN_ZOOM, ViewportState.MAX_ZOOM)
        if (start == end) { callbacks.gestureEnd(owner.identity); return }
        clearCheckpoint(forInput = true)
        cancelPendingPlacement()
        val zoom = PageZoom(owner.identity, PointF(x, y), ValueAnimator.ofFloat(start, end))
        zoom.animator.apply {
            duration = 220L
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                val current = state ?: return@addUpdateListener
                if (activeZoom !== zoom || !ownsInput(current)) return@addUpdateListener
                val finalSample = it.animatedFraction == 1f
                val endpointPage = gestureAxisPage.takeIf { finalSample && samePageFrame(current, it) }
                transform(x, y, 0f, 0f, 1f,
                    absoluteZoom = if (finalSample) end else it.animatedValue as Float,
                    endpointPage = endpointPage)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (zoomAnimator !== animation) return
                    val current = state
                    if (!cancelled && end == 1f && owner.horizontal && owner.count == 1 && current != null &&
                        ownsInput(current) && samePageFrame(current, 0)) {
                        // A single fitted presentation has one legal slot and no scroll offset. Its
                        // adapter position can be unavailable for every sample of a zoom animation.
                        val placed = pageLayout.findViewByPosition(0)
                        if (pose.zoom != end) {
                            if (gestureAxisPage != 0) {
                                gestureAxisPage = 0
                                gestureAxisOrigin = placed?.left?.toDouble() ?: 0.0
                            }
                            transform(x, y, 0f, 0f, 1f, absoluteZoom = end, endpointPage = 0)
                        } else if (placed != null && !hasPendingAdapterUpdates() &&
                            (placed.width != width || placed.left != 0)) {
                            if (placed.width != width) pageAdapter.notifyItemChanged(0)
                            pageLayout.scrollToPositionWithOffset(0, 0)
                        }
                    }
                    finishZoom(zoom)
                }
            })
        }
        // A new command owns its pivot before the first sample or any reentrant bind/layout.
        pendingSourceAnchor = null
        activeZoom = zoom
        gesture = true
        notifyZoomAnimation(owner.identity, true)
        if (activeZoom !== zoom) return
        val afterCallback = state
        if (disposed || afterCallback == null || !ownsInput(afterCallback) || !sameViewportFrame(afterCallback)) {
            cancelZoom()
            return
        }
        zoom.animator.start()
    }
    private fun finishNavigation() {
        val value = state ?: return
        val current = currentReadingPage()
        if (navigationMoved && navigationPage != RecyclerView.NO_POSITION && current != navigationPage && current != RecyclerView.NO_POSITION)
            callbacks.navigationSettled(value.identity)
        navigationPage = RecyclerView.NO_POSITION
        navigationMoved = false
    }
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            presentationTapDown = if (presentationBandsExposed) presentationArtTap(event) else null
            return true
        }
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            val value = state ?: return false
            val page = findChildViewUnder(event.x, event.y) as? PageView
            if (!value.active || !callbacks.allowed(value.identity) || selection?.selection != null ||
                page != null && page.index in value.failedPages && page.index !in value.images) return false
            // An ordinary tap also retires a long-press whose metadata has not arrived yet.
            selection?.clear()
            pendingPresentationTap = presentationTapDown?.takeIf { it == presentationArtTap(event) }
            presentationTapDown = null
            tapRevealed = callbacks.revealControls(value.identity)
            if (!tapRevealed) pendingPresentationTap = null
            return tapRevealed
        }
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            pendingPresentationTap = null
            val value = state ?: return false
            if (!value.active || !callbacks.allowed(value.identity)) return false
            val page = findChildViewUnder(event.x, event.y) as? PageView
            val hadSelection = selection?.selection != null
            selection?.clear()
            if (!hadSelection && page != null && page.index in value.failedPages && page.index !in value.images) {
                if (!value.normalCutoutReclaimed || event.y >= value.selectionInsets.top)
                    callbacks.retryPage(value.identity, page.index)
            } else if (!hadSelection && !tapRevealed) callbacks.tap(value.identity)
            tapRevealed = false
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (pendingPresentationTap != null && clippedPresentation) {
                // Save the detector's first DOWN anchor. Start the zoom only after
                // normal page dispatch has cancelled any preceding zoom and claimed focus.
                acceptedBandTapAnchor = PointF(event.x, event.y)
                return true
            }
            return doubleTapPage(event.x, event.y)
        }
        override fun onLongPress(event: MotionEvent) {
            val value = state ?: return
            val hit = pagePoint(event.x, event.y) ?: return
            if (!value.accessiblePageText && !value.supportsPointSelection && !value.supportsRenderedLabels) return
            val controller = selection ?: return
            // The ordinary hit halo can otherwise pick a word concealed by the floating dock.
            val tolerance = if (inFreePresentationBottom(event.x, event.y)) PointF() else hit.tolerance
            if (!controller.beginWord(hit.page.index, hit.point, tolerance, hit.distanceScale)) return
            selectionGrabOffset.set(0f, 0f)
            selectionPage = hit.page.index
            lastSelectionTarget = hit
            stationaryWordPress = StationaryWordPress(PointF(event.x, event.y), controller.selectionGeneration)
            cancelTapTracking()
            parent?.requestDisallowInterceptTouchEvent(true)
        }
    })
    private val gap = (8f * resources.displayMetrics.density).roundToInt()
    private val pageAdapter = PagesAdapter()
    private val pageLayout = LinearLayoutManager(context)
    private var zoomInAction = View.generateViewId()
    private var zoomOutAction = View.generateViewId()
    private var readTextAction = View.generateViewId()
    private var copySelectionAction = View.generateViewId()
    private var clearSelectionAction = View.generateViewId()
    private var selectAllAction = View.generateViewId()
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            val value = state ?: return false
            val touch = fontTouch?.takeIf { it.identity == value.identity } ?: return false
            if (!value.active || !callbacks.allowed(value.identity)) return false
            val frameWidth = width
            val frameHeight = height
            val frameLeft = paddingLeft
            val frameRight = paddingRight
            val frameTop = paddingTop
            val frameBottom = paddingBottom
            val fitTop = presentationFitTop
            val fitBottom = presentationFitBottom
            val rotation = pose.rotation
            // RectF is mutable; keep values, not aliases, for the currently retained images.
            val crops = value.images.mapValues { (_, image) -> image.crop?.let(::RectF) }
            fun ownsFrame(current: NativeReaderPagesState) = !disposed && isAttachedToWindow && activeZoom == null && fontTouch === touch &&
                current.identity == value.identity && current.positionRevision == value.positionRevision &&
                current.active && current.horizontal == value.horizontal && current.count == value.count &&
                width == frameWidth && height == frameHeight && paddingLeft == frameLeft && paddingRight == frameRight &&
                paddingTop == frameTop && paddingBottom == frameBottom &&
                presentationFitTop == fitTop && presentationFitBottom == fitBottom && pose.rotation == rotation
            val capture: (NativeReaderPagesState, Int) -> Boolean = { current, page ->
                page in 0 until current.count && !staleSelectionPage(page) && ownsFrame(current) &&
                    current.aspects[page] == value.aspects[page] && current.images[page]?.crop == crops[page] &&
                    current.slideGeometryRevisions[page] == value.slideGeometryRevisions[page] &&
                    fontTouch === touch && state === current
            }
            pinchPageFrame = capture
            clearCheckpoint(forInput = true)
            cancelPendingPlacement()
            val startNotification = if (!gesture) notifyZoomAnimation(value.identity, true) else null
            // The callback can synchronously rebind, cancel, or replace this input owner.
            val current = state
            if (pinchPageFrame !== capture || current == null || !ownsFrame(current) || !callbacks.allowed(current.identity) ||
                state !== current || fontTouch !== touch || pinchPageFrame !== capture) {
                if (pinchPageFrame === capture) pinchPageFrame = null
                // Rejected input may never receive UP/CANCEL. Only balance this still-owned
                // notification: a successor start OR end supersedes it, even during disposal.
                if (startNotification != null && zoomNotificationEpoch == startNotification)
                    notifyZoomAnimation(value.identity, false)
                if (disposed || state?.identity != touch.identity || state?.active != true || !callbacks.allowed(touch.identity))
                    retireFontTouch(touch)
                return false
            }
            gesture = true
            lastX = detector.focusX
            lastY = detector.focusY
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val current = state ?: return false
            val touch = fontTouch?.takeIf { it.identity == current.identity } ?: return false
            val dx = detector.focusX - lastX
            val dy = detector.focusY - lastY
            // A preceding scale sample invalidates adapter positions until layout. Keep
            // applying this owned gesture to its model page; acknowledging an ignored
            // sample would advance the detector baseline and permanently lose its delta.
            val page = gestureAxisPage
            val capture = pinchPageFrame
            val retainsFrame = capture?.invoke(current, page) == true &&
                state === current && pinchPageFrame === capture && gestureAxisPage == page
            // Input admission can change inside the live geometry callback without a
            // new state object. Check it separately from page-frame compatibility.
            val admitted = !disposed && current.active && callbacks.allowed(current.identity)
            if (!admitted || state !== current || fontTouch !== touch || capture != null && pinchPageFrame !== capture) {
                if (pinchPageFrame === capture) pinchPageFrame = null
                // This sample belongs to the retired frame. Consume its detector baseline
                // without applying it later; never change a replacement touch's focus.
                if (fontTouch === touch) {
                    // A revision may have placed this row elsewhere. Its next valid
                    // sample must use that row, not the retired pinch's cached origin.
                    if (activeZoom == null && state?.identity == touch.identity && gestureAxisPage == page)
                        gestureAxisPage = RecyclerView.NO_POSITION
                    lastX = detector.focusX
                    lastY = detector.focusY
                }
                return true
            }
            if (page != RecyclerView.NO_POSITION && !retainsFrame && pinchPageFrame === capture) pinchPageFrame = null
            val pendingPage = page.takeIf {
                gesture && hasPendingAdapterUpdates() && retainsFrame &&
                    gesturePageChild(if (current.horizontal) lastX else lastY)?.let { child ->
                        getChildAdapterPosition(child) == RecyclerView.NO_POSITION
                    } == true
            }
            transform(lastX, lastY, dx, dy, detector.scaleFactor, endpointPage = pendingPage)
            lastX = detector.focusX
            lastY = detector.focusY
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) {
            pinchPageFrame = null
        }
    })

    private fun doubleTapPage(x: Float, y: Float): Boolean {
        val value = state ?: return false
        if (!value.active || !callbacks.allowed(value.identity)) return false
        if (tapRevealed) callbacks.restoreAfterDoubleTap(value.identity)
        tapRevealed = false
        if (state?.identity != value.identity || state?.active != true || !callbacks.allowed(value.identity)) return false
        val target = if (pose.zoom > 1.5f) 1f else 2f
        animateZoom(x, y, target)
        return true
    }

    private fun cancelTapTracking() {
        presentationTapDown = null
        pendingPresentationTap = null
        acceptedBandTapAnchor = null
        val now = android.os.SystemClock.uptimeMillis()
        val cancelled = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { taps.onTouchEvent(cancelled) } finally { cancelled.recycle() }
    }

    private fun cancelPointerDetectors() {
        cancelRetryTouch()
        retiredRetryTouch = retryPageTouch ?: retiredRetryTouch
        retryPageTouch = null
        cancelTapTracking()
        val now = android.os.SystemClock.uptimeMillis()
        val cancelled = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { scaleDetector.onTouchEvent(cancelled) } finally { cancelled.recycle() }
        selectionPage = null
        lastSelectionTarget = null
        stationaryWordPress = null
        retireWordReveal()
        tapRevealed = false
    }

    init {
        layoutManager = pageLayout
        adapter = pageAdapter
        itemAnimator = null
        isFocusable = true
        defaultFocusHighlightEnabled = false // Keyboard ownership must not tint authored page pixels.
        clipToPadding = false
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dx != 0 || dy != 0) {
                    retireWordReveal()
                    cancelPendingPlacement()
                }
                if (scrollState != SCROLL_STATE_IDLE && (dx != 0 || dy != 0)) preservePlacedAnchor = false
                if (navigationPage != RecyclerView.NO_POSITION && (dx != 0 || dy != 0)) navigationMoved = true
                for (i in 0 until childCount) (getChildAt(i) as? PageView)?.let { page ->
                    page.positionRetry()
                    page.refreshSelectionAccessibilityBounds()
                }
                publishVisible()
                removeCallbacks(requestDetails)
                postDelayed(requestDetails, 100)
            }
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState != SCROLL_STATE_IDLE) cancelAccessibilityProjection()
                if (newState == SCROLL_STATE_DRAGGING) {
                    clearCheckpoint(forInput = true)
                    cancelSearchPlacement()
                    cancelPendingPlacement()
                }
                if (newState == SCROLL_STATE_IDLE && !gesture && !coasting) finishMotion()
            }
        })
    }

    private fun staleSelectionPage(page: Int) =
        (state?.slideGeometryRevisions?.get(page) ?: 0L) != callbacks.slideGeometryRevision(page)

    private fun currentHighlight(value: NativeReaderPagesState) = value.searchHighlight?.takeIf {
        it.matchesGeometry(value.slideGeometryRevisions[it.page] ?: 0L, callbacks.slideGeometryRevision(it.page))
    }

    fun bind(next: NativeReaderPagesState) = bind(next, ownedColdTail = false)

    private fun bind(next: NativeReaderPagesState, ownedColdTail: Boolean) {
        if (disposed) return
        replaceColdBindTail()
        if (next.active) coldReuseRetired = true
        val old = state
        val changedOwner = old?.identity != next.identity
        val retiringFontTouch = fontTouch.takeIf { changedOwner || !next.active }
        if (changedOwner || !next.active) cancelKeyboardReveal()
        val orientationChanged = old?.horizontal != next.horizontal
        if (orientationChanged || old?.positionRevision != next.positionRevision) cancelPendingPresentationBandTap()
        val retry = retryTouch ?: retryHandoff ?: retryStarting
        if (retry != null && (changedOwner || !next.active || orientationChanged ||
                old?.positionRevision != next.positionRevision || old?.viewport != next.viewport ||
                old?.aspects != next.aspects || old?.count != next.count ||
                old?.images?.get(retry.index)?.crop != next.images[retry.index]?.crop ||
                old?.selectionInsets != next.selectionInsets || old?.leadingInset != next.leadingInset ||
                old?.trailingInset != next.trailingInset || retry.index !in next.failedPages)) cancelRetryTouch()
        if (changedOwner || !next.active || orientationChanged || old?.positionRevision != next.positionRevision ||
            old?.viewport?.rotation != next.viewport.rotation || old?.viewport?.zoom != next.viewport.zoom) {
            coastAxes?.carryEligible = false
            interruptedFling = null
        }
        // Model-originated Normal zoom has no pointer placement. Keep the reading-probe
        // source point on the scroll axis; the requested cross-axis center remains authoritative.
        // Gesture/animated zoom already places its own pivot before publishing the model pose.
        val externalNormalZoom = old != null && !changedOwner && !orientationChanged && !next.horizontal &&
            old.active && next.active && !gesture && !coasting && activeZoom == null &&
            old.viewport.rotation == next.viewport.rotation && old.aspects == next.aspects &&
            old.count == next.count && old.viewport.zoom != next.viewport.zoom && pose.zoom != next.viewport.zoom
        val geometryChanged = old != null && (orientationChanged || old.aspects != next.aspects ||
            old.viewport.rotation != next.viewport.rotation || externalNormalZoom)
        val highlight = currentHighlight(next)
        val search = pendingSearchPlacement
        if (search != null && (search.identity != next.identity || search.positionRevision != next.positionRevision ||
                search.match != highlight || search.match.page !in 0 until next.count || !next.active)) cancelSearchPlacement()
        if (changedOwner || highlight == null) handledSearch = null
        highlight?.takeIf { next.active && it != handledSearch && pendingSearchPlacement == null }?.let { match ->
            if (match.reveal && match.page in 0 until next.count && match.boxes.isNotEmpty()) {
                jumpPage = null
                restoredFocus = null
                pendingSearchPlacement = SearchPlacement(next.identity, next.positionRevision, match)
            } else handledSearch = match // Restored/zero-width results draw without acquiring viewport ownership.
        }
        presentationStep?.let { step ->
            if (changedOwner || !next.horizontal || step.revision != next.positionRevision ||
                step.page !in 0 until next.count || old?.viewport?.zoom != next.viewport.zoom ||
                old?.viewport?.rotation != next.viewport.rotation) cancelPresentationStep()
        }
        // Inactivity can suspend Present without abandoning its logical Normal return position.
        overviewReturn = overviewReturn?.takeIf {
            overviewCompatible(it, old, next) && (next.active || old?.horizontal == true && next.horizontal) &&
                pendingSearchPlacement == null
        }
        pendingOverviewReturn?.let { saved ->
            if (next.horizontal || !overviewMatches(saved, old, next) || pendingSearchPlacement != null)
                clearOverviewReturn()
        }
        // A contained overview cannot keep every Normal source point under the same screen point.
        // Keep one transient return intent, without replacing the shared persisted reading position.
        val returnCheckpoint = overviewReturn?.takeIf { next.active && orientationChanged && !next.horizontal }
        if (orientationChanged) {
            // Consume before callbacks can rebind; an unsettled Normal entry is not a new checkpoint.
            clearOverviewReturn()
            overviewReturn = if (!changedOwner && old?.active == true && next.active && next.horizontal &&
                revision == next.positionRevision && pendingSearchPlacement == null && !isLayoutRequested)
                saveCheckpoint()?.takeIf { overviewMatches(it, old, next) } else null
        }
        val keepCheckpoint = sourceCheckpoint?.let { checkpointMatches(it, next) } == true &&
            pendingSearchPlacement == null && presentationStep == null
        // Present always applies zero vertical padding, even when the chrome insets change.
        val paddingCheckpoint = if (sourceCheckpoint == null && old != null && !changedOwner && !orientationChanged &&
            revision == next.positionRevision && old.viewport == next.viewport && old.aspects == next.aspects &&
            (old.leadingInset != next.leadingInset || old.trailingInset != next.trailingInset) &&
            (!next.horizontal || paddingTop != 0 || paddingBottom != 0)) captureCheckpoint(width, height) else null
        val modePage = if (!changedOwner && orientationChanged && revision == next.positionRevision)
            currentReadingPage().takeIf { it != RecyclerView.NO_POSITION } else null
        if (changedOwner || revision != next.positionRevision || orientationChanged) {
            settledJumpPosition = null
            jumpPage = next.page.takeIf { !changedOwner && !orientationChanged && !next.horizontal && next.explicitJump }
            restoredFocus = next.restoredReadingPage.takeIf { changedOwner && !next.horizontal }
        }
        if (changedOwner || revision != next.positionRevision) {
            pendingModeSettlement = null
            pendingSourceAnchor = null
        }
        else if (orientationChanged || old?.viewport?.rotation != next.viewport.rotation) pendingModeSettlement = next.identity
        if (pendingSourceAnchor?.awaitFrame == true && (!next.active || pendingSearchPlacement != null ||
                old?.viewport?.zoom != next.viewport.zoom)) pendingSourceAnchor = null
        val canRestoreSource = !keepCheckpoint && !changedOwner && geometryChanged && presentationStep == null &&
            pendingPlacement == null && pendingSearchPlacement == null && revision == next.positionRevision
        val sourceAnchor = if (canRestoreSource && returnCheckpoint == null)
            (pendingSourceAnchor ?: captureSourceAnchor(preferredPage = modePage,
                readingProbe = externalNormalZoom))?.takeIf { anchor ->
                externalNormalZoom || orientationChanged || old?.viewport?.rotation != next.viewport.rotation ||
                    old?.aspects?.get(anchor.page) != next.aspects[anchor.page] ||
                    // A preceding visible row can move this reading point without changing its own page geometry.
                    !next.horizontal && old != null && height > paddingTop + paddingBottom &&
                    (0 until childCount).any { childIndex ->
                        val child = getChildAt(childIndex) as? PageView
                        child != null && child.index in 0 until anchor.page &&
                            child.bottom + pageGap(child.index, old) > paddingTop && child.top < height - paddingBottom &&
                            old.aspects[child.index] != next.aspects[child.index]
                    }
            } else null
        if (old != null && (changedOwner || old.active && !next.active)) {
            cancelZoom()
            stopCoast()
            resetVelocity()
            cancelPointerDetectors()
            if (gesture) notifyZoomAnimation(old.identity, false)
            gesture = false
            gestureAxisPage = RecyclerView.NO_POSITION
            if (presentationStep == null) publishPosition(true)
            cancelAccessibilityProjection()
        }
        if (BuildConfig.DEBUG && (changedOwner || old.images !== next.images || old.details !== next.details))
            diagnosticPublicationEpoch++
        if (!keepCheckpoint) clearCheckpoint()
        else if (geometryChanged) checkpointPlacementPending = true
        state = next
        if (changedOwner) {
            if (BuildConfig.DEBUG) for (i in 0 until childCount) (getChildAt(i) as? PageView)?.drawDiagnostic?.clear()
            setSelectionNotice(null)
            zoomInAction = View.generateViewId(); zoomOutAction = View.generateViewId()
            readTextAction = View.generateViewId(); copySelectionAction = View.generateViewId()
            clearSelectionAction = View.generateViewId(); selectAllAction = View.generateViewId()
            selectionActions?.close()
            selection?.close()
            val identity = next.identity
            selection = NativePageSelectionController(scope, identity,
                allowed = { state?.identity == it && callbacks.allowed(it) &&
                    selection?.usesChangedGeometry(::staleSelectionPage) != true },
                pageText = { index -> state?.selectionText(index)?.takeUnless { staleSelectionPage(index) } },
                requestPageText = { id, index ->
                    if (state?.supportsRenderedLabels == true) {
                        selection?.pendingRenderedLabelRequest(index)?.let { callbacks.requestRenderedLabels(id, index, it) }
                    } else {
                        val failed = selection?.pendingPageTextFailure(index)
                        val request = callbacks.requestPageTextWithFailure
                        if (request != null && failed != null) request(id, index, failed)
                        else callbacks.requestPageText(id, index)
                    }
                },
                selectText = callbacks.selectPageText?.takeIf { next.supportsPointSelection }?.let { select ->
                    query@{ id, page, start, end ->
                        if (staleSelectionPage(page)) return@query null
                        val lowerPoint = if (start == end) lowerPresentationPoint(page, start) else null
                        if (lowerPoint != null && !inFreePresentationBottom(lowerPoint.x, lowerPoint.y)) return@query null
                        val result = select(id, page, start, end)
                        if (lowerPoint == null || result == null) return@query result
                        val currentPoint = lowerPresentationPoint(page, start) ?: return@query null
                        result.takeIf {
                            inFreePresentationBottom(currentPoint.x, currentPoint.y) &&
                                it.boxes.any { box -> start.x in box.left..box.right && start.y in box.top..box.bottom }
                        }
                    }
                },
                invalidate = {
                    invalidateChildren()
                    updateSelectionActions()
                    if (releasedWord != null) postWordReveal()
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                },
                notice = { message -> if (state?.identity == identity) setSelectionNotice(message) },
                onInteraction = callbacks.selectionInteraction, readPage = callbacks.readSelectionPage)
            selectionActions = NativePageSelectionActions(this,
                allowed = { state?.identity == identity && callbacks.allowed(identity) },
                onCopy = { copySelection() }, onSelectAll = { selection?.selectAll() }, onClear = { selection?.clear() },
                palette = { appPalette },
                // A toolbar return preserves controls without cancelling a later input request.
                restoreReadingFocus = ::restoreSelectionReadingFocus,
                refreshAfterLayout = ::updateSelectionActions)
        }
        if (!changedOwner && old != null && old.slideGeometryRevisions !== next.slideGeometryRevisions) {
            selection?.clearIfGeometryChanged { page -> old.slideGeometryRevisions[page] != next.slideGeometryRevisions[page] }
        }
        selection?.setActive(next.active)
        retireFontTouch(retiringFontTouch)
        if (!next.active) selectionActions?.hide()
        updateSelectionNoticeVisibility()
        if (old?.text !== next.text) next.text.keys.forEach { selection?.pageTextChanged(it) }
        if (next.supportsRenderedLabels && old?.images !== next.images) {
            val active = selection?.selection
            if (active != null && next.images[active.page]?.renderedLabels !== active.cachedPage) selection?.clear()
            next.images.forEach { (page, image) ->
                if (image.renderedLabels != null && image !== old?.images?.get(page)) selection?.pageTextChanged(page)
            }
        }
        if (changedOwner || !gesture && !coasting) pose = next.viewport.normalized()
        else if (old?.viewport?.rotation != next.viewport.rotation) pose = pose.copy(rotation = next.viewport.normalized().rotation)
        if (changedOwner || orientationChanged) {
            stopCoast()
            removeCallbacks(requestDetails)
            stopScroll()
            pageLayout.orientation = if (next.horizontal) HORIZONTAL else VERTICAL
            fractionalScroll = 0f
        }
        val oldTop = paddingTop
        val oldBottom = paddingBottom
        applyPagePadding(next)
        if (oldTop != paddingTop || oldBottom != paddingBottom) {
            if (sourceCheckpoint == null && paddingCheckpoint?.let { checkpointMatches(it, next) } == true)
                sourceCheckpoint = paddingCheckpoint
            if (sourceCheckpoint != null) checkpointPlacementPending = true
        }
        val returningOverview = returnCheckpoint?.takeIf { canRestoreSource }
        if (returningOverview != null) pendingOverviewReturn = returningOverview
        // The overview return uses the actual next frame before native layout, not this old size.
        // A mode/rotation bind precedes the parent's measurement. Keep the old source point
        // until the final pane size and asymmetric fit insets are available together.
        val restoredSource = returningOverview != null || sourceAnchor?.let {
            if (next.horizontal && routeMeasuresFit && next.active) {
                pendingSourceAnchor = it.copy(awaitFrame = true)
                requestLayout()
                true
            } else restoreSourceAnchor(it, next, publishViewport = !externalNormalZoom,
                preserveCrossCenter = externalNormalZoom)
        } == true
        if (restoredSource && !gesture && !coasting) pendingModeSettlement = next.identity
        if (changedOwner || orientationChanged || old?.count != next.count || old?.aspects != next.aspects ||
            old?.viewport?.zoom != next.viewport.zoom || old?.viewport?.rotation != next.viewport.rotation) {
            pageAdapter.notifyDataSetChanged()
        } else invalidateChildren()
        if (changedOwner || orientationChanged && !restoredSource || revision != next.positionRevision) {
            revision = next.positionRevision
            pendingPlacement = if (modePage != null && sourceAnchor == null && returningOverview == null)
                next.copy(page = modePage, fraction = 0f) else next
        }
        if (!applyCheckpoint()) if (pendingPlacement != null) applyPendingPlacement()
        refreshAccessibleExcerpts(next)
        postBindTail(next, ownedColdTail)
        scheduleSearchPlacement()
        removeCallbacks(requestDetails)
        if (next.active) postDelayed(requestDetails, 100)
        else if (!next.retainInactiveRegions) callbacks.visibleRegions(next.identity, emptyMap())
    }

    fun dispose() {
        if (disposed) return
        replaceColdBindTail()
        clearOverviewReturn()
        cancelKeyboardReveal()
        if (isAttachedToWindow) viewTreeObserver.removeOnTouchModeChangeListener(touchModeListener)
        cancelSearchPlacement()
        cancelPresentationStep()
        cancelZoom()
        stopCoast()
        resetVelocity()
        cancelPointerDetectors()
        publishPosition(true)
        disposed = true
        retireFontTouch()
        removeCallbacks(requestDetails)
        selectionActions?.close()
        selection?.close()
        setSelectionNotice(null)
        cancelAccessibilityProjection()
        clearAccessibleExcerpts()
        scope.cancel()
        stopScroll()
        state?.let { callbacks.visibleRegions(it.identity, emptyMap()) }
        state = null
        if (BuildConfig.DEBUG) for (i in 0 until childCount) (getChildAt(i) as? PageView)?.drawDiagnostic?.clear()
        pendingSourceAnchor = null
        pendingModeSettlement = null
        pendingPlacement = null
        clearCheckpoint()
        adapter = null
    }

    override fun onDetachedFromWindow() {
        replaceColdBindTail()
        val retiringFontTouch = fontTouch
        clearOverviewReturn()
        cancelKeyboardReveal()
        viewTreeObserver.removeOnTouchModeChangeListener(touchModeListener)
        val value = state
        cancelSearchPlacement()
        cancelPresentationStep()
        cancelZoom()
        stopCoast()
        resetVelocity()
        cancelPointerDetectors()
        removeCallbacks(requestDetails)
        cancelAccessibilityProjection()
        clearAccessibleExcerpts()
        if (gesture && value != null) notifyZoomAnimation(value.identity, false)
        gesture = false
        selection?.setActive(false)
        retireFontTouch(retiringFontTouch)
        selectionActions?.hide()
        selectionNoticeView.visibility = View.GONE
        publishPosition(true)
        if (value != null && !value.retainInactiveRegions) callbacks.visibleRegions(value.identity, emptyMap())
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        coldReuseRetired = true
        coldDetachedBinding = null
        // Keep a still-current cold tail: attach without a successor bind must deliver it.
        // A subsequent full bind replaces it by generation before publishing current state.
        super.onAttachedToWindow()
        if (!disposed) viewTreeObserver.addOnTouchModeChangeListener(touchModeListener)
        selection?.setActive(state?.active == true)
        updateSelectionNoticeVisibility()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // View.onSizeChanged does not run for a change to F alone.
        updatePageCamera(width, height, width, height)
        if (routeMeasuresFit && state?.horizontal == true && checkpointPlacementPending)
            applyCheckpoint(measuredFrame = true)
        pendingSourceAnchor?.takeIf { it.awaitFrame }?.let { anchor ->
            pendingSourceAnchor = null
            val horizontal = state
            if (horizontal != null && horizontal.horizontal && horizontal.active && pendingPlacement == null && sourceCheckpoint == null &&
                presentationStep == null && pendingSearchPlacement == null && callbacks.allowed(horizontal.identity)) {
                restoreSourceAnchor(if (gesture) anchor else anchor.copy(focusX = width / 2f,
                    focusY = cameraCenterY()), horizontal)
            }
        }
        var projectedOverviewCheckpoint: NativeReaderPageCheckpoint? = null
        pendingOverviewReturn?.takeIf { width > 0 && height > 0 }?.let { saved ->
            // Consume before callbacks: newer input/revision must never inherit a delayed return.
            pendingOverviewReturn = null
            val value = state
            if (value != null && !value.horizontal && overviewMatches(saved, value, value) &&
                pendingSearchPlacement == null && presentationStep == null && sourceCheckpoint == null &&
                !gesture && !coasting && callbacks.allowed(value.identity)) {
                applyPagePadding(value)
                if (restoreSourceAnchor(overviewAnchor(saved), value, publishViewport = false)) {
                    // A follow-up chrome measurement must project the original Normal point,
                    // rather than sampling the temporarily clamped return frame.
                    val projected = saved.copy(viewport = pose)
                    projectedOverviewCheckpoint = projected.takeIf { checkpointMatches(it, value) }
                    sourceCheckpoint = projectedOverviewCheckpoint
                    callbacks.viewport(value.identity, pose)
                }
            } else pendingModeSettlement = null
        }
        val requested = pendingPlacement
        val commit = pendingPlacementCommit
        super.onLayout(changed, left, top, right, bottom)
        if (requested != null && commit != null) post {
            // A bind's post may run before traversal. Release target demand only after the layout
            // that consumed this exact command; a reentrant bind issues a different commit token.
            if (pendingPlacement === requested && pendingPlacementCommit === commit &&
                state?.identity == requested.identity && state?.positionRevision == requested.positionRevision &&
                width > 0 && height > 0 && !isLayoutRequested && !isComputingLayout &&
                !hasPendingAdapterUpdates() && !isLayoutSuppressed) {
                pendingPlacement = null
                publishVisible()
            }
        }
        val laidOut = state
        if (jumpPage != null && laidOut != null) post {
            if (laidOut === state) captureSettledJump(laidOut)
        }
        scheduleSearchPlacement()
        // A layout callback can bind a newer rotation that belongs to the next traversal.
        if (pendingSourceAnchor?.awaitFrame != true) pendingSourceAnchor = null
        updateSelectionActions()
        if (pendingModeSettlement != null && pendingModeSettlement == state?.identity &&
            pendingSourceAnchor?.awaitFrame != true &&
            (sourceCheckpoint == null || sourceCheckpoint === projectedOverviewCheckpoint)) {
            pendingModeSettlement = null
            preservePlacedAnchor = false
            publishPosition(true)
        }
        // The viewport can resize/expose a different band without laying out a retained row.
        state?.let(::refreshAccessibleExcerpts)
        // A same-position rebind need not dispatch onScrolled. Give retired slots one
        // coalesced layout wake after RecyclerView clears its layout/update guards.
        removeCallbacks(projectAfterLayout)
        if (!disposed) post(projectAfterLayout)
        presentationStep?.let { step ->
            // View clears its layout-request flag only after this override returns.
            post { if (presentationStep === step) finishPresentationStep() }
        }
    }

    private fun setSelectionNotice(message: String?) {
        if (selectionNotice != message) {
            selectionNotice = message
            updateSelectionNoticeVisibility()
            selectionNoticeText.text = message.orEmpty()
        }
        updateSelectionNoticeVisibility()
    }

    private fun updateSelectionNoticeVisibility() {
        val value = state
        selectionNoticeView.visibility = if (!disposed && isAttachedToWindow && value?.active == true &&
            callbacks.allowed(value.identity) && !selectionNotice.isNullOrEmpty()) View.VISIBLE else View.GONE
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val value = state ?: return
        info.contentDescription = "Document pages"
        if (!value.active || !callbacks.allowed(value.identity)) return
        if (value.horizontal) {
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            val page = presentationStep?.page ?: currentReadingPage()
            if (page in 0 until value.count - 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (page in 1 until value.count) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
        if (canZoomByStep(true)) info.addAction(AccessibilityNodeInfo.AccessibilityAction(zoomInAction, "Zoom in"))
        if (canZoomByStep(false)) info.addAction(AccessibilityNodeInfo.AccessibilityAction(zoomOutAction, "Zoom out"))
        if (value.canReadDocumentText && callbacks.readText != null)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(readTextAction, "Read document text"))
        selection?.selection?.let { selected ->
            if (selection?.canCopy == true) info.addAction(AccessibilityNodeInfo.AccessibilityAction(copySelectionAction, "Copy selected text"))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(clearSelectionAction, "Clear text selection"))
            if (selected.canSelectAll && selection?.multiplePages != true) info.addAction(AccessibilityNodeInfo.AccessibilityAction(selectAllAction, "Select all text"))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if ((action == zoomInAction || action == zoomOutAction) && !canZoomByStep(action == zoomInAction)) return false
        retireWordReveal()
        val value = state ?: return false
        if (!value.active || !callbacks.allowed(value.identity)) return false
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                clearCheckpoint(forInput = true)
                cancelSearchPlacement()
                if (value.horizontal) return stepPresentation(if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) 1 else -1)
                val handled = super.performAccessibilityAction(action, arguments)
                if (handled && state?.identity == value.identity && state?.positionRevision == value.positionRevision)
                    cancelPendingPlacement()
                return handled
            }
            zoomInAction, zoomOutAction -> return zoomByStep(value.identity, action == zoomInAction)
            readTextAction -> return value.canReadDocumentText && callbacks.readText?.invoke(value.identity) == true
            copySelectionAction -> return copySelection()
            clearSelectionAction -> { if (selection?.selection == null) return false; selection?.clear(); return true }
            selectAllAction -> return selection?.selectAll() == true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) scheduleKeyboardReveal() else {
            retireWordReveal()
            cancelKeyboardReveal()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            retireWordReveal()
            if (presentationTapDown != null || pendingPresentationTap != null) {
                cancelTapTracking()
                tapRevealed = false
            }
        }
    }

    fun requestReadingFocus(owner: Long): Boolean {
        fun permitted(): Boolean = !disposed && isAttachedToWindow && isShown && hasWindowFocus() &&
            state?.let { it.identity == owner && it.active && callbacks.allowed(owner) } == true &&
            selection?.selection == null
        if (!permitted()) return false
        val policy = descendantFocusability
        cancelKeyboardReveal()
        return try {
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            requestFocus() && isFocused && permitted()
        } finally {
            descendantFocusability = policy
            cancelKeyboardReveal()
        }
    }

    private fun ownsKeyboardFocus(owner: Long): Boolean = !disposed && isAttachedToWindow &&
        isShown && hasWindowFocus() && hasFocus() && !isInTouchMode &&
        state?.let { it.identity == owner && it.active && callbacks.allowed(owner) } == true

    private fun restoreSelectionReadingFocus(restore: () -> Unit) {
        val previous = selectionFocusReturnOwner
        selectionFocusReturnOwner = state?.identity
        try { restore() } finally { selectionFocusReturnOwner = previous }
    }

    private fun scheduleKeyboardReveal() {
        val owner = state?.identity ?: return
        if (selectionFocusReturnOwner == owner || !ownsKeyboardFocus(owner)) return
        // Android can consume the first navigation key while leaving touch mode, before
        // dispatchKeyEvent. Let its focus transition finish; reveal without moving focus.
        keyboardRevealOwner = owner
        removeCallbacks(revealKeyboardControls)
        post(revealKeyboardControls)
    }

    private fun cancelKeyboardReveal() {
        keyboardRevealOwner = null
        removeCallbacks(revealKeyboardControls)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        retireWordReveal()
        val value = state ?: return false
        if (!value.active || !callbacks.allowed(value.identity)) return false
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                clearCheckpoint(forInput = true)
                cancelSearchPlacement()
            }
        }
        if (!event.isAltPressed && !event.isShiftPressed && selection?.selection != null) {
            val command = event.isCtrlPressed || event.isMetaPressed
            when {
                event.isNativeSelectionCopyChord() -> return event.repeatCount > 0 || copySelection()
                command && keyCode == KeyEvent.KEYCODE_A -> return selection?.selectAll() == true
                !command && keyCode == KeyEvent.KEYCODE_ESCAPE -> { selection?.clear(); return true }
            }
        }
        if (event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val target = when (keyCode) {
                KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS -> pose.zoom * 1.25f
                KeyEvent.KEYCODE_MINUS -> pose.zoom / 1.25f
                KeyEvent.KEYCODE_0 -> 1f
                else -> return super.onKeyDown(keyCode, event)
            }.coerceIn(ViewportState.MIN_ZOOM, ViewportState.MAX_ZOOM)
            animateZoom(width / 2f, cameraCenterY(), target)
            return true
        }
        if (!event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed &&
            (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_UP)) {
            val direction = if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) 1 else -1
            if (value.horizontal) { stepPresentation(direction); return true }
            cancelPendingPlacement()
            cancelZoom()
            stopCoast()
            preservePlacedAnchor = false
            navigationPage = currentReadingPage()
            navigationMoved = false
            smoothScrollBy(0, direction * (height - paddingTop - paddingBottom).coerceAtLeast(1))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updatePageCamera(w, h, oldw, oldh)
    }

    private fun updatePageCamera(w: Int, h: Int, oldw: Int, oldh: Int) {
        val available = (h - 1).coerceAtLeast(0)
        val top = if (state?.horizontal == true) requestedFitTop.coerceIn(0, available) else 0
        val bottom = if (state?.horizontal == true) requestedFitBottom.coerceIn(0, available - top) else 0
        val fitChanged = top != presentationFitTop || bottom != presentationFitBottom
        if (w == oldw && h == oldh && (!fitChanged || state?.horizontal != true)) {
            presentationFitTop = top
            presentationFitBottom = bottom
            return
        }
        cancelAccessibilityProjection()
        val ownedPlacement = pendingOverviewReturn != null || presentationStep != null || pendingSourceAnchor?.awaitFrame == true
        if (!ownedPlacement && oldw > 0 && oldh > 0 && !gesture && !coasting &&
            pendingPlacement == null && pendingSearchPlacement == null && pendingModeSettlement == null) {
            val value = state
            val saved = sourceCheckpoint ?: captureCheckpoint(oldw, oldh)
            if (value != null && saved != null && checkpointMatches(saved, value)) {
                sourceCheckpoint = saved
                checkpointPlacementPending = true
            }
        }
        val preserveRequested = preservePlacedAnchor && !gesture && !coasting && pendingSearchPlacement == null
        val managedPresentation = routeMeasuresFit && state?.horizontal == true
        val sourceAnchor = if (!ownedPlacement && !checkpointPlacementPending && pendingPlacement == null &&
            pendingSearchPlacement == null && oldw > 0 && oldh > 0) {
            when {
                managedPresentation && pendingModeSettlement == null && (gesture || !preserveRequested) ->
                    pendingSourceAnchor ?: captureSourceAnchor(oldw, oldh)
                gesture -> captureSourceAnchor(oldw, oldh)
                else -> null
            }
        } else null
        val keepPointer = gesture
        presentationFitTop = top
        presentationFitBottom = bottom
        if (managedPresentation && zoomAnimator != null) {
            val owner = state ?: return
            withoutMotionSettlement { cancelZoom() }
            val current = state ?: return
            if (activeZoom != null || disposed || !current.active || current.identity != owner.identity ||
                current.positionRevision != owner.positionRevision || !current.horizontal ||
                current.viewport.rotation != owner.viewport.rotation) return
            pendingModeSettlement = current.identity
        }
        if (w > 0 && h > 0) {
            if (ownedPlacement) {
                state?.let(::applyPagePadding)
                pageAdapter.notifyDataSetChanged()
                return
            }
            if (checkpointPlacementPending) {
                state?.let(::applyPagePadding)
                pageAdapter.notifyDataSetChanged()
                if (applyCheckpoint(measuredFrame = true)) { scheduleSearchPlacement(); return }
            }
            if (preserveRequested && pendingPlacement == null) pendingPlacement = state
            if (!preserveRequested && sourceAnchor == null && pendingPlacement == null && pendingSearchPlacement == null &&
                oldw > 0 && oldh > 0) {
                state?.let { value ->
                    val index = pageLayout.findFirstVisibleItemPosition()
                    val child = pageLayout.findViewByPosition(index)
                    if (index >= 0 && child != null) {
                        val offset = if (value.horizontal) -child.left else paddingTop - child.top
                        val oldExtent = if (value.horizontal) child.width else child.height
                        pendingPlacement = value.copy(page = index, fraction = (offset / (oldExtent.toFloat() + pageGap(index, value))).coerceIn(0f, 1f))
                    }
                }
            }
            state?.let(::applyPagePadding)
            if (sourceAnchor != null) state?.let { value ->
                restoreSourceAnchor(if (keepPointer) sourceAnchor else sourceAnchor.copy(
                    focusX = w / 2f, focusY = cameraCenterY()), value)
            }
            pageAdapter.notifyDataSetChanged()
            applyPendingPlacement()
            scheduleSearchPlacement()
        }
    }

    private fun applyPagePadding(value: NativeReaderPagesState) {
        // Keep the requested insets in state for later resizes, while the actual
        // RecyclerView reading interval must remain positive when chrome overlaps.
        val available = (height - 1).coerceAtLeast(0)
        val leading = if (value.horizontal) 0 else value.leadingInset.coerceIn(0, available)
        val trailing = if (value.horizontal) 0 else value.trailingInset.coerceIn(0, available - leading)
        setPadding(0, leading, 0, trailing)
    }

    private fun cancelPendingPlacement() {
        if (pendingPlacement == null) return
        pendingPlacement = null
        preservePlacedAnchor = false
    }

    private fun applyPendingPlacement() {
        val requested = pendingPlacement ?: return
        val value = state ?: return
        if (width <= 0 || height <= 0 || value.count <= 0 || value.identity != requested.identity ||
            value.positionRevision != requested.positionRevision) {
            pendingPlacementCommit = null
            return
        }
        val index = requested.page.coerceIn(0, value.count - 1)
        // A positive saved fraction needs the real page extent. Keep its request across placeholder
        // layouts, then use current geometry even when the aspect arrives before the bitmap.
        val placingJump = jumpPage == index && !value.horizontal && requested.fraction == 0f
        if ((requested.fraction > 0f || placingJump) && value.aspects[index]?.let { it.isFinite() && it > 0f } != true) {
            pendingPlacementCommit = null
            if (index in value.failedPages && value.active && !gesture && !coasting && callbacks.allowed(value.identity) &&
                pendingPlacement === requested && state === value) {
                // Expose this target's Retry without consuming its saved fraction. Retry keeps the
                // revision, so its later aspect completes the same request unless input cancels it.
                val child = pageLayout.findViewByPosition(index)
                val params = child?.layoutParams as? LayoutParams
                val aligned = child != null && params != null && when {
                    value.horizontal && pageLayout.reverseLayout != (layoutDirection == View.LAYOUT_DIRECTION_RTL) ->
                        pageLayout.getDecoratedRight(child) + params.rightMargin == width - paddingRight
                    value.horizontal -> pageLayout.getDecoratedLeft(child) - params.leftMargin == paddingLeft
                    else -> pageLayout.getDecoratedTop(child) - params.topMargin == paddingTop
                }
                // A short final row can be clamped below the start boundary; its whole Retry
                // surface is already inside the reading interval, so do not repeatedly realign it.
                val visibleShortTail = !value.horizontal && index == value.count - 1 && child != null &&
                    child.top >= paddingTop && child.bottom <= height - paddingBottom && !canScrollVertically(1)
                if (!aligned && !visibleShortTail) pageLayout.scrollToPositionWithOffset(index, 0)
            }
            return
        }
        if (requested.fraction < 0f && index !in value.images) return
        if (requested.fraction <= 0f && !placingJump) pendingPlacement = null
        val extent = pageExtent(index, value)
        val viewport = if (value.horizontal) width.toFloat() else (height - paddingTop - paddingBottom).toFloat()
        val requestedOffset = if (requested.fraction < 0f) {
            val along = nativePageCrossCenter(requested.viewport, (requested.viewport.rotation + if (value.horizontal) 0 else 3) % 4)
            (along * extent - viewport / 2f).coerceAtLeast(0f).roundToInt()
        } else (requested.fraction * (extent + pageGap(index, value))).roundToInt()
        val offset = if (value.horizontal && extent <= width) 0 else requestedOffset
        if (requested.fraction > 0f || placingJump) {
            val geometry = PlacementGeometry(width, height,
                ReaderSelectionToolbarInsets(paddingLeft, paddingTop, paddingRight, paddingBottom),
                value.count, value.horizontal, layoutDirection, pageLayout.reverseLayout, value.aspects[index], pose, extent, offset)
            // Pixel/detail publications do not issue another layout command. Changed geometry
            // gets a distinct token so an older traversal cannot commit the newer placement.
            if (pendingPlacementCommit == geometry) return
            pendingPlacementCommit = geometry
        }
        preservePlacedAnchor = true
        // Center a short Go target on the reading probe where the document has enough runway.
        val jumpInset = if (placingJump)
            (viewport / 3f - extent / 2f).roundToInt().coerceAtLeast(0) else 0
        placePageAt(index, (if (value.horizontal) 0 else paddingTop) + jumpInset - offset,
            extent.roundToInt(), value)
    }

    /** LinearLayoutManager takes a logical start offset; camera coordinates are physical. */
    private fun placePageAt(index: Int, origin: Int, itemExtent: Int, value: NativeReaderPagesState) {
        val offset = when {
            !value.horizontal -> origin - paddingTop
            routeMeasuresFit && pageLayout.reverseLayout != (layoutDirection == View.LAYOUT_DIRECTION_RTL) ->
                width - paddingRight - origin - itemExtent - pageGap(index, value)
            else -> origin
        }
        pageLayout.scrollToPositionWithOffset(index, offset)
    }

    private fun pageExtent(index: Int, value: NativeReaderPagesState): Float {
        val image = pageImageExtent(index, value)
        return if (value.horizontal) max(width.coerceAtLeast(1).toFloat(), image) else image
    }

    private fun pageGap(index: Int, value: NativeReaderPagesState): Int = if (index + 1 < value.count) gap else 0

    private fun pageImageExtent(index: Int, value: NativeReaderPagesState): Float {
        val referenceHeight = if (value.horizontal) fitHeight(height) else height.coerceAtLeast(1)
        return nativePageImageExtent(width.coerceAtLeast(1).toFloat(), referenceHeight.toFloat(),
            value.aspects[index] ?: 1.4142135f, pose, value.horizontal, 16f * resources.displayMetrics.density)
    }

    private fun overviewMatches(saved: NativeReaderPageCheckpoint, before: NativeReaderPagesState?, after: NativeReaderPagesState): Boolean =
        after.active && overviewCompatible(saved, before, after)

    private fun overviewCompatible(saved: NativeReaderPageCheckpoint, before: NativeReaderPagesState?, after: NativeReaderPagesState): Boolean =
        saved.identity == after.identity && saved.revision == after.positionRevision &&
            before != null && before.count == after.count && saved.page in 0 until after.count && saved.page in after.images &&
            before.aspects[saved.page] == after.aspects[saved.page] &&
            before.images[saved.page]?.crop == after.images[saved.page]?.crop &&
            before.viewport.zoom == after.viewport.zoom && before.viewport.rotation == after.viewport.rotation

    private fun overviewAnchor(saved: NativeReaderPageCheckpoint) = SourceAnchor(saved.page,
        PointF(saved.sourceX, saved.sourceY),
        paddingLeft + saved.focusX * (width - paddingLeft - paddingRight),
        paddingTop + saved.focusY * (height - paddingTop - paddingBottom))

    private fun clearOverviewReturn() {
        overviewReturn = null
        if (pendingOverviewReturn != null) {
            pendingOverviewReturn = null
            pendingSourceAnchor = null
            pendingModeSettlement = null
        }
    }

    private fun clearCheckpoint(forInput: Boolean = false) {
        if (forInput) {
            if (pendingSourceAnchor?.awaitFrame == true) {
                pendingSourceAnchor = null
                pendingModeSettlement = null
            }
            jumpPage = null
            restoredFocus = null
            clearOverviewReturn()
        }
        if (forInput && sourceCheckpoint != null) preservePlacedAnchor = false
        sourceCheckpoint = null
        checkpointPlacementPending = false
    }

    private fun checkpointMatches(saved: NativeReaderPageCheckpoint, value: NativeReaderPagesState): Boolean =
        saved.identity == value.identity && saved.revision == value.positionRevision &&
            saved.anchorPage == value.page && saved.anchorFraction == value.fraction &&
            saved.anchorPage in 0 until value.count && saved.anchorFraction in 0f..1f &&
            saved.horizontal == value.horizontal && saved.viewport == value.viewport.normalized() &&
            saved.viewport == saved.viewport.normalized() && saved.page in 0 until value.count &&
            saved.sourceX in 0f..1f && saved.sourceY in 0f..1f && saved.focusX in 0f..1f && saved.focusY in 0f..1f

    /** Save only the current placed raster, never a placeholder or a pending navigation command. */
    fun saveCheckpoint(anchorPage: Int = state?.page ?: -1, anchorFraction: Float = state?.fraction ?: Float.NaN): NativeReaderPageCheckpoint? {
        val value = state ?: return null
        if (disposed || anchorPage != value.page || anchorFraction != value.fraction) return null
        sourceCheckpoint?.takeIf { checkpointMatches(it, value) }?.let { return it }
        return captureCheckpoint(width, height)
    }

    fun restoreCheckpoint(saved: NativeReaderPageCheckpoint) {
        if (disposed) return
        sourceCheckpoint = saved
        checkpointPlacementPending = true
    }

    /** A Notes layout change should keep the observed terminal edge, not a probe above it. */
    fun preserveTerminalPageForNotesResize(identity: Long) {
        val value = state ?: return
        if (!value.active || value.identity != identity || !callbacks.allowed(identity) || value.horizontal ||
            !isShown || isLayoutRequested || !canScrollVertically(-1) || canScrollVertically(1) ||
            currentReadingPage() != value.count - 1) return
        val saved = captureCheckpoint(width, height, terminalEdge = true) ?: return
        restoreCheckpoint(saved)
    }

    private fun captureCheckpoint(viewWidth: Int, viewHeight: Int,
        terminalEdge: Boolean = false): NativeReaderPageCheckpoint? {
        val value = state ?: return null
        if (disposed || gesture || coasting || scrollState != SCROLL_STATE_IDLE ||
            pendingPlacement != null || pendingSearchPlacement != null || presentationStep != null ||
            pendingModeSettlement != null || isComputingLayout || hasPendingAdapterUpdates() ||
            viewWidth <= paddingLeft + paddingRight || viewHeight <= paddingTop + paddingBottom ||
            value.page !in 0 until value.count || value.fraction !in 0f..1f || pose != value.viewport.normalized()) return null
        val first = pageLayout.findFirstVisibleItemPosition()
        val firstChild = pageLayout.findViewByPosition(first)
        val finalChild = pageLayout.findViewByPosition(value.count - 1)
        // View already exposes its new size in onSizeChanged; classify the old child frame
        // against the old reading interval instead of querying new-size scroll metrics.
        val completed = !value.horizontal && finalChild != null && firstChild != null &&
            (first > 0 || firstChild.top < paddingTop) && finalChild.top < viewHeight - paddingBottom &&
            finalChild.bottom <= viewHeight - paddingBottom
        val page = placedReadingPage(value, completed, viewWidth, viewHeight, first)
        if (terminalEdge && (!completed || page != value.count - 1)) return null
        val child = pageLayout.findViewByPosition(page) as? PageView ?: return null
        val geometry = child.geometry() ?: return null
        val source = geometry.source
        val corners = listOf(geometry.itemAt(source.left, source.top), geometry.itemAt(source.right, source.top),
            geometry.itemAt(source.left, source.bottom), geometry.itemAt(source.right, source.bottom))
        if (corners.any { !it.x.isFinite() || !it.y.isFinite() } || !geometry.fullHeight.isFinite() || geometry.fullHeight <= 0f) return null
        val visible = RectF(child.left + corners.minOf { it.x }, child.top + corners.minOf { it.y },
            child.left + corners.maxOf { it.x }, child.top + corners.maxOf { it.y })
        val readingTop = if (value.horizontal) presentationFitTop else paddingTop
        val readingBottom = viewHeight - if (value.horizontal) presentationFitBottom else paddingBottom
        if (!visible.intersect(paddingLeft.toFloat(), readingTop.toFloat(),
                (viewWidth - paddingRight).toFloat(), readingBottom.toFloat())) return null
        // Follow the reader's current-page policy, including the final-page end clamp.
        // The point must lie on its visible image, not on an adjacent tail or inter-page gap.
        val readingWidth = viewWidth - paddingLeft - paddingRight
        val readingHeight = readingBottom - readingTop
        val x = (paddingLeft + readingWidth / if (value.horizontal) 3f else 2f).coerceIn(visible.left, visible.right)
        val y = if (terminalEdge) {
            val edge = (viewHeight - paddingBottom).toFloat()
            if (kotlin.math.abs(visible.bottom - edge) > 1f) return null
            visible.bottom
        } else (readingTop + readingHeight / if (value.horizontal) 2f else 3f).coerceIn(visible.top, visible.bottom)
        val point = geometry.sourceAt(x - child.left, y - child.top)
        if (!point.x.isFinite() || !point.y.isFinite() || point.x !in source.left..source.right || point.y !in source.top..source.bottom) return null
        return NativeReaderPageCheckpoint(value.identity, value.positionRevision, value.page, value.fraction,
            value.horizontal, pose, page, point.x, point.y / geometry.fullHeight,
            (x - paddingLeft) / readingWidth, if (terminalEdge) 1f else (y - readingTop) / readingHeight)
    }

    /** One projection per actual resize/restore; ordinary bitmap binds never reissue it. */
    private fun applyCheckpoint(measuredFrame: Boolean = false): Boolean {
        if (!checkpointPlacementPending) return false
        val saved = sourceCheckpoint ?: return false
        val value = state ?: return true
        if (!checkpointMatches(saved, value) || pendingSearchPlacement != null || presentationStep != null || gesture || coasting) {
            clearCheckpoint(); return false
        }
        if (saved.page in value.failedPages && saved.page !in value.images) {
            clearCheckpoint()
            if (pendingPlacement == null) pendingPlacement = value
            return false
        }
        if (!value.active || width <= paddingLeft + paddingRight || height <= paddingTop + paddingBottom ||
            value.aspects[saved.page]?.let { it.isFinite() && it > 0f } != true || saved.page !in value.images) return true
        if (value.horizontal && routeMeasuresFit && !measuredFrame) {
            requestLayout()
            return true
        }
        val geometry = projectedPageGeometry(saved.page, value) ?: return true
        val sourceY = saved.sourceY * geometry.fullHeight
        if (saved.sourceX !in geometry.source.left..geometry.source.right || sourceY !in geometry.source.top..geometry.source.bottom) {
            clearCheckpoint()
            if (pendingPlacement == null) pendingPlacement = value
            return false
        }
        val anchor = SourceAnchor(saved.page, PointF(saved.sourceX, saved.sourceY),
            paddingLeft + saved.focusX * (width - paddingLeft - paddingRight),
            if (value.horizontal) presentationFitTop + saved.focusY * fitHeight(height)
            else paddingTop + saved.focusY * (height - paddingTop - paddingBottom))
        checkpointPlacementPending = false
        pendingModeSettlement = null
        if (!restoreSourceAnchor(anchor, value, publishViewport = false)) {
            checkpointPlacementPending = true
            return true
        }
        // Publish only after the retained intent matches the projected pose: callback rebinds
        // must neither discard it nor apply it twice. The numeric top anchor stays untouched.
        sourceCheckpoint = saved.copy(viewport = pose)
        callbacks.viewport(value.identity, pose)
        return true
    }

    private data class SourceAnchor(val page: Int, val point: PointF, val focusX: Float, val focusY: Float,
        val awaitFrame: Boolean = false)

    private fun projectedPageGeometry(index: Int, value: NativeReaderPagesState): NativePageGeometry? {
        val extent = pageExtent(index, value).roundToInt()
        return itemGeometry(value.images[index]?.crop ?: RectF(0f, 0f, 1f, 1f),
            value.aspects[index] ?: 1.4142135f,
            if (value.horizontal) extent.toFloat() else width.toFloat(),
            if (value.horizontal) height else extent, value.horizontal)
    }

    private fun itemGeometry(crop: RectF, aspect: Float, itemWidth: Float, itemHeight: Int,
        horizontal: Boolean): NativePageGeometry? {
        if (itemHeight <= 0) return null
        return nativeCanonicalPageGeometry(crop, aspect, itemWidth,
            (if (horizontal) fitHeight(itemHeight) else itemHeight).toFloat(), pose, horizontal,
            if (horizontal) 16f * resources.displayMetrics.density else 0f,
            originY = if (horizontal) presentationFitTop.toFloat() else 0f)
    }

    private fun captureSourceAnchor(viewWidth: Int = width, viewHeight: Int = height, preferredPage: Int? = null,
        readingProbe: Boolean = false): SourceAnchor? {
        val value = state ?: return null
        val pivot = activeZoom?.pivot
        val x = pivot?.x ?: if (gesture) lastX else viewWidth / 2f
        val y = pivot?.y ?: if (gesture) lastY else if (value.horizontal) presentationFitTop + fitHeight(viewHeight) / 2f
            else paddingTop + (viewHeight - paddingTop - paddingBottom) / (if (readingProbe) 3f else 2f)
        val child = preferredPage?.let { pageLayout.findViewByPosition(it) as? PageView }
            ?: (0 until childCount).mapNotNull { getChildAt(it) as? PageView }.minByOrNull {
            if (value.horizontal) maxOf(it.left - x, x - it.right, 0f) else maxOf(it.top - y, y - it.bottom, 0f)
        } ?: return null
        val geometry = child.geometry() ?: return null
        val source = geometry.sourceAt(x - child.left, y - child.top)
        if (preferredPage != null && (source.x !in geometry.source.left..geometry.source.right ||
            source.y !in geometry.source.top..geometry.source.bottom)) return null
        return SourceAnchor(child.index, PointF(source.x, source.y / geometry.fullHeight), x, y)
    }

    /** Reproject the actual visible source point before changing layout geometry. */
    private fun restoreSourceAnchor(anchor: SourceAnchor, value: NativeReaderPagesState, publishViewport: Boolean = true,
        preserveCrossCenter: Boolean = false): Boolean {
        if (anchor.page !in 0 until value.count || width <= 0 || height <= 0) return false
        val extent = pageExtent(anchor.page, value).roundToInt().toFloat()
        val before = projectedPageGeometry(anchor.page, value) ?: return false
        val sourcePoint = PointF(anchor.point.x, anchor.point.y * before.fullHeight)
        if (!preserveCrossCenter) {
            val projected = before.itemAt(sourcePoint.x, sourcePoint.y)
            val crossRotation = (pose.rotation + if (value.horizontal) 3 else 0) % 4
            val axis = if (value.horizontal) fitHeight(height).toFloat() else width.toFloat()
            val rotatedSide = if ((pose.rotation % 2 != 0) == value.horizontal) before.source.width() else before.source.height()
            val crossExtent = rotatedSide * before.scale
            val half = min(.5f, axis / (2f * crossExtent))
            val current = nativePageCrossCenter(pose, crossRotation).coerceIn(half, 1f - half)
            val displacement = if (value.horizontal) projected.y - anchor.focusY else projected.x - anchor.focusX
            val next = (current + displacement / crossExtent).coerceIn(half, 1f - half)
            pose = when (crossRotation) {
                1 -> pose.copy(centerY = 1f - next)
                2 -> pose.copy(centerX = 1f - next)
                3 -> pose.copy(centerY = next)
                else -> pose.copy(centerX = next)
            }
        }
        val mapped = (projectedPageGeometry(anchor.page, value) ?: return false).itemAt(sourcePoint.x, sourcePoint.y)
        var origin = if (value.horizontal) (anchor.focusX - mapped.x).toDouble() else (anchor.focusY - mapped.y).toDouble()
        if (value.horizontal) origin = origin.coerceIn(-(extent - width).coerceAtLeast(0f).toDouble(), 0.0)
        else {
            if (anchor.page == 0) origin = minOf(origin, paddingTop.toDouble())
            origin = clampGestureTail(anchor.page, origin, value)
        }
        pendingPlacement = null
        pendingSourceAnchor = if (anchor.awaitFrame) anchor.copy(awaitFrame = false) else anchor
        gestureAxisPage = if (gesture) anchor.page else RecyclerView.NO_POSITION
        gestureAxisOrigin = origin
        placePageAt(anchor.page, origin.roundToInt(), extent.toInt(), value)
        if (publishViewport) callbacks.viewport(value.identity, pose)
        return true
    }

    private fun readingPageView(viewWidth: Int = width, viewHeight: Int = height): PageView? {
        val value = state ?: return null
        val probe = if (value.horizontal) viewWidth / 3f else paddingTop + (viewHeight - paddingTop - paddingBottom) / 3f
        return nearestAttachedPage(probe, value.horizontal)
    }

    private fun nearestAttachedPage(probe: Float, horizontal: Boolean): PageView? {
        var nearest: PageView? = null
        var bestDistance = 0f
        for (i in 0 until childCount) {
            val child = getChildAt(i) as? PageView ?: continue
            val start = if (horizontal) child.left.toFloat() else child.top.toFloat()
            val end = if (horizontal) child.right.toFloat() else child.bottom.toFloat()
            val distance = maxOf(start - probe, probe - end, 0f)
            if (nearest == null || distance.compareTo(bestDistance) < 0) {
                nearest = child
                bestDistance = distance
            }
        }
        return nearest
    }

    private fun cancelAccessibilityProjection() {
        accessibilityProjection = null
        accessibilityJob?.cancel()
        accessibilityJob = null
    }

    private fun refreshAccessibleExcerpts(value: NativeReaderPagesState) {
        if (state !== value) return
        for (i in 0 until childCount) (getChildAt(i) as? PageView)?.refreshAccessibleExcerpt(value)
    }

    private fun clearAccessibleExcerpts() {
        removeCallbacks(projectAfterLayout)
        for (i in 0 until childCount) (getChildAt(i) as? PageView)?.clearAccessibleExcerpt()
    }

    private fun publishVisible() {
        val value = state ?: return
        // Revoke stale speech even during motion or before a placement/demand early return.
        refreshAccessibleExcerpts(value)
        val checkpoint = sourceCheckpoint
        if (checkpointPlacementPending && checkpoint != null && checkpointMatches(checkpoint, value)) {
            callbacks.visiblePages(value.identity, checkpoint.page..checkpoint.page)
            return
        }
        val requested = pendingPlacement
        if (requested != null && (requested.fraction > 0f || jumpPage == requested.page) && value.count > 0 &&
            requested.identity == value.identity && requested.positionRevision == value.positionRevision) {
            // Placeholder rows must not replace the target's render demand before its aspect
            // arrives. The existing request owns one bounded target until placement or input wins.
            val target = requested.page.coerceIn(0, value.count - 1)
            callbacks.visiblePages(value.identity, target..target)
            if (pendingPlacement === requested && state?.identity == value.identity &&
                state?.positionRevision == value.positionRevision) callbacks.pendingCurrentPage(value.identity, target)
            return
        }
        val first = pageLayout.findFirstVisibleItemPosition()
        val last = pageLayout.findLastVisibleItemPosition()
        if (first < 0 || last < first) return
        val measuredDemand = callbacks.measuredPageDemand
        if (measuredDemand == null) callbacks.visiblePages(value.identity, first..last)
        val current = currentReadingPage()
        val displayed = value.active && isShown && isAttachedToWindow && width > 0 && height > 0 &&
            pendingPlacement == null && !hasPendingAdapterUpdates()
        if (measuredDemand != null) measuredDemand(value.identity, first..last, current, displayed)
        else if (displayed) callbacks.currentPage(value.identity, current)
        else callbacks.pendingCurrentPage(value.identity, current)
        if (state === value) captureSettledJump(value)
        projectAccessibleText(value, first..last)
    }

    private fun projectAccessibleText(value: NativeReaderPagesState, visible: IntRange) {
        if (state !== value) return
        refreshAccessibleExcerpts(value)
        if (!value.accessiblePageText || !value.active || disposed || !isAttachedToWindow ||
            gesture || coasting || scrollState != SCROLL_STATE_IDLE ||
            isComputingLayout || hasPendingAdapterUpdates() || accessibilityJob?.isActive == true) return
        // Consume available metadata before asking for another page that could evict it.
        // Ordinary text-only binds leave this batch alive; each row validates its own slot.
        val pages = (0 until childCount).mapNotNull { i ->
            val child = getChildAt(i) as? PageView ?: return@mapNotNull null
            val excerpt = child.accessibleExcerpt ?: return@mapNotNull null
            val text = value.text[child.index] ?: return@mapNotNull null
            if (excerpt.projected) return@mapNotNull null
            excerpt.source = WeakReference(text)
            AccessiblePageProjection(child, excerpt, text)
        }
        if (pages.isEmpty()) {
            for (i in 0 until childCount) {
                if (state !== value) return
                val child = getChildAt(i) as? PageView ?: continue
                val excerpt = child.accessibleExcerpt ?: continue
                if (child.index in visible && child.index !in value.text && !excerpt.projected)
                    callbacks.requestVisiblePageText(value.identity, child.index)
            }
            return
        }
        val projection = Any()
        accessibilityProjection = projection
        accessibilityJob = scope.launch {
            try {
                val descriptions = withContext(Dispatchers.Default) {
                    pages.map { page ->
                        nativeAccessiblePageExcerpt(page.text, page.excerpt.key.regions)?.let {
                            accessiblePageDescription(page.excerpt.key.index, page.text.scope, it)
                        }
                    }
                }
                val current = state
                if (accessibilityProjection === projection && !disposed && isAttachedToWindow &&
                    current != null && current.active && current.accessiblePageText &&
                    !gesture && !coasting && scrollState == SCROLL_STATE_IDLE &&
                    !isComputingLayout && !hasPendingAdapterUpdates()) {
                    pages.forEachIndexed { at, page ->
                        val child = page.view
                        // Missing source means eviction, not changed ownership. A different
                        // source replaces the slot synchronously, even if it is later evicted.
                        child.refreshAccessibleExcerpt(current)
                        if (child.accessibleExcerpt === page.excerpt &&
                            child.accessibleExcerptKey(current) == page.excerpt.key &&
                            (current.text[child.index] == null || current.text[child.index] === page.text)) {
                            page.excerpt.projected = true
                            page.excerpt.description = descriptions[at]
                            child.refreshAccessibleExcerpt(current)
                        }
                    }
                }
                if (accessibilityProjection === projection) {
                    accessibilityProjection = null
                    accessibilityJob = null
                    // Drive the next finite batch/missing row after releasing this job's ownership.
                    publishVisible()
                }
            } finally {
                // A cancelled predecessor must not clear or restart a newer batch.
                if (accessibilityProjection === projection) {
                    accessibilityProjection = null
                    accessibilityJob = null
                }
            }
        }
    }

    private fun currentReadingPage(): Int {
        val value = state ?: return RecyclerView.NO_POSITION
        val finalChild = pageLayout.findViewByPosition(value.count - 1)
        val completed = !value.horizontal && canScrollVertically(-1) && !canScrollVertically(1) &&
            finalChild != null && finalChild.top < height - paddingBottom && finalChild.bottom <= height - paddingBottom
        return placedReadingPage(value, completed, width, height, pageLayout.findFirstVisibleItemPosition())
    }

    private fun placedReadingPage(value: NativeReaderPagesState, completed: Boolean, viewWidth: Int,
        viewHeight: Int, first: Int): Int {
        val probePage = readingPageView(viewWidth, viewHeight)?.index ?: first
        val selected = jumpPage ?: restoredFocus
        val row = selected?.let(pageLayout::findViewByPosition)
        if (!value.horizontal && selected != null && selected in value.images && row != null && row.height > 0 && row.top >= paddingTop &&
            row.bottom <= viewHeight - paddingBottom) {
            // A fresh Go can focus any fully displayed row. A reopened row only breaks an end-clamp
            // tie when the restored geometry independently puts it at the center or reading probe.
            val middle = paddingTop + (viewHeight - paddingTop - paddingBottom) / 2
            val wholeDeckVisible = first == 0 && pageLayout.findViewByPosition(0)?.top?.let { it >= paddingTop } == true &&
                pageLayout.findViewByPosition(value.count - 1)?.bottom?.let { it <= viewHeight - paddingBottom } == true
            if (jumpPage != null || wholeDeckVisible || completed && (middle in row.top until row.bottom || selected == probePage))
                return selected
        }
        return if (completed) value.count - 1 else probePage
    }

    private fun publishRegions() {
        val value = state ?: return
        if (disposed || !value.active || gesture || coasting || scrollState != SCROLL_STATE_IDLE) return
        val regions = linkedMapOf<Int, PageRegion>()
        for (i in 0 until childCount) {
            val child = getChildAt(i) as? PageView ?: continue
            child.visibleRegion()?.let { regions[child.index] = it }
            if (regions.size == 2) break
        }
        callbacks.visibleRegions(value.identity, regions)
    }

    private fun publishPosition(finish: Boolean) {
        val value = state ?: return
        if (pendingPlacement != null || pendingSearchPlacement != null || preservePlacedAnchor ||
            sourceCheckpoint?.let { checkpointMatches(it, value) } == true) {
            if (finish) callbacks.gestureEnd(value.identity)
            return
        }
        publishPlacedPosition(value, finish)
    }

    private fun captureSettledJump(value: NativeReaderPagesState) {
        val target = jumpPage ?: return
        if (disposed || !value.active || !callbacks.allowed(value.identity) || value.horizontal || !isShown || !searchLayoutReady() ||
            pendingPlacement != null || checkpointPlacementPending || pendingSearchPlacement != null ||
            scrollState != SCROLL_STATE_IDLE || gesture || coasting || target !in value.images) return
        val row = pageLayout.findViewByPosition(target) ?: return
        if (row.height > 0 && row.top >= paddingTop && row.bottom <= height - paddingBottom &&
            pageLayout.findFirstVisibleItemPosition() in value.aspects) publishPlacedPosition(value, finish = true, settledJump = true)
    }

    private fun publishPlacedPosition(value: NativeReaderPagesState, finish: Boolean, settledJump: Boolean = false) {
        val index = pageLayout.findFirstVisibleItemPosition()
        val child = pageLayout.findViewByPosition(index) ?: return
        // A newer zoom pose can precede layout; pair this offset with the same placed frame.
        val extent = if (value.horizontal) child.width else child.height
        if (extent <= 0) {
            if (finish) callbacks.gestureEnd(value.identity)
            return
        }
        val offset = if (value.horizontal) -child.left else paddingTop - child.top
        val fraction = (offset / (extent.toFloat() + pageGap(index, value))).coerceIn(0f, 1f)
        if (settledJump) {
            val previous = settledJumpPosition
            if (previous?.first == index && previous.second == fraction) return
            callbacks.currentPage(value.identity, jumpPage ?: return)
            if (state?.identity != value.identity || !callbacks.allowed(value.identity) ||
                state?.positionRevision != value.positionRevision) return
            settledJumpPosition = index to fraction
        }
        callbacks.position(value.identity, index, fraction)
        if (finish) callbacks.gestureEnd(value.identity)
    }

    /** Keep one explicit reveal until its target layout is ready, or newer input cancels it. */
    private fun cancelSearchPlacement() {
        pendingSearchPlacement?.let { handledSearch = it.match }
        pendingSearchPlacement = null
        removeCallbacks(requestSearchPlacement)
    }

    private fun scheduleSearchPlacement() {
        val request = pendingSearchPlacement ?: return
        val value = state ?: return
        if (request.queued || disposed || !value.active || !callbacks.allowed(value.identity) ||
            width <= 0 || height <= 0 || request.match.page !in value.images) return
        request.queued = true
        post(requestSearchPlacement)
    }

    private fun currentSearchPlacement(request: SearchPlacement): Boolean = state?.let { value ->
        !disposed && request.identity == value.identity && request.positionRevision == value.positionRevision &&
            request.match == currentHighlight(value) && value.active && callbacks.allowed(value.identity)
    } == true

    private fun searchLayoutReady(): Boolean = isAttachedToWindow && !isLayoutSuppressed &&
        !isLayoutRequested && !isComputingLayout && !hasPendingAdapterUpdates()

    private fun placeSearch(request: SearchPlacement) {
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request) || !searchLayoutReady()) return
        cancelPresentationStep()
        stopCoast()
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request) || !searchLayoutReady()) return
        val value = state ?: return
        val match = request.match
        val child = pageLayout.findViewByPosition(match.page) ?: return
        if (match.page !in 0 until value.count || match.boxes.isEmpty()) {
            cancelSearchPlacement()
            return
        }
        val image = value.images[match.page] ?: return
        val crop = image.crop ?: RectF(0f, 0f, 1f, 1f)
        if (!crop.left.isFinite() || !crop.top.isFinite() || !crop.right.isFinite() || !crop.bottom.isFinite() ||
            crop.width() <= 0f || crop.height() <= 0f) {
            cancelSearchPlacement()
            return
        }
        val x = (match.boxes.minOf { it.left } + match.boxes.maxOf { it.right }) / 2f
        val y = (match.boxes.minOf { it.top } + match.boxes.maxOf { it.bottom }) / 2f
        pose = pose.copy(centerX = ((x - crop.left) / crop.width()).coerceIn(0f, 1f),
            centerY = ((y - crop.top) / crop.height()).coerceIn(0f, 1f))
        // Persist the same cross-axis pose used to draw the hit. At fit, an off-centre
        // source match cannot pan the page; a later inset restore must not change its pose.
        projectedPageGeometry(match.page, value)?.let { geometry ->
            pose = nativePageCanonicalCrossPose(pose, geometry,
                (if (value.horizontal) fitHeight(height) else width).toFloat(), value.horizontal)
        }
        val along = nativePageCrossCenter(pose, (pose.rotation + if (value.horizontal) 0 else 3) % 4)
        val extent = pageExtent(match.page, value)
        val viewport = if (value.horizontal) width.toFloat() else (height - paddingTop - paddingBottom).toFloat()
        val imageExtent = pageImageExtent(match.page, value)
        val point = if (value.horizontal) (extent - imageExtent) / 2f + along * imageExtent else along * extent
        val offset = (point - viewport / 2f).coerceIn(0f, (extent - viewport).coerceAtLeast(0f))
        selection?.clear()
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request) || !searchLayoutReady()) return
        pendingPlacement = null
        pendingSourceAnchor = null
        preservePlacedAnchor = false
        // The coarse page jump has laid out the target. Fine reveal is synchronous, so cancelling
        // our request never leaves an unowned LayoutManager scroll waiting for a future layout.
        if (value.horizontal) {
            // Match LinearLayoutManager's resolved start/end anchor, including RTL.
            val fromEnd = pageLayout.reverseLayout != (layoutDirection == View.LAYOUT_DIRECTION_RTL)
            val params = child.layoutParams as LayoutParams
            val dx = if (fromEnd) pageLayout.getDecoratedRight(child) + params.rightMargin -
                (width - paddingRight) - offset.roundToInt()
                else pageLayout.getDecoratedLeft(child) - params.leftMargin - paddingLeft + offset.roundToInt()
            scrollBy(dx, 0)
        } else scrollBy(0, child.top - paddingTop + offset.roundToInt())
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request) || !searchLayoutReady()) return
        // These callbacks persist the completed reveal; their layout requests do not replay it.
        callbacks.viewport(value.identity, pose)
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request)) return
        callbacks.position(value.identity, match.page, offset / (extent + pageGap(match.page, value)))
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request)) return
        callbacks.currentPage(value.identity, match.page)
        if (pendingSearchPlacement !== request || !currentSearchPlacement(request)) return
        handledSearch = match
        pendingSearchPlacement = null
        invalidateChildren()
    }

    private fun FontTouch.matches(event: MotionEvent) = downTime == event.downTime && deviceId == event.deviceId

    private fun RetryTouch.current(value: NativeReaderPagesState) = !cancelled && identity == value.identity &&
        page.parent === this@NativeReaderPages && page.index == index && index in value.failedPages &&
        bounds == page.retryBounds() && page.retryAvailable() && value.active && callbacks.allowed(identity)

    private fun cancelRetryTouch() {
        val pending = retryTouch ?: retryHandoff ?: retryStarting ?: return
        if (pending.cancelled) return
        val locallyOwned = retryStarting === pending
        pending.cancelled = true
        retryTouch = null
        retryHandoff = null
        retiredRetryTouch = FontTouch(pending.identity, pending.down.downTime, pending.down.deviceId)
        pending.page.cancelRetryInput()
        if (retryPageTouch?.matches(pending.down) == true) retryPageTouch = null
        fontTouch?.takeIf { it.matches(pending.down) }?.let { retireFontTouch(it) }
        // An in-flight handoff owns its event locally until its finally block.
        if (!locallyOwned) pending.down.recycle()
    }

    /** Called after root DOWN dispatch. A real control can win without traversing pages. */
    internal fun cancelPendingPresentationBandTap() {
        if (pendingPresentationTap == null) return
        cancelTapTracking()
        tapRevealed = false
    }

    private fun presentationArtTap(event: MotionEvent): PresentationTap? {
        val value = state ?: return null
        val window = windowToken ?: return null
        if (!hasPresentationBands || !isLaidOut || disposed || !value.active ||
            !callbacks.allowed(value.identity) || !isShown || !hasWindowFocus() || event.pointerCount != 1) return null
        val page = findChildViewUnder(event.x, event.y) as? PageView ?: return null
        val geometry = page.geometry() ?: return null
        val source = geometry.sourceAt(event.x - page.left, event.y - page.top)
        if (!geometry.source.contains(source.x, source.y)) return null
        getLocationInWindow(tapWindowLocation)
        return PresentationTap(value.identity, value.positionRevision, window, event.deviceId, page, page.index,
            page.left, page.top, tapWindowLocation[0], tapWindowLocation[1], geometry)
    }

    private fun hitsPageControl(event: MotionEvent): Boolean {
        val page = findChildViewUnder(event.x, event.y) as? PageView ?: return false
        val x = event.x - page.left
        val y = event.y - page.top
        if (page.retryAvailable() && page.retryHit(x, y)) return true
        val selected = selection?.rangeOn(page.index) ?: return false
        return page.handleAt(x, y, selected) != null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelRetryTouch()
            retiredRetryTouch = null
            retryPageTouch = null
            val inBand = inPresentationBand(event.y)
            val pending = pendingPresentationTap
            if (inBand || pending != null) {
                if (inBand && (!isShown || !hasWindowFocus() ||
                        state?.let { it.active && callbacks.allowed(it.identity) } != true)) {
                    cancelPendingPresentationBandTap()
                    return false
                }
                val freeBottom = inBand && !presentationBandsExposed && inFreePresentationBottom(event.x, event.y)
                if (inBand && clippedPresentation && paintBehindPresentationDock && event.y >= displayBottom && !freeBottom) {
                    // Even a pending double tap cannot start under the now-visible dock or a system overlay.
                    cancelPendingPresentationBandTap()
                    return false
                }
                val art = presentationArtTap(event)
                val control = hitsPageControl(event)
                if (pending != null && (art != pending || control || selection?.selection != null))
                    cancelPendingPresentationBandTap()
                if (inBand && !presentationBandsExposed && !freeBottom) {
                    if (pendingPresentationTap == null) return false
                    // Only the existing detector can accept its own pending second DOWN
                    // (including Android's minimum/maximum time and double-tap slop).
                    taps.onTouchEvent(event)
                    if (acceptedBandTapAnchor == null) {
                        cancelPendingPresentationBandTap()
                        return false
                    }
                } else {
                    if (inBand && art == null && !control) return false
                    pendingPresentationTap = null
                }
            }
        }
        try {
            val handled = super.dispatchTouchEvent(event)
            // ViewGroup sends CANCEL to the old child on the interception event; it does
            // not deliver that same MOVE/POINTER_DOWN to this View's onTouchEvent. Seed the
            // existing page handler only after that cancellation has completed.
            val handoff = retryHandoff ?: return handled
            retryHandoff = null
            retryStarting = handoff
            // Remain retired if a synchronous callback invalidates this handoff before
            // page input starts; its remaining contacts must not pan a replacement owner.
            retiredRetryTouch = FontTouch(handoff.identity, event.downTime, event.deviceId)
            try {
                val value = state
                if (disposed || value == null || !handoff.current(value)) return handled
                cancelZoom()
                requestFocus()
                cancelKeyboardReveal()
                gestureAxisPage = RecyclerView.NO_POSITION
                navigationPage = currentReadingPage()
                navigationMoved = false
                interruptedFling = null
                if (disposed || state?.let { handoff.current(it) } != true) return handled
                retiredRetryTouch = null
                retryPageTouch = FontTouch(value.identity, event.downTime, event.deviceId)
                val began = onTouchEvent(handoff.down)
                val continueGesture = began && !handoff.cancelled && state?.let { handoff.current(it) } == true &&
                    retryPageTouch?.identity == state?.identity && retryPageTouch?.matches(event) == true
                if (!continueGesture) cancelRetryTouch()
                // From here, movement belongs to the page. Its own viewport/row changes
                // must not invalidate the button press that has already been cancelled.
                retryStarting = null
                if (continueGesture)
                    onTouchEvent(event)
                return true
            } finally {
                if (retryStarting === handoff) retryStarting = null
                handoff.down.recycle()
            }
        } finally {
            if (acceptedBandTapAnchor != null) cancelPendingPresentationBandTap()
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                retryTouch?.takeIf { it.down.downTime == event.downTime && it.down.deviceId == event.deviceId }
                    ?.let { cancelRetryTouch() }
                if (retiredRetryTouch?.matches(event) == true) retiredRetryTouch = null
                if (retryPageTouch?.matches(event) == true) retryPageTouch = null
            }
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (retiredRetryTouch?.matches(event) == true) return true
        val value = state ?: return false
        if (!value.active || !callbacks.allowed(value.identity)) return false
        retryTouch?.let { pending ->
            if (!pending.current(value) || pending.down.downTime != event.downTime ||
                pending.down.deviceId != event.deviceId) {
                cancelRetryTouch()
                return true
            }
            val ending = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
            val stationary = event.pointerCount == 1 && event.getPointerId(0) == pending.down.getPointerId(0) &&
                kotlin.math.hypot(event.x - pending.down.x, event.y - pending.down.y) <= touchSlop
            if (event.actionMasked == MotionEvent.ACTION_CANCEL || stationary) {
                if (ending) {
                    retryTouch = null
                    pending.down.recycle()
                }
                return false
            }
            // A moved release cancels instead of inventing a page tap or a late fling.
            if (ending) { cancelRetryTouch(); return true }
            retryTouch = null
            retryHandoff = pending
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            retireWordReveal()
            cancelKeyboardReveal()
            cancelSearchPlacement()
            cancelPresentationStep()
            val page = findChildViewUnder(event.x, event.y) as? PageView
            if (event.pointerCount == 1 && page?.retryHit(event.x - page.left, event.y - page.top) == true &&
                page.retryAvailable()) {
                stopCoast()
                cancelTapTracking()
                retryTouch = RetryTouch(value.identity, page, page.index, MotionEvent.obtain(event), page.retryBounds())
                return false
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelZoom()
            val interrupted = captureInterruptedFling(value, event)
            val caughtPose = pose
            val retirement = coastRetirement + 1
            stopCoast()
            requestFocus()
            cancelKeyboardReveal() // Pointer focus must not trigger keyboard-only chrome reveal.
            interruptedFling = interrupted?.takeIf {
                coastRetirement == retirement && !coasting && zoomAnimator == null && pose == caughtPose &&
                    state?.let { current -> current.active && current.identity == it.owner &&
                        current.positionRevision == it.revision && current.horizontal == it.horizontal } == true
            }
            lastX = event.x; lastY = event.y
            gestureAxisPage = RecyclerView.NO_POSITION
            navigationPage = currentReadingPage()
            navigationMoved = false
            val page = findChildViewUnder(event.x, event.y) as? PageView
            val selected = page?.let { selection?.rangeOn(it.index) }
            val handle = if (page != null && selected != null) page.handleAt(event.x - page.left, event.y - page.top, selected) else null
            if (handle != null && page != null && selected != null) {
                val point = page.pointAt(event.x - page.left, event.y - page.top, allowOutside = true)
                if (point != null && selection?.beginHandle(handle, point.point, point.distanceScale) == true) {
                    val tip = page.handleAnchor(selected, handle)
                    if (tip != null) selectionGrabOffset.set(tip.x + page.left - event.x, tip.y + page.top - event.y)
                    else selectionGrabOffset.set(0f, 0f)
                    selectionPage = page.index
                    lastSelectionTarget = point
                    return true
                }
            }
        }
        if (event.pointerCount > 1 || pose.zoom > 1f) return true
        return super.onInterceptTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            // Wheel input has a physical pointer position but never sends a touch DOWN.
            if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && inPresentationBand(event.y) &&
                ((!presentationBandsExposed && !inFreePresentationBottom(event.x, event.y)) ||
                    presentationArtTap(event) == null)) return false
            if (state?.let { it.active && callbacks.allowed(it.identity) } == true) {
                clearCheckpoint(forInput = true)
                cancelSearchPlacement()
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (retryHandoff != null || retiredRetryTouch?.matches(event) == true) return true
        // If no child admitted DOWN, discard its pending offer and use ordinary page input.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && retryTouch != null) {
            val pending = retryTouch!!
            retryTouch = null
            pending.down.recycle()
        }
        val value = state ?: return false
        if (disposed || !value.active || !callbacks.allowed(value.identity)) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val admitted = FontTouch(value.identity, event.downTime, event.deviceId)
            val previous = fontTouch
            fontTouch = admitted
            if (previous != null && previous.identity != admitted.identity)
                callbacks.selectionInteraction(fontTouchOwner, false, previous.identity)
            if (fontTouch === admitted && (previous == null || previous.identity != admitted.identity))
                callbacks.selectionInteraction(fontTouchOwner, true, admitted.identity)
            if (fontTouch !== admitted || disposed || state?.identity != value.identity || state?.active != true ||
                !callbacks.allowed(value.identity) || retryStarting?.cancelled == true) {
                retireFontTouch(admitted)
                return false
            }
        }
        val endingTouch = fontTouch?.takeIf {
            (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) &&
                it.identity == value.identity && it.downTime == event.downTime && it.deviceId == event.deviceId
        }
        try {
            return handlePageTouch(event, value)
        } finally {
            retireFontTouch(endingTouch)
        }
    }

    private fun retireFontTouch(expected: FontTouch? = fontTouch) {
        if (expected == null || fontTouch !== expected) return
        fontTouch = null
        callbacks.selectionInteraction(fontTouchOwner, false, expected.identity)
    }

    private fun handlePageTouch(event: MotionEvent, value: NativeReaderPagesState): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            uninterruptedFitDrag = !value.horizontal && pose.zoom == 1f
        else if (event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_CANCEL)
            uninterruptedFitDrag = false
        if (event.pointerCount > 1 || event.actionMasked == MotionEvent.ACTION_CANCEL) interruptedFling = null
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelSearchPlacement()
            cancelPresentationStep()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) selectionPointerRetired = false
        stationaryWordPress?.let { press ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.pointerCount != 1 ||
                kotlin.math.hypot(event.x - press.point.x, event.y - press.point.y) > touchSlop) stationaryWordPress = null
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && selectionPage != null && !selectionPointerRetired) {
            // The scale detector owns the remaining contacts. Keep this touch out of tap and fling handling until UP.
            selectionPointerRetired = true
            removeCallbacks(scrollSelection)
            selection?.cancelDrag()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && selectionPage != null) cancelTapTracking()
        if (selectionPage == null && retryPageTouch?.matches(event) != true) {
            val anchor = acceptedBandTapAnchor
            if (anchor == null) taps.onTouchEvent(event)
            else {
                if (pendingPresentationTap != presentationArtTap(event)) {
                    cancelPendingPresentationBandTap()
                    return false
                }
                acceptedBandTapAnchor = null
                pendingPresentationTap = null
                doubleTapPage(anchor.x, anchor.y)
            }
        }
        scaleDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) resetVelocity()
        trackVelocity(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y; accumulatedX = 0f; accumulatedY = 0f; return true }
            MotionEvent.ACTION_MOVE -> {
                val selectedPage = selectionPage
                if (selectedPage != null) {
                    if (!selectionPointerRetired && stationaryWordPress == null)
                        updateSelectionPointer(event.x, event.y, selectedPage, release = false)
                } else if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX; val dy = event.y - lastY
                    accumulatedX += dx; accumulatedY += dy
                    var dragY = dy
                    var dragStartY = lastY
                    if (!gesture && kotlin.math.hypot(accumulatedX, accumulatedY) > touchSlop) {
                        // Fit-vertical rows follow the same first displacement whether the
                        // pointer reached slop in one MOVE or several smaller MOVEs.
                        if (uninterruptedFitDrag && !value.horizontal && pose.zoom == 1f) {
                            dragY = accumulatedY
                            dragStartY = event.y - dragY
                        }
                        clearCheckpoint(forInput = true)
                        cancelPendingPlacement()
                        gesture = true
                        notifyZoomAnimation(value.identity, true)
                    }
                    if (gesture) {
                        navigationMoved = true
                        transform(lastX, dragStartY, dx, dragY, 1f, singlePointerDrag = true,
                            ownedDrag = fontTouch?.takeIf { it.matches(event) })
                    }
                    lastX = event.x; lastY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val controller = selection
                val press = stationaryWordPress
                val page = selectionPage
                stationaryWordPress = null
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) selection?.cancelDrag()
                else if (!selectionPointerRetired && page != null) {
                    if (controller != null && press?.generation == controller.selectionGeneration) {
                        val row = pageLayout.findViewByPosition(page) as? PageView
                        if (row != null) {
                            releasedWord = ReleasedWord(controller, press.generation, value.identity, row,
                                page, row.left, row.top, value.horizontal, value.positionRevision, pose)
                        }
                        controller.endStationaryWord()
                        if (releasedWord != null) postWordReveal()
                    } else updateSelectionPointer(event.x, event.y, page, release = true)
                }
                val selecting = page != null
                selectionPage = null
                lastSelectionTarget = null
                val interrupted = interruptedFling
                interruptedFling = null
                if (zoomAnimator != null) {
                    resetVelocity()
                    return true
                }
                val wasGesture = gesture
                gesture = false
                gestureAxisPage = RecyclerView.NO_POSITION
                val tracker = velocity
                if (velocitySamples >= 3) tracker?.computeCurrentVelocity(1000, viewConfiguration.scaledMaximumFlingVelocity.toFloat())
                val minimumVelocity = viewConfiguration.scaledMinimumFlingVelocity
                val vx = (if (velocitySamples >= 3) tracker?.getXVelocity(velocityPointerId) ?: 0f else 0f)
                    .takeIf { kotlin.math.abs(it) >= minimumVelocity && (value.horizontal || pose.zoom > 1f) } ?: 0f
                val vy = (if (velocitySamples >= 3) tracker?.getYVelocity(velocityPointerId) ?: 0f else 0f)
                    .takeIf { kotlin.math.abs(it) >= minimumVelocity && (!value.horizontal || pose.zoom > 1f) } ?: 0f
                resetVelocity()
                if (!selecting && wasGesture && event.actionMasked == MotionEvent.ACTION_UP && (vx != 0f || vy != 0f)) {
                    val maxVelocity = viewConfiguration.scaledMaximumFlingVelocity.toFloat()
                    val carried = interrupted?.takeIf {
                        it.owner == value.identity && it.revision == value.positionRevision &&
                            it.horizontal == value.horizontal && it.rotation == pose.rotation &&
                            it.zoom == pose.zoom && it.device == event.deviceId && selection?.selection == null
                    }
                    fun launch(velocity: Float, horizontal: Boolean, carry: AllDocFlingCarry?): Float =
                        if (velocity != 0f && hasAxisRunway(value, horizontal, velocity))
                            carry?.launchVelocity(velocity, event.downTime, event.eventTime, maxVelocity)
                                ?: velocity.coerceIn(-maxVelocity, maxVelocity)
                        else velocity.coerceIn(-maxVelocity, maxVelocity)
                    val flingX = launch(vx, true, carried?.x).roundToInt()
                    val flingY = launch(vy, false, carried?.y).roundToInt()
                    // Keep the existing reading-axis trajectory and its fit-only tests unchanged.
                    // The optional cross scroller drives real motion too; it is not a velocity estimator.
                    val crossVelocity = if (value.horizontal) flingY else flingX
                    val cross = if (crossVelocity == 0) null else OverScroller(context).apply {
                        fling(0, 0, if (value.horizontal) 0 else flingX, if (value.horizontal) flingY else 0,
                            -1000000, 1000000, -1000000, 1000000)
                    }
                    coastAxes = CoastAxes(value.identity, value.positionRevision, value.horizontal,
                        pose.zoom, pose.rotation, event.deviceId, cross)
                    coasting = true
                    coastX = 0; coastY = 0
                    scroller.fling(0, 0, if (value.horizontal) flingX else 0, if (value.horizontal) 0 else flingY,
                        -1000000, 1000000, -1000000, 1000000)
                    postOnAnimation(coast)
                } else {
                    refreshSettledDrawDiagnostic()
                    if (wasGesture) notifyZoomAnimation(value.identity, false)
                    finishMotion()
                }
                removeCallbacks(requestDetails)
                postDelayed(requestDetails, 100)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val index = if (event.actionIndex == 0) 1 else 0
                if (index < event.pointerCount) { lastX = event.getX(index); lastY = event.getY(index) }
            }
        }
        return true
    }

    private fun gesturePageChild(focus: Float): PageView? {
        val value = state ?: return null
        return pageLayout.findViewByPosition(gestureAxisPage) as? PageView
            ?: nearestAttachedPage(focus, value.horizontal)
    }

    private fun transform(focusX: Float, focusY: Float, dx: Float, dy: Float, factor: Float,
        absoluteZoom: Float? = null, endpointPage: Int? = null, singlePointerDrag: Boolean = false,
        ownedDrag: FontTouch? = null) {
        val value = state ?: return
        cancelAccessibilityProjection()
        val focus = if (value.horizontal) focusX else focusY
        // Animation has an exact placement for its final sample, even before RecyclerView
        // replaces the children whose adapter positions the preceding sample invalidated.
        val child = if (endpointPage == null) {
            gesturePageChild(focus)
        } else null
        val index = endpointPage ?: getChildAdapterPosition(child ?: return)
        if (index == RecyclerView.NO_POSITION) {
            if (singlePointerDrag && dy != 0f && gestureAxisPage == RecyclerView.NO_POSITION &&
                fitVerticalLayoutPending(value)) {
                preservePlacedAnchor = false
                scrollReadingAxis(-dy, horizontal = false)
            }
            return
        }
        val old = pose
        val zoom = (absoluteZoom ?: old.zoom * factor).coerceIn(ViewportState.MIN_ZOOM, ViewportState.MAX_ZOOM)
        val coastMove = coasting
        val translateFitRows = (coastMove || ownedDrag != null && gesture && dy != 0f) &&
            !value.horizontal && old.zoom == 1f && zoom == old.zoom && gestureAxisPage != index &&
            !value.standaloneDiagram && isHardwareAccelerated && pendingPlacement == null &&
            pendingSourceAnchor == null && pendingSearchPlacement == null && sourceCheckpoint == null
        val heldOwner = ownedDrag?.takeIf {
            translateFitRows && !coastMove && fontTouch === it && it.identity == value.identity &&
                selectionPage == null && selection?.selection == null && retryPageTouch == null &&
                accessibilityManager?.isTouchExplorationEnabled != true
        }
        if (dx != 0f || dy != 0f || zoom != old.zoom) { pendingPlacement = null; preservePlacedAnchor = false }
        val axis = if (value.horizontal) fitHeight(height).toFloat() else width.toFloat()
        val crossFocus = if (value.horizontal) focusY - presentationFitTop else focusX
        val crossPan = if (value.horizontal) dy else dx
        val ratio = value.aspects[index]?.takeIf { it.isFinite() && it > 0f } ?: 1.4142135f
        val rotated = if (old.rotation % 2 == 0) ratio else 1f / ratio
        val baseCross = if (value.horizontal) min((axis - 32f * resources.displayMetrics.density).coerceAtLeast(1f), width * rotated) else axis
        val oldLength = pageExtent(index, value)
        val oldImage = pageImageExtent(index, value)
        val origin = if (gestureAxisPage == index) gestureAxisOrigin else
            child?.let { if (value.horizontal) it.left.toDouble() else it.top.toDouble() } ?: return
        val sourceForNextLayout = if (pendingSourceAnchor != null || zoom != old.zoom) projectedPageGeometry(index, value)?.let {
            val source = it.sourceAt(if (value.horizontal) focusX - origin.toFloat() else focusX,
                if (value.horizontal) focusY else focusY - origin.toFloat())
            SourceAnchor(index, PointF(source.x, source.y / it.fullHeight), focusX + dx, focusY + dy)
        } else null
        pose = nativePagePan(old.copy(zoom = zoom), axis, crossFocus, crossPan, old.zoom, value.horizontal, baseCross)
        val nextLength = pageExtent(index, value)
        val nextImage = pageImageExtent(index, value)
        val pan = if (value.horizontal) dx else dy
        val point = (focus - origin - (oldLength - oldImage) / 2.0) / oldImage.coerceAtLeast(1f)
        var desired = focus + pan - (nextLength - nextImage) / 2.0 - point * nextImage
        if (value.horizontal) desired = desired.coerceIn(-(nextLength - width).coerceAtLeast(0f).toDouble(), 0.0)
        else if (index == 0) desired = desired.coerceAtMost(paddingTop.toDouble())
        if (zoom != old.zoom || gestureAxisPage == index) {
            if (!value.horizontal) desired = clampGestureTail(index, desired, value)
            gestureAxisPage = index
            gestureAxisOrigin = desired
            if (zoom != old.zoom) pageAdapter.notifyDataSetChanged()
            placePageAt(index, desired.roundToInt(), nextLength.roundToInt(), value)
        } else {
            gestureAxisPage = RecyclerView.NO_POSITION
            // Drag and coast share the page bounds; a cross-only pan must not snap an existing slot offset.
            val distance = if (value.horizontal && zoom > 1f && pan != 0f) (origin - desired).toFloat() else -pan
            scrollReadingAxis(distance, value.horizontal)
        }
        pendingSourceAnchor = sourceForNextLayout
        lastX = focusX + dx
        lastY = focusY + dy
        callbacks.viewport(value.identity, pose)
        val stillHeld = heldOwner != null && fontTouch === heldOwner && gesture && !coasting &&
            selectionPage == null && selection?.selection == null && retryPageTouch == null
        val keepRecordedRows = translateFitRows && (coastMove && coasting || stillHeld) && state === value && pose == old &&
            !isLayoutRequested && !hasPendingAdapterUpdates()
        invalidateChildren(keepRecordedRows = if (keepRecordedRows) value else null, heldMove = stillHeld,
            recordMotionDecision = BuildConfig.DEBUG && (coastMove || ownedDrag != null))
    }

    private fun scrollReadingAxis(distance: Float, horizontal: Boolean) {
        val amount = distance + fractionalScroll
        val pixels = amount.roundToInt()
        fractionalScroll = amount - pixels
        if (horizontal) scrollBy(pixels, 0) else scrollBy(0, pixels)
    }

    private fun clampGestureTail(index: Int, requested: Double, value: NativeReaderPagesState): Double {
        val end = (height - paddingBottom).toDouble()
        var remaining = 0.0
        var page = index
        // Once this position covers the viewport, distant rows cannot clamp it.
        while (page < value.count) {
            remaining += pageExtent(page, value).roundToInt().toDouble() + pageGap(page, value)
            if (requested + remaining >= end) return requested
            page++
        }
        val bounded = maxOf(requested, end - remaining)
        return if (index == 0) minOf(bounded, paddingTop.toDouble()) else bounded
    }

    private fun invalidateChildren(keepRecordedRows: NativeReaderPagesState? = null, heldMove: Boolean = false,
        recordMotionDecision: Boolean = false) {
        for (i in 0 until childCount) {
            val child = getChildAt(i) as? PageView ?: continue
            state?.let(child::refreshAccessibleExcerpt)
            val reuse = keepRecordedRows != null && child.canTranslateRecordedPage(keepRecordedRows, heldMove)
            if (BuildConfig.DEBUG && recordMotionDecision)
                child.drawDiagnostic?.motionDecision(keepRecordedRows != null, reuse)
            if (reuse) {
                if (BuildConfig.DEBUG) recordedMotionNeedsDiagnosticDraw = true
                continue
            }
            child.refreshState()
            child.invalidate()
        }
    }

    /** App-theme edge color already includes its intended alpha; this changes paint only. */
    fun setPageOutlineColor(color: Int) {
        if (pageOutlineColor == color) return
        pageOutlineColor = color
        for (i in 0 until childCount) (getChildAt(i) as? PageView)?.invalidate()
    }

    internal fun hasActiveSelection(owner: Long): Boolean = !disposed && isAttachedToWindow && isShown &&
        state?.let { it.identity == owner && it.active && callbacks.allowed(owner) } == true &&
        selection?.selection != null

    internal fun clearActiveSelection(owner: Long): Boolean {
        if (!hasActiveSelection(owner)) return false
        selection?.clear()
        return true
    }

    private var nextSelectionCopyMarkerForTest: (() -> String?)? = null

    /** Marks one real clipboard write on this view during the synchronous debug test action. */
    internal fun <T> withSelectionCopyMarkerForTest(marker: String, action: () -> T): T {
        check(BuildConfig.DEBUG && Looper.myLooper() == Looper.getMainLooper())
        check(nextSelectionCopyMarkerForTest == null)
        var pending: String? = marker
        nextSelectionCopyMarkerForTest = { pending.also { pending = null } }
        return try { action() } finally { nextSelectionCopyMarkerForTest = null }
    }

    private fun copySelection(): Boolean {
        selection?.clearIfGeometryChanged(::staleSelectionPage)
        val text = selection?.copyText ?: return false
        val clip = ClipData.newPlainText("Document text", text)
        if (BuildConfig.DEBUG) nextSelectionCopyMarkerForTest?.invoke()?.let { marker ->
            clip.description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, marker) }
        }
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        return true
    }

    internal fun dumpPageFrame(prefix: String, writer: java.io.PrintWriter) {
        if (!BuildConfig.DEBUG) return
        val value = state
        val rows = JSONArray()
        for (i in 0 until childCount) {
            val page = getChildAt(i) as? PageView ?: continue
            rows.put(JSONObject().put("page", page.index).put("shown", page.isShown)
                .put("attached", page.isAttachedToWindow)
                .put("draw", page.drawDiagnostic?.json(value?.identity, page.index) ?: JSONObject.NULL)
                .put("publishedBase", value?.images?.get(page.index)?.let { rendered ->
                    JSONObject().put("wrapperTag", System.identityHashCode(rendered))
                        .put("requestedWidth", rendered.renderWidth)
                        .put("bitmap", DiagnosticBitmap().apply { capture(rendered.bitmap) }.json())
                        .put("themeContextTag", rendered.themeContext?.let(System::identityHashCode) ?: 0)
                } ?: JSONObject.NULL)
                .put("publishedDetail", value?.details?.get(page.index)?.let { detail ->
                    JSONObject().put("wrapperTag", System.identityHashCode(detail))
                        .put("bitmap", DiagnosticBitmap().apply { capture(detail.bitmap) }.json())
                        .put("region", diagnosticRegion(detail.region))
                } ?: JSONObject.NULL))
        }
        writer.println("${prefix}alldocPageFrame=" + JSONObject().put("schema", 1)
            .put("scope", "completed_page_onDraw_cpu_only_not_gpu_or_pixel_identity")
            .put("identityTags", "process_local_identityHashCode_non_unique_not_serials")
            .put("documentEpoch", value?.identity ?: JSONObject.NULL)
            .put("publicationEpoch", diagnosticPublicationEpoch)
            .put("imagesTag", value?.images?.let(System::identityHashCode) ?: 0)
            .put("detailsTag", value?.details?.let(System::identityHashCode) ?: 0)
            .put("disposed", disposed).put("shown", isShown).put("attached", isAttachedToWindow)
            .put("status", if (disposed || value?.active != true || !isShown || !isAttachedToWindow || rows.length() == 0)
                "unavailable" else "inspect_per_page_completed_draw_status")
            .put("pages", rows))
    }

    internal fun pageGeometry(index: Int): NativePageGeometry? =
        (pageLayout.findViewByPosition(index) as? PageView)?.geometry()

    internal fun pageVisibleRegion(index: Int): PageRegion? =
        (pageLayout.findViewByPosition(index) as? PageView)?.visibleRegion()

    internal fun displayedPageBitmap(index: Int): android.graphics.Bitmap? =
        (pageLayout.findViewByPosition(index) as? PageView)?.displayedBitmap

    internal fun displayedPagePose(index: Int): ViewportState? =
        (pageLayout.findViewByPosition(index) as? PageView)?.displayedPose

    private data class PagePoint(val page: PageView, val point: PointF, val tolerance: PointF, val distanceScale: PointF,
        val index: Int = page.index)

    private data class StationaryWordPress(val point: PointF, val generation: Long)
    private var stationaryWordPress: StationaryWordPress? = null
    private data class ReleasedWord(val controller: NativePageSelectionController, val generation: Long,
        val identity: Long, val row: PageView, val page: Int, val left: Int, val top: Int,
        val horizontal: Boolean, val positionRevision: Long, val pose: ViewportState,
        val handle: NativeReaderSelectionHandle? = null)
    private var releaseEpoch = 0L
    private var releasedWord: ReleasedWord? = null
    private val wordReveal = Runnable {
        val released = releasedWord ?: return@Runnable
        val value = state
        if (disposed || !isAttachedToWindow || !hasWindowFocus() || value?.identity != released.identity || !value.active ||
            value.horizontal != released.horizontal || value.positionRevision != released.positionRevision ||
            !callbacks.allowed(released.identity) || selection !== released.controller ||
            released.controller.selectionGeneration != released.generation || pose != released.pose ||
            pageLayout.findViewByPosition(released.page) !== released.row ||
            released.row.index != released.page || released.row.left != released.left || released.row.top != released.top) {
            retireWordReveal()
            return@Runnable
        }
        val word = released.controller.selection ?: return@Runnable
        retireWordReveal()
        if (word.page != released.page) return@Runnable
        if (released.handle == null) revealStationaryWordGrips(value, released.row, word)
        else if (selectionPage == null && canScrollVertically(1)) {
            val distance = released.row.dockRevealDistance(word, released.handle)
            if (distance > 0) scrollBy(0, distance)
        }
    }

    private fun postWordReveal() {
        removeCallbacks(wordReveal)
        postOnAnimation(wordReveal)
    }

    private fun retireWordReveal() {
        releaseEpoch++
        if (releasedWord == null) return
        releasedWord = null
        removeCallbacks(wordReveal)
    }

    private fun revealStationaryWordGrips(value: NativeReaderPagesState, page: PageView, word: NativeReaderPageSelection) {
        if (!value.horizontal && !canScrollVertically(1)) return
        val visible = Rect()
        if (!page.getLocalVisibleRect(visible)) return
        val bottom = presentationLowerExposure()?.band?.bottom?.toInt() ?: displayBottom
        if (value.horizontal && !visible.intersect(0, displayTop - page.top, page.width, bottom - page.top)) return
        val bounds = page.selectionBounds(word) ?: return
        if (!RectF.intersects(bounds, RectF(visible))) return
        val start = page.handleAnchor(word, NativeReaderSelectionHandle.Start) ?: return
        val end = page.handleAnchor(word, NativeReaderSelectionHandle.End) ?: return
        if (start.x !in visible.left.toFloat()..visible.right.toFloat() ||
            end.x !in visible.left.toFloat()..visible.right.toFloat() ||
            min(start.y, end.y) <= visible.bottom) return
        // Prefer room for the real artwork. Recycler scrolling still stops at the actual end,
        // where the existing grip placement can fit any visible anchors inward.
        val artwork = page.selectionGripHeight(word)
        if (artwork <= 0) return
        val distance = kotlin.math.ceil(max(start.y, end.y) - visible.bottom + artwork)
        if (!value.horizontal) {
            scrollBy(0, distance.toInt())
            return
        }
        // Present's vertical movement is across the reading axis. Use the currently
        // painted crop, scale and rotation to keep the pan bounds identical to drawing.
        val geometry = page.geometry() ?: return
        val sourceHeight = if (pose.rotation % 2 == 0) geometry.source.height() else geometry.source.width()
        val extent = sourceHeight * geometry.scale
        val axis = fitHeight(page.height).toFloat()
        if (extent <= axis) return
        val adjusted = nativePagePan(pose, axis, axis / 2f, -distance, pose.zoom,
            horizontal = true, baseCross = extent / pose.zoom)
        if (adjusted == pose) return
        pose = adjusted
        cancelAccessibilityProjection()
        invalidateChildren()
        page.refreshSelectionAccessibilityBounds()
        updateSelectionActions()
        if (!disposed && state?.identity == value.identity && pose == adjusted) callbacks.viewport(value.identity, adjusted)
    }

    private var selectionPointerX = 0f
    private var selectionPointerY = 0f
    private val scrollSelection = object : Runnable {
        override fun run() {
            val value = state ?: return
            val origin = selectionPage ?: return
            if (!isAttachedToWindow || !value.active || !callbacks.allowed(value.identity)) return
            val axis = if (value.horizontal) selectionPointerX else selectionPointerY
            val extent = if (value.horizontal) width else height
            val edge = context.readerDp(48)
            val direction = when {
                axis < edge -> -1
                axis > extent - edge -> 1
                else -> return
            }
            if (value.horizontal && !canScrollHorizontally(direction) || !value.horizontal && !canScrollVertically(direction)) return
            // Selection scrollBy stays idle; this admitted input supersedes the placed bookmark.
            clearCheckpoint(forInput = true)
            cancelSearchPlacement()
            cancelPendingPlacement()
            preservePlacedAnchor = false
            val step = direction * context.readerDp(12)
            scrollBy(if (value.horizontal) step else 0, if (value.horizontal) 0 else step)
            updateSelectionPointer(selectionPointerX, selectionPointerY, origin, release = false)
        }
    }

    private fun updateSelectionPointer(x: Float, y: Float, origin: Int, release: Boolean) {
        removeCallbacks(scrollSelection)
        selectionPointerX = x
        selectionPointerY = y
        val localX = x.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        val tipX = (localX + selectionGrabOffset.x).coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        val rawTipY = y + selectionGrabOffset.y
        val lower = if (rawTipY >= displayBottom) presentationLowerExposure()?.takeIf { it.accepts(tipX, rawTipY) }
            else null
        val firstY = displayTop.toFloat()
        val lastY = (displayBottom - 1).coerceAtLeast(displayTop).toFloat()
        val localY = if (lower != null) y else y.coerceIn(firstY, lastY)
        val tipY = if (lower != null) rawTipY else (localY + selectionGrabOffset.y).coerceIn(firstY, lastY)
        val child = findChildViewUnder(tipX, tipY) as? PageView
        // A page margin has no text. On release, finish the last sampled range even if the
        // originating row has scrolled away or the engine is still resolving that sample.
        val target = if (child == null) lastSelectionTarget.takeIf { release } else {
            // The origin controller adds the original grab offset to this sample.
            val pointerY = if (clippedPresentation) tipY - selectionGrabOffset.y else localY
            val hit = if (child.index == origin) pagePoint(localX, pointerY, origin) else pagePoint(tipX, tipY, child.index)
            hit?.also { lastSelectionTarget = it }
        }
        val controller = selection
        val value = state
        if (target != null && controller != null) {
            if (release && value != null && !value.horizontal && target.page.parent === this && target.page.index == target.index) {
                val row = target.page
                val epoch = releaseEpoch
                val snapshot = ReleasedWord(controller, 0L, value.identity, row, row.index, row.left,
                    row.top, false, value.positionRevision, pose)
                controller.moveTo(row.index, target.point, target.distanceScale, true) { handle ->
                    if (releaseEpoch == epoch) {
                        releasedWord = snapshot.copy(generation = controller.selectionGeneration, handle = handle)
                        postWordReveal()
                    }
                }
            } else controller.moveTo(target.index, target.point, target.distanceScale, release)
        } else if (release) controller?.cancelDrag()
        if (!release) postOnAnimation(scrollSelection)
    }

    private fun pagePoint(x: Float, y: Float, page: Int? = null): PagePoint? {
        if (page == null && clippedPresentation &&
            (y < displayTop || y >= displayBottom && !inFreePresentationBottom(x, y))) return null
        val child = (if (page == null) findChildViewUnder(x, y) as? PageView else pageLayout.findViewByPosition(page) as? PageView)
            ?: return null
        return child.pointAt(x - child.left, y - child.top, allowOutside = page != null)
    }

    /** The host converts measured chrome bounds into this view's local coordinates. */
    internal fun updateSelectionInsets(owner: Long, insets: ReaderSelectionToolbarInsets) {
        val current = state ?: return
        if (disposed || current.identity != owner || !current.active || !callbacks.allowed(owner) ||
            current.selectionInsets == insets) return
        state = current.copy(selectionInsets = insets)
        if (selection?.selection != null) invalidateChildren()
        else if (hasPresentationBands && current.failedPages.isNotEmpty()) {
            for (i in 0 until childCount) {
                val page = getChildAt(i) as? PageView ?: continue
                if (page.index in current.failedPages) {
                    page.positionRetry()
                    page.invalidate()
                }
            }
        }
        updateSelectionActions()
    }

    private fun updateSelectionActions() {
        val value = state
        if (disposed || !isAttachedToWindow || value?.active != true || !callbacks.allowed(value.identity)) {
            selectionActions?.hide()
            return
        }
        val selected = selection?.selection
        if (selected == null || selection?.canCopy != true) { selectionActions?.hide(); return }
        val page = pageLayout.findViewByPosition(selected.page) as? PageView ?: run { selectionActions?.hide(); return }
        val bounds = page.selectionBounds(selected) ?: run { selectionActions?.hide(); return }
        bounds.offset(page.left.toFloat(), page.top.toFloat())
        if (clippedPresentation && !bounds.intersect(0f, displayTop.toFloat(), width.toFloat(), displayBottom.toFloat())) {
            val exposed = presentationLowerExposure()?.regions()?.firstOrNull { RectF.intersects(bounds, it) }
            if (exposed == null || !bounds.intersect(exposed)) {
                selectionActions?.hide()
                return
            }
        }
        val handleExclusion = Rect().takeIf { page.copySelectionHandleBounds(selected, it) }?.apply { offset(page.left, page.top) }
        selectionActions?.show(Rect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt()),
            selected.canSelectAll && selection?.multiplePages != true, value.selectionInsets, value.paper, handleExclusion)
    }

    private inner class PagesAdapter : Adapter<PageHolder>() {
        override fun getItemCount() = state?.count?.coerceAtLeast(0) ?: 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = PageHolder(PageView(parent.context))
        override fun onViewRecycled(holder: PageHolder) {
            holder.page.clearAccessibleExcerpt()
            holder.page.displayedBitmap = null
            holder.page.displayedPose = null
            holder.page.clearAppearanceDiagramDraw()
            holder.page.retireSelectionAccessibility()
            if (BuildConfig.DEBUG) holder.page.drawDiagnostic?.clear()
            super.onViewRecycled(holder)
        }
        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            holder.page.clearAccessibleExcerpt()
            if (holder.page.index != position) {
                holder.page.retireSelectionAccessibility()
                holder.page.clearAppearanceDiagramDraw()
                holder.page.displayedBitmap = null
                holder.page.displayedPose = null
            }
            holder.page.index = position
            val value = state ?: return
            if (BuildConfig.DEBUG) holder.page.drawDiagnostic?.bind(value.identity, position)
            holder.page.bindRetry(value.identity, position)
            val extent = pageExtent(position, value).roundToInt()
            holder.page.layoutParams = LayoutParams(if (value.horizontal) extent else LayoutParams.MATCH_PARENT,
                if (value.horizontal) LayoutParams.MATCH_PARENT else extent).apply {
                if (value.horizontal) rightMargin = pageGap(position, value) else bottomMargin = pageGap(position, value)
            }
            if (value.accessiblePageText) holder.page.contentDescription = nativePageRenderDescription(position,
                hasImage = position in value.images, failed = position in value.failedPages)
            holder.page.refreshState()
            holder.page.invalidate()
        }
    }
    private inner class PageHolder(val page: PageView) : ViewHolder(page)
    private inner class PageView(context: Context) : NativeSurface(context, normalPageSurfaceStyle) {
        var index = 0
        var accessibleExcerpt: AccessiblePageExcerpt? = null

        fun clearAccessibleExcerpt() {
            accessibleExcerpt = null
            val value = state
            contentDescription = nativePageRenderDescription(index,
                hasImage = value?.images?.containsKey(index) == true,
                failed = value?.failedPages?.contains(index) == true)
        }

        fun accessibleExcerptKey(value: NativeReaderPagesState): AccessiblePageExcerptKey? {
            if (state !== value || disposed || !value.active || !value.accessiblePageText || !isAttachedToWindow ||
                parent !== this@NativeReaderPages || getChildAdapterPosition(this) != index) return null
            val geometry = geometry() ?: return null
            val regions = accessibleRegions(geometry)
            if (regions.isEmpty()) return null
            return AccessiblePageExcerptKey(value.identity, value.pageTextGeneration, index,
                value.slideGeometryRevisions[index] ?: 0L, geometry.copy(source = RectF(geometry.source)),
                regions.map { RectF(it) })
        }

        fun refreshAccessibleExcerpt(value: NativeReaderPagesState) {
            if (state !== value) return
            val key = accessibleExcerptKey(value)
            val source = value.text[index]
            val old = accessibleExcerpt
            if (key == null) accessibleExcerpt = null
            else if (old == null || old.key != key ||
                source != null && old.source != null && old.source?.get() !== source)
                accessibleExcerpt = AccessiblePageExcerpt(key)
            val excerpt = accessibleExcerpt
            val description = (if (excerpt?.projected == true) excerpt.description else null) ?: nativePageRenderDescription(
                index, hasImage = index in value.images, failed = index in value.failedPages)
            if (contentDescription != description) contentDescription = description
        }

        val drawDiagnostic = if (BuildConfig.DEBUG) PageDrawDiagnostic() else null
        private var retryIdentity = Long.MIN_VALUE
        private var retryIndex = -1
        private val retry = readerAction(context, "", pageControlPalette, style = NativeMaterialButtonStyle(12,
            verticalPaddingDp = 0, minimumHeightDp = 48)) {
            val owner = retryIdentity
            val page = retryIndex
            val value = state
            if (value != null && value.identity == owner && index == page && value.active &&
                callbacks.allowed(owner) && page in value.failedPages &&
                (!value.normalCutoutReclaimed || retryAvailable())) callbacks.retryPage(owner, page)
        }
        init {
            setWillNotDraw(false)
            addView(retry, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        fun positionRetry() {
            // A GONE child has no action to position. INVISIBLE Retry still measures so
            // it can return when its scrolled row has room below the cutout.
            if (retry.visibility == GONE) {
                val pending = retryTouch ?: retryHandoff ?: retryStarting
                if (pending?.page === this) cancelRetryTouch()
                return
            }
            val margin = 8f * resources.displayMetrics.density
            val viewport = this@NativeReaderPages
            val value = state
            val insets = value?.selectionInsets
            val controlTop = maxOf(viewport.paddingTop, insets?.top ?: 0, displayTop)
            retry.translationX = nativePageRetryPosition(left, width,
                max(viewport.paddingLeft, insets?.left ?: 0),
                viewport.width - max(viewport.paddingRight, insets?.right ?: 0),
                retry.width, margin, alignEnd = true) - retry.left
            retry.translationY = nativePageRetryPosition(top, height,
                controlTop, minOf(viewport.height - max(viewport.paddingBottom, insets?.bottom ?: 0), displayBottom),
                retry.height, margin, alignEnd = false) - retry.top
            val clearsCutout = value?.normalCutoutReclaimed != true || top + retry.y >= controlTop
            val visibility = if (clearsCutout) VISIBLE else INVISIBLE
            if (retry.visibility != visibility) {
                if (!clearsCutout) retry.cancelInput()
                retry.visibility = visibility
            }
            val pending = retryTouch ?: retryHandoff ?: retryStarting
            if (pending?.page === this && (!clearsCutout || pending.bounds != retryBounds())) cancelRetryTouch()
        }
        fun bindRetry(identity: Long, page: Int) {
            if (retryIdentity != identity || retryIndex != page) {
                if (retryTouch?.page === this || retryHandoff?.page === this || retryStarting?.page === this) cancelRetryTouch()
                retry.cancelInput()
            }
            retryIdentity = identity
            retryIndex = page
        }
        fun retryHit(x: Float, y: Float): Boolean = retry.visibility == VISIBLE &&
            x >= retry.x && x <= retry.x + retry.width && y >= retry.y && y <= retry.y + retry.height
        fun retryAvailable(): Boolean = retry.isEnabled && retry.isShown && retry.isAttachedToWindow
        fun retryBounds() = RectF(left + retry.x, top + retry.y, left + retry.x + retry.width, top + retry.y + retry.height).apply {
            if (clippedPresentation && !intersect(0f, displayTop.toFloat(), this@NativeReaderPages.width.toFloat(),
                    displayBottom.toFloat())) setEmpty()
        }
        fun cancelRetryInput() = retry.cancelInput()
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            positionRetry()
            refreshSelectionAccessibilityBounds()
            state?.let(::refreshAccessibleExcerpt)
        }
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            refreshSelectionAccessibility()
            state?.let(::refreshAccessibleExcerpt)
        }
        override fun onDetachedFromWindow() {
            clearAccessibleExcerpt()
            if (retryTouch?.page === this || retryHandoff?.page === this || retryStarting?.page === this) cancelRetryTouch()
            retireSelectionAccessibility()
            super.onDetachedFromWindow()
        }
        var displayedBitmap: android.graphics.Bitmap? = null
        var displayedPose: ViewportState? = null
        private var fitMoveDocument = Long.MIN_VALUE
        private var fitMoveRevision = Long.MIN_VALUE
        private var fitMoveGeneration = 0
        private var highlightPainter: AllDocSelectionHandlePainter? = null
        private var highlightBounds: RectF? = null
        private var highlightPathBounds: RectF? = null
        private var highlightTransform: Matrix? = null
        private var handles = ReaderSelectionGrips(context).apply { bind(pageControlPalette) }
        private var handleDensity = resources.displayMetrics.densityDpi
        private var handleUiMode = resources.configuration.uiMode
        private val handleVisible = Rect()
        private val handleClip = RectF()
        private val handleOrigin = android.graphics.Point()
        private val handleDock = Rect()
        private val handleNodeBounds = RectF()
        private var selectionAccessibility: SelectionAccessibilityHost? = null

        private fun accessibleSelection(): NativeReaderPageSelection? {
            val value = state ?: return null
            if (disposed || !value.active || !callbacks.allowed(value.identity) ||
                !isAttachedToWindow || !isShown || !isEnabled) return null
            return selection?.rangeOn(index)
        }

        private fun refreshSelectionAccessibility() {
            if (accessibleSelection() == null) {
                retireSelectionAccessibility()
                return
            }
            val host = selectionAccessibility ?: SelectionAccessibilityHost().also {
                selectionAccessibility = it
                // Retry keeps the first chance to receive a hover above the handle-only host.
                addView(it, 0, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            host.refreshBounds()
        }

        fun refreshSelectionAccessibilityBounds() { selectionAccessibility?.refreshBounds() }

        fun retireSelectionAccessibility() {
            val host = selectionAccessibility ?: return
            host.retire()
            selectionAccessibility = null
            removeView(host)
        }

        private inner class SelectionAccessibilityHost : View(this@PageView.context) {
            private val start = Rect()
            private val end = Rect()
            private val oldStart = Rect()
            private val oldEnd = Rect()
            private var live = true
            private var lastScreenX = 0
            private var lastScreenY = 0
            private val screenLocation = IntArray(2)
            private var actionController: NativePageSelectionController? = null
            private var actionRange: NativeReaderPageSelection? = null
            private var actionGeneration = Long.MIN_VALUE
            private var actionReady = false
            private var actionHandles = 0
            private var actionsMaterialized = false
            // Fresh IDs prevent an old virtual node from acting on a replacement at the same bounds.
            private val endpointActions = mutableMapOf<Int, Triple<Int, String, () -> Boolean>>()

            private fun refreshEndpointActions(): Boolean {
                val controller = selection
                val range = accessibleSelection()
                val generation = controller?.selectionGeneration ?: Long.MIN_VALUE
                val ready = controller?.endpointActionsReady == true &&
                    this@NativeReaderPages.isEnabled && isEnabled && fontTouch == null &&
                    selectionPage == null && !gesture && !scaleDetector.isInProgress
                val handles = (if (available(1)) 1 else 0) or (if (available(2)) 2 else 0)
                if (controller === actionController && range === actionRange && generation == actionGeneration &&
                    ready == actionReady && handles == actionHandles) return false
                actionController = controller
                actionRange = range
                actionGeneration = generation
                actionReady = ready
                actionHandles = handles
                endpointActions.clear()
                actionsMaterialized = false
                return true
            }

            /** Ordinary pointer release only refreshes the stamp; provider demand owns the scans. */
            private fun ensureEndpointActions() {
                refreshEndpointActions()
                if (actionsMaterialized) return
                actionsMaterialized = true
                val controller = actionController
                if (actionReady && controller != null && actionRange != null) {
                    for (id in 1..2) if (available(id)) {
                        val handle = if (id == 1) NativeReaderSelectionHandle.Start else NativeReaderSelectionHandle.End
                        for (earlier in listOf(true, false)) {
                            val move = controller.endpointAdjustment(index, handle, earlier) ?: continue
                            val label = "Move selection ${if (id == 1) "start" else "end"} ${if (earlier) "earlier" else "later"}"
                            // Same non-platform action-ID namespace as the worksheet selection commands.
                            endpointActions[0x02000000 or View.generateViewId()] = Triple(id, label, move)
                        }
                    }
                }
            }

            private val helper = object : ExploreByTouchHelper(this@SelectionAccessibilityHost) {
                override fun getVirtualViewAt(x: Float, y: Float): Int {
                    val selected = accessibleSelection() ?: return INVALID_ID
                    return when (handleAt(x, y, selected)) {
                        NativeReaderSelectionHandle.Start -> if (available(1)) 1 else INVALID_ID
                        NativeReaderSelectionHandle.End -> if (available(2)) 2 else INVALID_ID
                        null -> INVALID_ID
                    }
                }

                override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
                    if (available(1)) virtualViewIds.add(1)
                    if (available(2)) virtualViewIds.add(2)
                }

                override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
                    node.contentDescription = if (id == 1) "Selection start handle" else "Selection end handle"
                    node.setBoundsInParent(if (id == 1) start else end)
                    node.isEnabled = available(id)
                    node.isFocusable = false // Reader keyboard focus remains on the document.
                    ensureEndpointActions()
                    for ((action, entry) in endpointActions) if (entry.first == id)
                        node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(action, entry.second))
                }

                override fun onPerformActionForVirtualView(id: Int, action: Int, arguments: Bundle?): Boolean {
                    ensureEndpointActions()
                    val entry = endpointActions[action] ?: return false
                    if (entry.first != id || !available(id) || !actionReady) return false
                    val changed = entry.third()
                    if (refreshEndpointActions()) invalidateRoot()
                    return changed
                }
            }
            private val helperProvider = requireNotNull(helper.getAccessibilityNodeProvider(this))
            private val provider = object : AccessibilityNodeProvider() {
                override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
                    refreshEndpointActions()
                    return if (id == HOST_VIEW_ID || available(id)) helperProvider.createAccessibilityNodeInfo(id)?.unwrap()
                    else null
                }

                override fun performAction(id: Int, action: Int, arguments: Bundle?): Boolean {
                    ensureEndpointActions()
                    return (id == HOST_VIEW_ID || available(id) || action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) &&
                        helperProvider.performAction(id, action, arguments)
                }

                override fun findFocus(focus: Int): AccessibilityNodeInfo? {
                    val id = helper.accessibilityFocusedVirtualViewId
                    return if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && available(id))
                        helperProvider.findFocus(focus)?.unwrap() else null
                }
            }

            init {
                isFocusable = false // ExploreByTouchHelper enables it by default.
                setWillNotDraw(true)
            }

            override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = provider
            override fun onTouchEvent(event: MotionEvent) = false
            override fun dispatchHoverEvent(event: MotionEvent): Boolean = live && helper.dispatchHoverEvent(event)

            override fun onDetachedFromWindow() {
                retire()
                super.onDetachedFromWindow()
            }

            private fun available(id: Int): Boolean = live && isEnabled && this@NativeReaderPages.isEnabled &&
                isAttachedToWindow && accessibleSelection() != null && when (id) {
                1 -> !start.isEmpty
                2 -> !end.isEmpty
                else -> false
            }

            fun refreshBounds() {
                if (!live) return
                oldStart.set(start)
                oldEnd.set(end)
                val selected = accessibleSelection()
                val geometry = if (selected == null) null else geometry()
                if (selected != null && geometry != null) {
                    updateHandles(selected, geometry)
                    copyHandleBounds(NativeReaderSelectionHandle.Start, start)
                    copyHandleBounds(NativeReaderSelectionHandle.End, end)
                } else {
                    start.setEmpty()
                    end.setEmpty()
                }
                val focused = helper.accessibilityFocusedVirtualViewId
                if (focused != ExploreByTouchHelper.INVALID_ID && !available(focused)) clearAccessibilityFocus(focused)
                getLocationOnScreen(screenLocation)
                val actionsChanged = refreshEndpointActions()
                if (actionsChanged || start != oldStart || end != oldEnd || lastScreenX != screenLocation[0] || lastScreenY != screenLocation[1]) {
                    lastScreenX = screenLocation[0]
                    lastScreenY = screenLocation[1]
                    helper.invalidateRoot()
                }
            }

            private fun copyHandleBounds(endpoint: NativeReaderSelectionHandle, out: Rect) {
                if (handles.copyTouchBounds(endpoint, handleNodeBounds)) handleNodeBounds.roundOut(out)
                else out.setEmpty()
            }

            private fun clearAccessibilityFocus(id: Int) {
                helperProvider.performAction(id, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null)
            }

            fun retire() {
                if (!live) return
                val focused = helper.accessibilityFocusedVirtualViewId
                if (focused != ExploreByTouchHelper.INVALID_ID) clearAccessibilityFocus(focused)
                live = false
                endpointActions.clear()
                actionController = null
                actionRange = null
                actionReady = false
                actionsMaterialized = false
                start.setEmpty()
                end.setEmpty()
            }
        }
        // The scroll listener still handles Retry placement, selection accessibility bounds
        // and visible demand. Only already-painted, page-local content can reuse its drawing.
        fun canTranslateRecordedPage(value: NativeReaderPagesState, heldMove: Boolean): Boolean {
            val bitmap = displayedBitmap ?: return false
            val image = value.images[index] ?: return false
            if (isLayoutRequested || bitmap.isRecycled || displayedPose != pose || image.bitmap !== bitmap) return false
            if (heldMove && (image.crop != null || image.renderedLabels != null ||
                    fitMoveDocument != value.identity || fitMoveRevision != value.positionRevision ||
                    fitMoveGeneration != bitmap.generationId)) return false
            return index !in value.failedPages && index !in value.details &&
                value.searchHighlight?.page != index && selection?.rangeOn(index) == null && selectionAccessibility == null
        }

        fun refreshState() {
            val value = state ?: return
            applyStyle(if (value.horizontal) presentationPageSurfaceStyle else normalPageSurfaceStyle)
            applyControlPalette()
            if (index !in value.failedPages) retry.visibility = GONE
            else if (retry.visibility == GONE) retry.visibility = VISIBLE
            positionRetry() // Chrome insets can change without changing this page's measured bounds.
            refreshSelectionAccessibility()
            refreshAccessibleExcerpt(value)
            val base = when {
                index in value.failedPages -> if (index in value.images) "Detail unavailable" else "Unavailable"
                index in value.images -> "Ready"
                else -> "Loading"
            }
            val suffix = when {
                selection?.selection?.page == index -> ", text selected"
                currentHighlight(value)?.let { it.page == index && it.boxes.isNotEmpty() } == true -> ", match highlighted"
                else -> ""
            }
            ViewCompat.setStateDescription(this, base + suffix)
        }
        fun applyControlPalette() {
            highlightPainter?.bind(pageControlPalette)
            outlineGrain.bind(pageControlPalette)
            placeholderGrain.bind(pageControlPalette)
            handles.bind(pageControlPalette)
            val value = state
            val retryEnabled = !disposed && value != null && value.active &&
                value.identity == retryIdentity && index == retryIndex &&
                index in value.failedPages && callbacks.allowed(value.identity)
            // The retiring button already owns keyboard focus. Return it to reading before
            // disabling or hiding the button can look like a new keyboard entry into Pages.
            if (retry.isFocused && !retry.isInTouchMode && retry.isShown && retry.isAttachedToWindow &&
                value != null && value.active && value.identity == retryIdentity && index == retryIndex &&
                index !in value.failedPages && parent === this@NativeReaderPages &&
                pageLayout.findViewByPosition(index) === this) {
                requestReadingFocus(value.identity)
            }
            retry.bindReaderAction(pageControlPalette, "Retry page ${index + 1}",
                enabled = retryEnabled, primary = true)
            invalidate()
        }
        private val placeholderGrain = AllDocPageStatusTextPainter().apply { bind(pageControlPalette) }
        private val placeholderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private var placeholderLayout: StaticLayout? = null
        private var placeholderFailed = false
        private var placeholderLocales: android.os.LocaleList? = null
        private var placeholderFontWeight = 0
        private var placeholderDirection = -1
        private var placeholderHeight = -1
        private var placeholderLineHeight = 1
        private var placeholderHeightIndependent = false
        private var placeholderTextSize = Float.NaN

        private fun drawPlaceholder(canvas: Canvas, value: NativeReaderPagesState) {
            val visibleLeft = max(0, this@NativeReaderPages.paddingLeft - left)
            val visibleRight = min(width, this@NativeReaderPages.width - this@NativeReaderPages.paddingRight - left)
            val visibleTop = max(0, max(this@NativeReaderPages.paddingTop, displayTop) - top)
            val visibleBottom = min(height, min(displayBottom,
                this@NativeReaderPages.height - this@NativeReaderPages.paddingBottom) - top)
            if (visibleRight <= visibleLeft || visibleBottom <= visibleTop) return
            val density = resources.displayMetrics.density
            val retryIntersectsWidth = retry.visibility == VISIBLE && retry.width > 0 && retry.height > 0 &&
                retry.x < visibleRight && retry.x + retry.width > visibleLeft
            val textTop = nativePagePlaceholderTop(visibleTop, visibleBottom,
                if (retryIntersectsWidth) retry.y else null,
                if (retryIntersectsWidth) retry.y + retry.height else null,
                (8f * density).roundToInt())
            val availableHeight = visibleBottom - textTop
            if (availableHeight <= 0) return // Full status semantics remain on the page node.
            val availableWidth = nativePagePlaceholderWidth(visibleRight - visibleLeft, density)
            val textSize = 16f * resources.displayMetrics.scaledDensity
            val failed = index in value.failedPages
            val config = resources.configuration
            val fontWeight = if (Build.VERSION.SDK_INT >= 31) config.fontWeightAdjustment else 0
            val cached = placeholderLayout
            val typographyChanged = cached == null || placeholderTextSize != textSize ||
                placeholderLocales != config.locales || placeholderFontWeight != fontWeight
            if (typographyChanged) {
                // The layout shares this paint. Retire its geometry before a short-pane return
                // can leave changed paint paired with the previous committed typography key.
                placeholderLayout = null
                placeholderPaint.textSize = textSize
                placeholderPaint.textLocales = config.locales
                placeholderPaint.typeface = if (Build.VERSION.SDK_INT >= 31 &&
                    fontWeight != android.content.res.Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED) {
                    android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT,
                        (400 + fontWeight).coerceIn(1, 1000), false)
                } else android.graphics.Typeface.DEFAULT
                placeholderLineHeight = ceil(placeholderPaint.fontSpacing).toInt().coerceAtLeast(1)
            }
            val layout = if (cached != null && !typographyChanged && cached.width == availableWidth &&
                (placeholderHeight == availableHeight || placeholderHeightIndependent && cached.height <= availableHeight) &&
                placeholderFailed == failed && placeholderDirection == layoutDirection) cached else {
                val lineLimit = nativePagePlaceholderLineLimit(availableHeight, placeholderLineHeight)
                if (lineLimit == 0) return
                val message = if (failed) "Page unavailable" else "Loading page"
                fun build(lines: Int) = StaticLayout.Builder.obtain(message, 0, message.length, placeholderPaint, availableWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
                    .setTextDirection(if (layoutDirection == View.LAYOUT_DIRECTION_RTL)
                        TextDirectionHeuristics.FIRSTSTRONG_RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
                    .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
                    .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
                    .setEllipsizedWidth(availableWidth).build()
                var lines = lineLimit
                var measured = build(lines)
                val fallbackMetricsConstrained = measured.height > availableHeight
                // Fallback-font metrics can exceed the base paint's nominal line spacing.
                while (measured.height > availableHeight && lines > 1) {
                    lines = min(lines - 1, (measured.lineCount - 1).coerceAtLeast(1))
                    measured = build(lines)
                }
                measured.also {
                    placeholderLayout = it
                    placeholderHeight = availableHeight
                    placeholderTextSize = textSize
                    val lastLine = it.lineCount - 1
                    // Pixel scrolling must not rebuild complete text that still physically fits.
                    // Truncated or fallback-constrained layouts retain exact-height invalidation.
                    placeholderHeightIndependent = !fallbackMetricsConstrained && lastLine >= 0 &&
                        it.getEllipsisCount(lastLine) == 0 && it.getLineEnd(lastLine) == it.text.length
                    placeholderFailed = failed
                    placeholderLocales = config.locales
                    placeholderFontWeight = fontWeight
                    placeholderDirection = layoutDirection
                }
            }
            if (layout.height > availableHeight) return
            placeholderPaint.color = nativePagePlaceholderInk(value.paper)
            val checkpoint = canvas.save()
            try {
                canvas.clipRect(visibleLeft, textTop, visibleRight, visibleBottom)
                canvas.translate(visibleLeft + (visibleRight - visibleLeft - availableWidth) / 2f,
                    textTop + (availableHeight - layout.height) / 2f)
                placeholderGrain.draw(canvas, this, layout)
            } finally { canvas.restoreToCount(checkpoint) }
        }
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val bitmapDestination = RectF()
        private val fill = Paint()
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val outlineBounds = RectF()
        private val outlineGrain = AllDocHomeGroupGrain().apply { bind(pageControlPalette) }
        private var appearanceDiagramDraw: AppearanceDiagramDraw? = null
        private val diagramLocation = IntArray(2)
        private val diagramVisible = Rect()

        fun clearAppearanceDiagramDraw() { appearanceDiagramDraw = null }

        private fun measureDiagramPlacement(): Boolean {
            if (!isAttachedToWindow || !getLocalVisibleRect(diagramVisible)) return false
            getLocationInWindow(diagramLocation)
            return true
        }

        private fun matchesDiagramPlacement(value: NativeReaderPagesState, previous: AppearanceDiagramDraw) =
            previous.identity == value.identity && previous.revision == value.positionRevision && previous.page == index &&
                previous.viewport == pose && previous.x == diagramLocation[0] && previous.y == diagramLocation[1] &&
                previous.width == width && previous.height == height && previous.density == resources.displayMetrics.density &&
                previous.leading == value.leadingInset && previous.trailing == value.trailingInset && previous.visible == diagramVisible

        private fun rememberAppearanceDiagramDraw(value: NativeReaderPagesState, bitmap: android.graphics.Bitmap,
            geometry: NativePageGeometry) {
            val previous = appearanceDiagramDraw
            val sameBitmap = previous?.bitmap?.get() === bitmap
            if (previous != null && sameBitmap && previous.geometry == geometry &&
                previous.paper == value.paper && matchesDiagramPlacement(value, previous)) return

            val draw = previous ?: AppearanceDiagramDraw(java.lang.ref.WeakReference(bitmap), geometry, pose, value.paper)
            if (previous != null && !sameBitmap) draw.bitmap = java.lang.ref.WeakReference(bitmap)
            draw.geometry = geometry
            draw.paper = value.paper
            draw.identity = value.identity
            draw.revision = value.positionRevision
            draw.page = index
            draw.viewport = pose
            draw.x = diagramLocation[0]
            draw.y = diagramLocation[1]
            draw.width = width
            draw.height = height
            draw.density = resources.displayMetrics.density
            draw.leading = value.leadingInset
            draw.trailing = value.trailingInset
            // Placement checks overwrite diagramVisible, including during fallback.
            draw.visible.set(diagramVisible)
            appearanceDiagramDraw = draw
        }

        fun geometry(): NativePageGeometry? {
            val value = state ?: return null
            val rendered = value.images[index] ?: return null
            val bitmap = rendered.bitmap
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
            val crop = rendered.crop?.takeIf { it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
                it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f && it.width() > 0f && it.height() > 0f }
                ?: RectF(0f, 0f, 1f, 1f)
            return geometry(value, crop)
        }

        private fun geometry(value: NativeReaderPagesState, crop: RectF): NativePageGeometry? {
            return itemGeometry(crop, value.aspects[index] ?: 1.4142135f, width.toFloat(), height, value.horizontal)
        }

        fun pointAt(x: Float, y: Float, allowOutside: Boolean = false): PagePoint? {
            val geometry = geometry() ?: return null
            val source = geometry.sourceAt(x, y)
            if (!allowOutside && (source.x !in geometry.source.left..geometry.source.right || source.y !in geometry.source.top..geometry.source.bottom)) return null
            val radius = 24f * resources.displayMetrics.density / geometry.scale
            return PagePoint(this, PointF(source.x, source.y / geometry.fullHeight),
                PointF(radius, radius / geometry.fullHeight), PointF(1f, geometry.fullHeight))
        }

        private fun updateHandles(selected: NativeReaderPageSelection, geometry: NativePageGeometry) {
            val value = state
            if (selected.page != index || value?.active != true || !callbacks.allowed(value.identity) ||
                !isAttachedToWindow || !getGlobalVisibleRect(handleVisible, handleOrigin)) {
                handles.clear()
                return
            }
            val density = resources.displayMetrics.densityDpi
            val uiMode = resources.configuration.uiMode
            if (density != handleDensity || uiMode != handleUiMode) {
                handles = ReaderSelectionGrips(context).apply { bind(pageControlPalette) }
                handleDensity = density
                handleUiMode = uiMode
            }
            val source = geometry.source
            val start = geometry.itemAt(selected.start.x.coerceIn(source.left, source.right),
                (selected.start.y * geometry.fullHeight).coerceIn(source.top, source.bottom))
            val end = geometry.itemAt(selected.end.x.coerceIn(source.left, source.right),
                (selected.end.y * geometry.fullHeight).coerceIn(source.top, source.bottom))
            handleVisible.offset(-handleOrigin.x, -handleOrigin.y)
            val lower = presentationLowerExposure()
            val lowerBand = lower?.band
            val viewportLeft = lowerBand?.left?.toInt() ?: 0
            val viewportRight = lowerBand?.right?.toInt() ?: this@NativeReaderPages.width
            val viewportBottom = lowerBand?.bottom?.toInt() ?: displayBottom
            val viewportTop = if (value.normalCutoutReclaimed) maxOf(displayTop, value.selectionInsets.top) else displayTop
            if ((clippedPresentation || value.normalCutoutReclaimed) &&
                !handleVisible.intersect(viewportLeft - left, viewportTop - top,
                    viewportRight - left, viewportBottom - top)) {
                handles.clear()
                return
            }
            handleClip.set(handleVisible)
            if (callbacks.visibleDockBounds(handleDock)) handleDock.offset(-handleOrigin.x, -handleOrigin.y)
            else handleDock.setEmpty()
            handles.setViewport(handleClip, handleDock)
            fun clearOfLowerOcclusion(point: PointF) = !clippedPresentation || !paintBehindPresentationDock ||
                point.y + top < displayBottom || lower?.accepts(point.x + left, point.y + top) == true
            handles.place(NativeReaderSelectionHandle.Start, start.x, start.y, selected.startRtl,
                visible = selection?.showsHandle(index, true) == true && clearOfLowerOcclusion(start))
            handles.place(NativeReaderSelectionHandle.End, end.x, end.y, selected.endRtl,
                visible = selection?.showsHandle(index, false) == true && clearOfLowerOcclusion(end))
        }

        fun dockRevealDistance(selected: NativeReaderPageSelection, endpoint: NativeReaderSelectionHandle): Int {
            updateHandles(selected, geometry() ?: return 0)
            return handles.dockRevealDistance(endpoint, height)
        }

        fun selectionGripHeight(selected: NativeReaderPageSelection): Int = if (!handles.hasArtwork) 0 else maxOf(
            handles.artworkHeight(NativeReaderSelectionHandle.Start, selected.startRtl),
            handles.artworkHeight(NativeReaderSelectionHandle.End, selected.endRtl))

        fun handleAnchor(selected: NativeReaderPageSelection, handle: NativeReaderSelectionHandle): PointF? {
            val geometry = geometry() ?: return null
            val tip = if (handle == NativeReaderSelectionHandle.Start) selected.start else selected.end
            return geometry.itemAt(tip.x.coerceIn(geometry.source.left, geometry.source.right),
                (tip.y * geometry.fullHeight).coerceIn(geometry.source.top, geometry.source.bottom))
        }

        fun handleAt(x: Float, y: Float, selected: NativeReaderPageSelection): NativeReaderSelectionHandle? {
            updateHandles(selected, geometry() ?: return null)
            return handles.pick(x, y)
        }

        fun copySelectionHandleBounds(selected: NativeReaderPageSelection, out: Rect): Boolean {
            updateHandles(selected, geometry() ?: return false)
            val bounds = RectF()
            val endpointBounds = RectF()
            for (endpoint in NativeReaderSelectionHandle.entries) {
                if (handles.copyPaintedBounds(endpoint, endpointBounds))
                    bounds.union(endpointBounds)
                if (handles.copyTouchBounds(endpoint, endpointBounds)) bounds.union(endpointBounds)
            }
            bounds.roundOut(out)
            return !out.isEmpty
        }

        fun selectionBounds(selected: NativeReaderPageSelection): RectF? {
            val geometry = geometry() ?: return null
            if (selected.boxes.isEmpty()) return null
            val bounds = RectF(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
            selected.boxes.forEach { box ->
                val a = geometry.itemAt(box.left, box.top * geometry.fullHeight)
                val b = geometry.itemAt(box.right, box.bottom * geometry.fullHeight)
                bounds.left = minOf(bounds.left, a.x, b.x); bounds.top = minOf(bounds.top, a.y, b.y)
                bounds.right = maxOf(bounds.right, a.x, b.x); bounds.bottom = maxOf(bounds.bottom, a.y, b.y)
            }
            return bounds
        }

        fun visibleRegion(): PageRegion? {
            val image = state?.images?.get(index) ?: return null
            // Ordinary detail tiles belong to the ordinary visual draw, not a selected raster.
            if (image.renderedLabels != null) return null
            val bitmap = image.bitmap
            val geometry = geometry() ?: return null
            return nativePageVisibleRegion(bitmap.width, bitmap.height, geometry, displayedItemRegion(paintedBottom))
        }

        private fun displayedItemRegion(bottom: Int = displayBottom) =
            RectF(max(0f, -left.toFloat()), max(0f, displayTop - top.toFloat()),
                min(width.toFloat(), this@NativeReaderPages.width - left.toFloat()),
                min(height.toFloat(), bottom - top.toFloat()))

        fun accessibleRegions(geometry: NativePageGeometry): List<RectF> {
            val source = RectF(geometry.source.left, geometry.source.top / geometry.fullHeight,
                geometry.source.right, geometry.source.bottom / geometry.fullHeight)
            val lower = presentationLowerExposure()?.regions().orEmpty().mapNotNull { visible ->
                visible.offset(-left.toFloat(), -top.toFloat())
                visible.takeIf { it.intersect(0f, 0f, width.toFloat(), height.toFloat()) }
            }
            return (listOf(displayedItemRegion()) + lower).mapNotNull { visible ->
                nativeAccessiblePageRegion(1, 1, source, visible) {
                    val point = geometry.sourceAt(it.x, it.y)
                    PointF(point.x, point.y / geometry.fullHeight)
                }
            }
        }
        override fun onDraw(canvas: Canvas) {
            if (BuildConfig.DEBUG) drawDiagnostic?.begin()
            val value = state ?: return
            val rendered = value.images[index] ?: run {
                displayedBitmap = null
                displayedPose = null
                val previous = appearanceDiagramDraw
                val bitmap = value.appearanceDiagram?.get()
                if (value.standaloneDiagram && value.horizontal && value.count == 1 && index == 0 &&
                    !value.active && index !in value.failedPages && bitmap != null &&
                    !bitmap.isRecycled && previous != null && previous.bitmap.get() === bitmap &&
                    previous.geometry.fullHeight == (value.aspects[index] ?: 1.4142135f) &&
                    measureDiagramPlacement() && matchesDiagramPlacement(value, previous)) {
                    // The uncropped aspect and every placement input still match the saved draw.
                    drawBase(canvas, value.horizontal, previous.paper, bitmap, previous.geometry)
                    canvas.restore()
                    return
                }
                clearAppearanceDiagramDraw()
                canvas.drawColor(value.paper)
                drawPlaceholder(canvas, value)
                return
            }
            val bitmap = rendered.bitmap
            if (bitmap.isRecycled) return
            val geometry = geometry() ?: return
            displayedBitmap = bitmap
            displayedPose = pose
            drawBase(canvas, value.horizontal, value.paper, bitmap, geometry)
            if (value.standaloneDiagram && value.horizontal && value.count == 1 && index == 0 &&
                rendered.crop == null && rendered.renderedLabels == null && index !in value.details && measureDiagramPlacement()) {
                rememberAppearanceDiagramDraw(value, bitmap, geometry)
            } else clearAppearanceDiagramDraw()
            val source = geometry.source
            value.details[index]?.let { detail ->
                if (!detail.bitmap.isRecycled) {
                    val region = detail.region
                    bitmapDestination.set(region.left, region.top * geometry.fullHeight,
                        region.right, region.bottom * geometry.fullHeight)
                    canvas.drawRect(bitmapDestination, fill)
                    canvas.drawBitmap(detail.bitmap, null, bitmapDestination, paint)
                    if (BuildConfig.DEBUG) drawDiagnostic?.detail(detail)
                }
            }
            if (Color.alpha(pageOutlineColor) != 0) drawPageOutline(canvas, geometry)
            val highlight = currentHighlight(value)?.takeIf { it.page == index }
            val currentSelection = selection?.takeUnless { it.usesChangedGeometry(::staleSelectionPage) }
            val selectedRange = currentSelection?.rangeOn(index)
            canvas.restore() // return from drawBase's document transform to this View
            if (highlight?.boxes?.isNotEmpty() == true || selectedRange != null) {
                val painter = highlightPainter ?: AllDocSelectionHandlePainter().also {
                    it.bind(pageControlPalette)
                    highlightPainter = it
                }
                painter.drawOverlay(canvas, this, inkBounds = {
                    // No bounds/matrix scratch is allocated or evaluated on flat/pending frames.
                    val bounds = highlightBounds ?: RectF().also { highlightBounds = it }
                    val pathBounds = highlightPathBounds ?: RectF().also { highlightPathBounds = it }
                    val transform = highlightTransform ?: Matrix().also { highlightTransform = it }
                    bounds.setEmpty()
                    highlight?.boxes?.forEach { box ->
                        bounds.union(box.left, box.top * geometry.fullHeight,
                            box.right, box.bottom * geometry.fullHeight)
                    }
                    selectedRange?.highlightPath?.let { path ->
                        path.computeBounds(pathBounds, true)
                        pathBounds.top *= geometry.fullHeight
                        pathBounds.bottom *= geometry.fullHeight
                        bounds.union(pathBounds)
                    }
                    transform.setTranslate(geometry.centerX, geometry.centerY)
                    transform.preRotate(pose.rotation * 90f)
                    transform.preScale(geometry.scale, geometry.scale)
                    transform.preTranslate(-source.centerX(), -source.centerY())
                    transform.mapRect(bounds)
                    bounds
                }) { overlay ->
                    overlay.translate(geometry.centerX, geometry.centerY)
                    overlay.rotate(pose.rotation * 90f)
                    overlay.scale(geometry.scale, geometry.scale)
                    overlay.translate(-source.centerX(), -source.centerY())
                    overlay.clipRect(source)
                    highlight?.boxes?.forEach { box ->
                        fill.color = 0x66ffc107
                        overlay.drawRect(box.left, box.top * geometry.fullHeight,
                            box.right, box.bottom * geometry.fullHeight, fill)
                    }
                    currentSelection?.draw(overlay, index, geometry.fullHeight, fill,
                        renderedLabels = rendered.renderedLabels != null)
                }
            }
            selectedRange?.let { selected ->
                updateHandles(selected, geometry)
                handles.draw(canvas, this)
            }
            if (canvas.isHardwareAccelerated && !value.horizontal && pose.zoom == 1f &&
                rendered.crop == null && rendered.renderedLabels == null) {
                fitMoveDocument = value.identity
                fitMoveRevision = value.positionRevision
                fitMoveGeneration = bitmap.generationId
            } else fitMoveDocument = Long.MIN_VALUE
            if (BuildConfig.DEBUG) drawDiagnostic?.complete(value, index, rendered, geometry, pose,
                this, this@NativeReaderPages, diagnosticPublicationEpoch)
        }

        private fun drawPageOutline(canvas: Canvas, geometry: NativePageGeometry) {
            val source = geometry.source
            val scale = geometry.scale
            val stroke = resources.displayMetrics.density
            val inset = stroke / scale / 2f
            val left = source.left + inset
            val top = source.top + inset
            outlineBounds.set(left * scale, top * scale, max(left, source.right - inset) * scale,
                max(top, source.bottom - inset) * scale)
            edge.color = pageOutlineColor
            edge.strokeWidth = stroke
            val saved = canvas.save()
            try {
                // Keep drawBase's source clip and quarter turn. The painter's thin mask bands
                // and grain use pixel units, so cancel the normalized page scale for this draw.
                canvas.scale(1f / scale, 1f / scale)
                outlineGrain.drawOutline(canvas, this, outlineBounds, radius = 0f, paint = edge)
            } finally {
                canvas.restoreToCount(saved)
            }
        }

        private fun drawBase(canvas: Canvas, horizontal: Boolean, paper: Int, bitmap: android.graphics.Bitmap,
            geometry: NativePageGeometry) {
            val source = geometry.source
            canvas.save()
            canvas.translate(geometry.centerX, geometry.centerY)
            canvas.rotate(pose.rotation * 90f)
            canvas.scale(geometry.scale, geometry.scale)
            canvas.translate(-source.centerX(), -source.centerY())
            if (horizontal) {
                // The presentation slot can include letterboxes; frame the transformed paper only.
                val spread = 2f * resources.displayMetrics.density / geometry.scale
                fill.color = ColorUtils.setAlphaComponent(Color.BLACK, (255f * .18f).roundToInt())
                canvas.drawRect(source.left - spread, source.top - spread,
                    source.right + spread, source.bottom + spread, fill)
            }
            canvas.clipRect(source)
            fill.color = paper
            canvas.drawRect(source, fill)
            bitmapDestination.set(0f, 0f, 1f, geometry.fullHeight)
            canvas.drawBitmap(bitmap, null, bitmapDestination, paint)
        }
    }

    private class AppearanceDiagramDraw(var bitmap: java.lang.ref.WeakReference<android.graphics.Bitmap>,
        var geometry: NativePageGeometry, var viewport: ViewportState, var paper: Int) {
        var identity = 0L
        var revision = 0L
        var page = 0
        var x = 0
        var y = 0
        var width = 0
        var height = 0
        var density = 0f
        var leading = 0
        var trailing = 0
        val visible = Rect()
    }

    // Debug-only, bounded scalar snapshots. No bitmap, document, session or view is retained.
    // Two slots keep the previous completed CPU draw intact if a later draw exits early or fails.
    private class PageDrawDiagnostic {
        private var documentEpoch = Long.MIN_VALUE
        private var page = -1
        private var attempt = 0L
        private var completedAttempt = 0L
        private var decisionSequence = 0L
        private var attemptAtDecision = 0L
        private var translationEligible = false
        private var skippedRefresh = false
        private var pending = DiagnosticDraw()
        private var completed = DiagnosticDraw()
        fun bind(identity: Long, index: Int) {
            if (identity == documentEpoch && page == index) return
            clear(); documentEpoch = identity; page = index
        }
        fun clear() {
            documentEpoch = Long.MIN_VALUE; page = -1; attempt = 0; completedAttempt = 0
            decisionSequence = 0
        }
        fun motionDecision(eligible: Boolean, reuse: Boolean) {
            decisionSequence++
            attemptAtDecision = attempt
            translationEligible = eligible
            skippedRefresh = reuse
        }
        fun begin() { attempt++; pending.detailPresent = false }
        fun detail(value: ReaderPageDetail) {
            pending.detailPresent = true
            pending.detailTag = System.identityHashCode(value)
            pending.detail.capture(value.bitmap)
            pending.region[0] = value.region.left.toRawBits(); pending.region[1] = value.region.top.toRawBits()
            pending.region[2] = value.region.right.toRawBits(); pending.region[3] = value.region.bottom.toRawBits()
            pending.regionWidth = value.region.width; pending.regionHeight = value.region.height
        }
        fun complete(value: NativeReaderPagesState, index: Int, rendered: ReaderPageImage,
            geometry: NativePageGeometry, pose: ViewportState, page: View, parent: View,
            publicationEpoch: Long) {
            pending.documentEpoch = value.identity; pending.page = index
            pending.positionRevision = value.positionRevision; pending.publicationEpoch = publicationEpoch
            pending.imagesTag = System.identityHashCode(value.images); pending.detailsTag = System.identityHashCode(value.details)
            pending.baseTag = System.identityHashCode(rendered); pending.base.capture(rendered.bitmap)
            pending.requestedWidth = rendered.renderWidth
            val theme = rendered.themeContext
            pending.themeTag = if (theme == null) 0 else System.identityHashCode(theme)
            pending.sourceTag = if (theme?.vectorSource == null) 0 else System.identityHashCode(theme.vectorSource)
            pending.fittedWidth = theme?.width ?: 0; pending.fittedHeight = theme?.height ?: 0
            pending.geometry[0] = geometry.source.left.toRawBits(); pending.geometry[1] = geometry.source.top.toRawBits()
            pending.geometry[2] = geometry.source.right.toRawBits(); pending.geometry[3] = geometry.source.bottom.toRawBits()
            pending.geometry[4] = geometry.centerX.toRawBits(); pending.geometry[5] = geometry.centerY.toRawBits()
            pending.geometry[6] = geometry.scale.toRawBits(); pending.geometry[7] = geometry.fullHeight.toRawBits()
            pending.geometryRotation = geometry.rotation
            pending.pose[0] = pose.zoom.toRawBits(); pending.pose[1] = pose.centerX.toRawBits(); pending.pose[2] = pose.centerY.toRawBits()
            pending.poseRotation = pose.rotation
            pending.bounds[0] = page.left; pending.bounds[1] = page.top
            pending.bounds[2] = page.width; pending.bounds[3] = page.height
            pending.bounds[4] = parent.width; pending.bounds[5] = parent.height
            pending.bounds[6] = parent.paddingLeft; pending.bounds[7] = parent.paddingTop
            pending.bounds[8] = parent.paddingRight; pending.bounds[9] = parent.paddingBottom
            page.getLocationOnScreen(pending.screenOrigin)
            val previous = completed; completed = pending; pending = previous
            completedAttempt = attempt
        }
        fun json(identity: Long?, index: Int): JSONObject {
            val current = completedAttempt > 0 && completed.documentEpoch == identity && completed.page == index
            return JSONObject().put("attempt", attempt).put("completedAttempt", completedAttempt)
                .put("latestAttemptCompleted", attempt > 0 && attempt == completedAttempt)
                .put("currentPageCompleted", current)
                .put("status", when {
                    !current -> "unavailable_no_completed_current_page_image_draw"
                    attempt != completedAttempt -> "partial_later_attempt_did_not_complete_image_draw"
                    else -> "completed_cpu_image_draw"
                })
                .put("lastCompletedImageDraw", if (completedAttempt > 0) completed.json() else JSONObject.NULL)
                .put("lastMotionReuseDecision", if (decisionSequence == 0L) JSONObject.NULL else JSONObject()
                    .put("sequence", decisionSequence).put("attemptAtDecision", attemptAtDecision)
                    .put("translationEligible", translationEligible)
                    .put("rowEligible", if (translationEligible) skippedRefresh else JSONObject.NULL)
                    .put("skippedRefresh", skippedRefresh))
        }
    }

    private class DiagnosticDraw {
        var documentEpoch = 0L; var page = -1; var positionRevision = 0L; var publicationEpoch = 0L
        var imagesTag = 0; var detailsTag = 0; var baseTag = 0; var detailTag = 0
        val base = DiagnosticBitmap(); val detail = DiagnosticBitmap()
        var requestedWidth = 0; var themeTag = 0; var sourceTag = 0; var fittedWidth = 0; var fittedHeight = 0
        var detailPresent = false; val region = IntArray(4); var regionWidth = 0; var regionHeight = 0
        val geometry = IntArray(8); var geometryRotation = 0
        val pose = IntArray(3); var poseRotation = 0
        val bounds = IntArray(10); val screenOrigin = IntArray(2)
        fun json() = JSONObject().put("documentEpoch", documentEpoch).put("page", page)
            .put("positionRevision", positionRevision).put("publicationEpoch", publicationEpoch)
            .put("imagesTag", imagesTag).put("detailsTag", detailsTag)
            .put("base", JSONObject().put("wrapperTag", baseTag).put("bitmap", base.json())
                .put("requestedWidth", requestedWidth).put("themeContextTag", themeTag).put("vectorSourceTag", sourceTag)
                .put("fittedContextWidth", fittedWidth).put("fittedContextHeight", fittedHeight))
            .put("detail", if (detailPresent) JSONObject().put("wrapperTag", detailTag).put("bitmap", detail.json())
                .put("region", diagnosticFloats(region, arrayOf("left", "top", "right", "bottom")))
                .put("regionOutputWidth", regionWidth).put("regionOutputHeight", regionHeight) else JSONObject.NULL)
            .put("geometry", diagnosticFloats(geometry, arrayOf("sourceLeft", "sourceTop", "sourceRight", "sourceBottom",
                "centerX", "centerY", "scale", "fullHeight")).put("rotation", geometryRotation))
            .put("pose", diagnosticFloats(pose, arrayOf("zoom", "centerX", "centerY")).put("rotation", poseRotation))
            .put("bounds", JSONObject().put("left", bounds[0]).put("top", bounds[1]).put("width", bounds[2]).put("height", bounds[3])
                .put("parentWidth", bounds[4]).put("parentHeight", bounds[5])
                .put("parentPaddingLeft", bounds[6]).put("parentPaddingTop", bounds[7])
                .put("parentPaddingRight", bounds[8]).put("parentPaddingBottom", bounds[9])
                .put("screenX", screenOrigin[0]).put("screenY", screenOrigin[1]))
    }

    private class DiagnosticBitmap {
        var tag = 0; var generation = 0; var width = 0; var height = 0; var recycled = false
        var config: android.graphics.Bitmap.Config? = null
        fun capture(bitmap: android.graphics.Bitmap) {
            tag = System.identityHashCode(bitmap); recycled = bitmap.isRecycled
            if (recycled) { generation = 0; width = 0; height = 0; config = null; return }
            generation = bitmap.generationId; width = bitmap.width; height = bitmap.height; config = bitmap.config
        }
        fun json() = JSONObject().put("identityTag", tag).put("generationId", generation)
            .put("width", width).put("height", height).put("config", config?.name ?: JSONObject.NULL).put("recycled", recycled)
    }

    private companion object {
        fun diagnosticFloats(bits: IntArray, names: Array<String>): JSONObject = JSONObject().also { result ->
            for (index in bits.indices) result.put(names[index], JSONObject().put("rawBits", bits[index])
                .put("value", Float.fromBits(bits[index]).toString()))
        }
        fun diagnosticRegion(region: PageRegion): JSONObject = diagnosticFloats(
            intArrayOf(region.left.toRawBits(), region.top.toRawBits(), region.right.toRawBits(), region.bottom.toRawBits()),
            arrayOf("left", "top", "right", "bottom")).put("outputWidth", region.width).put("outputHeight", region.height)
    }
}

internal data class NativePageGeometry(val source: RectF, val centerX: Float, val centerY: Float,
    val scale: Float, val rotation: Int, val fullHeight: Float = 1f) {
    fun sourceAt(x: Float, y: Float): PointF {
        val dx = (x - centerX) / scale
        val dy = (y - centerY) / scale
        val point = when (rotation) {
            1 -> PointF(dy, -dx)
            2 -> PointF(-dx, -dy)
            3 -> PointF(-dy, dx)
            else -> PointF(dx, dy)
        }
        return PointF(source.centerX() + point.x, source.centerY() + point.y)
    }
    fun itemAt(x: Float, y: Float): PointF {
        val dx = (x - source.centerX()) * scale
        val dy = (y - source.centerY()) * scale
        val point = when (rotation) {
            1 -> PointF(-dy, dx)
            2 -> PointF(-dx, -dy)
            3 -> PointF(dy, -dx)
            else -> PointF(dx, dy)
        }
        return PointF(centerX + point.x, centerY + point.y)
    }
}

/** Page coordinates are independent of the integer dimensions of any published raster. */
internal fun nativePageImageExtent(width: Float, height: Float, aspect: Float, pose: ViewportState,
    horizontal: Boolean, inset: Float): Float {
    val ratio = aspect.takeIf { it.isFinite() && it > 0f } ?: 1.4142135f
    val rotated = if (pose.rotation % 2 == 0) ratio else 1f / ratio
    val base = if (horizontal) min(width, (height - 2f * inset).coerceAtLeast(1f) / rotated) else width * rotated
    return (base * pose.zoom).coerceIn(1f, 131000f)
}

internal fun nativeCanonicalPageGeometry(crop: RectF, displayAspect: Float, width: Float, height: Float,
    pose: ViewportState, horizontal: Boolean, inset: Float, originY: Float = 0f): NativePageGeometry? {
    if (!displayAspect.isFinite() || displayAspect <= 0f || !width.isFinite() || width <= 0f ||
        !height.isFinite() || height <= 0f || !inset.isFinite() ||
        !crop.left.isFinite() || !crop.top.isFinite() || !crop.right.isFinite() || !crop.bottom.isFinite() ||
        crop.left < 0f || crop.top < 0f || crop.right > 1f || crop.bottom > 1f || crop.width() <= 0f || crop.height() <= 0f) return null
    val fullHeight = displayAspect * crop.width() / crop.height()
    if (!fullHeight.isFinite() || fullHeight <= 0f) return null
    val source = RectF(crop.left, crop.top * fullHeight, crop.right, crop.bottom * fullHeight)
    val sideways = pose.rotation % 2 != 0
    val rw = if (sideways) source.height() else source.width()
    val rh = if (sideways) source.width() else source.height()
    val scale = if (horizontal) min(width / rw * min(1f, pose.zoom),
        (height - 2f * inset).coerceAtLeast(1f) / rh * pose.zoom)
    else min(width / rw * pose.zoom, height / rh)
    if (!scale.isFinite() || scale <= 0f) return null
    val cross = nativePageCrossCenter(pose, (pose.rotation + if (horizontal) 3 else 0) % 4)
    val axis = if (horizontal) height else width
    val extent = (if (horizontal) rh else rw) * scale
    val half = min(.5f, axis / (2f * extent))
    val shift = (.5f - cross.coerceIn(half, 1f - half)) * extent
    return NativePageGeometry(source, width / 2f + if (horizontal) 0f else shift,
        originY + (height / 2f + if (horizontal) shift else 0f), scale, pose.rotation, fullHeight)
}

/** Normalize only the constrained axis, retaining the along-page reveal and admissible pans. */
internal fun nativePageCanonicalCrossPose(pose: ViewportState, geometry: NativePageGeometry,
    axis: Float, horizontal: Boolean): ViewportState {
    val crossIsY = (pose.rotation % 2 != 0) != horizontal
    val extent = (if (crossIsY) geometry.source.height() else geometry.source.width()) * geometry.scale
    val half = min(.5f, axis / (2f * extent))
    // The bounds are symmetric: clamp in source coordinates to avoid rounding an already
    // admissible centre through a reversed-axis 1 - (1 - centre) conversion.
    return if (crossIsY) pose.copy(centerY = pose.centerY.coerceIn(half, 1f - half))
        else pose.copy(centerX = pose.centerX.coerceIn(half, 1f - half))
}

private fun nativePageCrossCenter(pose: ViewportState, rotation: Int): Float = when (rotation) {
    1 -> 1f - pose.centerY
    2 -> 1f - pose.centerX
    3 -> pose.centerY
    else -> pose.centerX
}

internal fun nativePagePan(pose: ViewportState, axis: Float, focus: Float, pan: Float,
    previousZoom: Float, horizontal: Boolean, baseCross: Float): ViewportState {
    if (axis <= 0f || !axis.isFinite() || baseCross <= 0f || !baseCross.isFinite() || !focus.isFinite() || !pan.isFinite()) return pose
    val rotation = (pose.rotation + if (horizontal) 3 else 0) % 4
    val previousHalf = min(.5f, axis / (2f * baseCross * previousZoom))
    val center = nativePageCrossCenter(pose, rotation).coerceIn(previousHalf, 1f - previousHalf)
    val half = min(.5f, axis / (2f * baseCross * pose.zoom))
    val next = (center + (focus - axis / 2f) / (baseCross * previousZoom) -
        (focus + pan - axis / 2f) / (baseCross * pose.zoom)).coerceIn(half, 1f - half)
    return when (rotation) {
        1 -> pose.copy(centerY = 1f - next)
        2 -> pose.copy(centerX = 1f - next)
        3 -> pose.copy(centerY = next)
        else -> pose.copy(centerX = next)
    }
}
