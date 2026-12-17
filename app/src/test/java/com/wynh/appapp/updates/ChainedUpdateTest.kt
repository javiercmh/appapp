package com.wynh.appapp.updates

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChainedUpdateTest {
    /** Strings and longs in memory, shared by every [ChainedUpdate] made from it, as one App² install and the next. */
    private class Prefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
        override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String, value: String?) = apply { values[key] = value }
            override fun putLong(key: String, value: Long) = apply { values[key] = value }
            override fun remove(key: String) = apply { values.remove(key) }
            override fun apply() {}
            override fun commit() = true
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun clear() = this
        }
        override fun getAll(): MutableMap<String, *> = values
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private val prefs = Prefs()
    private var clock = 1_000_000L
    private fun app(build: Long) = ChainedUpdate(prefs, build) { clock }

    @Test
    fun followsOnlyOnceAppTwoIsNewer() {
        app(46).save("lingo")
        assertNull("App² not replaced yet (installer cancelled)", app(46).take())
        assertEquals("lingo", app(47).take())
        assertNull("taken once", app(47).take())
    }

    @Test
    fun anotherAppsScreenLeavesItForItsOwn() {
        app(46).save("lingo")
        assertNull(app(47).take(only = "other"))
        assertEquals("lingo", app(47).take(only = "lingo"))
    }

    @Test
    fun expires() {
        app(46).save("lingo")
        clock += ChainedUpdate.MAX_AGE_MS + 1
        assertNull(app(47).take())
        clock -= ChainedUpdate.MAX_AGE_MS + 1
        assertNull("cleared when it expired", app(47).take())
    }
}
