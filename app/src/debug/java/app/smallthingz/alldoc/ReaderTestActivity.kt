package app.smallthingz.alldoc

import android.content.res.Configuration
import android.content.res.Resources
import androidx.activity.ComponentActivity

/** Hosts component tests without opening documents or changing reading state. */
class ReaderTestActivity : ComponentActivity() {
    private var doubleFontResources: Resources? = null
    private var sourceConfiguration: Configuration? = null

    override fun getResources(): Resources {
        val original = super.getResources()
        if (intent?.getBooleanExtra(EXTRA_DOUBLE_FONT, false) != true) return original
        // Activity attachment/theme setup may read Resources before onCreate; do not use
        // applyOverrideConfiguration after that read. This is a local resource context,
        // like the existing component fixtures, never an application/system mutation.
        if (doubleFontResources == null || sourceConfiguration != original.configuration) {
            sourceConfiguration = Configuration(original.configuration)
            doubleFontResources = baseContext.createConfigurationContext(
                Configuration(original.configuration).apply { fontScale = 2f }).resources
        }
        return checkNotNull(doubleFontResources)
    }

    companion object {
        const val EXTRA_DOUBLE_FONT = "app.smallthingz.alldoc.fixture.DOUBLE_FONT"
    }
}
