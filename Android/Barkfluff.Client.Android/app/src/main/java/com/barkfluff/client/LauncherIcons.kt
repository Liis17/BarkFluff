package com.barkfluff.client

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.widget.LinearLayout
import com.google.android.material.radiobutton.MaterialRadioButton

internal fun PersonalizationSettingsActivity.setupLauncherIcons(container: LinearLayout) {
    val icons = listOf(
        "Default" to R.mipmap.ic_launcher,
        "Orbit" to R.mipmap.launcher_orbit,
        "Eclipse" to R.mipmap.launcher_eclipse,
        "Frost" to R.mipmap.launcher_frost,
        "Blueprint" to R.mipmap.launcher_blueprint,
        "Proof" to R.mipmap.launcher_proof,
        "Signal" to R.mipmap.launcher_signal
    )
    val aliases = icons.map { (name, _) -> ComponentName(this, "com.barkfluff.client.Launcher$name") }
    val size = (56 * resources.displayMetrics.density).toInt()
    val pm = packageManager
    var active = aliases.indexOfFirst {
        pm.getComponentEnabledSetting(it) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }.coerceAtLeast(0)
    icons.forEachIndexed { index, (name, icon) ->
        val button = MaterialRadioButton(this).apply {
            text = if (index == 0) getString(R.string.settings_icon_default) else name
            isChecked = index == active
            val preview = context.getDrawable(icon)!!.mutate()
            preview.setBounds(0, 0, size, size)
            setCompoundDrawables(null, preview, null, null)
            setPadding(size / 6, size / 6, size / 6, 0)
            setOnClickListener {
                val previous = active
                if (previous == index) return@setOnClickListener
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
                active = index
                (container.getChildAt(previous) as MaterialRadioButton).isChecked = false
            }
        }
        container.addView(button)
    }
}
