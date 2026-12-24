package com.autotube.car

import android.content.Context

/**
 * This is a self-built fork of debkol35/autotube, signed with its own key. Upstream AutoTube
 * releases can't be installed over it (different signature), so the fork does not offer upstream
 * APKs as updates. Rebuild and install your own APK to update.
 */
object Updates {
    const val PAGE = "https://github.com/debkol35/autotube/releases/latest"
    const val APK = "https://github.com/debkol35/autotube/releases/latest/download/AutoTube.apk"

    fun current(ctx: Context): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0" } catch (e: Exception) { "0" }

    /** This fork never offers an update (upstream builds are signed with a different key). */
    fun available(ctx: Context): String? = null

    /** No-op in the fork: no update requests are made. */
    fun check(ctx: Context, force: Boolean = false, done: () -> Unit = {}) {
        done()
    }

    /** "2.10" > "2.9"; non-numeric parts count as 0. */
    fun isNewer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
}
