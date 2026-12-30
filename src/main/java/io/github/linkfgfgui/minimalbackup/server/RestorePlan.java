package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;

/**
 * Resolved execution plan for one restore request, shared between preview, extra-file impact
 * confirmation checks, and execution across both {@code /backup restore} and the Time Tree GUI.
 */
public record RestorePlan(
        String slot,
        EffectiveMode effectiveMode,
        String token,
        ExtraFileStore.RestorePreview extraFiles) {

    public enum EffectiveMode {
        LOCAL_RELOAD,
        EXTERNAL
    }

    public static RestorePlan of(String slot, EffectiveMode effectiveMode, String worldIdentity,
                                 ExtraFileStore.RestorePreview extraFiles) {
        String safeSlot = slot == null ? "" : slot;
        ExtraFileStore.RestorePreview safeExtra = extraFiles == null
                ? new ExtraFileStore.RestorePreview(ExtraFileStore.Coverage.OFF, 0, 0, 0, 0, 0,
                        java.util.List.of(), false, "off")
                : extraFiles;
        String token = safeSlot + ":" + digest(worldIdentity) + ":" + effectiveMode.name()
                + ":extra:" + safeExtra.fingerprint();
        return new RestorePlan(safeSlot, effectiveMode, token, safeExtra);
    }

    public String previewCode() {
        return "preview|" + effectiveMode.name() + "|" + token;
    }

    public String changedCode() {
        return "plan-changed|" + effectiveMode.name() + "|" + token;
    }

    public String armedCode() {
        return "armed|" + effectiveMode.name();
    }

    public String describeForPrompt() {
        String restart = switch (effectiveMode) {
            case LOCAL_RELOAD -> "Run /backup restore " + slot + " confirm to roll back; "
                    + "the local world reloads.";
            case EXTERNAL -> "Run /backup restore " + slot + " confirm to roll back; "
                    + "the server will stop cleanly and restore on the next startup "
                    + "(external restart required).";
        };
        return restart + " " + extraFiles.summary()
                + (extraFiles.samples().isEmpty() ? "" : " Files: "
                        + String.join(", ", extraFiles.samples()));
    }

    public String describeArmedMessage() {
        return switch (effectiveMode) {
            case LOCAL_RELOAD -> "Armed " + slot + "; the world is reloading.";
            case EXTERNAL -> "Armed " + slot
                    + "; the server is stopping cleanly. Start the server again "
                    + "(or let your supervisor restart it) to finish restoring the snapshot.";
        };
    }

    private static String digest(String value) {
        try {
            byte[] bytes = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte item : bytes) {
                result.append(Character.forDigit((item >>> 4) & 0xF, 16));
                result.append(Character.forDigit(item & 0xF, 16));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
