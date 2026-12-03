package com.clipbridge.x8.clipboard

import android.content.ClipData
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * 基于 Shizuku（UID 2000 ADB Shell 权限）的零闪烁后台剪切板读取桥接：
 * 直接通过 IClipboard Binder 读取系统剪切板，无需前台焦点、无需拉起任何透明 Activity。
 */
object ShizukuClipboardBridge {
    @Volatile
    private var hiddenApiExempted = false

    @Volatile
    private var cachedProxy: Any? = null

    @Volatile
    private var cachedGetMethod: Method? = null

    fun ensureHiddenApiExempted() {
        if (hiddenApiExempted) return
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
            hiddenApiExempted = true
        } catch (_: Throwable) {
        }
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun isAuthorized(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun invalidateCache() {
        cachedProxy = null
        cachedGetMethod = null
    }

    fun readPrimaryClip(): ClipData? {
        if (!isAuthorized()) return null
        ensureHiddenApiExempted()

        return try {
            val (proxy, method) = getOrCreateClipboardMethod() ?: return null
            val callingPkg = try {
                if (Shizuku.getUid() == 0) "android" else "com.android.shell"
            } catch (_: Throwable) {
                "com.android.shell"
            }

            val args = buildArgsForMethod(method, callingPkg)
            method.invoke(proxy, *args) as? ClipData
        } catch (e: Throwable) {
            if (e.cause is RemoteException || e is RemoteException) {
                invalidateCache()
            }
            null
        }
    }

    private fun getOrCreateClipboardMethod(): Pair<Any, Method>? {
        val existingProxy = cachedProxy
        val existingMethod = cachedGetMethod
        if (existingProxy != null && existingMethod != null) {
            return existingProxy to existingMethod
        }

        val rawBinder = SystemServiceHelper.getSystemService("clipboard") ?: return null
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val proxy = asInterface.invoke(null, wrappedBinder) ?: return null

        val methods = proxy.javaClass.methods.filter { it.name == "getPrimaryClip" }
        val method = methods.maxByOrNull { it.parameterCount } ?: return null
        method.isAccessible = true

        cachedProxy = proxy
        cachedGetMethod = method
        return proxy to method
    }

    private fun buildArgsForMethod(method: Method, callingPkg: String): Array<Any?> {
        var stringIndex = 0
        return method.parameterTypes.map { paramType ->
            when (paramType) {
                String::class.java -> {
                    val value = if (stringIndex == 0) callingPkg else null
                    stringIndex++
                    value
                }
                Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
                Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
                Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
                else -> null
            }
        }.toTypedArray()
    }
}
