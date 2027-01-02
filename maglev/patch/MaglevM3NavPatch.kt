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
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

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

private val INITIAL_STYLE_VALUES = mapOf(
    "Material 3 Expressive (Recommended)" to "expressive",
    "Liquid Glass" to "glass",
    "Frosted Glass" to "frosted",
    "Solid Pill" to "solid",
)

private val EXPRESSIVE_BAR_VALUES = mapOf(
    "Shape toolbar (Recommended)" to "0",
    "Button group" to "1",
    "Named tab" to "2",
    "Docked" to "3",
    "Glow" to "4",
)

private val DYNAMIC_COLOR_VALUES = mapOf(
    "Wallpaper colors (Android 12+)" to "true",
    "Maglev Neon Lime (#CCFF00)" to "maglev_lime",
    "Maglev Neon Cyan (#00E5FF)" to "maglev_cyan",
    "Maglev Neon Pink (#F864C8)" to "maglev_pink",
    "Maglev Neon Mint (#52F0B8)" to "maglev_mint",
    "Material Green palette" to "false",
)

private val ICON_STYLE_VALUES = mapOf(
    "Material 3 Expressive (Recommended)" to "m3e",
    "Bold M3 Expressive" to "m3e_bold",
    "Original Maglev" to "pixel",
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
            minSdk = 26,
        ),
    ),
)

private object DefaultEnabledFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "defaultEnabled",
    returnType = "Z",
    parameters = listOf(),
)

private object InitialStyleFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "initialStyle",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object InitialExpressiveBarFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "initialExpressiveBar",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object InitialDynamicColorFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "initialDynamicColor",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

private object InitialIconStyleFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "initialIconStyle",
    returnType = STRING_TYPE,
    parameters = listOf(),
)

@Suppress("unused")
val maglevM3NavPatch = patch(
    name = "Liquid Glass & M3E navigation bar",
    description = "Replaces Maglev's bottom navigation bar with the full southstar21 floating bar engine: iOS 26 style Liquid Glass (live blur, edge refraction, rainbow dispersion, wobble drop), Frosted & Solid presets, all 5 Material 3 Expressive bars (Shape toolbar, Button group, Named tab, Docked, Glow) with Material You wallpaper & Maglev neon colors (Lime, Cyan, Pink, Mint), integrated detached Add (+) button on Transfers, consistent rounded Material 3 tab icons, Glass & Expressive garages, shareable look codes, and a full in-app settings menu inside Maglev's Settings header (or hold Settings/Transfers tab). Works across Maglev versions and ABIs without touching Hermes bytecode. Patch options only set initial defaults on first launch.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MAGLEV_ANY)
    extendWith("extensions/maglevm3e.mpe")

    val enabledOption by stringOption(
        key = "maglevM3NavEnabled",
        default = "true",
        values = FEATURE_TOGGLE_VALUES,
        title = "Enable floating bar patch",
        description = "Master toggle for the Liquid Glass / Solid / Material 3 Expressive navigation bar. Patch options only set where in-app settings start.",
    ) {
        it == null || FEATURE_TOGGLE_VALUES.containsValue(it)
    }

    val initialStyleOption by stringOption(
        key = "maglevInitialStyle",
        default = "expressive",
        values = INITIAL_STYLE_VALUES,
        title = "Starting bar style",
        description = "Sets the initial style on first launch (can be switched anytime inside Maglev's Bar settings menu).",
    ) {
        it == null || INITIAL_STYLE_VALUES.containsValue(it)
    }

    val initialExpressiveBarOption by stringOption(
        key = "maglevInitialExpressiveBar",
        default = "0",
        values = EXPRESSIVE_BAR_VALUES,
        title = "Starting Expressive bar",
        description = "Sets which Material 3 Expressive bar layout starts selected on first launch.",
    ) {
        it == null || EXPRESSIVE_BAR_VALUES.containsValue(it)
    }

    val initialDynamicColorOption by stringOption(
        key = "maglevInitialDynamicColor",
        default = "true",
        values = DYNAMIC_COLOR_VALUES,
        title = "Starting bar color",
        description = "Sets whether the bar starts with Android 12+ wallpaper colors, one of Maglev's neon accents (Lime, Cyan, Pink, Mint), or Material Green.",
    ) {
        it == null || DYNAMIC_COLOR_VALUES.containsValue(it)
    }

    val initialIconStyleOption by stringOption(
        key = "maglevInitialIconStyle",
        default = "m3e",
        values = ICON_STYLE_VALUES,
        title = "Starting tab icon style",
        description = "Sets whether tabs start with crisp rounded Material 3 Expressive vector icons or original Maglev pixel icons.",
    ) {
        it == null || ICON_STYLE_VALUES.containsValue(it)
    }

    finalize {
        val enabled = enabledOption != "false"
        val style = initialStyleOption ?: "expressive"
        val expressiveBar = initialExpressiveBarOption ?: "0"
        val dynamicColor = initialDynamicColorOption ?: "true"
        val iconStyle = initialIconStyleOption ?: "m3e"

        DefaultEnabledFingerprint.clearMatch()
        DefaultEnabledFingerprint.method.returnEarly(enabled)

        InitialStyleFingerprint.clearMatch()
        InitialStyleFingerprint.method.returnEarly(style)

        InitialExpressiveBarFingerprint.clearMatch()
        InitialExpressiveBarFingerprint.method.returnEarly(expressiveBar)

        InitialDynamicColorFingerprint.clearMatch()
        InitialDynamicColorFingerprint.method.returnEarly(dynamicColor)

        InitialIconStyleFingerprint.clearMatch()
        InitialIconStyleFingerprint.method.returnEarly(iconStyle)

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
                "Liquid Glass & M3E navigation bar: could not find onCreate() in Maglev MainApplication or MainActivity classes",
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
                    // Insert right after super.onCreate(...) when present so Application/Activity state is initialized.
                    val superIndex = instructions.indexOfFirst { insn ->
                        insn.opcode == Opcode.INVOKE_SUPER &&
                            ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.name == methodName
                    }
                    val insertAt = if (superIndex >= 0) superIndex + 1 else 0
                    method.addInstruction(insertAt, instruction)
                    return true
                }
            }
        }
        val classDef = runCatching { classDefBy(currentType) }.getOrNull() ?: break
        currentType = classDef.superclass
    }
    return false
}
