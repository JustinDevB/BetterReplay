package me.justindevb.replay;

import me.justindevb.replay.recording.TimelineEvent;

import java.util.Objects;

/** State of one recorded UUID, advanced identically during playback and seek reconstruction. */
final class ReplayEntityState {
    private TimelineEvent.EntityDeath death;
    private boolean sawDyingPose;
    private TimelineEvent creation;
    private TimelineEvent location;
    private TimelineEvent.InventoryStorageUpdate storage;
    private TimelineEvent.EquipmentStateUpdate equipment;
    private Double health;

    /** Returns false for samples that must not reach the viewer. */
    boolean apply(TimelineEvent event) {
        switch (event) {
            case TimelineEvent.EntityDeath e -> {
                endLife();
                death = e;
            }
            case TimelineEvent.PlayerQuit ignored -> endLife();
            case TimelineEvent.PlayerMove move -> {
                if ("DYING".equals(move.pose())) {
                    sawDyingPose = true;
                    return false;
                }
                if (death != null && !isRespawn(move)) return false;
                setLocation(move);
            }
            case TimelineEvent.EntityMove move -> {
                if (death != null) return false;
                setLocation(move);
            }
            case TimelineEvent.EntitySpawn spawn -> setLocation(spawn);
            case TimelineEvent.InventoryStorageUpdate update -> storage = update;
            case TimelineEvent.EquipmentStateUpdate update -> equipment = update;
            case TimelineEvent.Damaged damage -> {
                if (damage.health() >= 0 && death == null) health = damage.health();
            }
            case TimelineEvent.HealthUpdate update -> {
                if (death == null || update.health() > 0) health = update.health();
            }
            default -> {}
        }
        return true;
    }

    private boolean isRespawn(TimelineEvent.PlayerMove move) {
        // New recordings capture restored health immediately before the post-respawn position.
        if (health != null && health > 0) return true;
        // Older recordings sampled the death screen every tick, sometimes without a pose.
        return move.tick() > death.tick() && (sawDyingPose
                || !Objects.equals(move.world(), death.world())
                || move.x() != death.x() || move.y() != death.y() || move.z() != death.z());
    }

    private void setLocation(TimelineEvent event) {
        death = null;
        sawDyingPose = false;
        if (creation == null) creation = event;
        location = event;
    }

    private void endLife() {
        death = null;
        sawDyingPose = false;
        creation = null;
        location = null;
        health = null;
        // Keep the last inventory and equipment: unchanged items aren't recorded again on respawn.
    }

    boolean isDead() { return death != null; }
    TimelineEvent creation() { return creation; }
    TimelineEvent location() { return location; }
    TimelineEvent.InventoryStorageUpdate storage() { return storage; }
    TimelineEvent.EquipmentStateUpdate equipment() { return equipment; }
    Double health() { return health; }
}
