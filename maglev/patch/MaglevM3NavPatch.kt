package app.morphe.patches.maglev.layout.m3nav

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
    "Lapp/morphe/extension/maglev/patches/m3nav/MaglevM3NavHelper;"

private const val STRING_TYPE = "Ljava/lang/String;"

private val MAGLEV_APPLICATION_CANDIDATES = listOf(
    "Lcom/maglev/MainApplication;",
)

private val MAGLEV_ACTIVITY_CANDIDATES = listOf(
    "Lcom/maglev/MainActivity;",
)

private val FEATURE_TOGGLE_VALUES = mapOf(
    "Enabled" to "true",
    "Disabled" to "false",
)

private val PILL_STYLE_VALUES = mapOf(
    "Material You Tonal (Recommended)" to "tonal",
    "Vibrant Accent" to "vibrant",
    "Translucent Glass" to "glass",
)

private val DYNAMIC_COLOR_VALUES = mapOf(
    "Wallpaper colors (Android 12+)" to "true",
    "Theme adaptive palette" to "false",
)

private val BOTTOM_MARGIN_VALUES = mapOf(
    "8 dp" to "8",
    "12 dp (Recommended)" to "12",
    "16 dp" to "16",
    "20 dp" to "20",
)

private val HORIZONTAL_MARGIN_VALUES = mapOf(
    "12 dp" to "12",
    "16 dp (Recommended)" to "16",
    "24 dp" to "24",
    "28 dp" to "28",
)

private val ANIMATION_MODE_VALUES = mapOf(
    "Expressive spring (Recommended)" to "spring",
    "Smooth ease" to "smooth",
    "None" to "none",
)

private val COMPATIBILITY_MAGLEV_ANY = Compatibility(
    name = "Maglev",
    packageName = "com.maglev",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x0B2A30,
    signatures = null,
    targets = listOf(
        AppTarget(
            version = null,
            minSdk = 24,
        ),
    ),
)

private object DefaultEnabledFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "defaultEnabled",
    returnType = "Z",
    parameters = listOf(),
)

private object PillStyleFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "pillStyle",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object UseDynamicColorFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "useDynamicColor",
    returnType = "Z",
    parameters = listOf(),
)

private object BottomMarginDpFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "bottomMarginDpValue",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object HorizontalMarginDpFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "horizontalMarginDpValue",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object AnimationModeFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "animationMode",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object HideOnKeyboardFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "hideOnKeyboard",
    returnType = "Z",
    parameters = listOf(),
)

private object PressSquashFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "pressSquash",
    returnType = "Z",
    parameters = listOf(),
)

@Suppress("unused")
val maglevM3NavPatch = patch(
    name = "M3 Expressive floating navigation bar",
    description = "Detaches Maglev's bottom navigation bar into a floating Material You / Material 3 Expressive capsule with dynamic wallpaper colors (Android 12+), staggered elastic sliding active pill animation, tactile press squash, subtle tonal outline and shadow, and automatic hide while the keyboard is open. Works across versions and ABIs without touching Hermes bytecode.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MAGLEV_ANY)
    extendWith("extensions/maglevm3e.mpe")

    val enabledOption by stringOption(
        key = "maglevM3NavEnabled",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Enable floating M3E navigation bar",
        description = "Detaches Maglev's bottom tab bar into a floating Material 3 Expressive capsule.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val pillStyleOption by stringOption(
        key = "maglevM3NavStyle",
        default = "tonal",
        values = PILL_STYLE_VALUES,
        title = "Capsule style",
        description = "Choose between Material You Tonal, bold Vibrant Accent, or Translucent Glass.",
    ) {
        it == null || PILL_STYLE_VALUES.containsValue(it)
    }

    val dynamicColorOption by stringOption(
        key = "maglevM3NavDynamicColor",
        default = "true",
        values = DYNAMIC_COLOR_VALUES,
        title = "Material You colors",
        description = "Uses Android 12+ dynamic wallpaper colors when enabled, or Maglev-matched tonal palettes.",
    ) {
        it == null || DYNAMIC_COLOR_VALUES.containsValue(it)
    }

    val bottomMarginOption by stringOption(
        key = "maglevM3NavBottomMargin",
        default = "12",
        values = BOTTOM_MARGIN_VALUES,
        title = "Bottom float distance",
        description = "Vertical gap separating the floating capsule from the system navigation bar.",
    ) {
        it == null || BOTTOM_MARGIN_VALUES.containsValue(it)
    }

    val horizontalMarginOption by stringOption(
        key = "maglevM3NavHorizontalMargin",
        default = "16",
        values = HORIZONTAL_MARGIN_VALUES,
        title = "Side inset margin",
        description = "Horizontal margin detaching the capsule from the left and right screen edges.",
    ) {
        it == null || HORIZONTAL_MARGIN_VALUES.containsValue(it)
    }

    val animationOption by stringOption(
        key = "maglevM3NavAnimation",
        default = "spring",
        values = ANIMATION_MODE_VALUES,
        title = "Active pill animation",
        description = "Controls how the active capsule indicator moves between tabs.",
    ) {
        it == null || ANIMATION_MODE_VALUES.containsValue(it)
    }

    val hideOnKeyboardOption by stringOption(
        key = "maglevM3NavHideKeyboard",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Hide while keyboard is open",
        description = "Fades the floating bar out while typing in Search, Assistant, or Browser.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val pressSquashOption by stringOption(
        key = "maglevM3NavPressSquash",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Tactile press squash",
        description = "Adds an expressive spring scale-down feedback when tapping tab items.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    finalize {
        val enabled = enabledOption != "false"
        val pillStyle = pillStyleOption ?: "tonal"
        val dynamicColor = dynamicColorOption != "false"
        val bottomMargin = bottomMarginOption ?: "12"
        val horizontalMargin = horizontalMarginOption ?: "16"
        val animMode = animationOption ?: "spring"
        val hideKeyboard = hideOnKeyboardOption != "false"
        val pressSquash = pressSquashOption != "false"

        DefaultEnabledFingerprint.clearMatch()
        DefaultEnabledFingerprint.method.returnEarly(enabled)

        PillStyleFingerprint.clearMatch()
        PillStyleFingerprint.method.returnEarly(pillStyle)

        UseDynamicColorFingerprint.clearMatch()
        UseDynamicColorFingerprint.method.returnEarly(dynamicColor)

        BottomMarginDpFingerprint.clearMatch()
        BottomMarginDpFingerprint.method.returnEarly(bottomMargin)

        HorizontalMarginDpFingerprint.clearMatch()
        HorizontalMarginDpFingerprint.method.returnEarly(horizontalMargin)

        AnimationModeFingerprint.clearMatch()
        AnimationModeFingerprint.method.returnEarly(animMode)

        HideOnKeyboardFingerprint.clearMatch()
        HideOnKeyboardFingerprint.method.returnEarly(hideKeyboard)

        PressSquashFingerprint.clearMatch()
        PressSquashFingerprint.method.returnEarly(pressSquash)

        if (!enabled) return@finalize

        val appHooked = MAGLEV_APPLICATION_CANDIDATES.any { appClass ->
            hookBeforeReturnVoidInHierarchy(
                startClassType = appClass,
                methodName = "onCreate",
                parameters = listOf(),
                instruction = "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->install(Landroid/content/Context;)V",
            )
        }

        val activityHooked = MAGLEV_ACTIVITY_CANDIDATES.any { activityClass ->
            hookBeforeReturnVoidInHierarchy(
                startClassType = activityClass,
                methodName = "onCreate",
                parameters = listOf("Landroid/os/Bundle;"),
                instruction = "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onActivityReady(Landroid/app/Activity;)V",
            )
        }

        if (!appHooked && !activityHooked) {
            throw PatchException(
                "M3 Expressive floating navigation bar: could not find onCreate() in Maglev Application or MainActivity classes",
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
