package com.wynh.appapp.updates

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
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
    fun dueOnlyOnceAppTwoIsNewerAndListedUntilDone() {
        app(46).save(listOf("lingo", "hours"))
        assertEquals("App² not replaced yet (installer cancelled)", emptySet<String>(), app(46).due())
        assertEquals(setOf("lingo", "hours"), app(47).due())
        assertEquals("reading it takes nothing", setOf("lingo", "hours"), app(47).due())
        app(47).done("lingo")
        assertEquals(setOf("hours"), app(47).due())
        app(47).done("hours")
        assertEquals(emptySet<String>(), app(47).due())
    }

    @Test
    fun oneAppsScreenSeesAndFinishesOnlyItsOwn() {
        app(46).save(listOf("lingo", "hours"))
        assertEquals(emptySet<String>(), app(47).due(only = "other"))
        assertEquals(setOf("lingo"), app(47).due(only = "lingo"))
        app(47).done("other")
        app(47).done("lingo")
        assertEquals(setOf("hours"), app(47).due())
    }

    @Test
    fun theLastChoiceReplacesAnEarlierOne() {
        app(46).save(listOf("lingo", "hours"))
        app(46).save(listOf("hours"))
        assertEquals(setOf("hours"), app(47).due())
        app(46).save(emptyList())
        assertEquals(emptySet<String>(), app(47).due())
    }

    @Test
    fun readsTheSingleAppThatAnOlderVersionSaved() {
        prefs.values["app"] = "lingo"
        prefs.values["from_build"] = 46L
        prefs.values["saved_at"] = clock
        assertEquals(setOf("lingo"), app(47).due())
        app(47).done("lingo")
        assertEquals(emptySet<String>(), app(47).due())
    }

    @Test
    fun expires() {
        app(46).save(listOf("lingo"))
        clock += ChainedUpdate.MAX_AGE_MS + 1
        assertEquals(emptySet<String>(), app(47).due())
        clock -= ChainedUpdate.MAX_AGE_MS + 1
        assertEquals("cleared when it expired", emptySet<String>(), app(47).due())
    }
}
