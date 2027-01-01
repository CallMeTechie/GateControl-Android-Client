package com.gatecontrol.android.ui.remotefiles

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.remotefiles.ChangedLines
import com.gatecontrol.android.remotefiles.FilesKit
import com.gatecontrol.android.remotefiles.FilesSession
import com.gatecontrol.android.remotefiles.FilesState
import com.gatecontrol.android.ui.components.GcIconButton
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.theme.GateControlTheme

/** A text file: head with „Speichern“, the note about characters nobody sees, the text with its line numbers. */
@Composable
internal fun TextScreen(session: FilesSession, s: FilesState) {
    val t = s.text ?: return
    val ui by t.ui.collectAsStateWithLifecycle()
    val x = GateControlTheme.extraColors
    val viewer = session.viewer
    BackHandler(onBack = viewer::leaveText)
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            GcIconButton(GcIcons.Back, stringResource(R.string.files_text_back), viewer::leaveText, tint = MaterialTheme.colorScheme.onBackground)
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(FilesKit.shown(ui.name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val says = when {
                    ui.saving -> stringResource(R.string.files_text_saving)
                    ui.dirty -> stringResource(R.string.files_text_dirty)
                    !t.write -> stringResource(R.string.files_read_only)
                    s.root -> stringResource(R.string.files_head_root, s.deviceName)
                    else -> s.deviceName
                }
                Text(says, style = MaterialTheme.typography.bodySmall, color = x.muted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("text_state"))
            }
            if (t.write) {
                if (ui.dirty && !ui.saving) {
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        GcIconButton(GcIcons.MoreVertical, stringResource(R.string.files_more), { menu = true }, size = 44.dp)
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.files_text_drop)) }, onClick = {
                                menu = false
                                viewer.revert()
                            })
                        }
                    }
                }
                GcPrimaryButton(stringResource(R.string.files_text_save), viewer::save, enabled = ui.dirty, loading = ui.saving, fillWidth = false, minHeight = 40.dp, modifier = Modifier.testTag("text_save"))
            }
        }
        ui.unseen?.let { u ->
            Text(
                pluralStringResource(if (u.turns) R.plurals.files_text_turns else R.plurals.files_text_unseen, u.count, FilesKit.count(u.count, locale()), u.line.toString()),
                style = MaterialTheme.typography.bodyMedium, color = x.warn, modifier = Modifier.fillMaxWidth().background(x.warnBg).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        val colors = CodeColors(MaterialTheme.colorScheme.onSurface.toArgb(), x.faint.toArgb(), x.panel2.toArgb(), x.accentBg.toArgb(), MaterialTheme.colorScheme.primary.toArgb())
        // another text, or the same one put back: the field begins anew
        androidx.compose.runtime.key(t, ui.version) {
            AndroidView(
                factory = { c -> CodeField(c).apply { begin(t.live.toString()) { viewer.typed(t, it) } } },
                update = {
                    it.look(colors)
                    it.changed = ui.changed
                    it.allowEdit(t.write && !ui.saving)
                },
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).testTag("text_field"),
            )
        }
    }
}

internal data class CodeColors(val text: Int, val number: Int, val margin: Int, val changed: Int, val cursor: Int)

/**
 * A plain text field for up to 1 MB: Android's own lays out only the lines that changed. It keeps nothing: no saved state,
 * no autofill, no suggestions, a keyboard that must not learn; what is pasted loses its format.
 */
@SuppressLint("AppCompatCustomView", "ViewConstructor")
internal class CodeField(context: Context) : EditText(context) {
    private val number = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint()
    private var colors: CodeColors? = null
    private var margin = 0
    private var lines = 0
    var changed: ChangedLines? = null
        set(v) {
            if (field != v) invalidate()
            field = v
        }

    init {
        background = null
        gravity = Gravity.TOP or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        isSingleLine = false
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setHorizontallyScrolling(true)
        isVerticalScrollBarEnabled = true
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setLineSpacing(0f, 1.25f)
        typeface = ResourcesCompat.getFont(context, com.gatecontrol.android.core.designsystem.R.font.jetbrains_mono_regular) ?: android.graphics.Typeface.MONOSPACE
        // the names of variables stay as they are written
        fontFeatureSettings = "calt 0, liga 0"
    }

    fun begin(text: String, onText: (CharSequence) -> Unit) {
        setText(text)
        setSelection(0)
        widen()
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                widen()
                if (s != null) onText(s)
            }
        })
    }

    fun look(c: CodeColors) {
        if (c == colors) return
        colors = c
        setTextColor(c.text)
        highlightColor = (c.cursor and 0x00ffffff) or 0x44000000
        textCursorDrawable?.setTint(c.cursor)
        invalidate()
    }

    /** Read only it can still be scrolled, selected and copied. */
    fun allowEdit(on: Boolean) {
        if (on == (keyListener != null)) return
        if (on) {
            keyListener = android.text.method.TextKeyListener.getInstance(false, android.text.method.TextKeyListener.Capitalize.NONE)
            setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        } else {
            keyListener = null
            setTextIsSelectable(true)
        }
    }

    override fun onTextContextMenuItem(id: Int): Boolean = super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)

    /** The margin is as wide as the highest number. */
    private fun widen() {
        val n = lineCountOf(text)
        if (n == lines) return
        lines = n
        val d = resources.displayMetrics.density
        number.textSize = textSize * 0.85f
        number.typeface = typeface
        margin = (number.measureText("0".repeat(n.toString().length.coerceAtLeast(2))) + 20 * d).toInt()
        setPadding(margin + (10 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
    }

    private fun lineCountOf(s: CharSequence?): Int {
        var n = 1
        if (s != null) for (i in s.indices) if (s[i] == '\n') n++
        return n
    }

    override fun onDraw(canvas: Canvas) {
        val c = colors
        val l = layout
        if (c != null && l != null) {
            val left = scrollX.toFloat()
            // lines do not wrap: a line of the layout is a line of the file
            val first = l.getLineForVertical(scrollY)
            val last = l.getLineForVertical(scrollY + height)
            val top = extendedPaddingTop
            changed?.takeIf { it.now > 0 }?.let { ch ->
                val from = maxOf(ch.from, first)
                val to = minOf(ch.from + ch.now - 1, last)
                if (from <= to) {
                    fill.color = c.changed
                    canvas.drawRect(left, (top + l.getLineTop(from)).toFloat(), left + width, (top + l.getLineBottom(to)).toFloat(), fill)
                }
            }
            super.onDraw(canvas)
            fill.color = c.margin
            canvas.drawRect(left, scrollY.toFloat(), left + margin, (scrollY + height).toFloat(), fill)
            number.color = c.number
            number.textAlign = Paint.Align.RIGHT
            val x = left + margin - 8 * resources.displayMetrics.density
            for (i in first..last) canvas.drawText((i + 1).toString(), x, (top + l.getLineBaseline(i)).toFloat(), number)
        } else {
            super.onDraw(canvas)
        }
    }
}

/** A picture, shown only when its bytes are one; two fingers make it larger. */
@Composable
internal fun PictureScreen(session: FilesSession, s: FilesState) {
    val p = s.picture ?: return
    val x = GateControlTheme.extraColors
    val viewer = session.viewer
    val loc = locale()
    BackHandler(onBack = viewer::end)
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            GcIconButton(GcIcons.Back, stringResource(R.string.files_text_back), viewer::end, tint = MaterialTheme.colorScheme.onBackground)
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(FilesKit.shown(p.entry.name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val size = p.size?.let { FilesKit.count(it.w, loc) + " × " + FilesKit.count(it.h, loc) }
                Text(listOfNotNull(size, (p.bytes ?: p.entry.size)?.let { FilesKit.size(it, loc) }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = x.muted)
            }
            GcIconButton(GcIcons.Download, stringResource(R.string.files_to_phone), { session.transfers.download(p.entry) }, tint = MaterialTheme.colorScheme.onBackground)
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val b = p.bitmap
            when {
                b != null -> Zoom { m -> Image(b.asImageBitmap(), contentDescription = stringResource(R.string.files_opened_picture, p.entry.name), contentScale = ContentScale.Fit, modifier = m.testTag("picture")) }
                p.fault != null -> PictureNote(words(p.fault), null) { GcPrimaryButton(stringResource(R.string.files_download), { session.transfers.download(p.entry) }, fillWidth = false) }
                p.huge != null -> PictureNote(words(p.huge), stringResource(R.string.files_picture_huge)) {
                    GcOutlineButton(stringResource(R.string.files_picture_anyway), viewer::pictureAnyway, fillWidth = false, modifier = Modifier.testTag("picture_anyway"))
                    GcPrimaryButton(stringResource(R.string.files_download), { session.transfers.download(p.entry) }, fillWidth = false)
                }
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val all = p.entry.size ?: 0
                    if (p.entry.type == "file" && all > 0 && p.got > 0) LinearProgressIndicator(progress = { (p.got.toFloat() / all).coerceIn(0f, 1f) }, modifier = Modifier.height(4.dp)) else CircularProgressIndicator()
                    Text(FilesKit.size(p.got, loc), color = x.muted, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun PictureNote(text: String, title: String?, buttons: @Composable () -> Unit) {
    val x = GateControlTheme.extraColors
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(GcIcons.Photo, contentDescription = null, tint = x.faint, modifier = Modifier.size(40.dp))
        if (title != null) Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(text, color = x.muted, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        buttons()
    }
}

@Composable
private fun Zoom(content: @Composable (Modifier) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val move = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 8f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    Box(
        Modifier.fillMaxSize().clipToBounds().transformable(move).pointerInput(Unit) {
            detectTapGestures(onDoubleTap = {
                scale = if (scale > 1f) 1f else 3f
                offset = Offset.Zero
            })
        },
    ) {
        content(
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                // never further than its edge
                val mx = size.width * (scale - 1) / 2
                val my = size.height * (scale - 1) / 2
                translationX = offset.x.coerceIn(-mx, mx)
                translationY = offset.y.coerceIn(-my, my)
            },
        )
    }
}
