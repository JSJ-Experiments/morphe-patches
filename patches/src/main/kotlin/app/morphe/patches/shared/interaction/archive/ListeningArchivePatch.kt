package app.morphe.patches.shared.interaction.archive

import app.morphe.patcher.patch.PatchDefinition
import app.morphe.patcher.patch.patch
import app.morphe.patches.shared.misc.settings.preference.BasePreferenceScreen
import app.morphe.patches.shared.misc.settings.preference.InputType
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceCategory
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference

internal fun listeningArchivePatch(screen: BasePreferenceScreen.Screen, block: PatchDefinition.() -> Unit) = patch(
    name = "Listening archive",
    description = "Adds local playback history, passive audio stream reuse, storage dashboard, and server offload."
) {
    block()
    execute {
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
