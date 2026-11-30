package app.smallthingz.alldoc.oacp

import app.smallthingz.alldoc.ui.NativeGraphicsMemory
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.ui.NativeControlStyle
import app.smallthingz.alldoc.ui.NativeReaderTheme
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import smallthingz.ui.dsl.nativeView
import app.smallthingz.alldoc.ui.readerAction
import smallthingz.ui.components.NativeMaterialButtonStyle
import app.smallthingz.alldoc.ui.readerCircularProgress
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import org.oacp.android.Oacp
import org.oacp.android.OacpParams
import org.oacp.android.OacpResult

/** OACP foreground adapter. Private results always have an explicit recipient. */
class DocumentCapabilityActivity : ComponentActivity() {
    private lateinit var model: DocumentCapabilityModel
    private var request: CapabilityRequest? = null
    private var header: Pair<String, String>? = null
    private var recipient: String? = null
    private var recipientName = ""
    private var failure: String? = null
    private var completed = false
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) cancel() else request?.let { model.start(it.copy(uri = uri)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeGraphicsMemory.install(application, this)
        enableEdgeToEdge()
        model = ViewModelProvider(this)[DocumentCapabilityModel::class.java]
        try {
            header = CapabilityRequest.header(intent, packageName)
            val params = OacpParams(intent)
            val initialCaller = if (Build.VERSION.SDK_INT >= 35) {
                getInitialCaller().let { it.getPackage() to it.getUid() }
            } else null
            val caller = callingPackage ?: initialCaller?.takeIf { it.second >= 0 }?.first
            recipient = caller ?: params.getString("recipient_package")?.takeIf { it.length in 1..256 }
            val target = recipient ?: throw CapabilityFailure(Oacp.ERROR_MISSING_PARAMETERS, "A reply app is required.")
            val application = packageManager.getApplicationInfo(target, 0)
            if (callingPackage == null && caller != null && initialCaller?.second != application.uid)
                throw CapabilityFailure(Oacp.ERROR_NOT_AUTHORIZED, "The calling app could not be verified.")
            recipientName = packageManager.getApplicationLabel(application).toString().takeScalarSafe(120)
            request = CapabilityRequest.parse(intent, packageName)
            val source = request!!.uri
            if (caller != null && source != null) {
                val owner = packageManager.resolveContentProvider(source.authority.orEmpty(), 0)?.applicationInfo?.uid
                val granted = checkUriPermission(source, -1, application.uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                if (owner != application.uid && !granted)
                    throw CapabilityFailure(Oacp.ERROR_NOT_AUTHORIZED, "The calling app cannot read this document.")
                if (model.start(request!!)) OacpResult.accepted().send(this, request!!.requestId, request!!.capability, target)
            }
            // Without authenticated caller identity, only a fresh user picker selection is admitted.
        } catch (error: Exception) {
            val code = (error as? CapabilityFailure)?.code ?: Oacp.ERROR_INVALID_PARAMETERS
            failure = (error as? CapabilityFailure)?.message ?: "Could not open this document request."
            finishWith(OacpResult.error(code, failure!!), RESULT_CANCELED, code = code)
        }
        if (isFinishing) return
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancel()
        })
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + .5f).toInt()
        val column = nativeView(this, ::LinearLayout) {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val scroll = nativeView(this, ::ScrollView) {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.uiState.collect { state ->
                    val outcome = state.result
                    if (outcome != null && model.takeResult()) {
                        when (outcome) {
                            is CapabilityOutcome.Success -> {
                                val target = recipient ?: return@collect
                                try {
                                    val uri = outcome.uri
                                    grantUriPermission(target, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    val data = mapOf("uri" to uri.toString(), "mimeType" to outcome.mime,
                                        "bytes" to outcome.bytes, "format" to outcome.format,
                                        "fidelity" to outcome.fidelity, "warnings" to outcome.warnings) +
                                        (outcome.worksheet ?: mapOf("page" to outcome.page, "continuous" to outcome.continuous))
                                    finishWith(OacpResult.success("Document ready.", data), RESULT_OK, uri, outcome.mime)
                                    model.releaseResult()
                                } catch (_: Exception) {
                                    model.rejectResult()
                                    finishWith(OacpResult.error(Oacp.ERROR_INTERNAL, "Could not share the result."), RESULT_CANCELED, code = Oacp.ERROR_INTERNAL)
                                }
                            }
                            is CapabilityOutcome.Failure -> finishWith(if (outcome.code == Oacp.ERROR_CANCELLED)
                                OacpResult.cancelled(outcome.message) else OacpResult.error(outcome.code, outcome.message), RESULT_CANCELED, code = outcome.code)
                        }
                    }
                    if (!isFinishing) renderContent(column, state, dp(16))
                }
            }
        }
    }

    private fun renderContent(column: LinearLayout, state: CapabilityUiState, spacing: Int) {
        val palette = NativeReaderTheme.apply(this, state.appAppearance)
        val controls = NativeControlStyle(palette).palette
        fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
        val bodyStyle = NativeTextStyle(16f, 24f, letterSpacingSp = .5f)
        column.setBackgroundColor(palette.background)
        column.removeAllViews()
        fun label(value: String, style: NativeTextStyle = bodyStyle) {
            column.addView(NativeText(this, controls, style).apply {
                text = value
                gravity = Gravity.CENTER
            })
        }
        fun space(height: Int = spacing) { column.addView(View(this), LinearLayout.LayoutParams(1, height)) }
        fun button(value: String, primary: Boolean = false, action: () -> Unit) {
            column.addView(readerAction(this, value, if (primary) controls else controls.copy(content = palette.accent),
                primary, NativeMaterialButtonStyle(if (primary) 24 else 12, minimumHeightDp = 48), onClick = action), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        label("AllDoc", NativeTextStyle(22f, 28f))
        space(dp(24))
        when {
            failure != null -> { label(failure!!); button("Close", action = ::cancel) }
            state.running -> {
                column.addView(readerCircularProgress(this, palette.accent, lifecycleScope, strokeWidthDp = 4f),
                    LinearLayout.LayoutParams(dp(48), dp(48)))
                space()
                label("Reading document…")
                button("Cancel", action = ::cancel)
            }
            else -> {
                label("Send to $recipientName", NativeTextStyle(16f, 24f, weight = 500, letterSpacingSp = .2f))
                label(recipient.orEmpty(), NativeTextStyle(12f, 16f, letterSpacingSp = .4f))
                space(dp(20))
                button("Choose document", primary = true) {
                    try { picker.launch(app.smallthingz.alldoc.core.DocumentFormats.pickerMimeTypes) }
                    catch (_: android.content.ActivityNotFoundException) {
                        failure = "No document picker is installed."
                        renderContent(column, model.uiState.value, spacing)
                    }
                }
                button("Cancel", action = ::cancel)
            }
        }
    }

    // A second launch must not replace the recipient of work already in progress.
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent) }

    private fun cancel() {
        model.cancel()
        finishWith(OacpResult.cancelled("Cancelled."), RESULT_CANCELED, code = Oacp.ERROR_CANCELLED)
    }

    private fun finishWith(result: OacpResult, status: Int, uri: Uri? = null, mime: String? = null, code: String? = null) {
        if (completed) return
        completed = true
        val current = header
        // A failed broadcast must not strand the Activity or suppress its result callback.
        if (current != null && recipient != null) runCatching { result.send(this, current.first, current.second, recipient) }
        setResult(status, Intent().apply {
            putExtra(Oacp.EXTRA_REQUEST_ID, current?.first)
            putExtra(Oacp.EXTRA_STATUS, if (status == RESULT_OK) Oacp.STATUS_COMPLETED else if (code == Oacp.ERROR_CANCELLED) Oacp.STATUS_CANCELLED else Oacp.STATUS_FAILED)
            code?.let { putExtra(Oacp.EXTRA_ERROR_CODE, it) }
            if (uri != null) {
                setDataAndType(uri, mime)
                clipData = ClipData.newRawUri("Document result", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        })
        finish()
    }
}
