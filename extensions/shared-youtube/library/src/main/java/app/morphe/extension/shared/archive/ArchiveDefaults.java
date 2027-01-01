package app.morphe.extension.shared.archive;

/**
 * Optional build-time defaults injected via {@code Listening archive} patch options
 * by private builders. Always empty in public builds.
 */
@SuppressWarnings("unused")
public final class ArchiveDefaults {
    private ArchiveDefaults() {
    }

    public static String getDefaultServerUrl() {
        return "";
    }

    public static String getDefaultEnrollSecret() {
        return "";
    }
}
