package dev.r1reborn.agent0.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.KeyEvent
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimationControlListener
import android.view.WindowInsetsAnimationController
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.Language
import dev.r1reborn.agent0.hw.SideKeyCodes
import dev.r1reborn.agent0.hw.SideKeyTarget
import java.util.Locale

/**
 * Every screen: full screen (the R1 has 240x320 dp and no back key), side button and wheel
 * routing, and change notifications from the app.
 */
abstract class BaseActivity : ComponentActivity(), SideKeyTarget {
    protected val app: App get() = App.get(this)

    /** The language this screen was built in; it is built again when another one is chosen. */
    private lateinit var builtIn: Language

    private val onChange: () -> Unit = { if (!isFinishing && !rebuildIfLanguageChanged()) refresh() }

    /** One locale only, so nothing falls back to the system's. Side-loaded with both languages inside. */
    @SuppressLint("AppBundleLocaleChanges")
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        builtIn = App.get(newBase).language
        applyOverrideConfiguration(Configuration().apply { setLocales(LocaleList(Locale.forLanguageTag(builtIn.tag))) })
    }

    private fun rebuildIfLanguageChanged(): Boolean {
        if (builtIn == app.language) return false
        recreate()
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No window transitions (spec 3: nothing animates). The theme asks for none as well.
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // Keys are taken before the view hierarchy sees them (a focused button would otherwise eat
        // the wheel's DPAD events), by wrapping the window callback the activity installed.
        val inner = window.callback
        window.callback = object : Window.Callback by inner {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = handleKey(event) || inner.dispatchKeyEvent(event)
        }
    }

    override fun onStart() {
        super.onStart()
        app.changes.add(onChange)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        app.sideKeys.foreground = this
        if (!rebuildIfLanguageChanged()) refresh()
    }

    override fun onPause() {
        if (app.sideKeys.foreground === this) app.sideKeys.foreground = null
        super.onPause()
    }

    override fun onStop() {
        app.changes.remove(onChange)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            window.decorView.post { dropSystemBars() }
        }
    }

    /**
     * Ends the system bars' fade-out at once. After the screen wakes, that fade stops half way on
     * the R1 and leaves faint navigation keys over the bottom row; taking the animation over and
     * finishing it hidden removes them (and nothing animates).
     */
    private fun dropSystemBars() {
        if (isFinishing || !hasWindowFocus()) return
        window.insetsController?.controlWindowInsetsAnimation(
            WindowInsets.Type.systemBars(), 0, null, null,
            object : WindowInsetsAnimationControlListener {
                override fun onReady(controller: WindowInsetsAnimationController, types: Int) = controller.finish(false)
                override fun onFinished(controller: WindowInsetsAnimationController) = Unit
                override fun onCancelled(controller: WindowInsetsAnimationController?) = Unit
            },
        )
    }

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** Re-reads state into the views. Called on resume and whenever something changed. */
    open fun refresh() = Unit

    /** Wheel turned: -1 up, +1 down. Return true if used. */
    override fun onWheel(direction: Int): Boolean = false

    /** Enter / DPAD center (emulator keyboard). */
    open fun onEnterKey(): Boolean = false

    /** Side button, wheel and Enter. True if the event was used. */
    private fun handleKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (SideKeyCodes.isSideKey(code)) {
            if (event.repeatCount == 0 && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
                app.sideKeys.frameworkEdge(event.action == KeyEvent.ACTION_DOWN)
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && onWheel(if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)) return true
            if (event.action == KeyEvent.ACTION_UP) return true
        }
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) && currentFocus !is android.widget.EditText) {
            if (event.action == KeyEvent.ACTION_UP && onEnterKey()) return true
        }
        return false
    }

    /** Default for a tap on screens that have nothing better to do: go home. */
    override fun onSideTap(): Boolean {
        goHome()
        return true
    }

    fun goHome() {
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        if (this !is HomeActivity) finish()
    }

    protected fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
