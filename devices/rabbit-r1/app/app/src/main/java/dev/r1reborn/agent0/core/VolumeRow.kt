package dev.r1reborn.agent0.core

/**
 * The volume row on the settings page (0.5.1): the music stream that spoken replies, the recording
 * player and clips all use, in the same [ClipVolume] steps as the player page. Android keeps one
 * level per output, so the row says which one it is ([Output]). After each change a short tone
 * lets the owner hear how loud it now is ([tone]).
 */
object VolumeRow {
    /** How long the tone after a change lasts. */
    const val TONE_MS = 120

    /** Where the level shown applies. */
    enum class Output {
        /** Headphones or a speaker are connected (Bluetooth, wired or USB). */
        EXTERNAL,

        /** The R1's own speaker. */
        SPEAKER,
    }

    fun output(external: Boolean): Output = if (external) Output.EXTERNAL else Output.SPEAKER

    /**
     * Whether a change to [level] sounds the tone: not at 0 (nothing to hear), not while the
     * microphone is in use (a recording, a clip, holding to talk: it would be recorded), and not
     * while something else plays music (the change itself is heard). [ownTone]: the music stream is
     * busy only with the tone of the step just before.
     */
    fun tone(level: Int, micBusy: Boolean, musicActive: Boolean, ownTone: Boolean = false): Boolean =
        level > 0 && !micBusy && (!musicActive || ownTone)
}
