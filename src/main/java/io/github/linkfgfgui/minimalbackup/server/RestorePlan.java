package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.RestartMode;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;

/**
 * Resolved execution plan for one restore request, shared between preview, confirmation re-checks,
 * and execution across both {@code /backup restore} and the Time Tree GUI.
 */
public record RestorePlan(
        String slot,
        RestartMode configuredMode,
        EffectiveMode effectiveMode,
        boolean requiresManualStart,
        String fallbackReason,
        String token,
        ExtraFileStore.RestorePreview extraFiles) {

    public enum EffectiveMode {
        LOCAL_RELOAD,
        IN_PROCESS,
        EXTERNAL
    }

    public static RestorePlan of(String slot, RestartMode configuredMode,
                                 EffectiveMode effectiveMode, boolean requiresManualStart,
                                 String fallbackReason, String worldIdentity,
                                 ExtraFileStore.RestorePreview extraFiles) {
        String safeSlot = slot == null ? "" : slot;
        String safeReason = sanitize(fallbackReason);
        ExtraFileStore.RestorePreview safeExtra = extraFiles == null
                ? new ExtraFileStore.RestorePreview(ExtraFileStore.Coverage.OFF, 0, 0, 0, 0, 0,
                        java.util.List.of(), false, "off")
                : extraFiles;
        String token = safeSlot + ":" + digest(worldIdentity) + ":" + effectiveMode.name() + ":"
                + configuredMode.name() + ":"
                + (requiresManualStart ? "manual:" : "auto:")
                + (safeReason.isEmpty() ? "ok" : Integer.toHexString(safeReason.hashCode()))
                + ":extra:" + safeExtra.fingerprint();
        return new RestorePlan(safeSlot, configuredMode, effectiveMode, requiresManualStart,
                safeReason, token, safeExtra);
    }

    public boolean isAutoFallback() {
        return configuredMode == RestartMode.AUTO && effectiveMode == EffectiveMode.EXTERNAL;
    }

    public String previewCode() {
        return "preview|" + effectiveMode.name() + "|" + token + "|" + fallbackReason;
    }

    public String changedCode() {
        return "plan-changed|" + effectiveMode.name() + "|" + token + "|" + fallbackReason;
    }

    public String armedCode() {
        return "armed|" + effectiveMode.name();
    }

    public String describeForPrompt() {
        String restart = switch (effectiveMode) {
            case LOCAL_RELOAD -> "Run /backup restore " + slot + " confirm to roll back; "
                    + "the local world reloads.";
            case IN_PROCESS -> "Run /backup restore " + slot + " confirm to roll back; "
                    + "mode=IN_PROCESS (same-JVM restart, no manual start required).";
            case EXTERNAL -> {
                String base = "Run /backup restore " + slot + " confirm to roll back; "
                        + "mode=EXTERNAL (normal shutdown; external supervisor or manual start "
                        + "required; auto-restart depends on your supervisor/script config).";
                yield fallbackReason.isEmpty()
                        ? base
                        : base + " Fallback reason: " + fallbackReason;
            }
        };
        return restart + " " + extraFiles.summary()
                + (extraFiles.samples().isEmpty() ? "" : " Files: "
                        + String.join(", ", extraFiles.samples()));
    }

    public String describeArmedMessage() {
        return switch (effectiveMode) {
            case LOCAL_RELOAD -> "Armed " + slot + "; the world is reloading.";
            case IN_PROCESS -> "Armed " + slot
                    + "; the server is restarting in-process and capable clients will reconnect.";
            case EXTERNAL -> "Armed " + slot
                    + "; the server is stopping normally (external restart required; "
                    + "auto-restart depends on your supervisor/script configuration).";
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

    /** Strips delimiters and control characters so codes/tokens stay safe in packets. */
    public static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 160));
        for (int i = 0; i < raw.length() && out.length() < 160; i++) {
            char c = raw.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') {
                out.append(' ');
            } else if (c == '|') {
                out.append('/');
            } else {
                out.append(c);
            }
        }
        return out.toString().trim();
    }
}
