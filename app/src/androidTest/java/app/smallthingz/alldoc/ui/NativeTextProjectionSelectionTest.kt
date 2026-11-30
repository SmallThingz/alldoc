package app.smallthingz.alldoc.ui

import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownTextProjection
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeTextProjectionSelectionTest {
    @Test fun rowBindingRejectsForeignProjectionAndChangedDisplayText() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val selection = NativeTextSelection(RecyclerView(activity))
                val projection = MarkdownTextProjection(0, "A B", "A\u2069\n\u2068 B", intArrayOf(0, 1, 1, 1, 1, 2, 3))
                try {
                    selection.updateSource(1, "A B")
                    val row = TextView(activity).apply { text = projection.displayText }
                    selection.bindRow(row, 0, 3, projection)
                    selection.unbindRow(row)
                    row.text = "changed"
                    assertThrows(IllegalArgumentException::class.java) { selection.bindRow(row, 0, 3, projection) }
                    row.text = projection.displayText
                    selection.updateSource(2, "other")
                    assertThrows(IllegalArgumentException::class.java) { selection.bindRow(row, 0, 3, projection) }
                } finally { selection.close() }
            }
        }
    }
}
