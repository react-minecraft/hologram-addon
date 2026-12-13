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
    private @Nullable HistoryEntryAddedListener historyListener;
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
                this::trackViewer,
                this::refreshViewerState,
                this::untrackViewer
        ));
        for (final Player player : Bukkit.getOnlinePlayers()) {
            this.trackViewer(player);
        }

        final HistoryEntryAddedListener listener = new HistoryEntryAddedListener(
                this.viewerManager,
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
                final Player owner = Bukkit.getPlayer(id);
                if (owner != null) {
                    this.playerScheduler.scheduleEntity(owner, () -> {
                        if (!this.viewerManager.visible(viewerId, id)) {
                            hologram.removeViewer(viewer);
                        }
                    }, TickSchedule.instant());
                }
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
        final @NotNull Player player
    ) {

        if (this.disabled) {
            return;
        }

        final UUID uuid = player.getUniqueId();
        final Task previous = this.viewerTasks.remove(uuid);

        if (previous != null) {
            previous.cancel();
        }

        this.refreshViewerState(player);
        final Task scheduled = this.playerScheduler.scheduleEntity(player, task -> {
            if (this.disabled || !player.isOnline()) {
                task.cancel();
                this.viewerTasks.remove(uuid, task);
                return;
            }

            this.refreshViewerState(player);
        }, TickSchedule.repeating(PERMISSION_REFRESH_TICKS, PERMISSION_REFRESH_TICKS));
        this.viewerTasks.put(uuid, scheduled);

        if (this.disabled && this.viewerTasks.remove(uuid, scheduled)) {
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

        for (final TargetedHologram hologram : this.holograms.values()) {
            hologram.removeViewer(player);
        }

    }

    public void destroyHologram(final @NotNull UUID uuid) {

        final TargetedHologram removed = this.holograms.remove(uuid);

        if (removed != null) {
            removed.hide();
        }

    }

    private @Nullable TargetedHologram hologram(final @NotNull Player target) {

        final TargetedHologram existing = this.holograms.get(target.getUniqueId());

        if (existing != null && !this.disabled) {
            return existing;
        }

        synchronized (this) {
            if (this.disabled) {
                return null;
            }

            return this.holograms.computeIfAbsent(target.getUniqueId(), ignored -> {
                final TargetedHologram hologram = this.hologramFactory.create(target);
                this.playerScheduler.scheduleEntity(target, task -> {
                    if (!hologram.move()) {
                        task.cancel();
                    }
                }, TickSchedule.fixedRate(5));
                return hologram;
            });
        }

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
        this.holograms.values().forEach(TargetedHologram::hide);
        this.holograms.clear();
        this.hologramFactory = new HologramFactory(
                configuration.modern(),
                configuration.legacy(),
                configuration.createTeam()
        );
        this.hologramTextGenerator = configuration.textGenerator();

    }

    private @NotNull HologramConfiguration load() {

        return HologramConfiguration.load(environment(), getClass().getClassLoader());

    }

}
