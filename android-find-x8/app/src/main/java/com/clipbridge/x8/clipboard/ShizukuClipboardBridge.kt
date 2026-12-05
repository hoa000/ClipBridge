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

    @Volatile
    private var cachedSetMethod: Method? = null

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
        cachedSetMethod = null
    }

    fun writePrimaryClip(clip: ClipData): Boolean {
        if (!isAuthorized()) return false
        ensureHiddenApiExempted()

        return try {
            val (proxy, method) = getOrCreateSetClipboardMethod() ?: return false
            val callingPkg = try {
                if (Shizuku.getUid() == 0) "android" else "com.android.shell"
            } catch (_: Throwable) {
                "com.android.shell"
            }

            val args = buildArgsForMethod(method, callingPkg, clip)
            method.invoke(proxy, *args)
            true
        } catch (e: Throwable) {
            if (e.cause is RemoteException || e is RemoteException) {
                invalidateCache()
            }
            false
        }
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

    private fun getOrCreateProxy(): Any? {
        val existingProxy = cachedProxy
        if (existingProxy != null) return existingProxy

        val rawBinder = SystemServiceHelper.getSystemService("clipboard") ?: return null
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val proxy = asInterface.invoke(null, wrappedBinder) ?: return null
        cachedProxy = proxy
        return proxy
    }

    private fun getOrCreateClipboardMethod(): Pair<Any, Method>? {
        val proxy = getOrCreateProxy() ?: return null
        val existingMethod = cachedGetMethod
        if (existingMethod != null) {
            return proxy to existingMethod
        }

        val methods = proxy.javaClass.methods.filter { it.name == "getPrimaryClip" }
        val method = methods.maxByOrNull { it.parameterCount } ?: return null
        method.isAccessible = true
        cachedGetMethod = method
        return proxy to method
    }

    private fun getOrCreateSetClipboardMethod(): Pair<Any, Method>? {
        val proxy = getOrCreateProxy() ?: return null
        val existingMethod = cachedSetMethod
        if (existingMethod != null) {
            return proxy to existingMethod
        }

        val methods = proxy.javaClass.methods.filter {
            it.name == "setPrimaryClip" && it.parameterTypes.firstOrNull() == ClipData::class.java
        }
        val method = methods.maxByOrNull { it.parameterCount } ?: return null
        method.isAccessible = true
        cachedSetMethod = method
        return proxy to method
    }

    private fun buildArgsForMethod(method: Method, callingPkg: String, clip: ClipData? = null): Array<Any?> {
        var stringIndex = 0
        return method.parameterTypes.map { paramType ->
            when (paramType) {
                ClipData::class.java -> clip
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
