package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.R

@RunWith(AndroidJUnit4::class)
class NativeResourceFallbackDeviceTest {
    @Test
    fun existingReverbTranslationsResolveAlongsideEnglishFallback() {
        val resources = localizedResources("ar")
        assertEquals("مسح", resources.getString(R.string.clear_buffer))
        assertEquals("استئناف التسجيل بعد إعادة تشغيل الجهاز",
            resources.getString(R.string.onboarding_restart_resume_title))
        assertEquals("Show previous option", resources.getString(R.string.native_dropdown_previous_option))
    }

    @Test
    fun platformSemanticsRemainLocalizedWhenCustomCopyFallsBack() {
        val resources = localizedResources("lo")
        assertEquals("ເລືອກແລ້ວ", resources.getString(R.string.selected))
        assertEquals("Review permissions", resources.getString(R.string.reverb_permission_notices_review))
    }

    @Test fun englishFallbackRetainsPluralBranchesAndFormatArguments() {
        val resources = localizedResources("en")
        assertEquals("1 permission needs attention",
            resources.getQuantityString(R.plurals.reverb_permission_notices_summary, 1, 1))
        assertEquals("2 permissions need attention",
            resources.getQuantityString(R.plurals.reverb_permission_notices_summary, 2, 2))
        assertEquals("09:15 · 2 min",
            resources.getString(R.string.reverb_incident_time_duration, "09:15", "2 min"))
        assertEquals("Playing · 2 min", resources.getString(R.string.recording_playing_details, "2 min"))
    }

    private fun localizedResources(language: String): Resources {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val localeConfig = Configuration().apply { setLocales(LocaleList(Locale.forLanguageTag(language))) }
        return target.createConfigurationContext(localeConfig).resources.also {
            assertEquals(language, it.configuration.locales[0].language)
        }
    }
}
