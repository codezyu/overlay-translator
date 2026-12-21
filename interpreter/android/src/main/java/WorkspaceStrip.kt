package app.interpreter.bili

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import android.widget.RadioGroup
import kotlin.math.abs

internal fun workspaceStep(dx:Float,dy:Float) = when {
    abs(dx)<42f || abs(dx)<abs(dy)*1.5f -> 0
    dx<0 -> 1
    else -> -1
}

// Confine horizontal swipes to the tab strip, leaving the player and seek bar alone.
class WorkspaceStrip(context:Context,attrs:AttributeSet) : HorizontalScrollView(context,attrs) {
    private var startX=0f
    private var startY=0f
    private var single=false
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX=event.x; startY=event.y; single=true }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> single=false
            MotionEvent.ACTION_UP -> if (single) {
                single=false
                val d=resources.displayMetrics.density
                val step=workspaceStep((event.x-startX)/d,(event.y-startY)/d)
                val group=getChildAt(0) as? RadioGroup
                if (step!=0 && group!=null) {
                    val at=group.indexOfChild(group.findViewById(group.checkedRadioButtonId))
                    val target=group.getChildAt(at+step)
                    if (target!=null) {
                        val cancel=MotionEvent.obtain(event)
                        cancel.action=MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        group.check(target.id)
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
