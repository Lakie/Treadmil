package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText

/**
 * Екранна клавіатура (Gboard на планшеті): поля вводу — лише через [field], клавіатура ховається
 * на ✓, на дотик поза полем, при переході між сторінками, відкритті/закритті діалогу і старті руху
 * полотна. Інакше вона лишалась поверх «Дому» і могла накрити «Стоп» нижньої панелі.
 * Сторож — `KeyboardWiringTest` (`:console-core`).
 */
object Keyboard {
    /**
     * Однорядкове поле з ✓ (`IME_ACTION_DONE`, без повноекранного режиму вводу). ✓ ховає
     * клавіатуру, знімає фокус і викликає [onDone] (застосувати значення, якщо є що).
     */
    fun field(context: Context, inputType: Int, onDone: ((EditText) -> Unit)? = null): EditText = EditText(context).apply {
        this.inputType = inputType
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setOnEditorActionListener { v, actionId, event ->
            val done = actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL && event?.action == android.view.KeyEvent.ACTION_DOWN
            if (done) {
                hide(v)
                onDone?.invoke(this)
            }
            done
        }
    }

    /** Сховати клавіатуру й зняти фокус з поля у вікні [activity]. */
    fun hide(activity: Activity) {
        val focused = activity.currentFocus
        if (focused != null) hide(focused) else hideFrom(activity, activity.window?.decorView)
    }

    /** Сховати клавіатуру, відкриту для [view], і зняти з нього фокус. */
    fun hide(view: View) {
        hideFrom(view.context, view)
        view.clearFocus()
    }

    private fun hideFrom(context: Context, view: View?) {
        val token = view?.windowToken ?: return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(token, 0)
    }

    /**
     * Дотик поза полем у фокусі — сховати клавіатуру (з `Activity.dispatchTouchEvent`). Сам дотик
     * проходить далі як завжди: кнопка під пальцем спрацьовує.
     */
    fun onTouch(activity: Activity, ev: MotionEvent) {
        if (ev.actionMasked != MotionEvent.ACTION_DOWN) return
        val focused = activity.currentFocus as? EditText ?: return
        val r = Rect()
        focused.getGlobalVisibleRect(r)
        if (!r.contains(ev.rawX.toInt(), ev.rawY.toInt())) hide(focused)
    }
}
