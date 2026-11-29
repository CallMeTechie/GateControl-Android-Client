package com.gatecontrol.android.ui.mail

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.mail.MAi
import com.gatecontrol.android.mail.MTodo
import com.gatecontrol.android.mail.MailLogic
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Mail 1.19.0 in German: a to-do of the AI is a suggestion — „Als Aufgabe übernehmen“ in its menu puts it into
 * „Notizen & Aufgaben“, „Aus den Aufgaben nehmen“ takes it out (only with the feature `todoTasks`); a taken one has the
 * accent border and a check. With `MAIL_TODO_SHOTS=<dir>` the drawn card is saved there (for a look, not part of CI).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h891dp")
class MailTodoTaskUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val todos = listOf(
        MTodo(MTodo.DEADLINE, "Unterlagen bis 04.12. schicken", "2026-12-04", null, null, null, taken = true, index = 0),
        MTodo(MTodo.TASK, "Termin bestätigen", null, null, null, null, taken = false, index = 1),
    )
    private val calls = mutableListOf<Pair<Int, Boolean>>()

    private fun show(tasks: Boolean, dark: Boolean = false) = rule.setContent {
        var list by remember { mutableStateOf(todos) }
        GateControlTheme(darkTheme = dark) {
            Column(Modifier.background(MaterialTheme.colorScheme.background).padding(16.dp).testTag("shot")) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AiContent(
                        MAi(done = true, summary = "Die Praxis braucht die Unterlagen bis Freitag.", todos = list, replies = emptyList()),
                        family = false,
                        tasks = tasks,
                        onFamily = {},
                        onTask = { todo, on -> calls += todo.index to on; list = MailLogic.withTaken(list, todo.index, on) },
                        onCalendar = {},
                    )
                }
            }
        }
    }

    private fun shot(name: String, root: Boolean = false) {
        rule.waitForIdle()
        System.getenv("MAIL_TODO_SHOTS")?.let { dir ->
            val node = if (root) rule.onNode(isPopup()) else rule.onNodeWithTag("shot")
            val bmp = node.captureToImage().asAndroidBitmap()
            File(dir).mkdirs()
            File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private val taken = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Als Aufgabe übernommen")

    @Test
    fun `take over as a task and out again, the state from todo_taken`() {
        show(tasks = true)
        rule.onAllNodes(taken).assertCountEquals(1)
        shot("mail-todo-light")
        // a suggestion: „Als Aufgabe übernehmen“
        rule.onNodeWithText("Termin bestätigen", useUnmergedTree = true).performClick()
        rule.onNodeWithText("Als Aufgabe übernehmen").assertExists()
        rule.onAllNodesWithText("In meinen Kalender").assertCountEquals(0)
        shot("mail-todo-menu", root = true)
        rule.onNodeWithText("Als Aufgabe übernehmen").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1 to true), calls)
        rule.onAllNodes(taken).assertCountEquals(2)
        // a taken one: „Aus den Aufgaben nehmen“, the calendar beside it for a deadline
        rule.onNodeWithText("Unterlagen bis 04.12. schicken", useUnmergedTree = true).performClick()
        rule.onNodeWithText("In meinen Kalender").assertExists()
        rule.onAllNodesWithText("Aus den Aufgaben nehmen").onFirst().performClick()
        rule.waitForIdle()
        assertEquals(listOf(1 to true, 0 to false), calls)
        rule.onAllNodes(taken).assertCountEquals(1)
    }

    @Test
    fun `without todoTasks no button and no mark, a task chip stays plain`() {
        show(tasks = false)
        rule.onAllNodes(taken).assertCountEquals(0)
        rule.onNodeWithText("Termin bestätigen", useUnmergedTree = true).performClick()
        rule.onAllNodesWithText("Als Aufgabe übernehmen").assertCountEquals(0)
        rule.onNodeWithText("Unterlagen bis 04.12. schicken", useUnmergedTree = true).performClick()
        rule.onNodeWithText("In meinen Kalender").assertExists()
        rule.onAllNodesWithText("Aus den Aufgaben nehmen").assertCountEquals(0)
        assertEquals(emptyList<Pair<Int, Boolean>>(), calls)
    }

    @Test
    fun `dark theme`() {
        show(tasks = true, dark = true)
        rule.onAllNodes(taken).assertCountEquals(1)
        shot("mail-todo-dark")
    }
}
