package com.g4vrk.hologramAddon.manager;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks online players with hologram view permission and their last known world.
 */
@ApiStatus.Internal
public final class HologramViewerManager {

    private final ConcurrentHashMap<UUID, ViewerState> states = new ConcurrentHashMap<>();
    private final Set<UUID> permitted = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, UUID> focus = new ConcurrentHashMap<>();

    public void focus(
        final @NotNull UUID viewer,
        final @Nullable UUID target
    ) {

        if (target == null) {
            this.focus.remove(viewer);
        } else {
            this.focus.put(viewer, target);
        }

    }

    public boolean visible(
        final @NotNull UUID viewer,
        final @NotNull UUID target
    ) {

        final UUID selected = this.focus.get(viewer);
        return this.permitted.contains(viewer) && (selected == null || selected.equals(target));

    }

    /**
     * Records a player's permission and world state, returning whether they were previously permitted.
     *
     * @param uuid      player unique id
     * @param allowed   whether the player holds {@code react.hologram.view}
     * @param worldId   player's current world unique id
     * @return {@code true} if the player was previously permitted
     */
    public boolean update(
        final @NotNull UUID uuid,
        final boolean allowed,
        final @NotNull UUID worldId
    ) {

        final ViewerState previous = this.states.put(uuid, new ViewerState(allowed, worldId));

        if (allowed) {
            this.permitted.add(uuid);
        } else {
            this.permitted.remove(uuid);
            this.focus.remove(uuid);
        }

        return previous != null && previous.permitted();

    }

    public boolean remove(
        final @NotNull UUID uuid
    ) {

        this.states.remove(uuid);
        this.focus.remove(uuid);
        this.focus.values().removeIf(uuid::equals);
        return this.permitted.remove(uuid);

    }

    public void clear() {

        this.states.clear();
        this.focus.clear();
        this.permitted.clear();

    }

    public @NotNull Set<UUID> receivers() {

        return this.permitted;

    }

    public @Nullable UUID worldOf(
        final @NotNull UUID uuid
    ) {

        final ViewerState state = this.states.get(uuid);
        return state == null ? null : state.worldId();

    }

    private record ViewerState(
        boolean permitted,
        @NotNull UUID worldId
    ) {

    }

}
