package com.g4vrk.hologramAddon.command;

import com.g4vrk.functionalActions.list.ExecutableActionList;
import com.g4vrk.hologramAddon.manager.HologramViewerManager;
import com.g4vrk.react.api.extension.environment.AddonEnvironment;
import com.g4vrk.react.api.platform.player.PlatformPlayer;
import com.g4vrk.schedula.task.TickSchedule;
import net.kyori.adventure.audience.Audience;
import org.incendo.cloud.key.CloudKey;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;

import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * A personal target selection. It never grants visibility or changes another viewer's filters.
 */
public final class FocusCommand {

    private static final CloudKey<PlatformPlayer> TARGET = CloudKey.of("target", PlatformPlayer.class);

    private final AddonEnvironment environment;
    private final HologramViewerManager viewers;
    private final BiConsumer<UUID, UUID> refresh;

    private volatile Feedback feedback;

    public FocusCommand(
        final @NotNull AddonEnvironment environment,
        final @NotNull HologramViewerManager viewers,
        final @NotNull BiConsumer<UUID, UUID> refresh,
        final @NotNull ConfigurationNode config
    ) {

        this.environment = environment;
        this.viewers = viewers;
        this.refresh = refresh;
        reload(config);
        final var commands = environment.commands();
        commands.register("react", commands.command("react")
            .literal("hologram")
            .literal("focus")
            .permission("react.hologram.view")
            .argument(commands.singlePlayerArgument(TARGET, false))
            .handler(context -> select(context.sender().asPlayer(), context.optional(TARGET).orElse(null))));

    }

    public void reload(
        final @NotNull ConfigurationNode config
    ) {

        try {
            final ConfigurationNode focus = config.node("focus");
            this.feedback = new Feedback(
                this.environment.actions().parseAll(focus.node("selected").getList(String.class, List.of("[msg] <aqua>Focus: {target}"))),
                this.environment.actions().parseAll(focus.node("cleared").getList(String.class, List.of("[msg] <aqua>Focus off")))
            );
        } catch (final SerializationException failure) {
            throw new IllegalArgumentException("Invalid hologram focus actions", failure);
        }

    }

    private void select(
        final @Nullable PlatformPlayer viewer,
        final @Nullable PlatformPlayer target
    ) {

        if (viewer == null) {
            return;
        }
        this.environment.scheduler().scheduleEntity(viewer, () -> {
            if (!viewer.online() || !viewer.hasPermission("react.hologram.view") || target != null && !target.online()) {
                return;
            }
            final UUID id = target == null ? null : target.uniqueId();
            this.viewers.focus(viewer.uniqueId(), id);
            this.refresh.accept(viewer.uniqueId(), id);
            if (target == null) {
                this.feedback.cleared().run(viewer);
            } else {
                this.feedback.selected().run(viewer, line -> line.replace("{target}", target.name()));
            }
        }, TickSchedule.instant());

    }

    /**
     * One configuration revision, published together.
     */
    private record Feedback(
        ExecutableActionList<? super Audience> selected,
        ExecutableActionList<? super Audience> cleared
    ) {

    }

}
