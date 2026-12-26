package com.g4vrk.hologramAddon.hologram;

import com.g4vrk.schedula.task.Task;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the viewer and packet state of a single target hologram.
 */
@ApiStatus.Internal
public abstract class TargetedHologram implements Hologram {

    public static final long TRACKING_TTL_NANOS = 2_000_000_000L;

    private final Set<Player> viewers = new ObjectOpenHashSet<>();
    private final Set<UUID> activeViewerIds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> revisions = new HashMap<>();
    private final AtomicLong revisionCounter = new AtomicLong();

    protected final Player target;
    protected final UUID targetId;

    private boolean displayed;
    private @Nullable Task movement;
    private volatile boolean hasViewers;
    private volatile boolean closed;
    private volatile @Nullable UUID targetWorldId;
    private volatile Set<UUID> trackedIds = Set.of();
    private volatile long trackedAt = Long.MIN_VALUE;

    protected TargetedHologram(
        final @NotNull Player target
    ) {

        this.target = target;
        this.targetId = target.getUniqueId();

    }

    public final synchronized void attachMovement(
        final @NotNull Task movement
    ) {

        if (this.closed) {
            movement.cancel();
            return;
        }
        this.movement = movement;

    }

    public final long nextRevision() {

        return this.revisionCounter.incrementAndGet();

    }

    public final boolean isClosed() {

        return this.closed;

    }

    public final boolean hasActiveViewer(
        final @NotNull UUID viewerId
    ) {

        return this.activeViewerIds.contains(viewerId);

    }

    /**
     * Tells whether the cached tracker snapshot is newer than {@code maxAgeNanos}.
     *
     * @param maxAgeNanos maximum snapshot age in nanoseconds
     * @return {@code true} when a recent snapshot is available
     */
    public final boolean hasFreshTracking(
        final long maxAgeNanos
    ) {

        final long at = this.trackedAt;
        return at != Long.MIN_VALUE && System.nanoTime() - at < maxAgeNanos;

    }

    /**
     * Lock-free visibility check against the last tracker snapshot refreshed on the target's thread.
     *
     * @param viewerId      viewer unique id
     * @param viewerWorldId viewer's cached world id
     * @param maxAgeNanos   maximum snapshot age in nanoseconds
     * @return {@code true} when the viewer is in the same world and tracks this target
     */
    public final boolean isFreshlyTrackedBy(
        final @NotNull UUID viewerId,
        final @NotNull UUID viewerWorldId,
        final long maxAgeNanos
    ) {

        final UUID worldId = this.targetWorldId;

        if (worldId == null || !worldId.equals(viewerWorldId) || !this.hasFreshTracking(maxAgeNanos)) {
            return false;
        }

        return viewerId.equals(this.targetId) || this.trackedIds.contains(viewerId);

    }

    /**
     * Refreshes the target's world and tracked viewer ids on the target's entity scheduler.
     *
     * @param maxAgeNanos maximum snapshot age in nanoseconds
     */
    public final void refreshTracking(
        final long maxAgeNanos
    ) {

        final long now = System.nanoTime();
        this.targetWorldId = this.target.getWorld().getUID();

        if (this.trackedAt == Long.MIN_VALUE || now - this.trackedAt >= maxAgeNanos) {
            final Set<Player> players = this.target.getTrackedPlayers();
            final Set<UUID> ids = new ObjectOpenHashSet<>(players.size());

            for (final Player player : players) {
                ids.add(player.getUniqueId());
            }

            this.trackedIds = ids;
            this.trackedAt = now;
        }

    }

    /**
     * Tells whether the viewer tracks this hologram's target.
     *
     * <p>The server copies its tracker set on every call, so the copy is reused for a short time.
     * A change of tracking becomes visible after at most {@code maxAgeNanos}. Must be called on
     * the target's entity scheduler.</p>
     *
     * @since 1.3.0
     */
    public final boolean trackedBy(
        final @NotNull Player viewer,
        final long maxAgeNanos
    ) {

        this.refreshTracking(maxAgeNanos);
        final UUID viewerId = viewer.getUniqueId();
        return viewerId.equals(this.targetId) || this.trackedIds.contains(viewerId);

    }

    /**
     * Attempts to push updated text lines to an already-spawned viewer without touching the server thread.
     *
     * @param viewerId viewer unique id
     * @param lines    rendered hologram lines
     * @param revision monotonic update revision
     * @return {@code true} when handled asynchronously (or superseded by a newer revision)
     */
    public boolean tryAsyncUpdateViewer(
        final @NotNull UUID viewerId,
        final @NotNull List<Component> lines,
        final long revision
    ) {

        return false;

    }

    protected final synchronized AsyncRevision reserveAsyncRevision(
        final @NotNull UUID viewerId,
        final long revision
    ) {

        if (this.closed || !this.activeViewerIds.contains(viewerId)) {
            return AsyncRevision.NEEDS_SYNC;
        }

        if (revision < this.revisions.getOrDefault(viewerId, 0L)) {
            return AsyncRevision.STALE;
        }

        this.revisions.put(viewerId, revision);
        return AsyncRevision.SEND;

    }

    public final synchronized void updateViewer(
        final @NotNull Player viewer,
        final boolean visible,
        final @NotNull List<Component> lines,
        final long revision
    ) {

        if (this.closed) {
            return;
        }

        final UUID uuid = viewer.getUniqueId();

        if (!viewer.isOnline()) {
            this.revisions.remove(uuid);
            this.activeViewerIds.remove(uuid);

            if (this.viewers.remove(viewer)) {
                this.hasViewers = !this.viewers.isEmpty();
                this.hideFrom(viewer);
            }

            return;
        }

        final long previous = this.revisions.getOrDefault(uuid, 0L);
        if (revision < previous || (visible && revision == previous)) {
            return;
        }

        this.revisions.put(uuid, revision);

        if (visible) {
            this.viewers.add(viewer);
            this.activeViewerIds.add(uuid);
            this.hasViewers = true;
            this.displayed = true;
            this.showTo(viewer, lines);
        } else {
            this.activeViewerIds.remove(uuid);

            if (this.viewers.remove(viewer)) {
                this.hasViewers = !this.viewers.isEmpty();
                this.hideFrom(viewer);
            }
        }

    }

    public final synchronized void removeViewer(
        final @NotNull Player viewer,
        final boolean disconnecting
    ) {

        final UUID uuid = viewer.getUniqueId();

        if (!disconnecting && viewer.isOnline()) {
            this.revisions.put(uuid, this.revisionCounter.incrementAndGet());
        } else {
            this.revisions.remove(uuid);
        }

        this.activeViewerIds.remove(uuid);

        if (!this.viewers.remove(viewer)) {
            return;
        }

        this.hasViewers = !this.viewers.isEmpty();
        this.hideFrom(viewer);

    }

    @Override
    public final synchronized void hide() {

        this.closed = true;
        if (this.movement != null) {
            this.movement.cancel();
            this.movement = null;
        }

        if (!this.displayed) {
            this.viewers.clear();
            this.activeViewerIds.clear();
            this.revisions.clear();
            return;
        }

        this.displayed = false;

        for (final Player viewer : this.viewers) {
            this.hideFrom(viewer);
        }

        this.viewers.clear();
        this.activeViewerIds.clear();
        this.revisions.clear();
        this.hasViewers = false;

    }

    public final boolean move() {

        if (this.closed) {
            return false;
        }

        if (!this.hasViewers) {
            return true;
        }

        synchronized (this) {
            if (this.closed) {
                return false;
            }

            if (this.trackedAt != Long.MIN_VALUE && !this.hasFreshTracking(TRACKING_TTL_NANOS)) {
                this.pruneViewers();
            }

            this.prepareMove();

            for (final Player viewer : this.viewers) {
                this.moveTo(viewer);
            }

            return true;
        }

    }

    private void pruneViewers() {

        this.refreshTracking(TRACKING_TTL_NANOS);
        final Iterator<Player> iterator = this.viewers.iterator();
        while (iterator.hasNext()) {
            final Player viewer = iterator.next();
            final UUID viewerId = viewer.getUniqueId();
            if (viewerId.equals(this.targetId) || this.trackedIds.contains(viewerId)) {
                continue;
            }
            iterator.remove();
            this.activeViewerIds.remove(viewerId);
            this.revisions.remove(viewerId);
            this.hideFrom(viewer);
        }
        this.hasViewers = !this.viewers.isEmpty();

    }

    protected void prepareMove() {

    }

    protected void moveTo(
        final @NotNull Player viewer
    ) {

    }

    protected abstract void showTo(
        @NotNull Player viewer,
        @NotNull List<Component> lines
    );

    public abstract void hideFrom(
        @NotNull Player viewer
    );

    protected enum AsyncRevision {

        SEND,
        STALE,
        NEEDS_SYNC

    }

}
