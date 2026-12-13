package com.parallelc.micts.hooker

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.os.Binder
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.parallelc.micts.BuildConfig
import com.parallelc.micts.config.TriggerService
import com.parallelc.micts.config.XposedConfig.CONFIG_NAME
import com.parallelc.micts.config.XposedConfig.DEFAULT_CONFIG
import com.parallelc.micts.config.XposedConfig.KEY_GESTURE_TRIGGER
import com.parallelc.micts.config.XposedConfig.KEY_TRIGGER_SERVICE
import com.parallelc.micts.config.XposedConfig.KEY_VIBRATE
import com.parallelc.micts.module
import com.parallelc.micts.ui.activity.triggerCircleToSearch
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.util.concurrent.Executors

object NativeLauncherTriggerHooker {
    private const val ANDROID_17 = 37

    private val LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
    )

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= ANDROID_17

    /** Prevents a bridge-initiated request from being mistaken for a launcher request. */
    private val selfInvocation = ThreadLocal<Boolean>()

    private val triggerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "native-launcher-trigger").apply { isDaemon = true }
    }

    fun <T> asSelfInvocation(block: () -> T): T {
        val previous = selfInvocation.get()
        selfInvocation.set(true)
        return try {
            block()
        } finally {
            if (previous == null) selfInvocation.remove() else selfInvocation.set(previous)
        }
    }

    @SuppressLint("PrivateApi")
    fun hook(param: SystemServerStartingParam) {
        val stub = param.classLoader.loadClass(
            "com.android.server.contextualsearch.ContextualSearchManagerService\$ContextualSearchManagerStub"
        )
        val starts = findStartMethods(stub)
        if (starts.isEmpty()) {
            throw NoSuchMethodException(
                "${stub.name}.startContextualSearch/startContextualSearchForApp"
            )
        }
        starts.forEach { start ->
            module!!.hook(start).intercept(StartHooker(start.name))
        }
    }

    /** QPR1 added configs; HyperOS 4's native launcher uses the app-specific entry point. */
    private fun findStartMethods(stub: Class<*>): List<Method> = stub.declaredMethods.filter {
        if (it.returnType != Void.TYPE) return@filter false
        val parameters = it.parameterTypes
        when (it.name) {
            "startContextualSearch" -> when (parameters.size) {
                1 -> parameters[0] == Int::class.javaPrimitiveType
                2 -> parameters[0] == Int::class.javaPrimitiveType &&
                    parameters[1].name == "android.app.contextualsearch.ContextualSearchConfig"
                else -> false
            }
            "startContextualSearchForApp" -> parameters.size == 1 &&
                parameters[0].name == "android.app.contextualsearch.ContextualSearchConfig"
            else -> false
        }
    }

    @SuppressLint("PrivateApi")
    private fun systemContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    /**
     * Asks the package manager which packages the caller runs as, rather than
     * caching one launcher UID: that UID would only cover the user the system
     * server resolved it for, so a launcher in a secondary user would be missed.
     */
    private fun isLauncherCaller(uid: Int): Boolean {
        val context = systemContext() ?: return false
        // Answer as the system server, not with the launcher's binder identity.
        val token = Binder.clearCallingIdentity()
        val packages = try {
            context.packageManager.getPackagesForUid(uid)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return packages?.any { it in LAUNCHER_PACKAGES } == true
    }

    // This hook is installed only on Android 17; the system server owns VIBRATE.
    @SuppressLint("MissingPermission", "NewApi")
    private fun vibrate() {
        runCatching {
            val context = systemContext() ?: return
            val vibrator = context.getSystemService(Vibrator::class.java) ?: return
            if (!vibrator.hasVibrator()) return
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setFlags(128)
                .build()
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK), attributes)
        }.onFailure { e ->
            module!!.log(Log.ERROR, BuildConfig.APP_NAME, "native launcher trigger vibrate fail", e)
        }
    }

    /** What to do with a contextual-search request seen in the system server. */
    private enum class Action {
        /** Not ours — let the platform handle it unchanged. */
        PASS_THROUGH,

        /** The launcher's request: let it through, but with our bypass applied. */
        BRIDGE,

        /** Already handled (or deliberately dropped); stop the platform call. */
        CONSUME,
    }

    /** [vibrate]: play the haptic once the bridged request has gone through. */
    private class Decision(val action: Action, val vibrate: Boolean = false)

    private val PASS_THROUGH = Decision(Action.PASS_THROUGH)
    private val CONSUME = Decision(Action.CONSUME)

    class StartHooker(private val methodName: String) : Hooker {
        override fun intercept(chain: Chain): Any? {
            val decision = runCatching { decide(chain) }.getOrElse { error ->
                module!!.log(
                    Log.ERROR, BuildConfig.APP_NAME,
                    "native launcher trigger gate failed; passing the request through",
                    error
                )
                PASS_THROUGH
            }
            return when (decision.action) {
                Action.PASS_THROUGH -> chain.proceed()
                // A failed start throws; only a request that went through earns
                // the haptic.
                Action.BRIDGE -> CSMSHooker.withPermissionBypass { chain.proceed() }
                    .also { if (decision.vibrate) vibrate() }
                Action.CONSUME -> null
            }
        }

        private fun decide(chain: Chain): Decision {
            if (selfInvocation.get() == true) return PASS_THROUGH
            if (!isLauncherCaller(Binder.getCallingUid())) return PASS_THROUGH

            module!!.log(
                Log.INFO,
                BuildConfig.APP_NAME,
                "native launcher trigger intercepted via $methodName"
            )

            val prefs = module!!.getRemotePreferences(CONFIG_NAME)
            if (!prefs.getBoolean(
                    KEY_GESTURE_TRIGGER,
                    DEFAULT_CONFIG[KEY_GESTURE_TRIGGER] as Boolean
                )
            ) {
                module!!.log(
                    Log.INFO,
                    BuildConfig.APP_NAME,
                    "native launcher trigger is disabled; ignoring"
                )
                return CONSUME
            }
            val vibrate = prefs.getBoolean(KEY_VIBRATE, DEFAULT_CONFIG[KEY_VIBRATE] as Boolean)
            val selected = if (BuildConfig.APP_NAME == "VISTrigger") {
                TriggerService.VIS.ordinal
            } else {
                prefs.getInt(
                    KEY_TRIGGER_SERVICE,
                    DEFAULT_CONFIG[KEY_TRIGGER_SERVICE] as Int
                )
            }
            if (selected == TriggerService.CSService.ordinal) {
                return Decision(Action.BRIDGE, vibrate)
            }

            val entryPoint = chain.args.firstOrNull { it is Int } as? Int ?: 1
            triggerExecutor.execute {
                // triggerCircleToSearch plays the haptic itself, and only if the
                // trigger succeeded.
                asSelfInvocation {
                    triggerCircleToSearch(
                        entryPoint, if (vibrate) systemContext() else null, vibrate
                    )
                }
            }
            return CONSUME
        }
    }
}
