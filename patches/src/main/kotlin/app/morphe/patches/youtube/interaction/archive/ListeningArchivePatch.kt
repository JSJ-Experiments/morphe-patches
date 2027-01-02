package app.morphe.patches.youtube.interaction.archive

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patches.youtube.shared.YouTubeActivityOnCreateFingerprint
import app.morphe.patcher.patch.patch
import app.morphe.patches.shared.interaction.archive.listeningArchivePatch
import app.morphe.patches.shared.misc.mediasession.addSetMetadataHook
import app.morphe.patches.shared.misc.mediasession.addSetPlaybackStateHook
import app.morphe.patches.shared.misc.mediasession.mediaSessionHookPatch
import app.morphe.patches.shared.misc.request.hookMediaRequest
import app.morphe.patches.shared.misc.request.hookMediaResponseChunk
import app.morphe.patches.shared.misc.settings.preference.PreferenceCategory
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.seekBarPreference
import app.morphe.patches.youtube.misc.auth.authHookPatch
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.request.mediaRequestPatch
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patches.youtube.video.information.videoInformationPatch
import app.morphe.patches.youtube.video.information.videoTimeHook

private const val HOOK = "Lapp/morphe/extension/youtube/patches/ArchiveHook;"
private const val STREAM_CAPTURE = "Lapp/morphe/extension/shared/archive/StreamAudioCapture;"

private val archiveHooks = patch {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        authHookPatch,
        videoInformationPatch,
        mediaSessionHookPatch,
        mediaRequestPatch
    )
    execute {
        YouTubeActivityOnCreateFingerprint.method.addInstruction(
            0, "invoke-static { p0 }, Lapp/morphe/extension/shared/archive/ListeningArchive;->onCreate(Landroid/app/Activity;)V"
        )
        videoTimeHook(HOOK, "onTick")
        addSetMetadataHook("${HOOK}->onMetadata(Landroid/media/MediaMetadata;)V")
        addSetPlaybackStateHook("${HOOK}->onPlaybackState(Landroid/media/session/PlaybackState;)V")
        hookMediaRequest("${STREAM_CAPTURE}->onMediaRequest")
        hookMediaResponseChunk("${STREAM_CAPTURE}->onMediaResponseChunk")

        PreferenceScreen.ARCHIVE.addPreferences(
            PreferenceCategory(
                key = "morphe_jsj_continue_watching_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_miniplayer_restore_session_sync", summary = true),
                    SwitchPreference("morphe_miniplayer_restore_session_live", summary = true),
                    SwitchPreference("morphe_miniplayer_restore_session_preserve_queue", summary = true),
                )
            ),
            PreferenceCategory(
                key = "morphe_jsj_captions_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_caption_scale_with_video", summary = true),
                    SwitchPreference("morphe_caption_protect_contrast", summary = true),
                    SwitchPreference("morphe_caption_apply_bg_to_publisher", summary = true),
                    seekBarPreference("morphe_caption_max_bg_opacity"),
                )
            )
        )
    }
}

@Suppress("unused")
val listeningArchivePatch = listeningArchivePatch(PreferenceScreen.ARCHIVE) {
    dependsOn(archiveHooks)
    compatibleWith(COMPATIBILITY_YOUTUBE)
}
