package app.morphe.patches.music.interaction.archive

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.misc.auth.authHookPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.request.mediaRequestPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.video.information.musicVideoInformationPatch
import app.morphe.patches.music.video.information.musicVideoTimeHook
import app.morphe.patches.shared.interaction.archive.listeningArchivePatch
import app.morphe.patches.shared.misc.mediasession.addSetMetadataHook
import app.morphe.patches.shared.misc.mediasession.addSetPlaybackStateWithSessionHook
import app.morphe.patches.shared.misc.mediasession.mediaSessionHookPatch
import app.morphe.patches.shared.misc.request.hookMediaRequest
import app.morphe.patches.shared.misc.request.hookMediaResponseChunk
import app.morphe.patches.shared.misc.settings.preference.PreferenceCategory
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference

private const val HOOK = "Lapp/morphe/extension/music/patches/ArchiveHook;"
private const val STREAM_CAPTURE = "Lapp/morphe/extension/shared/archive/StreamAudioCapture;"
private const val SESSION_HOOK = "Lapp/morphe/extension/music/patches/MusicPlaybackSessionPatch;"

private val archiveHooks = patch {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        authHookPatch,
        musicVideoInformationPatch,
        mediaSessionHookPatch,
        mediaRequestPatch
    )
    execute {
        MusicActivityOnCreateFingerprint.method.addInstruction(
            0, "invoke-static { p0 }, Lapp/morphe/extension/shared/archive/ListeningArchive;->onCreate(Landroid/app/Activity;)V"
        )
        MusicActivityOnCreateFingerprint.method.addInstruction(
            1, "invoke-static { p0 }, ${SESSION_HOOK}->onCreate(Landroid/app/Activity;)V"
        )
        musicVideoTimeHook(HOOK, "onTick")
        app.morphe.patches.music.interaction.audioducking.AudioFocusChangeFingerprint.method.addInstruction(
            0, "invoke-static/range { p1 .. p1 }, Lapp/morphe/extension/shared/archive/ListeningArchive;->focusChanged(I)V"
        )
        addSetMetadataHook("${HOOK}->onMetadata(Landroid/media/MediaMetadata;)V")
        addSetPlaybackStateWithSessionHook("${HOOK}->onPlaybackState(Landroid/media/session/MediaSession;Landroid/media/session/PlaybackState;)V")
        hookMediaRequest("${STREAM_CAPTURE}->onMediaRequest")
        hookMediaResponseChunk("${STREAM_CAPTURE}->onMediaResponseChunk")

        PreferenceScreen.ARCHIVE.addPreferences(
            PreferenceCategory(
                key = "morphe_jsj_continue_watching_category",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_music_restore_session", summary = true),
                    SwitchPreference("morphe_music_restore_session_sync", summary = true),
                    SwitchPreference("morphe_music_restore_session_live", summary = true),
                    SwitchPreference("morphe_music_restore_session_preserve_queue", summary = true),
                )
            )
        )
    }
}

@Suppress("unused")
val listeningArchivePatch = listeningArchivePatch(PreferenceScreen.ARCHIVE) {
    dependsOn(archiveHooks)
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)
}
