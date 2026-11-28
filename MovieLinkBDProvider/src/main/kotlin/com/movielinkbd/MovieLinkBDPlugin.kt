package com.movielinkbd

import android.content.Context
import android.app.AlertDialog
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

internal object MovieLinkBDSettings {
    private const val PREFS = "movielinkbd_settings"
    private const val MODE_KEY = "mirror_mode"
    private const val CACHE_KEY = "working_base"

    private lateinit var appContext: Context

    @Volatile
    var mode: Int = 1
        private set

    @Volatile
    var cachedBase: String? = null
        private set

    fun init(context: Context) {
        appContext = context.applicationContext

        val prefs = appContext.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        )

        mode = prefs.getInt(MODE_KEY, 1).coerceIn(1, 3)
        cachedBase = prefs.getString(CACHE_KEY, null)
    }

    fun setMode(context: Context, value: Int) {
        mode = value.coerceIn(1, 3)

        context.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        ).edit()
            .putInt(MODE_KEY, mode)
            .apply()
    }

    fun saveBase(url: String) {
        cachedBase = url

        if (!::appContext.isInitialized) return

        appContext.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        ).edit()
            .putString(CACHE_KEY, url)
            .apply()
    }

    fun clearBase() {
        cachedBase = null

        if (!::appContext.isInitialized) return

        appContext.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        ).edit()
            .remove(CACHE_KEY)
            .apply()
    }
}

@CloudstreamPlugin
class MovieLinkBDPlugin : Plugin() {

    override fun load(context: Context) {
        MovieLinkBDSettings.init(context)

        registerMainAPI(MovieLinkBDProvider())

        openSettings = { settingsContext ->

            val options = arrayOf(
                "1. Auto / Cache First",
                "2. Mirror First",
                "3. Landing First"
            )

            AlertDialog.Builder(settingsContext)
                .setTitle("MovieLinkBD Settings")
                .setSingleChoiceItems(
                    options,
                    MovieLinkBDSettings.mode - 1
                ) { dialog, which ->
                    MovieLinkBDSettings.setMode(
                        settingsContext,
                        which + 1
                    )
                    dialog.dismiss()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }
}
