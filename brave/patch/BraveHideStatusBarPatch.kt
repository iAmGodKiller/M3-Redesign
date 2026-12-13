package app.morphe.patches.brave.layout.hidestatusbar

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.returnEarly
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/brave/patches/hidestatusbar/BraveHideStatusBarHelper;"

private const val STRING_TYPE = "Ljava/lang/String;"

// Non-obfuscated AndroidManifest-declared entry classes across Chromium/Brave builds.
private val BRAVE_APPLICATION_CANDIDATES = listOf(
    "Lorg/chromium/chrome/browser/base/SplitChromeApplication;",
    "Lorg/chromium/chrome/browser/ChromeApplication;",
    "Lorg/chromium/chrome/browser/base/SplitCompatApplication;",
)

private val BRAVE_ACTIVITY_CANDIDATES = listOf(
    "Lorg/chromium/chrome/browser/ChromeTabbedActivity;",
    "Lorg/chromium/chrome/browser/app/BraveActivity;",
    "Lorg/chromium/chrome/browser/app/ChromeActivity;",
)

private val FEATURE_TOGGLE_VALUES = mapOf(
    "Enabled" to "true",
    "Disabled" to "false",
)

private val CUTOUT_MODE_VALUES = mapOf(
    "Draw into cutout (short edges)" to "short_edges",
    "Always draw into cutout (Android 11+)" to "always",
    "Keep system cutout behavior" to "default",
)

private val COMPATIBILITY_BRAVE_ANY = Compatibility(
    name = "Brave",
    packageName = "com.brave.browser",
    apkFileType = ApkFileType.APK,
    appIconColor = 0xFB542B,
    signatures = null,
    targets = listOf(
        AppTarget(
            version = null,
            minSdk = 28,
        ),
    ),
)

private object DefaultEnabledFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "defaultEnabled",
    returnType = "Z",
    parameters = listOf(),
)

private object CutoutModeFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "cutoutMode",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object ReclaimTopSpaceFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "reclaimTopSpace",
    returnType = "Z",
    parameters = listOf(),
)

private object HideInCustomTabsFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "hideInCustomTabs",
    returnType = "Z",
    parameters = listOf(),
)

private object HideInSettingsFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "hideInSettings",
    returnType = "Z",
    parameters = listOf(),
)

@Suppress("unused")
val braveHideStatusBarPatch = patch(
    name = "Hide status bar",
    description = "Hides the Android status bar in Brave Browser while keeping the navigation bar visible, reclaiming the top status-bar area and drawing cleanly around display cutouts. Swipe down from the top edge anytime to temporarily reveal the status bar.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_BRAVE_ANY)
    extendWith("extensions/bravehidestatusbar.mpe")

    val hideStatusBarEnabled by stringOption(
        key = "hideStatusBarEnabled",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Hide status bar",
        description = "Hides the Android status bar across Brave Browser. Set to Disabled to leave Brave unmodified.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val displayCutoutMode by stringOption(
        key = "displayCutoutMode",
        default = "short_edges",
        values = CUTOUT_MODE_VALUES,
        title = "Display cutout mode",
        description = "Controls how Brave extends into the camera cutout area when the status bar is hidden.",
    ) {
        it == null || CUTOUT_MODE_VALUES.containsValue(it)
    }

    val reclaimTopSpace by stringOption(
        key = "reclaimTopSpace",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Reclaim top status bar space",
        description = "Suppresses the system status-bar scrim and residual top padding so Brave's toolbar and web pages use the full screen height.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val hideInCustomTabs by stringOption(
        key = "hideInCustomTabs",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Hide in Custom Tabs",
        description = "Also hides the status bar when opening links inside Brave Custom Tabs.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val hideInSettings by stringOption(
        key = "hideInSettings",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Hide in Brave Settings",
        description = "Also hides the status bar inside Brave Settings screens to avoid layout jumps when switching back to tabs.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    finalize {
        val enabled = hideStatusBarEnabled != "false"
        val cutout = displayCutoutMode ?: "short_edges"
        val reclaim = reclaimTopSpace != "false"
        val customTabs = hideInCustomTabs != "false"
        val settings = hideInSettings != "false"

        DefaultEnabledFingerprint.clearMatch()
        DefaultEnabledFingerprint.method.returnEarly(enabled)

        CutoutModeFingerprint.clearMatch()
        CutoutModeFingerprint.method.returnEarly(cutout)

        ReclaimTopSpaceFingerprint.clearMatch()
        ReclaimTopSpaceFingerprint.method.returnEarly(reclaim)

        HideInCustomTabsFingerprint.clearMatch()
        HideInCustomTabsFingerprint.method.returnEarly(customTabs)

        HideInSettingsFingerprint.clearMatch()
        HideInSettingsFingerprint.method.returnEarly(settings)

        // When disabled via patch options, perform zero modifications to Brave classes.
        if (!enabled) {
            return@finalize
        }

        val appHooked = BRAVE_APPLICATION_CANDIDATES.any { appClass ->
            hookBeforeReturnVoidInHierarchy(
                startClassType = appClass,
                methodName = "onCreate",
                parameters = listOf(),
                instruction = "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->install(Landroid/content/Context;)V",
            )
        }

        val activityHooked = BRAVE_ACTIVITY_CANDIDATES.any { activityClass ->
            hookBeforeReturnVoidInHierarchy(
                startClassType = activityClass,
                methodName = "onCreate",
                parameters = listOf("Landroid/os/Bundle;"),
                instruction = "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onActivityReady(Landroid/app/Activity;)V",
            )
        }

        if (!appHooked && !activityHooked) {
            throw PatchException(
                "Hide status bar: could not find onCreate() in Brave Application or Activity classes",
            )
        }
    }
}

private fun hookBeforeReturnVoidInHierarchy(
    startClassType: String,
    methodName: String,
    parameters: List<String>,
    instruction: String,
): Boolean {
    var currentType: String? = startClassType
    val visited = HashSet<String>()
    while (currentType != null && visited.add(currentType)) {
        val fp = Fingerprint(
            definingClass = currentType,
            name = methodName,
            returnType = "V",
            parameters = parameters,
        )
        val match = fp.matchOrNull()
        if (match != null) {
            val method = match.method
            val impl = method.implementation
            val instructions = impl?.instructions?.toList()
            if (instructions != null) {
                // Instance method: p0 is registerCount - (1 + parameters.size).
                val p0Reg = impl.registerCount - (1 + parameters.size)
                val p0Untouched = p0Reg >= 0 && instructions.none { insn ->
                    insn.opcode.setsRegister() &&
                        (insn as? OneRegisterInstruction)?.registerA == p0Reg
                }
                if (p0Untouched) {
                    var inserted = false
                    for (i in instructions.indices.reversed()) {
                        if (instructions[i].opcode == Opcode.RETURN_VOID) {
                            method.replaceInstruction(i, instruction)
                            method.addInstruction(i + 1, "return-void")
                            inserted = true
                        }
                    }
                    if (inserted) return true
                } else {
                    method.addInstruction(0, instruction)
                    return true
                }
            }
        }
        val classDef = runCatching { classDefBy(currentType) }.getOrNull() ?: break
        currentType = classDef.superclass
    }
    return false
}
