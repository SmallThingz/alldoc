package app.smallthingz.alldoc.oacp

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.components.NativeMaterialButtonView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ui.OacpActivityDisplayScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.oacp.android.Oacp

@RunWith(AndroidJUnit4::class)
class DocumentCapabilityActivityTest {
    @Test fun pickerChoiceAndCancelSurviveRecreation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(context, DocumentCapabilityActivity::class.java).apply {
            action = "${context.packageName}.oacp.ACTION_READ_DOCUMENT"
            putExtra(Oacp.EXTRA_REQUEST_ID, "native-activity-test")
            putExtra("recipient_package", context.packageName)
        }
        OacpActivityDisplayScope.run(intent) { scenario ->
            fun assertPickerAvailable() = scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                val labels = descendants(root).mapNotNull { view -> when (view) {
                    is TextView -> view.text.toString()
                    is NativeMaterialButtonView -> view.label.getText()
                    else -> null
                } }
                assertTrue(labels.any { it.startsWith("Send to ") })
                assertTrue(labels.contains("Choose document"))
                assertTrue(labels.contains("Cancel"))
            }
            assertPickerAvailable()
            scenario.recreate()
            assertPickerAvailable()
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                val cancel = descendants(root).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Cancel" }
                assertTrue(cancel.performClick())
                assertTrue(activity.isFinishing)
            }
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
}
