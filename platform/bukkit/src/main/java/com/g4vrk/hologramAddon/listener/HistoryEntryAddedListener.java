package com.g4vrk.hologramAddon.listener;

import com.g4vrk.hologramAddon.hologram.TargetedHologram;
import com.g4vrk.hologramAddon.hologram.text.HologramTextGenerator;
import com.g4vrk.hologramAddon.manager.HologramViewerManager;
import com.g4vrk.react.api.event.EventPriority;
import com.g4vrk.react.api.event.bus.Subscribe;
import com.g4vrk.react.api.event.check.InferenceResultEvent;
import com.g4vrk.react.api.player.TrackedPlayer;
import com.g4vrk.schedula.task.TickSchedule;
import com.g4vrk.schedula.task.scheduler.TaskScheduler;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Updates a player's hologram when a new model result reaches their history.
 *
 * <p>Text rendering and metadata packet updates for already-spawned modern displays run on a
 * dedicated daemon thread with per-target coalescing. The server thread is only touched to
 * refresh entity tracking snapshots and to spawn or hide displays when visibility changes.</p>
 */
public final class HistoryEntryAddedListener implements AutoCloseable {

    private static final boolean LEGACY_TRACKING = legacyTracking();
    private static final long TRACKING_TTL_NANOS = 2_000_000_000L;

    private final HologramViewerManager viewerManager;
    private final Function<UUID, @Nullable TargetedHologram> existingHologram;
    private final Function<Player, @Nullable TargetedHologram> hologramFactory;
    private final Supplier<HologramTextGenerator<TrackedPlayer>> hologramTextGeneratorSupplier;
    private final TaskScheduler<Player> scheduler;
    private final ConcurrentHashMap<UUID, TrackedPlayer> pending = new ConcurrentHashMap<>();
    private final Set<UUID> pendingSync = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "React-Hologram");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    public HistoryEntryAddedListener(
        final @NotNull HologramViewerManager viewerManager,
        final @NotNull Function<UUID, @Nullable TargetedHologram> existingHologram,
        final @NotNull Function<Player, @Nullable TargetedHologram> hologramFactory,
        final @NotNull Supplier<HologramTextGenerator<TrackedPlayer>> hologramTextGeneratorSupplier,
        final @NotNull TaskScheduler<Player> scheduler
    ) {

        this.viewerManager = viewerManager;
        this.existingHologram = existingHologram;
        this.hologramFactory = hologramFactory;
        this.hologramTextGeneratorSupplier = hologramTextGeneratorSupplier;
        this.scheduler = scheduler;

    }

    @Subscribe(priority = EventPriority.MONITOR)
    public void onInferenceResult(
        final @NotNull InferenceResultEvent event
    ) {

        if (this.closed || this.viewerManager.receivers().isEmpty()) {
            return;
        }

        this.refresh(event.check().player());

    }

    public void refresh(
        final @NotNull TrackedPlayer player
    ) {

        if (this.closed || this.viewerManager.receivers().isEmpty()) {
            return;
        }
        final UUID targetId = player.uniqueId();

        if (this.pending.put(targetId, player) != null) {
            return;
        }

        try {
            this.executor.execute(() -> this.process(targetId));
        } catch (final RejectedExecutionException ignored) {
            this.pending.remove(targetId);
        }

    }

    @Override
    public void close() {

        this.closed = true;
        this.pending.clear();
        this.pendingSync.clear();
        this.executor.shutdown();

    }

    private void process(
        final @NotNull UUID targetId
    ) {

        final TrackedPlayer player = this.pending.remove(targetId);

        if (player == null || this.closed) {
            return;
        }

        final Set<UUID> viewers = this.viewerManager.receivers();

        if (viewers.isEmpty()) {
            return;
        }

        final List<Component> lines = this.hologramTextGeneratorSupplier.get().generate(player);
        final TargetedHologram existing = this.existingHologram.apply(targetId);

        if (!LEGACY_TRACKING && existing != null && !existing.isClosed()) {
            final long revision = existing.nextRevision();
            final boolean fresh = existing.hasFreshTracking(TRACKING_TTL_NANOS);
            boolean needsSync = !fresh;

            for (final UUID viewerId : viewers) {
                if (!this.viewerManager.visible(viewerId, targetId)) {
                    needsSync |= existing.hasActiveViewer(viewerId);
                    continue;
                }
                if (existing.hasActiveViewer(viewerId)) {
                    if (!existing.tryAsyncUpdateViewer(viewerId, lines, revision)) {
                        needsSync = true;
                    }
                } else if (fresh) {
                    final UUID viewerWorld = this.viewerManager.worldOf(viewerId);

                    if (viewerWorld != null && existing.isFreshlyTrackedBy(viewerId, viewerWorld, TRACKING_TTL_NANOS)) {
                        needsSync = true;
                    }
                }
            }

            if (!needsSync) {
                return;
            }

            final Player target = (Player) player.platform().handle();
            this.scheduleSyncVisibility(targetId, target, lines, List.copyOf(viewers), revision);
            return;
        }

        final Player target = (Player) player.platform().handle();
        this.scheduleSyncVisibility(targetId, target, lines, List.copyOf(viewers), -1L);

    }

    private void scheduleSyncVisibility(
        final @NotNull UUID targetId,
        final @NotNull Player target,
        final @NotNull List<Component> lines,
        final @NotNull List<UUID> viewerIds,
        final long existingRevision
    ) {

        if (this.closed || !this.pendingSync.add(targetId)) {
            return;
        }

        try {
            this.scheduler.scheduleEntity(target, () -> {
                this.pendingSync.remove(targetId);

                if (this.closed || !target.isOnline()) {
                    return;
                }

                final TargetedHologram hologram = this.hologramFactory.apply(target);

                if (hologram == null) {
                    return;
                }

                final long revision = existingRevision >= 0L ? existingRevision : hologram.nextRevision();
                final UUID targetWorld = target.getWorld().getUID();

                if (!LEGACY_TRACKING) {
                    hologram.refreshTracking(TRACKING_TTL_NANOS);

                    for (final UUID viewerId : viewerIds) {
                        final Player viewer = Bukkit.getPlayer(viewerId);

                        if (viewer == null || !viewer.isOnline()) {
                            this.viewerManager.remove(viewerId);
                            continue;
                        }

                        final UUID viewerWorld = this.viewerManager.worldOf(viewerId);
                        final boolean permitted = this.viewerManager.visible(viewerId, targetId);
                        final boolean visible = permitted
                            && viewerWorld != null
                            && targetWorld.equals(viewerWorld)
                            && hologram.trackedBy(viewer, TRACKING_TTL_NANOS);
                        final boolean active = hologram.hasActiveViewer(viewerId);

                        if (visible && active) {
                            continue;
                        }

                        if (!visible && !active) {
                            continue;
                        }

                        hologram.updateViewer(viewer, visible, lines, revision);
                    }

                    return;
                }

                for (final UUID viewerId : viewerIds) {
                    final Player viewer = Bukkit.getPlayer(viewerId);

                    if (viewer == null || !viewer.isOnline()) {
                        this.viewerManager.remove(viewerId);
                        continue;
                    }

                    this.scheduler.scheduleEntity(viewer, () -> {
                        final boolean permitted = viewer.isOnline() && viewer.hasPermission("react.hologram.view");
                        final UUID viewerWorld = viewer.getWorld().getUID();
                        final boolean tracking = viewer.equals(target) || viewer.getTrackedPlayers().contains(target);
                        this.scheduler.scheduleEntity(target, () -> {
                            final boolean visible = permitted && this.viewerManager.visible(viewerId, targetId)
                                && tracking && target.isOnline() && target.getWorld().getUID().equals(viewerWorld);
                            hologram.updateViewer(viewer, visible, lines, revision);
                        }, TickSchedule.instant());
                    }, TickSchedule.instant());
                }
            }, TickSchedule.instant());
        } catch (final RuntimeException failure) {
            this.pendingSync.remove(targetId);
            throw failure;
        }

    }

    private static boolean legacyTracking() {

        try {
            Entity.class.getMethod("getTrackedPlayers");
            return false;
        } catch (final NoSuchMethodException ignored) {
            return true;
        }

    }

}
