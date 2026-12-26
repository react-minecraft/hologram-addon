package com.g4vrk.hologramAddon;

import com.g4vrk.hologramAddon.command.FocusCommand;
import com.g4vrk.hologramAddon.command.HologramCommand;
import com.g4vrk.hologramAddon.hologram.TargetedHologram;
import com.g4vrk.hologramAddon.hologram.factory.HologramFactory;
import com.g4vrk.hologramAddon.hologram.text.HologramTextGenerator;
import com.g4vrk.hologramAddon.listener.ConnectionListener;
import com.g4vrk.hologramAddon.listener.HistoryEntryAddedListener;
import com.g4vrk.hologramAddon.listener.HologramResyncListener;
import com.g4vrk.hologramAddon.manager.HologramViewerManager;
import com.g4vrk.react.api.addon.JavaAddon;
import com.g4vrk.react.api.extension.environment.AddonEnvironment;
import com.g4vrk.react.api.player.TrackedPlayer;
import com.g4vrk.schedula.task.Task;
import com.g4vrk.schedula.task.TickSchedule;
import com.g4vrk.schedula.task.scheduler.TaskScheduler;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shows each player's recent inference results in a hologram above their head.
 *
 * <p>Listeners and commands go through the addon environment, so the plugin removes them
 * when the addon is disabled.</p>
 */
public final class ReactHologramAddon extends JavaAddon {

    private static final String VIEW_PERMISSION = "react.hologram.view";
    private static final long PERMISSION_REFRESH_TICKS = 100L;

    private final HologramViewerManager viewerManager = new HologramViewerManager();
    private final Map<UUID, TargetedHologram> holograms = new ConcurrentHashMap<>();
    private final Map<UUID, Task> viewerTasks = new ConcurrentHashMap<>();
    private @Nullable CompletableFuture<Void> pendingReload;
    private volatile boolean disabled;

    private volatile HologramFactory hologramFactory;
    private volatile HologramTextGenerator<TrackedPlayer> hologramTextGenerator;
    private TaskScheduler<Player> playerScheduler;
    private volatile @Nullable HistoryEntryAddedListener historyListener;
    private HologramCommand command;
    private FocusCommand focus;

    @Override
    public void onEnable() {

        final AddonEnvironment environment = environment();
        final HologramConfiguration configuration = load();
        this.hologramFactory = new HologramFactory(
                configuration.modern(),
                configuration.legacy(),
                configuration.createTeam()
        );
        this.hologramTextGenerator = configuration.textGenerator();
        this.playerScheduler = environment.scheduler().mapEntity(environment.platform()::adaptPlayer);

        environment.listeners().register(new ConnectionListener(
                player -> this.trackViewer(player, true),
                this::refreshViewerState,
                this::untrackViewer
        ));
        for (final Player player : Bukkit.getOnlinePlayers()) {
            this.trackViewer(player, false);
        }

        final HistoryEntryAddedListener listener = new HistoryEntryAddedListener(
                this.viewerManager,
                environment.players(),
                this.holograms::get,
                this::hologram,
                () -> this.hologramTextGenerator,
                this.playerScheduler
        );
        this.historyListener = listener;
        environment.listeners().register(listener);
        environment.listeners().register(new HologramResyncListener(this::resync));

        this.command = new HologramCommand(
                environment.actions(),
                environment.scheduler(),
                this::reloadAsync,
                player -> this.resync(player.unwrap(Player.class)),
                configuration.main()
        );
        this.command.register(environment.commands());
        this.focus = new FocusCommand(environment, this.viewerManager, this::refreshFocus, configuration.main());

    }

    private void refreshFocus(
        final @NotNull UUID viewerId,
        final @Nullable UUID targetId
    ) {

        final Player viewer = Bukkit.getPlayer(viewerId);
        final HistoryEntryAddedListener listener = this.historyListener;
        if (viewer == null || listener == null || this.disabled) {
            return;
        }
        refreshViewerState(viewer);
        for (final Map.Entry<UUID, TargetedHologram> entry : this.holograms.entrySet()) {
            final UUID id = entry.getKey();
            final TargetedHologram hologram = entry.getValue();
            if (targetId == null) {
                final TrackedPlayer tracked = environment().players().get(id);
                if (tracked != null) {
                    listener.refresh(tracked);
                }
            } else if (!id.equals(targetId) && hologram.hasActiveViewer(viewerId)) {
                hologram.removeViewer(viewer, false);
            }
        }
        if (targetId != null) {
            final TrackedPlayer target = environment().players().get(targetId);
            if (target != null) {
                listener.refresh(target);
            }
        }

    }

    private void trackViewer(
        final @NotNull Player player,
        final boolean joining
    ) {

        if (this.disabled) {
            return;
        }

        final UUID uuid = player.getUniqueId();
        if (joining) {
            this.refreshViewerState(player);
        }

        final Task scheduled = this.playerScheduler.scheduleEntity(player, task -> {
            if (this.disabled || !player.isOnline()) {
                task.cancel();
                this.viewerTasks.remove(uuid, task);
                return;
            }

            this.refreshViewerState(player);
        }, TickSchedule.repeating(joining ? PERMISSION_REFRESH_TICKS : 1L, PERMISSION_REFRESH_TICKS));
        if (joining) {
            final Task previous = this.viewerTasks.put(uuid, scheduled);
            if (previous != null) {
                previous.cancel();
            }
        } else if (this.viewerTasks.putIfAbsent(uuid, scheduled) != null) {
            scheduled.cancel();
            return;
        }

        if ((this.disabled || scheduled.isCancelled() || (!joining && Bukkit.getPlayer(uuid) != player))
                && this.viewerTasks.remove(uuid, scheduled)) {
            scheduled.cancel();
        }

    }

    private void refreshViewerState(
        final @NotNull Player player
    ) {

        if (this.disabled || !player.isOnline()) {
            return;
        }

        final boolean permitted = player.hasPermission(VIEW_PERMISSION);
        final UUID worldId = player.getWorld().getUID();
        final boolean wasPermitted = this.viewerManager.update(player.getUniqueId(), permitted, worldId);

        if (wasPermitted && !permitted) {
            this.removeViewer(player);
        }

    }

    private void untrackViewer(
        final @NotNull UUID uuid
    ) {

        final Task task = this.viewerTasks.remove(uuid);

        if (task != null) {
            task.cancel();
        }

        this.viewerManager.remove(uuid);
        final HistoryEntryAddedListener listener = this.historyListener;
        if (listener != null) {
            listener.discard(uuid);
        }

    }

    @Override
    public void onDisable() {

        final CompletableFuture<Void> reload;
        final HistoryEntryAddedListener listener;
        synchronized (this) {
            this.disabled = true;
            reload = this.pendingReload;
            this.pendingReload = null;
            listener = this.historyListener;
            this.historyListener = null;
        }
        if (reload != null) {
            reload.cancel(false);
        }
        if (listener != null) {
            listener.close();
        }

        for (final Task task : this.viewerTasks.values()) {
            task.cancel();
        }
        this.viewerTasks.clear();

        this.holograms.values().forEach(TargetedHologram::hide);
        this.holograms.clear();
        this.viewerManager.clear();

    }

    /**
     * Clears stale displays after a change in this player's session or position.
     *
     * @param player player whose viewer state is cleared
     */
    public void resync(final @NotNull Player player) {

        this.removeViewer(player);
        this.destroyHologram(player.getUniqueId());

    }

    private void removeViewer(final @NotNull Player player) {

        final boolean disconnecting = this.viewerManager.worldOf(player.getUniqueId()) == null;
        for (final TargetedHologram hologram : this.holograms.values()) {
            hologram.removeViewer(player, disconnecting);
        }

    }

    public void destroyHologram(final @NotNull UUID uuid) {

        final TargetedHologram removed = this.holograms.remove(uuid);

        if (removed != null) {
            removed.hide();
        }

    }

    private synchronized @Nullable TargetedHologram hologram(
        final @NotNull Player target,
        final @NotNull HologramTextGenerator<TrackedPlayer> generator
    ) {

        if (this.disabled || this.hologramTextGenerator != generator) {
            return null;
        }

        return this.holograms.computeIfAbsent(target.getUniqueId(), ignored -> {
            final TargetedHologram hologram = this.hologramFactory.create(target);
            final Task movement = this.playerScheduler.scheduleEntity(target, task -> {
                if (!hologram.move()) {
                    task.cancel();
                }
            }, TickSchedule.fixedRate(5));
            hologram.attachMovement(movement);
            return hologram;
        });

    }

    /**
     * Reads the config off the server thread, then swaps the holograms on it.
     *
     * @return completes once the new settings are in use
     */
    public synchronized @NotNull CompletableFuture<Void> reloadAsync() {

        if (this.disabled) {
            return CompletableFuture.failedFuture(new IllegalStateException("Hologram addon is disabled"));
        }
        if (this.pendingReload != null && !this.pendingReload.isDone()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Hologram addon is already reloading"));
        }

        final CompletableFuture<Void> result = CompletableFuture.supplyAsync(this::load).thenAcceptAsync(this::applyReload, task -> this.playerScheduler.schedule(task, TickSchedule.instant()));
        this.pendingReload = result;
        result.whenComplete((ignored, failure) -> {
            if (failure != null && !result.isCancelled()) {
                logger().error("Could not reload the hologram addon", failure);
            }
        });
        return result;

    }

    private synchronized void applyReload(final @NotNull HologramConfiguration configuration) {

        if (this.disabled) {
            return;
        }
        this.focus.reload(configuration.main());
        this.command.reload(configuration.main());
        final Set<UUID> targets = Set.copyOf(this.holograms.keySet());
        this.holograms.values().forEach(TargetedHologram::hide);
        this.holograms.clear();
        this.hologramFactory = new HologramFactory(
                configuration.modern(),
                configuration.legacy(),
                configuration.createTeam()
        );
        this.hologramTextGenerator = configuration.textGenerator();
        final HistoryEntryAddedListener listener = this.historyListener;
        if (listener != null) {
            listener.reset();
            for (final UUID targetId : targets) {
                final TrackedPlayer player = environment().players().get(targetId);
                if (player != null) {
                    listener.refresh(player);
                }
            }
        }

    }

    private @NotNull HologramConfiguration load() {

        return HologramConfiguration.load(environment(), getClass().getClassLoader());

    }

}
