package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

/**
 * Zero-allocation classifier for YouTube audio-only DASH/SABR itags.
 */
public final class AudioItags {
    public static final String CONTAINER_WEBM = "webm";
    public static final String CONTAINER_M4A = "m4a";

    private AudioItags() {
    }

    /**
     * @return {@code true} if {@code itag} is a known YouTube audio-only stream format.
     */
    public static boolean isAudioItag(int itag) {
        return containerForItag(itag) != null;
    }

    /**
     * @return {@link #CONTAINER_WEBM}, {@link #CONTAINER_M4A}, or {@code null} for video/muxed/unknown itags.
     */
    @Nullable
    public static String containerForItag(int itag) {
        return switch (itag) {
            // WebM Opus / Vorbis audio-only
            case 171, 172, 249, 250, 251, 338, 600, 774 -> CONTAINER_WEBM;
            // MP4 AAC / HE-AAC / AC-3 / E-AC-3 / DTS audio-only
            case 139, 140, 141, 256, 258, 325, 327, 328, 380, 599 -> CONTAINER_M4A;
            default -> null;
        };
    }

    public static String mimeTypeForContainer(String container) {
        return CONTAINER_WEBM.equals(container) ? "audio/webm" : "audio/mp4";
    }
}
