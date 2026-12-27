package io.github.hypercar.spike

import android.media.AudioAttributes
import android.media.AudioManager
import java.lang.reflect.Method

/** Shell-only media routing. Restore the previous preference only while we still own it. */
internal class PlaybackRouteLease(private val audio: AudioManager) {
    private val strategyClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
    private val deviceClass = Class.forName("android.media.AudioDeviceAttributes")
    // 复数版 get/setPreferredDevicesForStrategy 是 API 31 才有的；Android 11 只有单数版
    // get/setPreferredDeviceForStrategy（同为 MODIFY_AUDIO_ROUTING 系统接口，shell 持有）。
    private val pluralGet = method("getPreferredDevicesForStrategy", strategyClass)
    private val pluralSet = method("setPreferredDevicesForStrategy", strategyClass, List::class.java)
    private val singleGet = if (pluralGet == null) method("getPreferredDeviceForStrategy", strategyClass) else null
    private val singleSet = if (pluralSet == null) method("setPreferredDeviceForStrategy", strategyClass, deviceClass) else null
    private val remove = AudioManager::class.java.getMethod("removePreferredDeviceForStrategy", strategyClass)
    private var strategy: Any? = null
    private var previous = emptyList<Any>()
    private var installed = emptyList<Any>()
    private var attempted = false

    init {
        check((pluralGet != null || singleGet != null) && (pluralSet != null || singleSet != null)) {
            "no preferred-device-for-strategy API"
        }
    }

    private fun method(name: String, vararg types: Class<*>): Method? =
        try { AudioManager::class.java.getMethod(name, *types) } catch (_: NoSuchMethodException) { null }

    fun acquire(): String {
        if (attempted) return "media route recovery already attempted"
        attempted = true
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        val strategies = AudioManager::class.java.getMethod("getAudioProductStrategies").invoke(null) as List<*>
        val supports = strategyClass.getMethod("supportsAudioAttributes", AudioAttributes::class.java)
        val selected = strategies.filterNotNull().firstOrNull { supports.invoke(it, media) == true }
            ?: return "media route recovery: no media strategy"
        val target = remoteSubmix()
        previous = read(selected)
        installed = listOf(target)
        strategy = selected // retain rollback information even if the setter throws after mutation
        val accepted = write(selected, installed)
        val api = if (pluralSet != null) "plural" else "single(api30)"
        return "media route recovery remote_submix accepted=$accepted api=$api previous=$previous"
    }

    /** REMOTE_SUBMIX 输出、legacy 地址 "0"。优先内部设备构造器，缺失时用系统接口构造器。 */
    private fun remoteSubmix(): Any = try {
        deviceClass.getConstructor(Int::class.javaPrimitiveType, String::class.java).newInstance(0x8000, "0")
    } catch (_: NoSuchMethodException) {
        // AudioDeviceAttributes(ROLE_OUTPUT=2, AudioDeviceInfo.TYPE_REMOTE_SUBMIX=25, "0")
        deviceClass.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
            .newInstance(2, 25, "0")
    }

    @Suppress("UNCHECKED_CAST")
    private fun read(selected: Any): List<Any> = if (pluralGet != null) {
        (pluralGet.invoke(audio, selected) as List<Any>?).orEmpty().toList()
    } else {
        listOfNotNull(singleGet!!.invoke(audio, selected))
    }

    private fun write(selected: Any, devices: List<Any>): Boolean = if (pluralSet != null) {
        pluralSet.invoke(audio, selected, devices) == true
    } else {
        // 单数版只能保存一个首选设备；previous 在 Android 11 上最多一个。
        singleSet!!.invoke(audio, selected, devices.first()) == true
    }

    fun release(): String {
        val selected = strategy ?: return "media route unchanged"
        strategy = null
        if (read(selected) != installed) return "media route changed externally; preserve current preference"
        val restored = if (previous.isEmpty()) remove.invoke(audio, selected)
            else write(selected, previous)
        return "media route restored=$restored"
    }
}
