package com.g4vrk.hologramAddon.listener;

import com.g4vrk.hologramAddon.hologram.TargetedHologram;
import com.g4vrk.hologramAddon.hologram.text.HologramTextGenerator;
import com.g4vrk.hologramAddon.manager.HologramViewerManager;
import com.g4vrk.react.api.event.EventPriority;
import com.g4vrk.react.api.event.bus.Subscribe;
import com.g4vrk.react.api.event.check.InferenceResultEvent;
import com.g4vrk.react.api.player.TrackedPlayer;
import com.g4vrk.react.api.player.registry.TrackedPlayerRegistry;
import com.g4vrk.schedula.task.Task;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.g4vrk.hologramAddon.hologram.TargetedHologram.TRACKING_TTL_NANOS;

/**
 * Updates a player's hologram when a new model result reaches their history.
 *
 * <p>Text rendering and metadata packet updates for already-spawned modern displays run on a
 * dedicated daemon thread with per-target coalescing. The server thread is only touched to
 * refresh entity tracking snapshots and to spawn or hide displays when visibility changes.</p>
 */
public final class HistoryEntryAddedListener implements AutoCloseable {

    private static final boolean LEGACY_TRACKING = legacyTracking();

    private final HologramViewerManager viewerManager;
    private final TrackedPlayerRegistry players;
    private final Function<UUID, @Nullable TargetedHologram> existingHologram;
    private final BiFunction<Player, HologramTextGenerator<TrackedPlayer>, @Nullable TargetedHologram> hologramFactory;
    private final Supplier<HologramTextGenerator<TrackedPlayer>> hologramTextGeneratorSupplier;
    private final TaskScheduler<Player> scheduler;
    private final ConcurrentHashMap<UUID, TrackedPlayer> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<Task>> pendingSync = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "React-Hologram");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    public HistoryEntryAddedListener(
        final @NotNull HologramViewerManager viewerManager,
        final @NotNull TrackedPlayerRegistry players,
        final @NotNull Function<UUID, @Nullable TargetedHologram> existingHologram,
        final @NotNull BiFunction<Player, HologramTextGenerator<TrackedPlayer>, @Nullable TargetedHologram> hologramFactory,
        final @NotNull Supplier<HologramTextGenerator<TrackedPlayer>> hologramTextGeneratorSupplier,
        final @NotNull TaskScheduler<Player> scheduler
    ) {

        this.viewerManager = viewerManager;
        this.players = players;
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

        if (this.players.get(targetId) != player || this.pending.put(targetId, player) != null) {
            return;
        }
        this.submit(targetId);

    }

    private void submit(
        final @NotNull UUID targetId
    ) {

        try {
            this.executor.execute(() -> this.process(targetId));
        } catch (final RejectedExecutionException ignored) {
            this.pending.remove(targetId);
        }

    }

    public void discard(
        final @NotNull UUID targetId
    ) {

        this.pending.remove(targetId);
        final CompletableFuture<Task> scheduled = this.pendingSync.remove(targetId);
        if (scheduled != null) {
            scheduled.thenAccept(Task::cancel);
        }

    }

    public void reset() {

        this.pending.clear();
        this.pendingSync.keySet().forEach(this::discard);

    }

    @Override
    public void close() {

        this.closed = true;
        this.reset();
        this.executor.shutdown();

    }

    private void process(
        final @NotNull UUID targetId
    ) {

        if (this.pendingSync.containsKey(targetId)) {
            return;
        }
        final TrackedPlayer player = this.pending.remove(targetId);

        if (player == null || this.closed || this.players.get(targetId) != player) {
            return;
        }

        final Set<UUID> viewers = this.viewerManager.receivers();

        if (viewers.isEmpty()) {
            return;
        }

        final HologramTextGenerator<TrackedPlayer> generator = this.hologramTextGeneratorSupplier.get();
        final TargetedHologram existing = this.existingHologram.apply(targetId);
        final List<Component> lines = generator.generate(player);
        if (this.closed || this.players.get(targetId) != player || this.hologramTextGeneratorSupplier.get() != generator) {
            return;
        }

        final long revision = existing == null ? -1L : existing.nextRevision();
        if (!LEGACY_TRACKING && existing != null && !existing.isClosed()) {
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
        }

        this.scheduleSyncVisibility(player, generator, existing, lines, revision);

    }

    private void scheduleSyncVisibility(
        final @NotNull TrackedPlayer player,
        final @NotNull HologramTextGenerator<TrackedPlayer> generator,
        final @Nullable TargetedHologram existing,
        final @NotNull List<Component> lines,
        final long existingRevision
    ) {

        final UUID targetId = player.uniqueId();
        final CompletableFuture<Task> scheduled = new CompletableFuture<>();
        if (this.pendingSync.putIfAbsent(targetId, scheduled) != null) {
            return;
        }

        if (this.closed || this.players.get(targetId) != player || this.viewerManager.worldOf(targetId) == null
                || this.hologramTextGeneratorSupplier.get() != generator) {
            this.release(targetId, scheduled);
            return;
        }

        try {
            final Player target = (Player) player.platform().handle();
            final Task task = this.scheduler.scheduleEntity(target, () -> {
                if (!this.release(targetId, scheduled) || this.closed || !target.isOnline()
                        || this.players.get(targetId) != player) {
                    return;
                }

                final Set<UUID> viewerIds = this.viewerManager.receivers();
                if (viewerIds.isEmpty()) {
                    return;
                }

                final TargetedHologram hologram = existing == null ? this.hologramFactory.apply(target, generator) : existing;
                if (hologram == null || hologram.isClosed()) {
                    return;
                }

                final long revision = existingRevision >= 0L ? existingRevision : hologram.nextRevision();
                final UUID targetWorld = target.getWorld().getUID();

                if (!LEGACY_TRACKING) {
                    hologram.refreshTracking(TRACKING_TTL_NANOS);

                    for (final UUID viewerId : viewerIds) {
                        final Player viewer = Bukkit.getPlayer(viewerId);

                        if (viewer == null || !viewer.isOnline()) {
                            continue;
                        }

                        synchronized (hologram) {
                            final boolean visible = this.viewerManager.visible(viewerId, targetId)
                                && targetWorld.equals(this.viewerManager.worldOf(viewerId))
                                && hologram.trackedBy(viewer, TRACKING_TTL_NANOS);
                            if (visible || hologram.hasActiveViewer(viewerId)) {
                                hologram.updateViewer(viewer, visible, lines, revision);
                            }
                        }
                    }

                    return;
                }

                for (final UUID viewerId : viewerIds) {
                    final Player viewer = Bukkit.getPlayer(viewerId);

                    if (viewer == null || !viewer.isOnline()) {
                        continue;
                    }

                    this.scheduler.scheduleEntity(viewer, () -> {
                        final boolean permitted = viewer.isOnline() && viewer.hasPermission("react.hologram.view");
                        final UUID viewerWorld = viewer.getWorld().getUID();
                        final boolean tracking = viewer.equals(target) || viewer.getTrackedPlayers().contains(target);
                        this.scheduler.scheduleEntity(target, () -> {
                            final boolean visible = permitted && this.viewerManager.visible(viewerId, targetId)
                                && tracking && target.isOnline() && target.getWorld().getUID().equals(viewerWorld);
                            if (visible || hologram.hasActiveViewer(viewerId)) {
                                hologram.updateViewer(viewer, visible, lines, revision);
                            }
                        }, TickSchedule.instant());
                    }, TickSchedule.instant());
                }
            }, TickSchedule.instant());
            scheduled.complete(task);
            if (task.isCancelled()) {
                this.release(targetId, scheduled);
            }
        } catch (final RuntimeException failure) {
            this.release(targetId, scheduled);
            throw failure;
        }

    }

    private boolean release(
        final @NotNull UUID targetId,
        final @NotNull CompletableFuture<Task> scheduled
    ) {

        if (!this.pendingSync.remove(targetId, scheduled)) {
            return false;
        }
        if (!this.closed && this.pending.containsKey(targetId)) {
            this.submit(targetId);
        }
        return true;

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
