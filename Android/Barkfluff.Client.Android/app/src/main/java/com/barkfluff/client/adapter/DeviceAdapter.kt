package com.barkfluff.client.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemDeviceBinding
import com.barkfluff.client.domain.model.SessionData

class DeviceAdapter(
    private val onItemClick: (SessionData) -> Unit
) : ListAdapter<SessionData, DeviceAdapter.DeviceViewHolder>(DeviceDiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val binding = ItemDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return DeviceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        holder.bind(getItem(position), position)
    }

    override fun onCurrentListChanged(previousList: List<SessionData>, currentList: List<SessionData>) {
        // Скругления группы зависят от первой и последней строки: при изменении размера
        // соседние строки, которые DiffUtil не перепривязал, получают новый фон.
        if (previousList.size != currentList.size && currentList.isNotEmpty()) {
            notifyItemRangeChanged(0, currentList.size, PAYLOAD_GROUP_SHAPE)
        }
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_GROUP_SHAPE }) {
            holder.bindGroupShape(position)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    inner class DeviceViewHolder(
        private val binding: ItemDeviceBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(session: SessionData, position: Int) {
            val context = binding.root.context
            binding.textDeviceName.text = displayName(context, session)
            val details = details(session)
            binding.textDeviceDetails.text = details
            binding.textDeviceDetails.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
            binding.imageDeviceIcon.setImageResource(getDeviceIcon(session))
            bindGroupShape(position)

            binding.root.setOnClickListener {
                onItemClick(session)
            }
        }

        fun bindGroupShape(position: Int) {
            binding.root.setBackgroundResource(groupBackground(position, itemCount))
        }
    }

    companion object {
        private const val PAYLOAD_GROUP_SHAPE = "group_shape"

        /** Фон строки в группе настроек по её позиции. */
        fun groupBackground(position: Int, count: Int): Int = when {
            count <= 1 -> R.drawable.bg_settings_item_single
            position == 0 -> R.drawable.bg_settings_item_top
            position == count - 1 -> R.drawable.bg_settings_item_bottom
            else -> R.drawable.bg_settings_item_middle
        }

        /** Заголовок: пользовательское имя, затем исходное, затем ОС или «Неизвестное устройство». */
        fun displayName(context: Context, session: SessionData): String =
            session.customName.ifBlank { session.originalName }.ifBlank { session.os }
                .ifBlank { context.getString(R.string.device_unknown_name) }

        /** Подпись: исходное имя (если заголовок переименован) и приложение без версии. */
        fun details(session: SessionData): String = listOfNotNull(
            session.originalName.takeIf { session.customName.isNotBlank() && it.isNotBlank() },
            appNameWithoutVersion(session.appName).takeIf { it.isNotBlank() },
        ).joinToString(" · ")

        /**
         * Извлекает имя приложения без версии (первые 2 слова)
         * Например: "BarkFluff Desktop 1.0.0" -> "BarkFluff Desktop"
         */
        fun appNameWithoutVersion(appName: String): String {
            val words = appName.trim().split(" ")
            return if (words.size >= 2) {
                // Проверяем, не является ли последнее слово версией (содержит цифры и точки)
                val lastWord = words.last()
                if (lastWord.matches(Regex("^[0-9.]+$"))) {
                    words.dropLast(1).joinToString(" ")
                } else {
                    words.take(2).joinToString(" ")
                }
            } else {
                appName.trim()
            }
        }

        /**
         * Иконки конкретных моделей из пака `Icons/device-*.svg`. Ищутся в имени устройства
         * (originalName + customName): Android присылает "$MANUFACTURER $MODEL", поэтому
         * для Samsung, OnePlus и Nothing указаны коды моделей. Порядок важен: первое совпадение.
         * Те же правила продублированы в веб-клиенте (wwwroot/js/app/device.js, iconFor).
         */
        private val MODEL_ICONS: List<Pair<List<String>, Int>> = listOf(
            listOf("pixel 9 pro xl") to R.drawable.icon_device_pixel_9_pro_xl,
            listOf("pixel 10") to R.drawable.icon_device_pixel_10,
            listOf("pixel 8") to R.drawable.icon_device_pixel_8,
            listOf("pixel 2 xl") to R.drawable.icon_device_pixel_2_xl,
            listOf("sm-s938", "galaxy s25 ultra") to R.drawable.icon_device_galaxy_s25_ultra,
            listOf("sm-a566", "galaxy a56") to R.drawable.icon_device_galaxy_a56,
            listOf("sm-f966", "fold7", "fold 7") to R.drawable.icon_device_galaxy_z_fold7,
            listOf("sm-f766", "flip7", "flip 7") to R.drawable.icon_device_galaxy_z_flip7,
            listOf("sm-x820", "sm-x826", "sm-x828", "tab s10+", "tab s10 plus") to R.drawable.icon_device_galaxy_tab_s10_plus,
            listOf("redmi note 14 pro") to R.drawable.icon_device_redmi_note_14_pro_5g,
            listOf("xiaomi 15 ultra") to R.drawable.icon_device_xiaomi_15_ultra,
            listOf("oneplus 13", "cph2653", "cph2655", "pjz110") to R.drawable.icon_device_oneplus_13,
            listOf("nothing a059", "phone (3a)", "phone 3a") to R.drawable.icon_device_nothing_phone_3a,
            listOf("iphone 17 pro") to R.drawable.icon_device_iphone_17_pro,
            listOf("iphone air") to R.drawable.icon_device_iphone_air,
            listOf("iphone 16") to R.drawable.icon_device_iphone_16,
            listOf("iphone 15 pro") to R.drawable.icon_device_iphone_15_pro,
            listOf("iphone 13") to R.drawable.icon_device_iphone_13,
            listOf("iphone se") to R.drawable.icon_device_iphone_se_3,
            listOf("ipad") to R.drawable.icon_device_ipad_a16,
            listOf("macbook pro") to R.drawable.icon_device_macbook_pro,
            listOf("macbook air") to R.drawable.icon_device_macbook_air,
            listOf("imac") to R.drawable.icon_device_imac,
            listOf("mac mini", "macmini") to R.drawable.icon_device_mac_mini,
            listOf("mac studio") to R.drawable.icon_device_mac_studio,
        )

        /**
         * Возвращает ID ресурса иконки в зависимости от типа устройства.
         * Доступен извне для использования в DevicesActivity (текущее устройство).
         */
        fun getDeviceIcon(session: SessionData): Int {
            val os = session.os.lowercase()
            val originalName = session.originalName.lowercase()
            val customName = session.customName.lowercase()
            val appName = session.appName.lowercase()
            val combinedName = "$originalName $customName"

            // Веб-клиент присылает имя браузера вместо имени устройства.
            if (appName.contains("web")) return getBrowserIcon(originalName)

            MODEL_ICONS.firstOrNull { (keys, _) -> keys.any { combinedName.contains(it) } }
                ?.let { return it.second }

            return when {
                // Steam Deck
                combinedName.contains("steam deck") || combinedName.contains("steamdeck") -> R.drawable.icon_device_steam_deck
                os.contains("steamos") || os.contains("steam os") -> R.drawable.icon_device_steam_deck

                // VR-гарнитура
                isVrDevice(os, combinedName) -> R.drawable.icon_default_vr_headset

                // Прочие модели семейств без своей иконки в паке
                originalName.contains("pixel") -> R.drawable.icon_default_pixel
                isSamsungUltra(originalName) -> R.drawable.icon_default_samsung_ultra
                originalName.contains("iphone") -> R.drawable.icon_default_iphone

                // Tablet / iPad
                os.contains("ipad") -> R.drawable.icon_device_ipad_a16
                os.contains("tablet") -> R.drawable.icon_default_tablet
                combinedName.contains("tablet") || combinedName.contains("планшет") -> R.drawable.icon_default_tablet

                // Mac без распознанной модели
                os.contains("macos") || os.contains("mac os") || combinedName.contains("macbook") -> R.drawable.icon_default_macbook

                // Desktop / PC: ноутбук по имени (Windows по умолчанию называет его LAPTOP-XXXX)
                isDesktop(os, combinedName) && isLaptop(combinedName) -> R.drawable.icon_device_windows_laptop
                isDesktop(os, combinedName) -> R.drawable.icon_device_desktop

                // Smartphone (по умолчанию)
                else -> R.drawable.icon_default_phone
            }
        }

        private fun getBrowserIcon(name: String): Int = when {
            name.contains("firefox") -> R.drawable.icon_device_browser_firefox
            name.contains("edge") -> R.drawable.icon_device_browser_edge
            name.contains("opera") -> R.drawable.icon_device_browser_opera
            name.contains("brave") -> R.drawable.icon_device_browser_brave
            name.contains("chrome") -> R.drawable.icon_device_browser_chrome
            name.contains("safari") -> R.drawable.icon_device_browser_safari
            else -> R.drawable.icon_device_browser_generic
        }

        private fun isLaptop(name: String): Boolean =
            name.contains("laptop") || name.contains("notebook") || name.contains("ноутбук")

        private fun isVrDevice(os: String, name: String): Boolean {
            val vrKeywords = listOf("quest", "oculus", "pico", "vive", "valve index", "vision pro")
            if (vrKeywords.any { name.contains(it) }) return true
            if (os.contains("vr") || os.contains("xros") || os.contains("quest")) return true
            return false
        }

        private fun isSamsungUltra(name: String): Boolean {
            if (name.contains("sm-s9")) return true
            if (name.contains("galaxy") && name.contains("ultra")) return true
            return false
        }

        private fun isDesktop(os: String, name: String): Boolean {
            val desktopOs = os.contains("windows") && !os.contains("phone") ||
                    os.contains("macos") || os.contains("mac os") ||
                    os.contains("linux") && !os.contains("android") ||
                    os.contains("ubuntu") || os.contains("fedora") || os.contains("debian")

            val desktopName = name.contains("desktop") || name.contains(" pc") || name.contains("pc ") ||
                    name.contains("computer") || name.contains("windows") && !name.contains("phone") ||
                    name.contains("macbook") || name.contains("imac") || name.contains("macmini")

            return desktopOs || desktopName
        }
    }

    class DeviceDiffCallback : DiffUtil.ItemCallback<SessionData>() {
        override fun areItemsTheSame(oldItem: SessionData, newItem: SessionData): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: SessionData, newItem: SessionData): Boolean {
            return oldItem == newItem
        }
    }
}
