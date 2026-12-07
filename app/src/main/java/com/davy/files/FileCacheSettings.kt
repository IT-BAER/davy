package com.davy.files

import android.content.Context

/** App-wide limit of the file cache (R16), stored with the other app settings. Pinned files do not count. */
object FileCacheSettings {
    private const val PREFS = "app_settings"
    private const val KEY = "files_cache_limit_mb"
    const val DEFAULT_MB = 500
    val OPTIONS_MB = listOf(100, 250, 500, 1000, 2000)

    fun limitMb(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, DEFAULT_MB)

    fun setLimitMb(context: Context, megabytes: Int) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, megabytes).apply()

    // Decimal megabytes, the unit Android shows sizes in.
    fun limitBytes(context: Context): Long = limitMb(context) * 1_000_000L
}
