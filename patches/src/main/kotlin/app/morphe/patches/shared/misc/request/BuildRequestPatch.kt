/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.patches.shared.misc.request

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.util.addMethod
import com.android.tools.smali.dexlib2.AccessFlags
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import java.lang.ref.WeakReference

private lateinit var buildRequestMethod: WeakReference<MutableMethod>
private var firstBuilderIndex = -1
private var builderIndex = -1
private var urlRegister = -1
private lateinit var builderReference: com.android.tools.smali.dexlib2.iface.reference.MethodReference
private var builderRegisters = ""
private var mapRegister = -1
private var bodyRegister = -1

internal val buildRequestPatch = patch(
    description = "buildRequestPatch",
) {
    execute {
        BuildRequestFingerprint.let {
            it.method.apply {
                val builderMatch = it.instructionMatches.first()
                builderReference = builderMatch.methodReference
                firstBuilderIndex = builderMatch.index
                builderIndex = builderMatch.index
                urlRegister = builderMatch.instruction.registersUsed[1]
                builderRegisters = builderMatch.instruction.registersUsed.joinToString(", ") { "v$it" }
                bodyRegister = it.instructionMatches[1].instruction.registersUsed[0]
                mapRegister = it.instructionMatches[2].instruction.registersUsed[0]
                buildRequestMethod = WeakReference(this)
            }
        }
    }
}

/**
 * @param hookHeader If the hook returns the headers to send.
 * @param includeBody If the hook is also given the body of the request, which is null if it has none.
 * @param hookBody If the hook returns the request body bytes to send.
 * @param first If the hook is called before the hooks added before it, so they are given the values it returns.
 */
internal fun hookBuildRequest(
    descriptor: String,
    hookHeader: Boolean = false,
    includeBody: Boolean = false,
    hookBody: Boolean = false,
    first: Boolean = false
) {
    require(!(hookHeader && hookBody)) { "hookHeader and hookBody cannot both be true" }
    val withBody = includeBody || hookBody
    val registers = if (withBody) "v$urlRegister, v$mapRegister, v$bodyRegister" else "v$urlRegister, v$mapRegister"
    val parameters = if (withBody) "Ljava/lang/String;Ljava/util/Map;[B" else "Ljava/lang/String;Ljava/util/Map;"

    buildRequestMethod.get()!!.addInstructions(
        if (first) firstBuilderIndex else builderIndex,
        when {
            hookHeader -> """
                invoke-static { $registers }, $descriptor($parameters)Ljava/util/Map;
                move-result-object v$mapRegister
            """
            hookBody -> """
                invoke-static { $registers }, $descriptor($parameters)[B
                move-result-object v$bodyRegister
            """
            else -> "invoke-static { $registers }, $descriptor($parameters)V"
        }
    )
    builderIndex += if (hookHeader || hookBody) 2 else 1
}

/** Observe responses only. No request body, headers or upload provider are passed to the extension. */
internal fun hookArchiveResponses() {
    val fingerprint = BuildRequestFingerprint
    val native = builderReference
    val helper = fingerprint.classDef.addMethod(
        name = "patch_buildArchiveRequest",
        accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.STATIC),
        parameters = listOf(native.definingClass) + native.parameterTypes.map(CharSequence::toString),
        returnType = native.returnType,
        smali = $$"""
            invoke-static { }, Lapp/morphe/extension/shared/archive/ListeningArchive;->activate()V
            invoke-static { p1, p2 }, Lapp/morphe/extension/shared/archive/ArchiveResponse;->wrap(Ljava/lang/String;Lorg/chromium/net/UrlRequest$Callback;)Lorg/chromium/net/UrlRequest$Callback;
            move-result-object p2
            invoke-virtual { p0, p1, p2, p3 }, $$native
            move-result-object v0
            return-object v0
        """
    )
    buildRequestMethod.get()!!.replaceInstruction(builderIndex, "invoke-static { $builderRegisters }, $helper")
}
