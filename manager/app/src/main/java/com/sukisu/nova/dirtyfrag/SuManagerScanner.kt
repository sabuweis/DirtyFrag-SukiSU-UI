package com.sukisu.nova.dirtyfrag

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * Which kernel branch a candidate manager drives.
 *
 * This is not cosmetic. Both branches expose the same `libksud.so` and both
 * late-load successfully, so they look interchangeable right up until `su` is
 * requested and nothing happens. The difference is how the kernel module learns
 * where SELinux's `inode_security_struct` lives:
 *
 *  - [KERNELSU] resolves it through exported symbols (`selinux_inode()`).
 *  - [SUKISU_NOVA] introspects the kernel `.BTF` section (`bpf_get_btf_vmlinux`)
 *    and gives up entirely when that section is absent.
 *
 * Picking across branches therefore fails silently, which is why the picker is
 * filtered by the switch in Settings instead of listing one flat priority order.
 */
enum class KernelRoute {
    KERNELSU,
    SUKISU_NOVA;

    val title: String
        get() = when (this) {
            KERNELSU -> "KernelSU"
            SUKISU_NOVA -> "SukiSU Nova"
        }

    val other: KernelRoute
        get() = when (this) {
            KERNELSU -> SUKISU_NOVA
            SUKISU_NOVA -> KERNELSU
        }
}

/**
 * Finds SU-manager candidates and orders them for ksud resolution.
 *
 * Ported from LSPrivilege's `ManagerScanner` — the design DirtyFrag itself says
 * its picker was rebuilt after. Unlike the older approach of listing only apps
 * that already carry `libksud.so`, every user-installed app is returned and
 * flagged with [Candidate.hasKsud], so the picker can show a manager that is
 * installed but incompatible instead of hiding it as if it were absent.
 */
object SuManagerScanner {

    const val PREF_NAME = "dfroot"
    const val PREF_SU_MANAGER = "su_manager"

    /**
     * Managers whose kernel module resolves SELinux internals through symbols.
     *
     * [com.kowx712.supermanager] is a manager front-end for upstream KernelSU and
     * [me.peile.coresu] is a KernelSU fork, so both ride this route.
     */
    val KERNELSU_FAMILY = listOf(
        "me.weishu.kernelsu.pr",
        "me.weishu.kernelsu",
        "com.kowx712.supermanager",
        "me.peile.coresu",
    )

    /**
     * Managers whose kernel module introspects `.BTF`.
     *
     * Everything here descends from SukiSU: Ultra, Nova, ReSukiSU and BakaSU.
     * `com.sukisu.nova` is the package name upstream actually builds (see
     * `kernel/Kbuild`), and it was missing from the old priority list.
     */
    val SUKISU_NOVA_FAMILY = listOf(
        "com.sukisu.nova.pr",
        "com.sukisu.nova",
        "com.sukisu.ultra.pr",
        "com.sukisu.ultra",
        "com.resukisu.resukisu",
        "org.bakasu.bakasu",
    )

    /**
     * Every manager we can name, both routes.
     *
     * Kept as a single list because it is only used to flag a candidate as
     * "known"; which route it belongs to is answered by [routeOf].
     */
    val BUILTIN = KERNELSU_FAMILY + SUKISU_NOVA_FAMILY

    private const val DAEMON_LIB = "libksud.so"

    data class Candidate(
        val packageName: String,
        val label: String,
        val hasKsud: Boolean,
        val builtin: Boolean,
        /** null when the package is not a manager we recognise. */
        val route: KernelRoute?,
    ) {
        /** A recognised manager of the wrong route can never grant SU. */
        fun isWrongRoute(active: KernelRoute): Boolean = route != null && route != active
    }

    /** Route a package belongs to, or null for anything unrecognised. */
    fun routeOf(packageName: String): KernelRoute? = when (packageName) {
        in KERNELSU_FAMILY -> KernelRoute.KERNELSU
        in SUKISU_NOVA_FAMILY -> KernelRoute.SUKISU_NOVA
        else -> null
    }

    /** Returns the manager daemon binary in [nativeLibDir], or null. */
    fun findDaemonBinary(nativeLibDir: String?): File? =
        nativeLibDir?.takeIf { it.isNotBlank() }?.let { dir ->
            File(dir, DAEMON_LIB).takeIf(File::isFile)
        }

    /** Route currently selected by the Settings switch. */
    fun activeRoute(context: Context): KernelRoute =
        if (DirtyFragSettings.isCompatSukiSuNova(context)) {
            KernelRoute.SUKISU_NOVA
        } else {
            KernelRoute.KERNELSU
        }

    /**
     * All user-installed apps, best match for [route] first.
     *
     * Relies on `QUERY_ALL_PACKAGES`; if that permission is ever dropped the
     * result degrades to an empty list, so the picker must handle "no
     * candidates" as a normal state rather than an error.
     */
    @Suppress("DEPRECATION")
    fun scan(
        pm: PackageManager,
        selfPackage: String,
        route: KernelRoute = KernelRoute.KERNELSU,
    ): List<Candidate> =
        pm.getInstalledPackages(0)
            .asSequence()
            .mapNotNull { pi -> pi.applicationInfo?.let { pi to it } }
            .filter { (pi, _) -> pi.packageName != selfPackage }
            .filter { (_, ai) -> (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { (pi, ai) ->
                Candidate(
                    packageName = pi.packageName,
                    label = ai.loadLabel(pm).toString(),
                    hasKsud = findDaemonBinary(ai.nativeLibraryDir) != null,
                    builtin = pi.packageName in BUILTIN,
                    route = routeOf(pi.packageName),
                )
            }
            .sortedWith(sortComparator(route))
            .toList()

    /**
     * Pure sort, extracted so it stays testable without a real PackageManager.
     *
     * Ordering is a [tier] bucket first so the active route always wins, then by
     * label. Nothing is ever dropped: a manager of the other route stays listed
     * at the bottom, because vanishing rows make an installed app look missing
     * and the user cannot tell "wrong branch" from "not installed".
     */
    fun sortComparator(route: KernelRoute = KernelRoute.KERNELSU) =
        compareBy<Candidate> { tier(it, route) }.thenBy { it.label.lowercase() }

    private fun tier(c: Candidate, route: KernelRoute): Int = when {
        // 0-1: active route, usable.
        c.route == route && c.builtin && c.hasKsud -> 0
        c.route == route && c.hasKsud -> 1
        // 2: unrecognised but carries the daemon - still worth offering.
        c.route == null && c.hasKsud -> 2
        // 3: wrong branch. Present, disabled, explained.
        c.hasKsud && c.isWrongRoute(route) -> 3
        // 4-6: no daemon at all, ordered by how close it is to being usable.
        c.route == route -> 4
        c.route == null -> 5
        else -> 6
    }

    fun scan(context: Context): List<Candidate> =
        scan(context.packageManager, context.packageName, activeRoute(context))

    /** First candidate that can actually drive `ksud late-load` on the active route. */
    fun firstUsable(context: Context): Candidate? {
        val route = activeRoute(context)
        return scan(context).firstOrNull { it.hasKsud && !it.isWrongRoute(route) }
    }

    private fun deContext(context: Context): Context =
        context.applicationContext.createDeviceProtectedStorageContext()

    /** Selected manager, or null when nothing (usable) is stored. */
    fun saved(context: Context): String? =
        deContext(context).getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(PREF_SU_MANAGER, null)

    /**
     * Persists the choice into the device-protected store `bootstrap.c` reads.
     * Passing null clears it, which makes the payload refuse to run.
     */
    fun save(context: Context, packageName: String?) {
        val sp = deContext(context).getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (packageName == null) {
            sp.edit().remove(PREF_SU_MANAGER).apply()
        } else {
            sp.edit().putString(PREF_SU_MANAGER, packageName).apply()
        }
    }

    /**
     * Restores the stored choice only if that app is still installed, still user
     * installed, still ships `libksud.so`, and still sits on the active route;
     * otherwise the stale key is dropped so the picker can ask again.
     *
     * The route check is the important one: `bootstrap.c` feeds this package name
     * straight into `ksud late-load --package-name`, so a route mismatch here
     * would run the exploit against a manager that cannot answer its supercalls.
     */
    fun restore(context: Context): Candidate? {
        val stored = saved(context) ?: return null
        val route = activeRoute(context)
        val match = scan(context).firstOrNull { it.packageName == stored && it.hasKsud }
        if (match == null || match.isWrongRoute(route)) {
            save(context, null)
            return null
        }
        return match
    }

    /** Label for the settings row subtitle. */
    fun displayName(context: Context, packageName: String?): String {
        if (packageName == null) return "未选择"
        val route = activeRoute(context)
        val candidate = scan(context).firstOrNull { it.packageName == packageName }
        if (candidate == null) return "$packageName（已卸载）"
        if (!candidate.hasKsud) return "${candidate.label}（缺少 libksud.so）"
        if (candidate.isWrongRoute(route)) {
            return "${candidate.label}（${candidate.route?.title} 路线，与当前模式不符）"
        }
        return "${candidate.label}  ($packageName)"
    }
}
