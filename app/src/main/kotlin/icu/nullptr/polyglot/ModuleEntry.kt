package icu.nullptr.polyglot

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Bundle
import android.widget.Toast
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.core.FileManager
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.DegradeNotifier
import icu.nullptr.polyglot.util.DexKitRuntime
import icu.nullptr.polyglot.util.FileLogger
import icu.nullptr.polyglot.util.HookStatus
import icu.nullptr.polyglot.util.findAndHookAfter
import icu.nullptr.polyglot.util.findClass
import icu.nullptr.polyglot.util.findConstructorExact
import icu.nullptr.polyglot.util.findMethodExact
import icu.nullptr.polyglot.util.logE
import icu.nullptr.polyglot.util.logI
import icu.nullptr.polyglot.youtube.CaptionHook
import icu.nullptr.polyglot.youtube.PlayerControlsHook
import icu.nullptr.polyglot.youtube.PlayerModeHook
import icu.nullptr.polyglot.youtube.SettingsHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

lateinit var module: ModuleEntry

private const val TARGET_PACKAGE = "com.google.android.youtube"
private const val TAG = "ModuleEntry"

class ModuleEntry : XposedModule() {
    private lateinit var fileManager: FileManager
    lateinit var hostVersionName: String
    lateinit var hostClassLoader: ClassLoader
    lateinit var config: ConfigManager
    lateinit var res: Resources
    private val hookInstalled = AtomicBoolean(false)

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        if (param.processName != TARGET_PACKAGE) {
            if (apiVersion >= API_102) detach()
            return
        }
        module = this
        logI(TAG, "Loaded in framework $frameworkName API $apiVersion")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != TARGET_PACKAGE || !param.isFirstPackage) {
            if (apiVersion >= API_102) detach()
            return
        }
        hostClassLoader = param.classLoader
        findAndHookAfter(
            clazz = Application::class.java,
            methodName = "attach",
            Context::class.java,
        ) { chain, _ ->
            if (!hookInstalled.compareAndSet(false, true)) {
                return@findAndHookAfter
            }
            val application = chain.thisObject as Application
            val context = chain.getArg(0) as Context
            fileManager = FileManager(context)
            config = ConfigManager(context, fileManager.configDir)
            FileLogger.init(fileManager.logDir)
            TranslationCache.init(fileManager.cacheDir)
            DegradeNotifier.init(application)
            registerAppLifecycleObserver(application)
            val amClass = findClass("android.content.res.AssetManager", javaClass.classLoader!!)
            val am = amClass.findConstructorExact().newInstance() as AssetManager
            amClass.findMethodExact("addAssetPath", String::class.java)
                .invoke(am, moduleApplicationInfo.sourceDir)
            @Suppress("DEPRECATION")
            res = Resources(am, context.resources.displayMetrics, context.resources.configuration)
            val packageInfo = application.packageManager.getPackageInfo(param.packageName, 0)
            hostVersionName = packageInfo.versionName!!
            HookStatus.reset(hostVersionName)
            val tag = "${param.packageName}:${packageInfo.longVersionCode}"
            DexKitRuntime.use(application.packageCodePath) {
                logI(TAG, "DexKit bridge ready for $tag")
                val hooks = listOf(
                    SettingsHook,
                    CaptionHook,
                    PlayerControlsHook,
                    PlayerModeHook,
                )
                var successful = 0
                var total = 0
                var coreFailed = 0
                for (hook in hooks) {
                    total += hook.totalHooks
                    runCatching {
                        val installed = hook.install(it)
                        successful += installed
                        if (!hook.optional && installed < hook.totalHooks) {
                            coreFailed += hook.totalHooks - installed
                        }
                        HookStatus.record(
                            name = hook.name,
                            installed = installed,
                            total = hook.totalHooks,
                            optional = hook.optional,
                        )
                    }.onFailure { e ->
                        if (!hook.optional) {
                            coreFailed += hook.totalHooks
                        }
                        HookStatus.record(
                            name = hook.name,
                            installed = 0,
                            total = hook.totalHooks,
                            error = e.message ?: e.javaClass.simpleName,
                            optional = hook.optional,
                        )
                        logE(TAG, "Error while installing hook ${hook.name}: ${e.message}")
                    }
                }
                logI(TAG, "$successful/$total hooks installed successfully")
                if (coreFailed > 0) {
                    val text = res.getQuantityString(
                        R.plurals.hook_failed, coreFailed, coreFailed
                    )
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
            }
        }
        logI(TAG, "Application.attach hook installed")
    }

    private fun registerAppLifecycleObserver(application: Application) {
        val startedActivities = AtomicInteger(0)
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (startedActivities.incrementAndGet() == 1) {
                        TranslationScheduler.onAppBackgroundChanged(inBackground = false)
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    if (startedActivities.decrementAndGet().coerceAtLeast(0) == 0) {
                        startedActivities.set(0)
                        TranslationScheduler.onAppBackgroundChanged(inBackground = true)
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }
}
