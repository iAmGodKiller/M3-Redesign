package app.morphe.patches.music.layout.miniplayer.m3navigation

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val PLAYLIST_LIKE_CLASS =
    "Lapp/morphe/extension/music/patches/miniplayer/PlaylistLikeButtonFilter;"

private const val MUSIC_ACTIVITY_CLASS =
    "Lcom/google/android/apps/youtube/music/activities/MusicActivity;"

private const val CRONET_URL_REQUEST = "Lorg/chromium/net/UrlRequest;"
private const val CRONET_BIDI_STREAM = "Lorg/chromium/net/BidirectionalStream;"
private const val CRONET_RESPONSE_INFO = "Lorg/chromium/net/UrlResponseInfo;"
private const val CRONET_EXCEPTION = "Lorg/chromium/net/CronetException;"

private val CRONET_BUILDER_TYPES = setOf(
    "Lorg/chromium/net/UrlRequest\$Builder;",
    "Lorg/chromium/net/ExperimentalUrlRequest\$Builder;",
    "Lorg/chromium/net/BidirectionalStream\$Builder;",
    "Lorg/chromium/net/ExperimentalBidirectionalStream\$Builder;"
)

private val CRONET_ENGINE_TYPES = setOf(
    "Lorg/chromium/net/CronetEngine;",
    "Lorg/chromium/net/ExperimentalCronetEngine;"
)

private object PlaylistLikeMusicActivityOnCreateFingerprint : Fingerprint(
    definingClass = MUSIC_ACTIVITY_CLASS,
    name = "onCreate",
    returnType = "V",
    parameters = listOf("Landroid/os/Bundle;")
)

// Cronet UrlRequest.Callback overrides in YouTube Music
private object UrlRequestOnReadCompletedFingerprint : Fingerprint(
    name = "onReadCompleted",
    returnType = "V",
    parameters = listOf(CRONET_URL_REQUEST, CRONET_RESPONSE_INFO, "Ljava/nio/ByteBuffer;"),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object UrlRequestOnSucceededFingerprint : Fingerprint(
    name = "onSucceeded",
    returnType = "V",
    parameters = listOf(CRONET_URL_REQUEST, CRONET_RESPONSE_INFO),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object UrlRequestOnFailedFingerprint : Fingerprint(
    name = "onFailed",
    returnType = "V",
    parameters = listOf(CRONET_URL_REQUEST, CRONET_RESPONSE_INFO, CRONET_EXCEPTION),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object UrlRequestOnCanceledFingerprint : Fingerprint(
    name = "onCanceled",
    returnType = "V",
    parameters = listOf(CRONET_URL_REQUEST, CRONET_RESPONSE_INFO),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

// Cronet BidirectionalStream.Callback overrides in YouTube Music
private object BidiStreamOnReadCompletedFingerprint : Fingerprint(
    name = "onReadCompleted",
    returnType = "V",
    parameters = listOf(CRONET_BIDI_STREAM, CRONET_RESPONSE_INFO, "Ljava/nio/ByteBuffer;", "Z"),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object BidiStreamOnSucceededFingerprint : Fingerprint(
    name = "onSucceeded",
    returnType = "V",
    parameters = listOf(CRONET_BIDI_STREAM, CRONET_RESPONSE_INFO),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object BidiStreamOnFailedFingerprint : Fingerprint(
    name = "onFailed",
    returnType = "V",
    parameters = listOf(CRONET_BIDI_STREAM, CRONET_RESPONSE_INFO, CRONET_EXCEPTION),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

private object BidiStreamOnCanceledFingerprint : Fingerprint(
    name = "onCanceled",
    returnType = "V",
    parameters = listOf(CRONET_BIDI_STREAM, CRONET_RESPONSE_INFO),
    custom = { method, classDef ->
        !classDef.type.startsWith("Lapp/morphe/") &&
            !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
            !AccessFlags.STATIC.isSet(method.accessFlags)
    }
)

// Call-site hooks for Cronet headers & request URLs (works even when Cronet impl is loaded from GMS)
private object CronetAddHeaderCallFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            name = "addHeader",
            parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;")
        )
    ),
    custom = { _, classDef ->
        !classDef.type.startsWith("Lapp/morphe/")
    }
)

private object CronetNewUrlRequestBuilderCallFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            name = "newUrlRequestBuilder",
            parameters = listOf(
                "Ljava/lang/String;",
                "Lorg/chromium/net/UrlRequest\$Callback;",
                "Ljava/util/concurrent/Executor;"
            )
        )
    ),
    custom = { _, classDef ->
        !classDef.type.startsWith("Lapp/morphe/")
    }
)

private object CronetNewBidiStreamBuilderCallFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            name = "newBidirectionalStreamBuilder",
            parameters = listOf(
                "Ljava/lang/String;",
                "Lorg/chromium/net/BidirectionalStream\$Callback;",
                "Ljava/util/concurrent/Executor;"
            )
        )
    ),
    custom = { _, classDef ->
        !classDef.type.startsWith("Lapp/morphe/")
    }
)

@Suppress("unused")
val playlistLikeButtonPatch = patch(
    name = "Playlist song like button",
    description = "Adds a quick like/unlike button alongside the menu button for every song in YouTube Music playlists.",
    default = false
) {
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC_ANY)
    extendWith("extensions/m3navigation.mpe")

    finalize {
        // 1. Hook MusicActivity.onCreate (primary lifecycle entry)
        PlaylistLikeMusicActivityOnCreateFingerprint.clearMatch()
        PlaylistLikeMusicActivityOnCreateFingerprint.matchOrNull()?.method?.addInstruction(
            0,
            "invoke-static/range { p0 .. p0 }, " +
                "$PLAYLIST_LIKE_CLASS->onMusicActivityCreated(Landroid/app/Activity;)V"
        )

        // 2. Hook MusicPlayerAttachFingerprint (guaranteed view-tree-ready fallback)
        MusicPlayerAttachFingerprint.let {
            it.clearMatch()
            it.method.apply {
                val findViewByIdIndex = it.instructionMatches[1].index
                val parentViewRegister = getInstruction<FiveRegisterInstruction>(findViewByIdIndex).registerC

                addInstruction(
                    findViewByIdIndex,
                    "invoke-static/range { v$parentViewRegister .. v$parentViewRegister }, " +
                        "$PLAYLIST_LIKE_CLASS->onAttach(Landroid/view/View;)V"
                )
            }
        }

        val hookedMethods = HashSet<String>()
        var networkHooks = 0

        // 3. Hook Cronet UrlRequest.Callback & BidirectionalStream.Callback overrides to observe
        //    playlist browse responses (track videoIds + like status entities) and live like updates.
        //    Pass p0 (Callback) as arg 0 so we can resolve the URL even if GMS UrlResponseInfoImpl
        //    blocks reflection on getUrl().
        networkHooks += hookMethodEntry(
            UrlRequestOnReadCompletedFingerprint,
            hookedMethods,
            "invoke-static/range { p0 .. p3 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetReadCompleted(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/nio/ByteBuffer;)V"
        )
        networkHooks += hookMethodEntry(
            UrlRequestOnSucceededFingerprint,
            hookedMethods,
            "invoke-static/range { p0 .. p2 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetSucceeded(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"
        )
        networkHooks += hookMethodEntry(
            UrlRequestOnFailedFingerprint,
            hookedMethods,
            "invoke-static/range { p1 .. p1 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetClosed(Ljava/lang/Object;)V"
        )
        networkHooks += hookMethodEntry(
            UrlRequestOnCanceledFingerprint,
            hookedMethods,
            "invoke-static/range { p1 .. p1 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetClosed(Ljava/lang/Object;)V"
        )

        networkHooks += hookMethodEntry(
            BidiStreamOnReadCompletedFingerprint,
            hookedMethods,
            "invoke-static/range { p0 .. p3 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetReadCompleted(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/nio/ByteBuffer;)V"
        )
        networkHooks += hookMethodEntry(
            BidiStreamOnSucceededFingerprint,
            hookedMethods,
            "invoke-static/range { p0 .. p2 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetSucceeded(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"
        )
        networkHooks += hookMethodEntry(
            BidiStreamOnFailedFingerprint,
            hookedMethods,
            "invoke-static/range { p1 .. p1 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetClosed(Ljava/lang/Object;)V"
        )
        networkHooks += hookMethodEntry(
            BidiStreamOnCanceledFingerprint,
            hookedMethods,
            "invoke-static/range { p1 .. p1 }, " +
                "$PLAYLIST_LIKE_CLASS->onCronetClosed(Ljava/lang/Object;)V"
        )

        // 4. Hook Cronet request URL & header call sites so authenticated like/removelike calls
        //    reuse YouTube Music's live OAuth2 token, API key, and Android app headers.
        networkHooks += hookCronetAddHeaderCalls(hookedMethods)
        networkHooks += hookCronetRequestUrlCalls(CronetNewUrlRequestBuilderCallFingerprint, "newUrlRequestBuilder", hookedMethods)
        networkHooks += hookCronetRequestUrlCalls(CronetNewBidiStreamBuilderCallFingerprint, "newBidirectionalStreamBuilder", hookedMethods)

        if (networkHooks == 0) {
            throw PatchException("Playlist song like button: failed to hook any Cronet InnerTube callbacks")
        }
    }
}

private fun hookMethodEntry(
    fingerprint: Fingerprint,
    hookedMethods: MutableSet<String>,
    smaliInstruction: String
): Int {
    fingerprint.clearMatch()
    val matches = runCatching { fingerprint.matchAll() }.getOrElse { emptyList() }
    var count = 0
    for (match in matches) {
        val method = match.method
        if (method.implementation == null) continue
        val key = "entry:${playlistMethodKey(method)}"
        if (!hookedMethods.add(key)) continue
        method.addInstruction(0, smaliInstruction)
        count++
    }
    return count
}

private fun hookCronetAddHeaderCalls(hookedMethods: MutableSet<String>): Int {
    CronetAddHeaderCallFingerprint.clearMatch()
    val matches = runCatching { CronetAddHeaderCallFingerprint.matchAll() }.getOrElse { emptyList() }
    var count = 0
    for (match in matches) {
        val method = match.method
        val key = "hdr:${playlistMethodKey(method)}"
        if (!hookedMethods.add(key)) continue
        val code = method.implementation?.instructions?.toList() ?: continue

        var methodHooked = false
        for (i in code.indices.reversed()) {
            val insn = code[i]
            val isInvoke = insn.opcode == Opcode.INVOKE_VIRTUAL ||
                insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE ||
                insn.opcode == Opcode.INVOKE_INTERFACE ||
                insn.opcode == Opcode.INVOKE_INTERFACE_RANGE ||
                insn.opcode == Opcode.INVOKE_SUPER ||
                insn.opcode == Opcode.INVOKE_SUPER_RANGE
            if (!isInvoke) continue
            val ref = (insn as? ReferenceInstruction)?.getReference<MethodReference>() ?: continue
            val isCronetBuilder = ref.definingClass in CRONET_BUILDER_TYPES ||
                (ref.definingClass.startsWith("Lorg/chromium/net/") && ref.definingClass.contains("Builder"))
            if (ref.name != "addHeader" || !isCronetBuilder) continue
            if (ref.parameterTypes.size != 2 ||
                ref.parameterTypes[0].toString() != "Ljava/lang/String;" ||
                ref.parameterTypes[1].toString() != "Ljava/lang/String;"
            ) {
                continue
            }

            when {
                insn is FiveRegisterInstruction && insn.registerCount == 3 -> {
                    method.addInstruction(
                        i,
                        "invoke-static { v${insn.registerC}, v${insn.registerD}, v${insn.registerE} }, " +
                            "$PLAYLIST_LIKE_CLASS->onCronetAddHeader(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V"
                    )
                    methodHooked = true
                }

                insn is RegisterRangeInstruction && insn.registerCount == 3 -> {
                    val start = insn.startRegister
                    method.addInstruction(
                        i,
                        "invoke-static/range { v$start .. v${start + 2} }, " +
                            "$PLAYLIST_LIKE_CLASS->onCronetAddHeader(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V"
                    )
                    methodHooked = true
                }
            }
        }
        if (methodHooked) count++
    }
    return count
}

private fun hookCronetRequestUrlCalls(
    fingerprint: Fingerprint,
    targetMethodName: String,
    hookedMethods: MutableSet<String>
): Int {
    fingerprint.clearMatch()
    val matches = runCatching { fingerprint.matchAll() }.getOrElse { emptyList() }
    var count = 0
    for (match in matches) {
        val method = match.method
        val key = "url:$targetMethodName:${playlistMethodKey(method)}"
        if (!hookedMethods.add(key)) continue
        val code = method.implementation?.instructions?.toList() ?: continue

        var methodHooked = false
        for (i in code.indices.reversed()) {
            val insn = code[i]
            val isInvoke = insn.opcode == Opcode.INVOKE_VIRTUAL ||
                insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE ||
                insn.opcode == Opcode.INVOKE_SUPER ||
                insn.opcode == Opcode.INVOKE_SUPER_RANGE
            if (!isInvoke) continue
            val ref = (insn as? ReferenceInstruction)?.getReference<MethodReference>() ?: continue
            val isCronetEngine = ref.definingClass in CRONET_ENGINE_TYPES ||
                (ref.definingClass.startsWith("Lorg/chromium/net/") && ref.definingClass.contains("CronetEngine"))
            if (ref.name != targetMethodName || !isCronetEngine) continue
            if (ref.parameterTypes.size != 3 || ref.parameterTypes[0].toString() != "Ljava/lang/String;") continue

            when {
                insn is FiveRegisterInstruction && insn.registerCount == 4 -> {
                    method.addInstruction(
                        i,
                        "invoke-static { v${insn.registerD}, v${insn.registerE} }, " +
                            "$PLAYLIST_LIKE_CLASS->onCronetNewRequest(Ljava/lang/String;Ljava/lang/Object;)V"
                    )
                    methodHooked = true
                }

                insn is RegisterRangeInstruction && insn.registerCount == 4 -> {
                    val urlReg = insn.startRegister + 1
                    val cbReg = insn.startRegister + 2
                    method.addInstruction(
                        i,
                        "invoke-static/range { v$urlReg .. v$cbReg }, " +
                            "$PLAYLIST_LIKE_CLASS->onCronetNewRequest(Ljava/lang/String;Ljava/lang/Object;)V"
                    )
                    methodHooked = true
                }
            }
        }
        if (methodHooked) count++
    }
    return count
}

private fun playlistMethodKey(method: Method): String =
    "${method.definingClass}->${method.name}(${method.parameterTypes.joinToString("")})${method.returnType}"
