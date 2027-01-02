package app.morphe.patches.shared.interaction.archive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import app.morphe.patcher.patch.PatchDefinition
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.stringOption
import app.morphe.patches.shared.misc.request.hookArchiveResponses
import app.morphe.patches.shared.misc.settings.preference.BasePreferenceScreen
import app.morphe.patches.shared.misc.settings.preference.InputType
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceCategory
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference

private const val ARCHIVE_DEFAULTS_CLASS = "Lapp/morphe/extension/shared/archive/ArchiveDefaults;"

private fun escapeSmaliString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")

internal fun listeningArchivePatch(screen: BasePreferenceScreen.Screen, block: PatchDefinition.() -> Unit) = patch(
    name = "Listening archive",
    description = "Adds local playback history, passive audio stream reuse, storage dashboard, and server offload."
) {
    val serverUrl by stringOption(
        key = "serverUrl",
        default = "",
        title = "Default archive server URL",
        description = "Optional preconfigured offload server base URL (e.g. https://host/morphe-archive)."
    )
    val enrollSecret by stringOption(
        key = "enrollSecret",
        default = "",
        title = "Default enrollment secret",
        description = "Optional preconfigured device auto-enrollment key for private builds."
    )

    block()
    execute {
        resourceXml("AndroidManifest.xml").use { manifest ->
            listOf(
                "android.permission.ACCESS_COARSE_LOCATION",
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_BACKGROUND_LOCATION",
            ).forEach { permission ->
                val existing = manifest.elements("uses-permission")
                    .filter { it.attribute("android:name") == permission }
                    .toList()
                if (existing.isEmpty()) {
                    manifest.root.appendChild("uses-permission") {
                        setAttribute("android:name", permission)
                    }
                } else {
                    existing.forEach { it.removeAttribute("android:maxSdkVersion") }
                }
            }
        }
        hookArchiveResponses()
        // The player may hand the rest of an Onesie response to a different
        // reader. Use Cronet's byte count and original offset, before dispatch,
        // not the lifespan of a thread-local ExoPlayer data source.
        val capture = "Lapp/morphe/extension/shared/archive/StreamAudioCapture;"
        val cronet = mutableClassDefBy("Lorg/chromium/net/impl/CronetUrlRequest;")
        val url = cronet.methods.first { it.name == "<init>" }.instructions.firstNotNullOf { op ->
            if (op.opcode == Opcode.IPUT_OBJECT) op.getReference<FieldReference>()
                ?.takeIf { it.type == "Ljava/lang/String;" } else null
        }
        cronet.methods.single { it.name == "start" && it.parameterTypes.isEmpty() }.apply {
            require(implementation!!.registerCount >= 3)
            addInstructions(0, """
                move-object/from16 v0, p0
                iget-object v1, v0, $url
                invoke-static { v0, v1 }, $capture->onCronetStart(Ljava/lang/Object;Ljava/lang/String;)V
            """)
        }
        cronet.methods.single {
            it.name == "onReadCompleted" && it.parameterTypes.joinToString("") == "Ljava/nio/ByteBuffer;IIIJ"
        }.addInstructions(0, """
            invoke-static/range { p0 .. p4 }, $capture->onCronetRead(Ljava/lang/Object;Ljava/nio/ByteBuffer;III)V
        """)
        cronet.methods.single { it.name == "onNativeAdapterDestroyed" }.addInstructions(0, """
            invoke-static/range { p0 .. p0 }, $capture->onCronetEnd(Ljava/lang/Object;)V
        """)
        val trimmedUrl = serverUrl?.trim().orEmpty()
        val trimmedSecret = enrollSecret?.trim().orEmpty()
        if (trimmedUrl.isNotEmpty() || trimmedSecret.isNotEmpty()) {
            val defaultsClass = mutableClassDefBy(ARCHIVE_DEFAULTS_CLASS)
            if (trimmedUrl.isNotEmpty()) {
                defaultsClass.methods.first { it.name == "getDefaultServerUrl" }.addInstructions(
                    0,
                    """
                        const-string v0, "${escapeSmaliString(trimmedUrl)}"
                        return-object v0
                    """
                )
            }
            if (trimmedSecret.isNotEmpty()) {
                defaultsClass.methods.first { it.name == "getDefaultEnrollSecret" }.addInstructions(
                    0,
                    """
                        const-string v0, "${escapeSmaliString(trimmedSecret)}"
                        return-object v0
                    """
                )
            }
        }

        fun action(name: String) = NonInteractivePreference(
            key = "morphe_archive_$name",
            tag = "app.morphe.extension.shared.archive.ArchivePreference",
            selectable = true
        )
        screen.addPreferences(
            action("dashboard"),
            action("recent"),
            action("sync_now"),
            PreferenceCategory(
                key = "morphe_archive_capture_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_archive_enabled", summary = true),
                    SwitchPreference("morphe_archive_audio", summary = true),
                    SwitchPreference("morphe_archive_network_names", summary = true),
                    SwitchPreference("morphe_archive_location", summary = true),
                    SwitchPreference("morphe_archive_output_names", summary = true),
                    SwitchPreference("morphe_archive_searches", summary = true),
                    SwitchPreference("morphe_archive_comments", summary = true),
                    TextPreference("morphe_archive_proxy_url", inputType = InputType.TEXT),
                    TextPreference("morphe_archive_proxy_secret", inputType = InputType.TEXT_PASSWORD),
                    TextPreference("morphe_archive_audio_max_mb", inputType = InputType.NUMBER),
                    SwitchPreference("morphe_archive_art", summary = true),
                    TextPreference("morphe_archive_max_minutes", inputType = InputType.NUMBER),
                    SwitchPreference("morphe_archive_charging", summary = true),
                    TextPreference("morphe_archive_min_battery", inputType = InputType.NUMBER)
                )
            ),
            PreferenceCategory(
                key = "morphe_archive_offload_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_archive_offload_enabled", summary = true),
                    TextPreference("morphe_archive_server_url", inputType = InputType.TEXT),
                    TextPreference("morphe_archive_server_token", inputType = InputType.TEXT),
                    TextPreference("morphe_archive_device_name", inputType = InputType.TEXT),
                    SwitchPreference("morphe_archive_wifi_only", summary = true),
                    TextPreference("morphe_archive_wifi_ssids", inputType = InputType.TEXT),
                    SwitchPreference("morphe_archive_idle_only", summary = true),
                    SwitchPreference("morphe_archive_reclaim_offloaded", summary = true),
                    SwitchPreference("morphe_archive_sync_settings", summary = true)
                )
            ),
            PreferenceCategory(
                key = "morphe_archive_data_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    action("export"),
                    action("clear")
                )
            )
        )
    }
}
