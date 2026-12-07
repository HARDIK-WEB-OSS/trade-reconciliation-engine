package com.reconengine.model;

/**
 * Severity ranking for a detected break, from most to least urgent.
 * Enum declaration order doubles as priority order (CRITICAL is most severe).
 */
public enum Severity {
    CRITICAL,
    HIGH,
    MEDIUM,
    LOW
}
