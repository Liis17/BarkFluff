package com.barkfluff.client

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.widget.GridLayout
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.databinding.ActivityLauncherIconsBinding
import com.barkfluff.client.security.AppLockGate
import com.google.android.material.radiobutton.MaterialRadioButton

private val icons = listOf(
    "Default" to R.mipmap.ic_launcher,
    "Orbit" to R.mipmap.launcher_orbit,
    "Eclipse" to R.mipmap.launcher_eclipse,
    "Frost" to R.mipmap.launcher_frost,
    "Blueprint" to R.mipmap.launcher_blueprint,
    "Proof" to R.mipmap.launcher_proof,
    "Signal" to R.mipmap.launcher_signal
)

private fun Context.launcherAliases() = icons.map { (name, _) ->
    ComponentName(this, "com.barkfluff.client.Launcher$name")
}

private fun Context.activeIcon() = launcherAliases().indexOfFirst {
    packageManager.getComponentEnabledSetting(it) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
}.coerceAtLeast(0)

internal fun Context.currentLauncherIcon() = icons[activeIcon()].second

class LauncherIconsActivity : AppCompatActivity() {
    private var selected = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        val state = AppLockGate.restoreDeferredSavedState(this, savedInstanceState)
        super.onCreate(state)
        val binding = ActivityLauncherIconsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        val active = activeIcon()
        selected = state?.getInt("selected", active) ?: active
        val size = (56 * resources.displayMetrics.density).toInt()
        val grid = binding.icons
        grid.columnCount = (resources.configuration.screenWidthDp / 100).coerceIn(2, 4)
        fun select(index: Int) {
            selected = index
            binding.save.isEnabled = selected != active
            binding.toolbar.logo = getDrawable(icons[index].second)
            for (i in icons.indices) {
                val button = grid.getChildAt(i) as MaterialRadioButton
                button.isChecked = i == index
                button.setBackgroundResource(if (button.isChecked) R.drawable.bg_icon_selected else 0)
            }
        }
        icons.forEachIndexed { index, (name, icon) ->
            val button = MaterialRadioButton(this).apply {
                buttonDrawable = null
                gravity = Gravity.CENTER
                text = if (index == 0) getString(R.string.settings_icon_default) else name
                val preview = context.getDrawable(icon)!!.mutate()
                preview.setBounds(0, 0, size, size)
                setCompoundDrawables(null, preview, null, null)
                compoundDrawablePadding = size / 8
                setPadding(0, size / 4, 0, size / 4)
                setOnClickListener { select(index) }
            }
            grid.addView(button, GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            })
        }
        select(selected)
        binding.save.setOnClickListener {
            applyIcon(active, selected)
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected", selected)
        super.onSaveInstanceState(outState)
    }

    private fun applyIcon(previous: Int, index: Int) {
        val aliases = launcherAliases()
        val pm = packageManager
        val flags = PackageManager.DONT_KILL_APP
        val enable = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val disable = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(listOf(
                PackageManager.ComponentEnabledSetting(aliases[index], enable, flags),
                PackageManager.ComponentEnabledSetting(aliases[previous], disable, flags)
            ))
        } else {
            pm.setComponentEnabledSetting(aliases[index], enable, flags)
            pm.setComponentEnabledSetting(aliases[previous], disable, flags)
        }
    }
}
