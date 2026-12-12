package app.morphe.patches.youtube.layout.fullscreen

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.addMethod
import app.morphe.patcher.util.cloneParameters
import app.morphe.patcher.util.getReference
import app.morphe.util.findInstructionIndicesReversedOrThrow
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val TABLET_ACTION_BAR_EXTENSION_CLASS =
    "Lapp/morphe/extension/youtube/patches/fullscreen/YouTubeTabletActionBarHelper;"

private const val TABLET_ACTION_BAR_CLIENT_INFO_CLASS =
    "Lcom/google/protos/youtube/api/innertube/InnertubeContext\$ClientInfo;"

private const val TABLET_ACTION_BAR_HELPER_METHOD = "patch_setTabletActionBarFormFactor"

private object YtTabActionBarRestoreOldActionBarClinitFingerprint : Fingerprint(
    definingClass = "Lapp/morphe/extension/youtube/patches/RestoreOldVideoActionBarPatch;",
    name = "<clinit>",
    returnType = "V",
    parameters = listOf(),
    filters = listOf(
        methodCall(smali = "Lapp/morphe/extension/shared/Utils;->isTablet()Z"),
        opcode(Opcode.MOVE_RESULT, location = MatchAfterImmediately())
    )
)

private object YtTabActionBarBuildDummyClientContextBodyFingerprint : Fingerprint(
    filters = listOf(
        fieldAccess(opcode = Opcode.IGET_OBJECT, name = "instance"),
        string("10.29", location = MatchAfterWithin(10)),
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = TABLET_ACTION_BAR_CLIENT_INFO_CLASS,
            type = "Ljava/lang/String;",
            location = MatchAfterImmediately()
        ),
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            type = TABLET_ACTION_BAR_CLIENT_INFO_CLASS
        )
    )
)

// 21.20+
private object YtTabActionBarAuthChangeListenerFingerprint : Fingerprint(
    classFingerprint = Fingerprint(
        returnType = "Ljava/util/List;",
        parameters = listOf(
            "Ljava/util/concurrent/Executor;",
            "Lcom/google/protobuf/MessageLite;",
            "L"
        ),
        filters = listOf(
            string("processFutAsync")
        )
    ),
    accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.FINAL),
    parameters = listOf("L"),
    returnType = "V",
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            returnType = "L",
            parameters = emptyList()
        )
    )
)

// 21.19 and older
private object YtTabActionBarAuthChangeListenerLegacyFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.FINAL),
    returnType = "V",
    strings = listOf("Authentication changed while request was being made"),
    filters = listOf(
        methodCall(opcode = Opcode.INVOKE_VIRTUAL, parameters = emptyList(), returnType = "L")
    )
)

private object YtTabActionBarClientFormFactorEnumConstructorFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.STATIC, AccessFlags.CONSTRUCTOR),
    strings = listOf(
        "UNKNOWN_FORM_FACTOR",
        "SMALL_FORM_FACTOR",
        "LARGE_FORM_FACTOR",
        "AUTOMOTIVE_FORM_FACTOR",
        "WEARABLE_FORM_FACTOR"
    )
)

private object YtTabActionBarClientFormFactorEnumOrdinalFingerprint : Fingerprint(
    classFingerprint = YtTabActionBarClientFormFactorEnumConstructorFingerprint,
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    returnType = "L",
    parameters = listOf("I")
)

private object YtTabActionBarGetWatchPrimaryFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.CONSTRUCTOR),
    returnType = "V",
    strings = listOf("get_watch"),
    custom = { _, classDef ->
        classDef.fields.find { it.type == "Ljava/util/function/Consumer;" } != null
    }
)

private object YtTabActionBarGetWatchSecondaryFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.CONSTRUCTOR),
    returnType = "V",
    strings = listOf("get_watch"),
    custom = { _, classDef ->
        classDef.fields.find { it.type == "Ljava/util/function/Consumer;" } == null
    }
)

private object YtTabActionBarNextEndpointFingerprint : Fingerprint(
    returnType = "Ljava/lang/String;",
    strings = listOf("watchNextType")
)

@Suppress("unused")
val tabletVideoActionBarPatch = patch(
    name = "Tablet video action bar layout",
    description = "Allows Morphe's Video action bar layout setting (including the single-row Minimal icon style) to work on tablets instead of staying locked to the two-row tablet action bar.",
    default = false
) {
    compatibleWith(COMPATIBILITY_YOUTUBE_ANY)
    extendWith("extensions/ytfullscreen.mpe")

    execute {
        registerYouTubeAddonPreferences(
            targetScreenKey = "morphe_player_screen",
            dedupeKey = "morphe_yt_tablet_action_bar_enabled",
            afterKey = "morphe_video_action_bar_layout"
        ) {
            appendSwitch(
                key = "morphe_yt_tablet_action_bar_enabled",
                title = "Apply video action bar layout on tablets",
                summary = "Use the selected Video action bar layout (such as single-row Minimal icons) on tablets instead of the default two-row tablet layout"
            )
        }
    }

    finalize {
        hookYouTubePreferenceFragmentIfNeeded()

        // 1. Unlock Morphe's RestoreOldVideoActionBarPatch on tablets by overriding its
        //    Utils.isTablet() check in <clinit> when this setting is enabled.
        YtTabActionBarRestoreOldActionBarClinitFingerprint.clearMatch()
        runCatching { YtTabActionBarRestoreOldActionBarClinitFingerprint.matchOrNull() }
            .getOrNull()
            ?.let { match ->
                match.method.apply {
                    val instrs = implementation?.instructions?.toList() ?: return@apply
                    val alreadyHooked = instrs.any { insn ->
                        val ref = (insn as? ReferenceInstruction)?.getReference<MethodReference>()
                        ref != null
                            && ref.definingClass == TABLET_ACTION_BAR_EXTENSION_CLASS
                            && ref.name == "overrideIsTabletForActionBar"
                    }
                    if (alreadyHooked) {
                        return@apply
                    }

                    val moveResultIndex = match.instructionMatches[1].index
                    val resultReg = getInstruction<OneRegisterInstruction>(moveResultIndex).registerA
                    addInstructions(
                        moveResultIndex + 1,
                        """
                            invoke-static/range { v$resultReg .. v$resultReg }, $TABLET_ACTION_BAR_EXTENSION_CLASS->overrideIsTabletForActionBar(Z)Z
                            move-result v$resultReg
                        """
                    )
                }
            }

        // 2. Request the single-row compactify_video_action_bar.e element on /get_watch and /next
        //    endpoints by switching LARGE_FORM_FACTOR -> SMALL_FORM_FACTOR only on watch-next
        //    requests (leaving browse, guide, search, and tablet two-column layout untouched).
        YtTabActionBarBuildDummyClientContextBodyFingerprint.clearMatch()
        val dummyMatches = YtTabActionBarBuildDummyClientContextBodyFingerprint.instructionMatches
        val messageLiteBuilderField = dummyMatches.first().fieldReference
        val clientInfoField = dummyMatches.last().fieldReference

        YtTabActionBarAuthChangeListenerFingerprint.clearMatch()
        YtTabActionBarAuthChangeListenerLegacyFingerprint.clearMatch()
        val authListeners = YtTabActionBarAuthChangeListenerFingerprint.matchOrNull()
            ?.let { listOf(it.method) }
            ?: YtTabActionBarAuthChangeListenerLegacyFingerprint.matchAll().map { it.method }

        val messageLiteBuilderMethod = authListeners.mapNotNull { listener ->
            listener.implementation?.instructions
                ?.filter { it.opcode == Opcode.INVOKE_VIRTUAL }
                ?.mapNotNull { (it as? ReferenceInstruction)?.getReference<MethodReference>() }
                ?.firstOrNull {
                    it.parameterTypes.isEmpty() && it.returnType == messageLiteBuilderField.definingClass
                }
        }.distinct().single()

        YtTabActionBarClientFormFactorEnumConstructorFingerprint.clearMatch()
        YtTabActionBarClientFormFactorEnumOrdinalFingerprint.clearMatch()
        val formFactorOrdinalMethod = YtTabActionBarClientFormFactorEnumOrdinalFingerprint.originalMethod
        val setClientFormFactorFingerprint = Fingerprint(
            accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
            returnType = "V",
            parameters = listOf("L"),
            filters = listOf(
                fieldAccess(
                    opcode = Opcode.IGET,
                    definingClass = TABLET_ACTION_BAR_CLIENT_INFO_CLASS,
                    type = "I"
                ),
                methodCall(
                    definingClass = formFactorOrdinalMethod.definingClass,
                    name = formFactorOrdinalMethod.name,
                    returnType = formFactorOrdinalMethod.returnType,
                    parameters = listOf("I")
                )
            )
        )
        val clientFormFactorField = setClientFormFactorFingerprint.instructionMatches.first().fieldReference

        val hookedEndpointClasses = HashSet<String>()
        listOf(
            YtTabActionBarGetWatchPrimaryFingerprint,
            YtTabActionBarGetWatchSecondaryFingerprint,
            YtTabActionBarNextEndpointFingerprint
        ).forEach { parentFingerprint ->
            parentFingerprint.clearMatch()
            val endpointRequestBodyFingerprint = Fingerprint(
                classFingerprint = parentFingerprint,
                accessFlags = listOf(AccessFlags.PROTECTED, AccessFlags.FINAL),
                returnType = "V",
                parameters = listOf()
            )

            endpointRequestBodyFingerprint.let { match ->
                if (!hookedEndpointClasses.add(match.originalClassDef.type)) {
                    return@let
                }
                if (match.classDef.methods.any { it.name == TABLET_ACTION_BAR_HELPER_METHOD }) {
                    return@let
                }
                match.method.apply {
                    cloneParameters()
                    match.classDef.addMethod(
                        name = TABLET_ACTION_BAR_HELPER_METHOD,
                        accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.FINAL),
                        smali = """
                            invoke-virtual { p0 }, $messageLiteBuilderMethod
                            move-result-object v0
                            if-eqz v0, :ignore
                            iget-object v0, v0, $messageLiteBuilderField
                            if-eqz v0, :ignore
                            check-cast v0, ${clientInfoField.definingClass}
                            iget-object v1, v0, $clientInfoField
                            if-eqz v1, :ignore
                            iget v2, v1, $clientFormFactorField
                            invoke-static { v2 }, $TABLET_ACTION_BAR_EXTENSION_CLASS->getWatchActionBarFormFactor(I)I
                            move-result v2
                            iput v2, v1, $clientFormFactorField
                            :ignore
                            return-void
                        """
                    )

                    findInstructionIndicesReversedOrThrow(Opcode.RETURN_VOID).forEach { index ->
                        addInstructionsAtControlFlowLabel(
                            index,
                            "invoke-direct/range { p0 .. p0 }, $definingClass->$TABLET_ACTION_BAR_HELPER_METHOD()V"
                        )
                    }
                }
            }
        }
    }
}
