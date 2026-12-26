package dev.r1reborn.agent0.ui

import android.text.TextUtils
import android.view.View
import android.widget.TextView
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.SpeechRules

/*
 * Change-only view updates (spec 3): setText always invalidates (and may lay out again), so screens
 * that refresh on a timer or on every upload step only touch a view when its value is different.
 */

/** Sets [value] only if the view shows something else. */
fun TextView.show(value: CharSequence) {
    if (!TextUtils.equals(text, value)) text = value
}

/** VISIBLE or GONE; a no-op if it already is. */
fun View.shown(visible: Boolean) {
    val v = if (visible) View.VISIBLE else View.GONE
    if (visibility != v) visibility = v
}

/** Content description, only when different (it is also an accessibility event). */
fun View.describe(value: CharSequence) {
    if (!TextUtils.equals(contentDescription, value)) contentDescription = value
}

/** A reply's play key (0.4.0): play, preparing (the Mac is still making the audio; static) or stop. */
fun TextView.showSpeech(key: SpeechRules.Key) {
    show(
        context.getString(
            when (key) {
                SpeechRules.Key.PLAY -> R.string.play_glyph
                SpeechRules.Key.PREPARING -> R.string.prep_glyph
                SpeechRules.Key.STOP -> R.string.stop_glyph
            },
        ),
    )
    describe(
        context.getString(
            when (key) {
                SpeechRules.Key.PLAY -> R.string.speech_play
                SpeechRules.Key.PREPARING -> R.string.speech_preparing
                SpeechRules.Key.STOP -> R.string.speech_stop
            },
        ),
    )
}

/**
 * The same on a key, lit orange when the reply's audio is already on the R1 (spec 0.5.0 section 3):
 * pressing it plays at once. Plain otherwise. Only redrawn when that changes.
 */
fun KeyButton.showSpeech(key: SpeechRules.Key, cached: Boolean) {
    showSpeech(key)
    accent = cached
}
