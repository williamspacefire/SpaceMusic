package com.spacemusic

import android.content.SharedPreferences
import java.lang.reflect.Proxy

/** Preferences held in memory: enough of them for code that reads and writes plain values. */
fun fakePreferences(): SharedPreferences {
    val values = HashMap<String, Any?>()
    val editor = java.util.concurrent.atomic.AtomicReference<Any>()
    editor.set(
        Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "apply" -> null
                "commit" -> true
                "clear" -> proxy.also { values.clear() }
                "remove" -> proxy.also { values.remove(args[0]) }
                else -> proxy.also { values[args[0] as String] = args[1] }
            }
        },
    )
    return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
        when (method.name) {
            "edit" -> editor.get()
            "contains" -> args[0] in values
            "getAll" -> values
            else -> if (args[0] in values) values[args[0]] else args[1]
        }
    } as SharedPreferences
}
