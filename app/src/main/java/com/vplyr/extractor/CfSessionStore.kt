package com.vplyr.extractor

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted Cloudflare solve state per host. Survives app restarts.
 */
object CfSessionStore {
    private const val PREFS = "cf_session"
    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun markSolved(ctx: Context, host: String) {
        prefs(ctx).edit().putLong("${host}|solvedAt", System.currentTimeMillis()).putBoolean("${host}|needsBrowser", true).apply()
    }

    fun markBrowserNeeded(ctx: Context, host: String) {
        prefs(ctx).edit().putBoolean("${host}|needsBrowser", true).apply()
    }

    fun needsBrowser(ctx: Context, host: String): Boolean {
        return prefs(ctx).getBoolean("${host}|needsBrowser", false)
    }

    fun clear(ctx: Context, host: String) {
        prefs(ctx).edit().remove("${host}|solvedAt").remove("${host}|needsBrowser").remove("${host}|lastOkAt").apply()
    }

    fun lastOkAt(ctx: Context, host: String): Long =
        prefs(ctx).getLong("${host}|lastOkAt", 0L)

    fun markOk(ctx: Context, host: String) {
        prefs(ctx).edit().putLong("${host}|lastOkAt", System.currentTimeMillis()).apply()
    }
}
