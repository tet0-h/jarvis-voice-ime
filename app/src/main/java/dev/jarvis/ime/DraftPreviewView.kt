package dev.jarvis.ime

import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/** Fixed-height preview: automatic reveal on draft changes, manual scroll to the rest. */
internal class DraftPreviewView(context: Context) : ScrollView(context) {
    private val body = TextView(context).apply {
        textSize = 21f
        setTextColor(Color.WHITE)
        includeFontPadding = false
        isSaveEnabled = false
    }
    val previewHeight: Int get() = body.lineHeight * 3
    private var displayed: String? = null
    private var anchor: Int? = null

    init {
        isSaveEnabled = false
        isVerticalScrollBarEnabled = true
        addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun show(text: String, partial: String) {
        val content = buildString {
            append(text.ifEmpty { "なし" })
            if (partial.isNotEmpty()) append("\n認識途中：").append(partial)
        }
        if (content == displayed) return
        anchor = draftPreviewAnchor(displayed.orEmpty(), content)
        displayed = content
        body.text = content
        requestLayout()
    }

    fun clear() {
        if (displayed == null) return
        displayed = null
        anchor = 0
        body.text = ""
        requestLayout()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val target = anchor ?: return
        val layout = body.layout ?: return
        anchor = null
        val line = layout.getLineForOffset(target)
        val top = layout.getLineTop(line)
        val bottom = layout.getLineBottom(line)
        when {
            target == 0 -> scrollTo(0, 0)
            top < scrollY -> scrollTo(0, top)
            bottom > scrollY + height -> scrollTo(0, bottom - height)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Give a long draft its own scroll gesture inside the IME's outer scroll view.
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            (canScrollVertically(-1) || canScrollVertically(1))) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return super.dispatchTouchEvent(event)
    }
}
