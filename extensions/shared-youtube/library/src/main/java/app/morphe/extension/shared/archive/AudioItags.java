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

    public static int rank(int itag) {
        return switch (itag) {
            case 774, 141, 258, 172, 325, 327, 328, 338, 380 -> 6;
            case 251, 256 -> 5;
            case 140, 171 -> 4;
            case 250 -> 3;
            case 249, 139 -> 2;
            case 600, 599 -> 1;
            default -> 0;
        };
    }

    // Only the opaque descriptor fingerprint leaves the phone, never raw URL parameters.
    static String trackKey(@Nullable String tags) {
        if (tags == null || tags.isEmpty()) return "";
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(tags.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return hexPrefix(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hexPrefix(byte[] digest) {
        String alphabet = "0123456789abcdef";
        char[] hex = new char[32];
        for (int i = 0; i < 16; i++) {
            hex[i * 2] = alphabet.charAt((digest[i] & 255) >>> 4);
            hex[i * 2 + 1] = alphabet.charAt(digest[i] & 15);
        }
        return new String(hex);
    }

    public static String mimeTypeForContainer(String container) {
        return CONTAINER_WEBM.equals(container) ? "audio/webm" : "audio/mp4";
    }
}
