package dev.r1reborn.agent0.hw

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.r1reborn.agent0.App

/**
 * Filters key events system-wide: the side button works from any app, and other apps never see
 * it. Being bound by the system also lets the app bring its screens forward from the background.
 * Reads no window content.
 */
class SideKeyAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (SideKeyCodes.isSideKey(code)) {
            if (event.repeatCount == 0 && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
                App.get(this).sideKeys.frameworkEdge(event.action == KeyEvent.ACTION_DOWN)
            }
            return true
        }
        // The wheel, while one of our screens is in front: handled here, before the window sees a
        // DPAD key and leaves touch mode (which would swallow the first step and show focus rings).
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            val target = App.get(this).sideKeys.foreground ?: return false
            if (event.action == KeyEvent.ACTION_DOWN) {
                val used = target.onWheel(if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                if (used) wheelDownTaken = true
                return used
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val taken = wheelDownTaken
                wheelDownTaken = false
                return taken
            }
        }
        return false
    }

    private var wheelDownTaken = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: SideKeyAccessibilityService? = null
            private set

        fun powerDialog(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) == true

        fun lockScreen(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) == true
    }
}
