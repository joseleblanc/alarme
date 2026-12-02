package app.alarme.sitio

import android.content.Context

object Prefs {
    fun get(c: Context) = c.getSharedPreferences("alarme", Context.MODE_PRIVATE)
}
