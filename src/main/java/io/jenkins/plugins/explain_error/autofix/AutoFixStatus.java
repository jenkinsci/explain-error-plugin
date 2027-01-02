package io.jenkins.plugins.explain_error.autofix;

public enum AutoFixStatus {
    CREATED,
    FAILED,
    NOT_APPLICABLE,
    SKIPPED_LOW_CONFIDENCE,
    SKIPPED_PATH_NOT_ALLOWED,
    /** The log spoke to the AI, or the fix runs downloaded code or needs administrator rights. */
    SKIPPED_UNSAFE,
    TIMED_OUT
}
