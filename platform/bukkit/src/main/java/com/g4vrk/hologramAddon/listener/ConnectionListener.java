package com.g4vrk.hologramAddon.listener;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Registers, updates and unregisters hologram viewer state on join, world change and quit.
 */
@ApiStatus.Internal
public final class ConnectionListener implements Listener {

    private final Consumer<Player> onJoin;
    private final Consumer<Player> onRefresh;
    private final Consumer<UUID> onQuit;

    public ConnectionListener(
        final @NotNull Consumer<Player> onJoin,
        final @NotNull Consumer<Player> onRefresh,
        final @NotNull Consumer<UUID> onQuit
    ) {

        this.onJoin = onJoin;
        this.onRefresh = onRefresh;
        this.onQuit = onQuit;

    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(
        final @NotNull PlayerJoinEvent event
    ) {

        this.onJoin.accept(event.getPlayer());

    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(
        final @NotNull PlayerChangedWorldEvent event
    ) {

        this.onRefresh.accept(event.getPlayer());

    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(
        final @NotNull PlayerQuitEvent event
    ) {

        this.onQuit.accept(event.getPlayer().getUniqueId());

    }

}
