package com.lumi.camera

import android.content.SharedPreferences
import java.lang.reflect.Proxy

/** Models Android's memory-before-disk commit, including a failed disk write. */
internal class TestPreferences {
    private val memory = mutableMapOf<String, Any>()
    private var disk = emptyMap<String, Any>()
    var failNextCommit = false

    fun restart() { memory.clear(); memory.putAll(disk) }

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any>()
        var clear = false
        val type = SharedPreferences.Editor::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "putString", "putBoolean" -> { changes[args[0] as String] = args[1]; self }
                "clear" -> { clear = true; self }
                "apply", "commit" -> {
                    if (clear) memory.clear()
                    memory.putAll(changes)
                    val ok = !failNextCommit
                    failNextCommit = false
                    if (ok) disk = memory.toMap()
                    ok
                }
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
    }

    private val type = SharedPreferences::class.java
    val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
        when (method.name) {
            "getAll" -> memory.toMap()
            "contains" -> args[0] in memory
            "getString", "getBoolean" -> memory[args[0]] ?: args[1]
            "edit" -> editor()
            else -> error(method.name)
        }
    } as SharedPreferences
}
