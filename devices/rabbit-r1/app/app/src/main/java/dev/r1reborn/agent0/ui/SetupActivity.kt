package dev.r1reborn.agent0.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.hw.Root
import dev.r1reborn.agent0.hw.SideKeyAccessibilityService
import dev.r1reborn.agent0.hw.SideKeyCodes

/** First-run checklist: permissions, side-button service, battery, root, home role, bridge. */
class SetupActivity : BaseActivity() {
    private lateinit var rows: LinearLayout
    private lateinit var scroll: ScrollView

    /** The permission asked for last, and those Android no longer asks for ("don't ask again"). */
    private var asking: String? = null
    private val blocked = HashSet<String>()

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Refused and no reason to show: Android will not ask again, so the row opens the app's settings.
        val perm = asking
        if (!granted && perm != null && !shouldShowRequestPermissionRationale(perm)) blocked += perm
        refresh()
    }
    private val askRole = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    private data class Row(val title: Int, val state: State, val action: Int?, val run: (() -> Unit)?)

    private enum class State { OK, MISSING, NA }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        rows = findViewById(R.id.rows)
        // ScrollView makes itself focusable in its constructor; the wheel scrolls it, focus never should.
        scroll = findViewById<ScrollView>(R.id.scroll).apply { isFocusable = false }
        findViewById<View>(R.id.backBtn).setOnClickListener { goHome() }
        findViewById<View>(R.id.doneBtn).setOnClickListener { goHome() }
    }

    /** Back from Magisk: pick up a grant made there. */
    override fun onResume() {
        super.onResume()
        if (Root.present && !Root.granted) checkRoot {}
    }

    private fun checkRoot(refused: () -> Unit) = app.io.execute {
        val ok = Root.run("id", 30_000) == 0
        app.main.post { if (ok) refresh() else refused() }
    }

    /** Magisk 31 shows no prompt: root is granted ahead of time on its Superuser page. */
    private fun askRoot() = checkRoot {
        val magisk = packageManager.getLaunchIntentForPackage("com.topjohnwu.magisk")
        app.toast(if (magisk != null) R.string.setup_root_hint else R.string.setup_root_none)
        if (magisk != null) startActivity(magisk)
    }

    override fun refresh() {
        val list = listOf(
            permissionRow(R.string.setup_mic, Manifest.permission.RECORD_AUDIO),
            permissionRow(R.string.setup_camera, Manifest.permission.CAMERA),
            // 0.5.1, optional (like every row: "done" never waits for it): system screenshots in the album.
            permissionRow(R.string.setup_screenshots, Manifest.permission.READ_MEDIA_IMAGES),
            permissionRow(R.string.setup_notify, Manifest.permission.POST_NOTIFICATIONS),
            Row(R.string.setup_a11y, if (a11yEnabled()) State.OK else State.MISSING, R.string.setup_open) { enableA11y() },
            Row(R.string.setup_battery, if (batteryExempt()) State.OK else State.MISSING, R.string.setup_open) { askBattery() },
            Row(R.string.setup_root, if (!Root.present) State.NA else if (Root.granted) State.OK else State.MISSING, R.string.setup_open) { askRoot() },
            keylayoutRow(),
            Row(
                R.string.setup_reader,
                if (!SideKeyCodes.r1KeyDevicePresent()) State.NA else if (app.sideKeys.readerAlive) State.OK else State.MISSING,
                R.string.setup_test,
            ) { app.sideKeys.startReader(); app.main.postDelayed({ refresh() }, 3_000) },
            Row(R.string.setup_home, if (homeRoleHeld()) State.OK else State.MISSING, R.string.setup_open) { askHome() },
            Row(
                R.string.setup_bridge,
                if (app.settings.bridgeUrl.isNotBlank() && !app.secrets.token().isNullOrEmpty()) State.OK else State.MISSING,
                R.string.setup_open,
            ) { startActivity(Intent(this, SettingsActivity::class.java)) },
        )
        while (rows.childCount < list.size) rows.addView(LayoutInflater.from(this).inflate(R.layout.item_setup, rows, false))
        list.forEachIndexed { i, r ->
            val v = rows.getChildAt(i)
            v.findViewById<TextView>(R.id.title).show(getString(r.title))
            v.findViewById<Lamp>(R.id.lamp).lit = r.state == State.OK
            v.findViewById<TextView>(R.id.state).apply {
                show(getString(when (r.state) { State.OK -> R.string.setup_ok; State.MISSING -> R.string.setup_missing; State.NA -> R.string.setup_na }))
                val c = getColor(if (r.state == State.MISSING) R.color.ink else R.color.ink2)
                if (currentTextColor != c) setTextColor(c)
            }
            val b = v.findViewById<TextView>(R.id.action)
            val show = r.state == State.MISSING && r.action != null && r.run != null
            b.shown(show)
            if (show) {
                b.show(getString(r.action!!))
                b.setOnClickListener { r.run!!.invoke() }
            }
        }
    }

    /**
     * "Allow" asks; once Android will not ask any more (refused with "don't ask again"), the row's key
     * says "open" and opens this app's page in Android's settings, where it can still be allowed.
     */
    private fun permissionRow(title: Int, perm: String): Row {
        val ok = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        if (ok) blocked -= perm
        if (perm in blocked) {
            return Row(title, State.MISSING, R.string.setup_open) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        return Row(title, if (ok) State.OK else State.MISSING, R.string.setup_grant) {
            asking = perm
            askPermission.launch(perm)
        }
    }

    private fun keylayoutRow(): Row {
        val state = when {
            !SideKeyCodes.r1KeyDevicePresent() -> State.NA
            SideKeyCodes.remapActive() -> State.OK
            else -> State.MISSING
        }
        return Row(R.string.setup_keylayout, state, null, null)
    }

    private fun a11yEnabled(): Boolean {
        if (SideKeyAccessibilityService.instance != null) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, SideKeyAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    /** With root: switch the service on directly. Without: open Android's accessibility settings. */
    private fun enableA11y() {
        val me = ComponentName(this, SideKeyAccessibilityService::class.java).flattenToString()
        if (!Root.present) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        app.io.execute {
            val current = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val value = (current.split(':').filter { it.isNotBlank() && it != me } + me).joinToString(":")
            val ok = Root.run("settings put secure enabled_accessibility_services '$value' && settings put secure accessibility_enabled 1", 30_000) == 0
            app.main.post {
                if (!ok) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                app.main.postDelayed({ refresh() }, 1_000)
            }
        }
    }

    private fun batteryExempt(): Boolean = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    // The R1 must upload with the screen off; this app is side-loaded, never on Play.
    @SuppressLint("BatteryLife")
    private fun askBattery() {
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    private fun homeRoleHeld(): Boolean = getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)

    private fun askHome() {
        val rm = getSystemService(RoleManager::class.java)
        if (rm.isRoleAvailable(RoleManager.ROLE_HOME)) askRole.launch(rm.createRequestRoleIntent(RoleManager.ROLE_HOME))
        else startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
    }

    override fun onWheel(direction: Int): Boolean {
        // A jump, not a smooth scroll (spec 3: nothing animates).
        scroll.scrollBy(0, direction * dp(80))
        return true
    }

    override fun holdTalks() = false
}
