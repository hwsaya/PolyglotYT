package icu.nullptr.polyglot.youtube

import android.view.View
import icu.nullptr.polyglot.captions.PlayerModeGuard
import icu.nullptr.polyglot.util.hook
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logI
import icu.nullptr.polyglot.util.logW
import icu.nullptr.polyglot.util.toMethod
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Method
import java.lang.reflect.Modifier

object PlayerModeHook : BaseHook {
    override val name = "PlayerModeHook"
    override val totalHooks = 1
    override val optional = true

    private val OBSERVER_CLASS_KEYWORDS = arrayOf(
        "YouTubePlayerOverlaysLayout",
        "PlayerOverlaysLayout",
        "NextGenWatchLayout",
        "NextGenWatchContainerLayout",
        "WatchWhileLayout",
    )
    private val EXTENSION_PACKAGE_PREFIXES = arrayOf(
        "app.revanced.",
        "app.morphe.",
        "app.rvx.",
    )

    override fun install(dexkit: DexKitBridge): Int {
        val candidateEnums = dexkit.findPlayerTypeClassNames()
        if (candidateEnums.isEmpty()) {
            PlayerModeGuard.markPlayerTypeHookInstalled(false)
            logW(name, "PlayerType enum class not found; watch-page guard falls back to view/PiP heuristics")
            return 0
        }
        logD(name, "Candidate PlayerType enum classes: ${candidateEnums.joinToString()}")
        val extensionHooks = dexkit.findExtensionPlayerTypeHooks(candidateEnums)
            .map { it.toMethod() }
            .distinctBy { it.stableId() }
        if (extensionHooks.isNotEmpty()) {
            for (method in extensionHooks) {
                hook(method) { chain ->
                    val modeName = extractModeName(chain.getArg(0))
                    if (modeName != null) {
                        PlayerModeGuard.onPlayerTypeObserved(modeName, method.shortName())
                    }
                    chain.proceed()
                }
                logD(name, "Hooked extension PlayerType observer: ${method.shortName()}")
            }
            PlayerModeGuard.markPlayerTypeHookInstalled(true)
            logI(name, "Installed PlayerModeHook on ${extensionHooks.size} extension method(s)")
            return 1
        }
        val nativeHooks = LinkedHashMap<String, Method>()
        val nativeEnums = candidateEnums.filterNot { isExtensionPackage(it) }
        for (playerTypeClassName in nativeEnums) {
            val observerMethods = dexkit.findPlayerTypeObserverMethods(playerTypeClassName)
            if (observerMethods.isEmpty()) {
                logD(name, "No observer method matched for $playerTypeClassName")
                continue
            }
            logD(name, "Resolved native PlayerType enum class: $playerTypeClassName")
            for (methodData in observerMethods) {
                val method = methodData.toMethod()
                nativeHooks.putIfAbsent(method.stableId(), method)
            }
        }
        if (nativeHooks.isEmpty()) {
            PlayerModeGuard.markPlayerTypeHookInstalled(false)
            logW(
                name,
                "PlayerType observer not matched for ${candidateEnums.joinToString()}; " +
                    "watch-page guard falls back to view/PiP heuristics",
            )
            return 0
        }
        for (method in nativeHooks.values) {
            hook(method) { chain ->
                val modeName = extractModeName(chain.getArg(0))
                if (modeName != null && shouldAcceptNativeEvent(chain.thisObject, modeName)) {
                    PlayerModeGuard.onPlayerTypeObserved(modeName, method.shortName())
                }
                chain.proceed()
            }
            logD(name, "Hooked native PlayerType observer: ${method.shortName()}")
        }
        PlayerModeGuard.markPlayerTypeHookInstalled(true)
        logI(name, "Installed PlayerModeHook on ${nativeHooks.size} native method(s)")
        return 1
    }

    private fun shouldAcceptNativeEvent(receiver: Any?, modeName: String): Boolean {
        if (!modeName.equals("NONE", ignoreCase = true)) {
            return true
        }
        val view = receiver as? View ?: return true
        var current: View? = view
        var depth = 0
        while (current != null && depth < 12) {
            val id = current.id
            if (id != View.NO_ID && id != 0) {
                val name = runCatching { current.resources.getResourceEntryName(id) }.getOrDefault("")
                if (name.contains("inline_player", ignoreCase = true)) {
                    return false
                }
            }
            current = current.parent as? View
            depth++
        }
        return true
    }

    private fun DexKitBridge.findPlayerTypeClassNames(): List<String> {
        val primary = findMethod {
            matcher {
                usingEqStrings(
                    "WATCH_WHILE_MINIMIZED",
                    "WATCH_WHILE_MAXIMIZED",
                    "WATCH_WHILE_FULLSCREEN",
                    "INLINE_MINIMAL",
                )
            }
        }
        val fallback = findMethod {
            matcher {
                usingEqStrings(
                    "WATCH_WHILE_MINIMIZED",
                    "WATCH_WHILE_MAXIMIZED",
                    "WATCH_WHILE_FULLSCREEN",
                )
            }
        }
        val combined = LinkedHashSet<String>()
        combined.addAll(resolveEnumClassNames(primary))
        combined.addAll(resolveEnumClassNames(fallback))
        return combined.sortedBy { className ->
            if (isExtensionPackage(className)) 1 else 0
        }
    }

    private fun resolveEnumClassNames(methods: List<MethodData>): List<String> {
        val enumClasses = methods
            .mapNotNull { it.declaredClass }
            .filter { it.superClass?.name == "java.lang.Enum" }
            .map { it.name }
            .distinct()
        if (enumClasses.isNotEmpty()) {
            return enumClasses
        }
        return methods
            .mapNotNull { it.declaredClass?.name }
            .distinct()
    }

    private fun isExtensionPackage(className: String): Boolean =
        EXTENSION_PACKAGE_PREFIXES.any { prefix -> className.startsWith(prefix) }

    private fun DexKitBridge.findExtensionPlayerTypeHooks(candidateEnums: List<String>): List<MethodData> {
        val extensionEnums = candidateEnums.filter { isExtensionPackage(it) }
        if (extensionEnums.isEmpty()) return emptyList()
        val results = ArrayList<MethodData>()
        for (extClass in extensionEnums) {
            val stringSetters = findMethod {
                matcher {
                    declaredClass(extClass)
                    returnType("void")
                    paramTypes("java.lang.String")
                }
            }.filter { method ->
                method.isMethod &&
                    Modifier.isStatic(method.modifiers) &&
                    method.name.equals("setFromString", ignoreCase = true)
            }
            if (stringSetters.isNotEmpty()) {
                results.addAll(stringSetters)
                continue
            }
            val enumSetters = findMethod {
                matcher {
                    declaredClass(extClass)
                    returnType("void")
                    paramTypes(extClass)
                }
            }.filter { method ->
                method.isMethod &&
                    Modifier.isStatic(method.modifiers) &&
                    method.name.startsWith("set", ignoreCase = true)
            }
            results.addAll(enumSetters)
        }
        return results
    }

    private fun DexKitBridge.findPlayerTypeObserverMethods(playerTypeClassName: String): List<MethodData> {
        val allCandidates = findMethod {
            matcher {
                returnType("void")
                paramTypes(playerTypeClassName)
            }
        }.filter { method ->
            method.isMethod &&
                !method.isConstructor &&
                !Modifier.isAbstract(method.modifiers) &&
                !Modifier.isStatic(method.modifiers) &&
                method.declaredClassName != playerTypeClassName
        }
        val matched = allCandidates.filter { method ->
            val className = method.declaredClassName
            OBSERVER_CLASS_KEYWORDS.any { keyword -> className.contains(keyword) }
        }
        if (matched.isEmpty() && allCandidates.isNotEmpty()) {
            val sample = allCandidates.take(8).joinToString { "${it.declaredClassName}#${it.name}" }
            logD(name, "Unmatched void($playerTypeClassName) candidates (${allCandidates.size}): $sample")
        }
        return matched
    }

    private fun extractModeName(value: Any?): String? =
        when (value) {
            is Enum<*> -> value.name
            is String -> value.takeIf { it.isNotBlank() }
            null -> null
            else -> value.toString().takeIf { it.isNotBlank() }
        }

    private fun Method.shortName(): String =
        "${declaringClass.name}#$name(${parameterTypes.joinToString { it.simpleName }})"

    private fun Method.stableId(): String =
        "${declaringClass.name}#$name#${parameterTypes.joinToString { it.name }}"
}
