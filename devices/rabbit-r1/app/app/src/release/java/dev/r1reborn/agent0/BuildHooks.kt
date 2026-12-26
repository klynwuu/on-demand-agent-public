package dev.r1reborn.agent0

/** Release builds: no fault injection exists, nothing to install. The debug build has its own BuildHooks. */
object BuildHooks {
    @Suppress("UNUSED_PARAMETER")
    fun install(app: App) = Unit
}
