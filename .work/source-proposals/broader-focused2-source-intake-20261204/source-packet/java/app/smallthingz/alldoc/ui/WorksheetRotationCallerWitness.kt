package app.smallthingz.alldoc.ui

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Read-only, digest-only witness of the exposed caller subtree; never a hidden-state claim. */
@android.annotation.SuppressLint("NewApi") // guard requires API30; no newer node APIs are used.
internal object WorksheetRotationCallerWitness {
    private const val CLOCK = "com.android.deskclock"
    private const val COMPONENT = "com.android.deskclock.worldclock.CitySelectionActivity"
    private val portrait = Rect(0, 0, 1080, 2400)
    // Fixed diagnostic vocabulary only; no node values or exception messages.
    private enum class Stage {
        SNAPSHOT_START, SERVICE_FLAGS_BEFORE, ACTIVE_ROOT, SNAPSHOT_SETUP, ROOT_ID,
        NODE_LIMITS, NODE_OWNERSHIP_REFRESH, NODE_PASSWORD, NODE_TEXT_SELECTION,
        EDITABLE_SELECTION, SCROLL_POSITION_METADATA, NODE_FIELDS, NODE_GEOMETRY,
        NODE_ACTIONS, NODE_RANGE, NODE_COLLECTION, NODE_COLLECTION_ITEM,
        CHILD_ACQUISITION, CHILD_POSITION, VISIBLE_COLLECTION_POSITION,
        ROOT_GEOMETRY, SERVICE_FLAGS_AFTER, DIGEST_FINALIZATION, CLEANUP, SNAPSHOT_EQUALITY,
        COLLECTION_ROW_COUNT_READ, COLLECTION_ROW_COUNT_VALIDATION,
        COLLECTION_COLUMN_COUNT_READ, COLLECTION_COLUMN_COUNT_VALIDATION,
        VISIBLE_POSITIONED_CHILDREN_VALIDATION
    }
    private class Diagnostic(var sample: Int = 0, var stage: Stage = Stage.SNAPSHOT_START)
    private data class Binding(val nonce: String, val windowId: Int, val windowBounds: Rect, val sha: String)
    private data class Snapshot(val digest: String, val windowId: Int, val bounds: Rect,
        val nodes: Int, val editable: Int, val scrollable: Int) {
        fun json() = JSONObject().put("sha256", digest).put("windowId", windowId)
            .put("rootBounds", bounds.flattenToString()).put("nodes", nodes)
            .put("editableNodes", editable).put("scrollableNodes", scrollable)
    }

    fun guard(args: Bundle, nonce: String, report: JSONObject, body: () -> Unit) {
        val evidence = JSONObject().put("scope", "exposed-active-window-subtree-v1")
            .put("hiddenStateQualified", false).put("status", "unavailable")
        report.put("callerInteractionWitness", evidence)
        // Refuse before the owned fixture launches. Do not change accessibility service flags.
        check(Build.VERSION.SDK_INT >= 30) { "Caller witness requires API30" }
        val binding = binding(args, nonce)
        evidence.put("bindingSha256", binding.sha)
        val automation = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val flags = checkNotNull(automation.serviceInfo).flags
        val before = stable(automation, binding, flags, binding.windowId, evidence, "before")
        evidence.put("before", before.json()).put("status", "captured-before")
        var primary: Throwable? = null
        try { body() }
        catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            try {
                // After scenario.close; a new root window ID is allowed only for the host to rejoin.
                val after = stable(automation, binding, flags, null, evidence, "after")
                evidence.put("after", after.json())
                check(before.digest == after.digest && before.bounds == after.bounds &&
                    before.nodes == after.nodes && before.editable == after.editable &&
                    before.scrollable == after.scrollable) { "Exposed caller interaction state changed" }
                evidence.put("status", "matched")
            } catch (failure: Throwable) {
                evidence.put("status", "failed")
                // No node text, node.toString(), exception message or cause is serialized.
                val safe = AssertionError("Caller interaction witness failed: ${failure.javaClass.simpleName}")
                primary?.addSuppressed(safe) ?: throw safe
            }
        }
    }

    private fun binding(args: Bundle, nonce: String): Binding {
        val raw = requireNotNull(args.getString("alldocWorksheetRotationCaller"))
        check(raw.length in 1..4096 && nonce.matches(Regex("[a-f0-9]{32}")))
        val value = JSONObject(raw)
        check(value.keys().asSequence().toSet() == setOf("schema", "nonce", "callerActivity", "callerTask",
            "callerWindow", "windowId", "windowBounds"))
        fun number(key: String) = (value.get(key) as? Int) ?: error("Caller binding integer missing")
        check(number("schema") == 1 && value.getString("nonce") == nonce)
        val task = number("callerTask"); check(task > 0)
        check(value.getString("callerActivity").matches(Regex(
            "ActivityRecord\\{[0-9a-f]+ u0 com\\.android\\.deskclock/\\.worldclock\\.CitySelectionActivity t$task\\}")))
        check(value.getString("callerWindow").matches(Regex("[0-9a-f]+ ${Regex.escape(CLOCK + "/" + COMPONENT)}")))
        val id = number("windowId"); check(id > 0)
        val array = value.getJSONArray("windowBounds"); check(array.length() == 4)
        val bounds = IntArray(4) { (array.get(it) as? Int) ?: error("Caller bounds integer missing") }
        val rect = Rect(bounds[0], bounds[1], bounds[2], bounds[3])
        check(!rect.isEmpty && portrait.contains(rect)) { "Caller binding is not portrait" }
        return Binding(nonce, id, rect, MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) })
    }

    private fun stable(automation: UiAutomation, binding: Binding, flags: Int, expectedId: Int?,
        evidence: JSONObject, endpoint: String): Snapshot {
        val diagnostic = Diagnostic()
        try {
            diagnostic.sample = 1
            val first = snapshot(automation, binding, flags, expectedId, diagnostic)
            diagnostic.sample = 2
            val second = snapshot(automation, binding, flags, expectedId, diagnostic)
            diagnostic.stage = Stage.SNAPSHOT_EQUALITY
            check(first == second) { "Caller subtree is not stable" }
            return second
        } catch (failure: Throwable) {
            evidence.put("failureDiagnostic", JSONObject().put("schema", 1)
                .put("endpoint", endpoint).put("sample", diagnostic.sample)
                .put("stage", diagnostic.stage.name))
            // Stage identifies the operation, not whether its API call or predicate threw.
            // An unavailable traversal never emits raw node text through instrumentation exceptions.
            throw AssertionError("Caller subtree unavailable: ${failure.javaClass.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshot(automation: UiAutomation, binding: Binding, flags: Int, expectedId: Int?,
        diagnostic: Diagnostic): Snapshot {
        diagnostic.stage = Stage.SERVICE_FLAGS_BEFORE
        check(checkNotNull(automation.serviceInfo).flags == flags) { "Accessibility service flags changed" }
        diagnostic.stage = Stage.ACTIVE_ROOT
        val root = checkNotNull(automation.rootInActiveWindow) { "Caller active root unavailable" }
        diagnostic.stage = Stage.SNAPSHOT_SETUP
        val allocated = ArrayList<AccessibilityNodeInfo>()
        val seen = HashSet<AccessibilityNodeInfo>()
        val digest = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(value: Int) {}
            override fun write(value: ByteArray, offset: Int, length: Int) {}
        }
        val output = DataOutputStream(DigestOutputStream(sink, digest))
        var editable = 0; var scrollable = 0
        fun text(value: CharSequence?) {
            if (value == null) { output.writeInt(-1); return }
            check(value.length <= 65536) { "Caller field exceeds complete-witness bound" }
            val bytes = value.toString().toByteArray(Charsets.UTF_8)
            output.writeInt(bytes.size); output.write(bytes)
        }
        fun rect(value: Rect) {
            output.writeInt(value.left); output.writeInt(value.top)
            output.writeInt(value.right); output.writeInt(value.bottom)
        }
        diagnostic.stage = Stage.ROOT_ID
        val rootId = root.windowId
        val rootBounds = Rect()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            diagnostic.stage = Stage.NODE_LIMITS
            allocated.add(node)
            check(depth <= 64 && allocated.size <= 4096 && seen.add(node)) { "Incomplete or cyclic caller subtree" }
            diagnostic.stage = Stage.NODE_OWNERSHIP_REFRESH
            check(node.refresh() && node.packageName?.toString() == CLOCK && node.windowId == rootId) {
                "Caller subtree ownership or freshness unavailable"
            }
            diagnostic.stage = Stage.NODE_PASSWORD
            check(!node.isPassword) { "Masked caller content cannot be qualified" }
            diagnostic.stage = Stage.NODE_TEXT_SELECTION
            val content = node.text
            val start = node.textSelectionStart; val end = node.textSelectionEnd
            if (node.isEditable) {
                diagnostic.stage = Stage.EDITABLE_SELECTION
                editable++
                check(content != null && start in 0..content.length && end in 0..content.length) {
                    "Editable caller text or selection unavailable"
                }
            }
            if (node.isScrollable) {
                diagnostic.stage = Stage.SCROLL_POSITION_METADATA
                scrollable++
                check(node.childCount > 0 && (node.collectionInfo != null || node.rangeInfo != null)) {
                    "Scrollable caller position metadata unavailable"
                }
            }
            diagnostic.stage = Stage.NODE_FIELDS
            output.writeInt(depth); output.writeInt(node.childCount)
            text(node.packageName); text(node.className); text(node.viewIdResourceName)
            text(content); text(node.contentDescription); text(node.hintText); text(node.error)
            text(node.stateDescription); text(node.paneTitle); text(node.tooltipText)
            output.writeInt(start); output.writeInt(end)
            for (flag in booleanArrayOf(node.isEditable, node.isFocusable, node.isFocused, node.isAccessibilityFocused,
                node.isSelected, node.isCheckable, node.isChecked, node.isEnabled, node.isVisibleToUser,
                node.isClickable, node.isLongClickable, node.isScrollable, node.isMultiLine,
                node.isDismissable, node.isContextClickable, node.isHeading, node.isShowingHintText,
                node.isContentInvalid)) output.writeBoolean(flag)
            diagnostic.stage = Stage.NODE_GEOMETRY
            val screen = Rect().also(node::getBoundsInScreen)
            rect(screen); rect(Rect().also(node::getBoundsInParent))
            if (depth == 0) rootBounds.set(screen)
            diagnostic.stage = Stage.NODE_ACTIONS
            val actions = node.actionList.sortedBy { it.id }
            output.writeInt(actions.size)
            for (action in actions) { output.writeInt(action.id); text(action.label) }
            diagnostic.stage = Stage.NODE_RANGE
            val range = node.rangeInfo
            output.writeBoolean(range != null)
            if (range != null) {
                check(range.min.isFinite() && range.max.isFinite() && range.current.isFinite() &&
                    range.min <= range.current && range.current <= range.max) { "Caller range unavailable" }
                output.writeInt(range.type); output.writeFloat(range.min)
                output.writeFloat(range.max); output.writeFloat(range.current)
            }
            diagnostic.stage = Stage.NODE_COLLECTION
            val collection = node.collectionInfo
            output.writeBoolean(collection != null)
            if (collection != null) {
                output.writeInt(collection.rowCount); output.writeInt(collection.columnCount)
                output.writeBoolean(collection.isHierarchical); output.writeInt(collection.selectionMode)
            }
            diagnostic.stage = Stage.NODE_COLLECTION_ITEM
            val item = node.collectionItemInfo
            output.writeBoolean(item != null)
            if (item != null) {
                output.writeInt(item.rowIndex); output.writeInt(item.rowSpan)
                output.writeInt(item.columnIndex); output.writeInt(item.columnSpan)
                output.writeBoolean(item.isHeading); output.writeBoolean(item.isSelected)
            }
            var visiblePositionedChildren = 0
            for (index in 0 until node.childCount) {
                diagnostic.stage = Stage.CHILD_ACQUISITION
                val child = checkNotNull(node.getChild(index)) { "Caller child unavailable" }
                // No invented getScrollX/Y API: require exposed item indices for collections.
                // Read after visit refreshes the child; wrappers stay alive until the whole snapshot closes.
                visit(child, depth + 1)
                diagnostic.stage = Stage.CHILD_POSITION
                val position = child.collectionItemInfo
                if (child.isVisibleToUser && position != null && position.rowIndex >= 0 && position.columnIndex >= 0)
                    visiblePositionedChildren++
            }
            diagnostic.stage = Stage.VISIBLE_COLLECTION_POSITION
            if (node.isScrollable && collection != null) {
                check(
                    run {
                        diagnostic.stage = Stage.COLLECTION_ROW_COUNT_READ
                        val rowCount = collection.rowCount
                        diagnostic.stage = Stage.COLLECTION_ROW_COUNT_VALIDATION
                        rowCount >= 0
                    } && run {
                        diagnostic.stage = Stage.COLLECTION_COLUMN_COUNT_READ
                        val columnCount = collection.columnCount
                        diagnostic.stage = Stage.COLLECTION_COLUMN_COUNT_VALIDATION
                        columnCount >= 0
                    } && run {
                        diagnostic.stage = Stage.VISIBLE_POSITIONED_CHILDREN_VALIDATION
                        visiblePositionedChildren > 0
                    }
                ) {
                    "Visible caller collection position unavailable"
                }
            }
        }
        try {
            diagnostic.stage = Stage.ROOT_ID
            check(rootId > 0 && (expectedId == null || rootId == expectedId)) { "Caller active window differs" }
            text("worksheet-caller-exposed-v1"); text(binding.nonce)
            visit(root, 0)
            diagnostic.stage = Stage.ROOT_GEOMETRY
            check(!rootBounds.isEmpty && portrait.contains(rootBounds) &&
                Rect.intersects(binding.windowBounds, rootBounds)) { "Caller root geometry differs" }
            diagnostic.stage = Stage.SERVICE_FLAGS_AFTER
            check(checkNotNull(automation.serviceInfo).flags == flags) { "Accessibility service flags changed" }
            diagnostic.stage = Stage.DIGEST_FINALIZATION
            output.flush()
            return Snapshot(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) },
                rootId, Rect(rootBounds), allocated.size, editable, scrollable)
        } finally {
            try {
                if (allocated.isEmpty()) root.recycle()
                else allocated.forEach { it.recycle() }
                output.close()
            } catch (failure: Throwable) {
                diagnostic.stage = Stage.CLEANUP
                throw failure
            }
        }
    }
}
