package ru.raskolnpc.npc.model;

import java.util.Objects;
import java.util.UUID;

/**
 * Stable internal UUID plus a persistent four-digit public identifier.
 * Equality intentionally uses only the UUID so adding a display number never
 * changes entity tags, repository keys, or references held by other systems.
 */
public record NpcId(UUID value, int publicId) {

    public NpcId {
        Objects.requireNonNull(value, "value");
        if (publicId != 0 && (publicId < 1000 || publicId > 9999)) {
            throw new IllegalArgumentException("publicId must be zero or between 1000 and 9999.");
        }
    }

    /** Compatibility constructor for code creating an ID before it is persisted. */
    public NpcId(UUID value) {
        this(value, 0);
    }

    public static NpcId create() {
        return new NpcId(UUID.randomUUID());
    }

    public static NpcId fromString(String value) {
        return new NpcId(UUID.fromString(value));
    }

    public static NpcId fromString(String value, int publicId) {
        return new NpcId(UUID.fromString(value), publicId);
    }

    public String displayString() {
        return publicId == 0 ? toString() : String.format(java.util.Locale.ROOT, "%04d", publicId);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof NpcId id && value.equals(id.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
