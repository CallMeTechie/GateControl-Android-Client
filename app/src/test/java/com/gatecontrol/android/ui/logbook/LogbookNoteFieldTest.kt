package com.gatecontrol.android.ui.logbook

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The note field follows the note until something is typed, and never replaces what is being typed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp")
class LogbookNoteFieldTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val note = mutableStateOf(LogbookTripViewModel.Note("Alt", "Alt"))
    private val typed = mutableListOf<Pair<String, String>>()
    private var left = 0
    private val elsewhere = FocusRequester()

    private val content = @androidx.compose.runtime.Composable {
        GateControlTheme(darkTheme = false) {
            Column {
                LogbookNoteField(41, note.value, true, { t, base -> typed += t to base }, { left++ })
                Box(Modifier.focusRequester(elsewhere).focusable())
            }
        }
    }

    private val field get() = rule.onNode(hasSetTextAction())
    private fun leave() = rule.runOnIdle { elsewhere.requestFocus() }
    private fun noteIs(text: String) = rule.runOnIdle { note.value = LogbookTripViewModel.Note(text, text) }

    @Test
    fun `only the cursor is in it - another note shows at once, and after it is left`() {
        rule.setContent(content)
        field.performClick()
        noteIs("Von Anna")
        field.assertTextContains("Von Anna")
        leave()
        field.assertTextContains("Von Anna")
        assertEquals(emptyList<Pair<String, String>>(), typed)
    }

    @Test
    fun `something is typed - another note does not replace it, and it says over which one the typing began`() {
        rule.setContent(content)
        field.performTextReplacement("W")
        noteIs("Von Anna")
        field.assertTextContains("W")
        field.performTextReplacement("Weber GmbH")
        field.assertTextContains("Weber GmbH")
        assertEquals(listOf("W" to "Alt", "Weber GmbH" to "Alt"), typed)
        leave()
        rule.runOnIdle { assertEquals(1, left) }
        field.assertTextContains("Von Anna")
        // … the next typing begins over that one
        field.performTextReplacement("Neu")
        assertEquals("Neu" to "Von Anna", typed.last())
    }

    @Test
    fun `brought back by Android with something typed - it is handed over again`() {
        val restore = StateRestorationTester(rule)
        restore.setContent(content)
        field.performTextReplacement("Weber GmbH")
        typed.clear()
        noteIs("Von Anna")
        restore.emulateSavedInstanceStateRestore()
        field.assertTextContains("Weber GmbH")
        rule.runOnIdle { assertEquals(listOf("Weber GmbH" to "Alt"), typed) }
    }
}
