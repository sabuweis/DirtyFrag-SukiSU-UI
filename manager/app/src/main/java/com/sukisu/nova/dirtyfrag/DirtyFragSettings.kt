package com.sukisu.nova.dirtyfrag

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.li.CoreSU.BootReceiver

/**
 * Every preference the DirtyFrag payload reads, in one place.
 *
 * All of these live in the **device-protected** store, because `bootstrap.c`
 * opens `/data/user_de/0/<applicationId>/shared_prefs/dfroot.xml` directly
 * while the kernel helper runs during direct boot, before credential storage is
 * unlocked. Writing them through a normal context would put them in
 * `/data/user/0/...` where the payload never looks.
 *
 * Two keys have non-obvious semantics:
 *  - [DISABLE_MODULES] is inverted relative to its UI. `bootstrap.c` treats a
 *    present `disable_modules=true` as "skip module mounting", so the switch is
 *    expressed as [setModulesEnabled] and the key is *removed* when enabled
 *    rather than written as false.
 *  - [SOFT_REBOOT] is a mirror of [AUTO_SOFT_REBOOT], written immediately before
 *    a run. The exploit binary used to take this as a flag; since upstream 3.2
 *    the kernel module execs `bootstrap`, which reads it from this file.
 *
 * There is no "use the payload this APK ships" switch: the daemon always comes
 * from an externally installed SU manager, exactly like DirtyFrag 1.15.
 */
object DirtyFragSettings {

    const val PREF_NAME = "dfroot"

    const val SU_MANAGER = "su_manager"
    const val AUTO_SOFT_REBOOT = "auto_soft_reboot"
    const val SOFT_REBOOT = "soft_reboot"
    const val DISABLE_MODULES = "disable_modules"
    const val ADVANCED_LOG = "advanced_log"

    /**
     * Which kernel route the manager picker targets.
     *
     * `false` = KernelSU and its forks, which resolve SELinux internals through
     * exported symbols. `true` = SukiSU Nova and its forks, which introspect the
     * kernel `.BTF` section instead. The two routes are not interchangeable: a
     * manager from the other branch late-loads successfully and still cannot
     * grant SU, which reads as "the exploit did nothing".
     *
     * Deliberately *not* consumed by `bootstrap.c` - it only changes which
     * managers the picker presents as usable.
     */
    const val COMPAT_SUKISU_NOVA = "compat_sukisu_nova"

    data class Snapshot(
        val autoSoftReboot: Boolean,
        val modulesEnabled: Boolean,
        val advancedLog: Boolean,
        val autorunEnabled: Boolean,
        val suManager: String?,
        val compatSukiSuNova: Boolean,
    )

    private fun deContext(context: Context): Context =
        context.applicationContext.createDeviceProtectedStorageContext()

    private fun prefs(context: Context) =
        deContext(context).getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun bootComponent(context: Context) =
        ComponentName(context.applicationContext, BootReceiver::class.java)

    fun snapshot(context: Context): Snapshot {
        val sp = prefs(context)
        return Snapshot(
            autoSoftReboot = sp.getBoolean(AUTO_SOFT_REBOOT, false),
            modulesEnabled = !sp.getBoolean(DISABLE_MODULES, false),
            advancedLog = sp.getBoolean(ADVANCED_LOG, true),
            autorunEnabled = isAutorunEnabled(context),
            suManager = sp.getString(SU_MANAGER, null),
            compatSukiSuNova = sp.getBoolean(COMPAT_SUKISU_NOVA, false),
        )
    }

    fun setAutoSoftReboot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(AUTO_SOFT_REBOOT, enabled).apply()
    }

    /** Mirrors [AUTO_SOFT_REBOOT] into the key `bootstrap.c` actually reads. */
    fun mirrorSoftReboot(context: Context) {
        val enabled = prefs(context).getBoolean(AUTO_SOFT_REBOOT, false)
        prefs(context).edit().putBoolean(SOFT_REBOOT, enabled).apply()
    }

    fun setAdvancedLog(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(ADVANCED_LOG, enabled).apply()
    }

    /** Whether the picker targets the SukiSU Nova kernel route. */
    fun isCompatSukiSuNova(context: Context): Boolean =
        prefs(context).getBoolean(COMPAT_SUKISU_NOVA, false)

    fun setCompatSukiSuNova(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(COMPAT_SUKISU_NOVA, enabled).apply()
    }

    // ---- KernelSU modules ---------------------------------------------------

    /** `bootstrap.c` disables modules only when `disable_modules` is present and true. */
    fun areModulesEnabled(context: Context): Boolean =
        !prefs(context).getBoolean(DISABLE_MODULES, false)

    fun setModulesEnabled(context: Context, enabled: Boolean) {
        val edit = prefs(context).edit()
        if (enabled) {
            edit.remove(DISABLE_MODULES)
        } else {
            edit.putBoolean(DISABLE_MODULES, true)
        }
        edit.apply()
    }

    // ---- Autorun ------------------------------------------------------------

    /**
     * Autorun is the receiver's enabled state, not a preference, so a failed run
     * can switch it off from `BootReceiver` without needing the UI.
     */
    fun isAutorunEnabled(context: Context): Boolean {
        val pm = context.applicationContext.packageManager
        return when (pm.getComponentEnabledSetting(bootComponent(context))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> false // manifest default is "disabled" until the user opts in
        }
    }

    fun setAutorunEnabled(context: Context, enabled: Boolean) {
        val pm = context.applicationContext.packageManager
        pm.setComponentEnabledSetting(
            bootComponent(context),
            if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP,
        )
    }
}
