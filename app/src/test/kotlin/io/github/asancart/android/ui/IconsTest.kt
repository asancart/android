package io.github.asancart.android.ui

import androidx.test.core.app.ApplicationProvider
import io.github.asancart.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Android reads the icons itself for a notification, and its parser is stricter than Compose's: arc
 * flags need a separator ("0 0 1 8", not "0 018"). Android 14 drops a notification whose icon it can't
 * read, without a word to the app.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconsTest {
    @Test
    fun androidItselfReadsEveryIcon() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val unread = R.drawable::class.java.fields.filter { it.name.startsWith("ic_") }.filter { runCatching { context.getDrawable(it.getInt(null)) }.isFailure }
        assertEquals(emptyList<String>(), unread.map { it.name })
    }

    /** Whatever Robolectric's parser accepts: no arc in the files has its flags run together. */
    @Test
    fun arcFlagsAreSeparated() {
        val files = java.io.File("src/main/res/drawable").listFiles { f -> f.name.startsWith("ic_") }!!
        assertEquals(true, files.isNotEmpty())
        val number = Regex("[-+]?(\\d+\\.?\\d*|\\.\\d+)")
        val bad = files.filter { f ->
            Regex("pathData=\"([^\"]*)\"").findAll(f.readText()).any { path ->
                Regex("[aA]([^a-zA-Z]*)").findAll(path.groupValues[1]).any { arc -> number.findAll(arc.groupValues[1]).count() % 7 != 0 }
            }
        }
        assertEquals(emptyList<String>(), bad.map { it.name }.sorted())
    }
}
