package app.morphe.patches.shared.interaction.archive

import app.morphe.patcher.patch.PatchDefinition
import app.morphe.patcher.patch.patch
import app.morphe.patches.shared.misc.settings.preference.BasePreferenceScreen
import app.morphe.patches.shared.misc.settings.preference.InputType
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference

internal fun listeningArchivePatch(screen: BasePreferenceScreen.Screen, block: PatchDefinition.() -> Unit) = patch(
    name = "Listening archive",
    description = "Adds an optional local playback history with range export and smart thumbnail downloads."
) {
    block()
    execute {
        fun action(name: String) = NonInteractivePreference(
            key = "morphe_archive_$name",
            tag = "app.morphe.extension.shared.archive.ArchivePreference",
            selectable = true
        )
        screen.addPreferences(
            PreferenceScreenPreference(
                key = "morphe_archive_screen",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_archive_enabled", summary = true),
                    action("dashboard"),
                    action("recent"),
                    SwitchPreference("morphe_archive_audio", summary = true),
                    TextPreference("morphe_archive_audio_max_mb", inputType = InputType.NUMBER),
                    SwitchPreference("morphe_archive_art", summary = true),
                    TextPreference("morphe_archive_max_minutes", inputType = InputType.NUMBER),
                    SwitchPreference("morphe_archive_charging", summary = true),
                    TextPreference("morphe_archive_min_battery", inputType = InputType.NUMBER),
                    action("export"),
                    action("clear")
                )
            )
        )
    }
}
