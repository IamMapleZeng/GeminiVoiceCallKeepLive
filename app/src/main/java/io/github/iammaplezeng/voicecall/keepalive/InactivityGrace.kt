package io.github.iammaplezeng.voicecall.keepalive

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Compatibility adapter for the on-device Google App build verified with apkanalyzer.
 * The application retains ownership of audio, networking, and the timer's coroutine.
 */
internal class InactivityGrace(
    private val module: LiveModule,
    private val app: Application,
    private val processName: String,
    private val prefs: SharedPreferences?,
    private val event: (String) -> Unit,
) {
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    @Volatile private var screenOff: ScreenOff? = null
    @Volatile private var lastScreenOnAt = -1L
    @Volatile private var foreground: ForegroundLive? = null

    fun screenOn() {
        lastScreenOnAt = SystemClock.elapsedRealtime()
        screenOff = null
    }

    @Synchronized
    fun startLive(service: Service) {
        if (foreground?.service?.get() !== service) {
            foreground = ForegroundLive(WeakReference(service), SystemClock.elapsedRealtime())
        }
    }

    @Synchronized
    fun stopLive(service: Service) {
        if (foreground?.service?.get() === service) foreground = null
    }

    @Suppress("DEPRECATION")
    fun install(): Boolean {
        if (processName != ModuleSettings.GOOGLE_SEARCH || app.packageName != ModuleSettings.GOOGLE) return false
        val version = app.packageManager.getPackageInfo(app.packageName, 0)
        val build = ModuleSettings.googleBuild(version.longVersionCode, version.versionName)
        if (!ModuleSettings.isVerifiedDevice() || build == null || prefs == null || power == null
        ) {
            module.framework("grace_unavailable process=$processName sdk=${Build.VERSION.SDK_INT} version_code=${version.longVersionCode}")
            return false
        }

        val loader = app.classLoader
        val timer = Class.forName(build.timer, false, loader)
        val continuation = Class.forName(build.continuation, false, loader)
        val helper = Class.forName(build.delay, false, loader)
        val unitType = Class.forName(build.unit, false, loader)
        val suspendedType = Class.forName(build.suspended, false, loader)
        val label = timer.getDeclaredField("a").apply { isAccessible = true }
        val tick = timer.getDeclaredMethod("invokeSuspend", Any::class.java)
        val delay = helper.getDeclaredMethod("c", Long::class.javaPrimitiveType!!, continuation)
            .apply { isAccessible = true }
        val unit = unitType.getDeclaredField("a").apply { isAccessible = true }.get(null)
        val suspended = suspendedType.getDeclaredField("a").apply { isAccessible = true }.get(null)
        check(continuation.isAssignableFrom(timer) && label.type == Int::class.javaPrimitiveType &&
            tick.returnType == Any::class.java && delay.returnType == Any::class.java &&
            Modifier.isStatic(delay.modifiers) && unitType.isInstance(unit) &&
            (suspended as? Enum<*>)?.name == "COROUTINE_SUSPENDED")
        registerPowerReasonReceiver()

        module.hook(tick).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
            val instance = chain.thisObject
            val deferred = deferContinuation(
                instance = instance,
                result = chain.getArg(0),
                labelField = label,
                delay = delay,
                unit = unit,
                suspended = suspended,
                eventName = "inactivity_timer_deferred",
                requirePrivacySwitch = false,
            )
            if (deferred) suspended else chain.proceed()
        }
        module.guard("privacy_timer_hook") {
            installPrivacyTimerHook(loader, build, continuation, delay, unit, suspended)
        }
        module.guard("floaty_task_hook") { installFloatyTaskObserver(loader, build) }
        module.framework("grace_ready process=$processName version_code=${version.longVersionCode} hook=${build.timer}.invokeSuspend")
        return true
    }

    private fun deferContinuation(
        instance: Any?,
        result: Any?,
        labelField: java.lang.reflect.Field,
        delay: java.lang.reflect.Method,
        unit: Any?,
        suspended: Any?,
        eventName: String,
        requirePrivacySwitch: Boolean,
    ): Boolean {
        try {
            if (instance != null && result === unit && labelField.getInt(instance) == 1) {
                if (requirePrivacySwitch && !prefs.enabled(ModuleSettings.PRIVACY_GRACE)) return false
                val window = eligibleWindow() ?: return false
                val minutes = ModuleSettings.graceMinutes(prefs!!, window.durationKey)
                val wait = nextDelayMs(window, minutes)
                if (wait > 0L) {
                    // Same cancellable delay used by the original timer. Label 1 resumes after delay.
                    val deferred = delay.invoke(null, wait, instance) === suspended
                    if (deferred) module.guard("grace_log") {
                        val label = if (minutes == ModuleSettings.UNLIMITED_GRACE_MINUTES) "unlimited" else minutes.toString()
                        event("$eventName reason=${window.reason} delay_ms=$wait window_minutes=$label")
                    }
                    return deferred
                }
            }
        } catch (failure: InvocationTargetException) {
            val cause = failure.targetException
            if (cause is CancellationException) throw cause
            module.framework("grace_error process=$processName error=${cause.javaClass.simpleName}")
        } catch (failure: Exception) {
            module.framework("grace_error process=$processName error=${failure.javaClass.simpleName}")
        } catch (failure: LinkageError) {
            module.framework("grace_error process=$processName error=${failure.javaClass.simpleName}")
        }
        return false
    }

    private fun nextDelayMs(window: GraceWindow, minutes: Int): Long {
        if (minutes == ModuleSettings.UNLIMITED_GRACE_MINUTES) return CHECK_INTERVAL_MS
        val remaining = minutes * 60_000L - (SystemClock.elapsedRealtime() - window.startedAt)
        return if (remaining > 0L) minOf(remaining, CHECK_INTERVAL_MS) else 0L
    }

    private fun installPrivacyTimerHook(
        loader: ClassLoader,
        build: ModuleSettings.GoogleBuild,
        continuation: Class<*>,
        delay: java.lang.reflect.Method,
        unit: Any?,
        suspended: Any?,
    ) {
        val privacyClassName = build.privacyTimer ?: return
        val privacyType = Class.forName(privacyClassName, false, loader)
        val privacyLabel = privacyType.getDeclaredField(build.privacyLabel).apply { isAccessible = true }
        val privacyTick = privacyType.getDeclaredMethod("invokeSuspend", Any::class.java)
        check(continuation.isAssignableFrom(privacyType) &&
            privacyLabel.type == Int::class.javaPrimitiveType &&
            privacyTick.returnType == Any::class.java)

        module.hook(privacyTick).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
            val deferred = deferContinuation(
                instance = chain.thisObject,
                result = chain.getArg(0),
                labelField = privacyLabel,
                delay = delay,
                unit = unit,
                suspended = suspended,
                eventName = "privacy_timer_deferred",
                requirePrivacySwitch = true,
            )
            if (deferred) suspended else chain.proceed()
        }
        module.framework("privacy_timer_hook_ready process=$processName hook=$privacyClassName.invokeSuspend")
    }

    private fun installFloatyTaskObserver(loader: ClassLoader, build: ModuleSettings.GoogleBuild) {
        if (build.taskHandler != null) {
            installTaskHandler(loader, build.taskHandler)
            return
        }
        val type = Class.forName(ModuleSettings.LIVE_SERVICE, false, loader)
        val callback = type.getDeclaredMethod("onTaskRemoved", Intent::class.java)
        val peer = type.getDeclaredMethod("b").apply { isAccessible = true }
        val floatyFlag = peer.returnType.getDeclaredField("k").apply { isAccessible = true }
        check(Service::class.java.isAssignableFrom(type) && callback.returnType == Void.TYPE &&
            peer.returnType.name == "bmcx" && floatyFlag.type == AtomicBoolean::class.java)

        module.hook(callback).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
            var changedFlag: AtomicBoolean? = null
            module.guard("floaty_task_removal") {
                val service = chain.thisObject as? Service ?: return@guard
                val root = (chain.getArg(0) as? Intent)?.component ?: return@guard
                if (root.packageName != ModuleSettings.GOOGLE || root.className != ModuleSettings.FLOATY_ACTIVITY) return@guard
                val screenOffNow = power?.isInteractive == false
                event("floaty_task_removed screen_off=$screenOffNow")
                if (!screenOffNow || !prefs.enabled(ModuleSettings.FLOATY_LOCK) ||
                    foreground?.service?.get() !== service || !hasMicrophoneForegroundService(service)
                ) return@guard

                // This build already has a Floaty-only branch in LiveService.onTaskRemoved.
                // Select it for this callback, then restore the app's flag.
                val flag = floatyFlag.get(peer.invoke(service)) as AtomicBoolean
                if (flag.compareAndSet(false, true)) changedFlag = flag
            }
            try {
                chain.proceed()
            } finally {
                changedFlag?.set(false)
                if (changedFlag != null) module.guard("floaty_task_log") { event("floaty_task_preserved") }
            }
        }
        module.framework("floaty_task_hook_ready process=$processName")
    }

    private fun installTaskHandler(loader: ClassLoader, className: String) {
        // Verified in Google 17.78.14, 17.80.14, 17.82.15, and 17.84.16. The boolean selects its native floaty/lock branch.
        val type = Class.forName(className, false, loader)
        val method = type.getDeclaredMethod("a", Intent::class.java, Boolean::class.javaPrimitiveType!!)
        check(method.returnType == Boolean::class.javaPrimitiveType)
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
            var preserve = false
            module.guard("floaty_task_handler") {
                val root = (chain.getArg(0) as? Intent)?.component
                val service = foreground?.service?.get()
                preserve = root?.packageName == ModuleSettings.GOOGLE &&
                    root.className == ModuleSettings.FLOATY_ACTIVITY && power?.isInteractive == false &&
                    prefs.enabled(ModuleSettings.FLOATY_LOCK) && service != null &&
                    hasMicrophoneForegroundService(service)
            }
            if (preserve) {
                val arguments = arrayOf<Any?>(chain.getArg(0), true)
                val result = chain.proceed(arguments)
                module.guard("floaty_task_log") { event("floaty_task_preserved") }
                result
            } else chain.proceed()
        }
        module.framework("floaty_task_hook_ready process=$processName")
    }

    private fun registerPowerReasonReceiver() {
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != PowerReasonBridge.ACTION) return
                module.guard("power_reason_received") {
                    val kind = intent.getStringExtra(PowerReasonBridge.EXTRA_KIND).orEmpty()
                    val at = intent.getLongExtra(PowerReasonBridge.EXTRA_TIME, -1)
                    if (kind != PowerReasonBridge.MANUAL && kind != PowerReasonBridge.AUTOMATIC) return@guard
                    if (at <= lastScreenOnAt || SystemClock.elapsedRealtime() - at !in 0..5_000 ||
                        power?.isInteractive != false
                    ) return@guard
                    if (screenOff == null) screenOff = ScreenOff(at, kind)
                    event("live_sleep_reason kind=$kind")
                }
            }
        }, IntentFilter(PowerReasonBridge.ACTION), PowerReasonBridge.PERMISSION, null, Context.RECEIVER_EXPORTED)
    }

    private fun eligibleWindow(): GraceWindow? {
        val live = foreground ?: return null
        val service = live.service.get() ?: return null
        val window = when (power?.isInteractive) {
            true -> {
                if (!prefs.enabled(ModuleSettings.AWAKE) || keyguard?.isDeviceLocked != false) return null
                GraceWindow("screen_on", maxOf(live.startedAt, lastScreenOnAt), ModuleSettings.AWAKE_GRACE_MINUTES)
            }
            false -> {
                val off = screenOff ?: return null
                val key = if (off.kind == PowerReasonBridge.MANUAL) ModuleSettings.MANUAL else ModuleSettings.AUTOMATIC
                if (off.at < live.startedAt || !prefs.enabled(key)) return null
                GraceWindow(off.kind, off.at, ModuleSettings.GRACE_MINUTES)
            }
            null -> return null
        }
        if (!hasMicrophoneForegroundService(service)) return null
        return window
    }

    private fun hasMicrophoneForegroundService(service: Service): Boolean =
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0

    private data class GraceWindow(val reason: String, val startedAt: Long, val durationKey: String)

    private data class ScreenOff(val at: Long, val kind: String)

    private data class ForegroundLive(val service: WeakReference<Service>, val startedAt: Long)

    companion object {
        private const val CHECK_INTERVAL_MS = 30_000L
    }
}
