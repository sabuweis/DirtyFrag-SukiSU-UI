package com.sukisu.nova.dirtyfrag

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * Which kernel branch a manager drives.
 *
 * Purely informational. Both branches expose the same `libksud.so` and both
 * late-load cleanly, so nothing here is used to hide or disable a manager: the
 * picker sorts and labels, and [SuManagerScanner.restore] picks the best
 * candidate on its own. The distinction is recorded because when an exploit run
 * does fail, "which branch was this manager from" is the first thing worth
 * knowing.
 *
 *  - [KERNELSU] resolves SELinux's `inode_security_struct` through exported
 *    symbols, so it works on essentially any kernel.
 *  - [SUKISU_NOVA] introspects the kernel `.BTF` section instead and gives up
 *    entirely when that section is absent, which is a property of the kernel,
 *    not of DirtyFrag.
 */
enum class KernelRoute(val title: String) {
    KERNELSU("KernelSU"),
    SUKISU_NOVA("SukiSU Nova"),
}

/**
 * Finds SU-manager candidates and orders them for ksud resolution.
 *
 * Ported from LSPrivilege's `ManagerScanner` — the design DirtyFrag itself says
 * its picker was rebuilt after. Unlike the older approach of listing only apps
 * that already carry `libksud.so`, every user-installed app is returned and
 * flagged with [Candidate.hasKsud], so the picker can show a manager that is
 * installed but incompatible instead of hiding it as if it were absent.
 *
 * Selection is automatic wherever it can be: [restore] keeps a stored choice
 * that still works, otherwise it adopts the best usable candidate itself. The
 * user only sees a picker when they deliberately open it.
 */
object SuManagerScanner {

    const val PREF_NAME = "dfroot"
    const val PREF_SU_MANAGER = "su_manager"

    /**
     * Managers whose kernel module resolves SELinux internals through symbols.
     *
     * [com.kowx712.supermanager] is a manager front-end for upstream KernelSU and
     * [me.peile.coresu] / [me.li.coresu] are KernelSU forks, so they ride here.
     */
    val KERNELSU_FAMILY = listOf(
        "me.weishu.kernelsu.pr",
        "me.weishu.kernelsu",
        "com.kowx712.supermanager",
        "me.peile.coresu",
        "me.li.coresu",
    )

    /**
     * Managers whose kernel module introspects `.BTF`.
     *
     * Everything here descends from SukiSU: Ultra, Nova, ReSukiSU and BakaSU.
     * `com.sukisu.nova` is the package name upstream actually builds (see
     * `kernel/Kbuild`), and it was missing from the old priority list entirely.
     */
    val SUKISU_NOVA_FAMILY = listOf(
        "com.sukisu.nova.pr",
        "com.sukisu.nova",
        "com.sukisu.ultra.pr",
        "com.sukisu.ultra",
        "com.resukisu.resukisu",
        "org.bakasu.bakasu",
    )

    /** Every manager we can name, both routes. */
    val BUILTIN = KERNELSU_FAMILY + SUKISU_NOVA_FAMILY

    private const val DAEMON_LIB = "libksud.so"

    data class Candidate(
        val packageName: String,
        val label: String,
        val hasKsud: Boolean,
        val builtin: Boolean,
        /** null when the package is not a manager we recognise. */
        val route: KernelRoute?,
    )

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

    /**
     * All user-installed apps, usable and known ones first.
     *
     * Relies on `QUERY_ALL_PACKAGES`; if that permission is ever dropped the
     * result degrades to an empty list, so callers must treat "no candidates" as
     * a normal state rather than an error.
     */
    @Suppress("DEPRECATION")
    fun scan(pm: PackageManager, selfPackage: String): List<Candidate> =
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
            .sortedWith(sortComparator())
            .toList()

    /**
     * Pure sort, extracted so it stays testable without a real PackageManager.
     *
     * A manager of a known branch that ships the daemon wins, then anything else
     * with the daemon, then the KernelSU route, then label.
     *
     * Route only *orders* rows, never removes them: a manager that is installed
     * but unusable must stay visible and explained, because hiding it makes a
     * present app look absent. KernelSU sorts ahead of SukiSU Nova because its
     * symbol resolution has no kernel-side prerequisite, whereas the Nova route
     * aborts when the kernel has no `.BTF` - so with no other information, the
     * former is the one more likely to actually grant SU.
     */
    fun sortComparator() = compareByDescending<Candidate> { it.builtin && it.hasKsud }
        .thenByDescending { it.hasKsud }
        .thenBy { it.route == KernelRoute.SUKISU_NOVA }
        .thenBy { it.label.lowercase() }

    fun scan(context: Context): List<Candidate> =
        scan(context.packageManager, context.packageName)

    /** Candidates that can actually drive `ksud late-load`, best first. */
    fun usable(context: Context): List<Candidate> = scan(context).filter { it.hasKsud }

    /** The candidate DirtyFrag would adopt with no user interaction. */
    fun firstUsable(context: Context): Candidate? = usable(context).firstOrNull()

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
     * Resolves the manager to run with, adopting one when that is unambiguous.
     *
     * Order of preference:
     *  1. the stored choice, if that app is still installed and still ships
     *     `libksud.so` - a deliberate user pick is never second-guessed;
     *  2. otherwise the best usable candidate, written back so `bootstrap.c`
     *     sees the same answer without the user opening Settings at all.
     *
     * A stored key is dropped as soon as its app loses the daemon or disappears,
     * so the payload can never be pointed at something that cannot answer.
     */
    fun restore(context: Context): Candidate? {
        val usable = usable(context)
        if (usable.isEmpty()) {
            save(context, null)
            return null
        }
        saved(context)?.let { stored ->
            usable.firstOrNull { it.packageName == stored }?.let { return it }
        }
        val adopted = usable.first()
        save(context, adopted.packageName)
        return adopted
    }

    /** Label for the settings row subtitle, including the detected branch. */
    fun displayName(context: Context, packageName: String?): String {
        if (packageName == null) return "未选择"
        val candidate = scan(context).firstOrNull { it.packageName == packageName }
        if (candidate == null) return "$packageName（已卸载）"
        if (!candidate.hasKsud) return "${candidate.label}（缺少 libksud.so）"
        val route = candidate.route?.title ?: return "${candidate.label}  ($packageName)"
        return "${candidate.label}  ($packageName) · $route 路线"
    }
}
