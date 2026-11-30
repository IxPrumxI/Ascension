/*
 * This file is part of DiscordSRV, licensed under the GPLv3 License
 * Copyright (c) 2016-2026 Austin "Scarsz" Shapiro, Henri "Vankka" Schubin and DiscordSRV contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.discordsrv.common.discord.api;

import com.discordsrv.api.discord.connection.details.DiscordGatewayIntent;
import com.discordsrv.api.discord.entity.DiscordUser;
import com.discordsrv.api.discord.entity.channel.DiscordMessageChannel;
import com.discordsrv.api.discord.entity.guild.DiscordGuildMember;
import com.discordsrv.api.discord.entity.interaction.DiscordInteractionHook;
import com.discordsrv.api.discord.entity.interaction.command.CommandOption;
import com.discordsrv.api.discord.entity.interaction.command.CommandType;
import com.discordsrv.api.discord.entity.interaction.command.DiscordCommand;
import com.discordsrv.api.discord.entity.interaction.command.SubCommandGroup;
import com.discordsrv.api.discord.entity.interaction.component.ComponentIdentifier;
import com.discordsrv.api.eventbus.Subscribe;
import com.discordsrv.api.events.Event;
import com.discordsrv.api.events.discord.interaction.DiscordModalInteractionEvent;
import com.discordsrv.api.events.discord.interaction.command.*;
import com.discordsrv.api.events.discord.interaction.component.DiscordSelectMenuInteractionEvent;
import com.discordsrv.api.events.discord.member.role.DiscordMemberRoleAddEvent;
import com.discordsrv.api.events.discord.member.role.DiscordMemberRoleRemoveEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageDeleteEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageReceiveEvent;
import com.discordsrv.api.events.discord.message.DiscordMessageUpdateEvent;
import com.discordsrv.api.events.lifecycle.DiscordSRVReloadedEvent;
import com.discordsrv.api.events.lifecycle.DiscordSRVShuttingDownEvent;
import com.discordsrv.api.module.Module;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.command.combined.abstraction.CombinedCommand;
import com.discordsrv.common.core.module.type.AbstractModule;
import com.discordsrv.common.core.messaging.MessageSubscription;
import com.discordsrv.common.core.messaging.MessagingMessage;
import com.discordsrv.common.core.messaging.Messenger;
import com.discordsrv.common.discord.api.entity.component.DiscordInteractionHookImpl;
import com.discordsrv.common.discord.api.entity.message.ReceivedDiscordMessageImpl;
import com.discordsrv.common.events.discord.interaction.command.DiscordChatInputInteractionEventImpl;
import com.discordsrv.common.events.discord.interaction.command.DiscordMessageContextInteractionEventImpl;
import com.discordsrv.common.events.discord.interaction.command.DiscordUserContextInteractionEventImpl;
import com.discordsrv.common.events.discord.interaction.component.DiscordButtonInteractionEventImpl;
import com.discordsrv.common.events.discord.interaction.modal.DiscordModalInteractionEventImpl;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import com.discordsrv.api.discord.entity.interaction.component.impl.DiscordModal;
import net.dv8tion.jda.api.events.interaction.command.*;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericSelectMenuInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.interactions.callbacks.IDeferrableCallback;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class DiscordAPIEventModule extends AbstractModule<DiscordSRV> {

    private static final Duration CACHED_INTERACTION_TTL = Duration.ofMinutes(2);
    private static final int MAX_CACHED_INTERACTIONS = 500;

    private final Map<String, CachedInteraction> cachedInteractions = new ConcurrentHashMap<>();
    private final Map<String, PendingInteractionRequest> pendingInteractionRequests = new ConcurrentHashMap<>();
    private final Object interactionCacheLock = new Object();
    private MessageSubscription interactionHandlingSubscription;
    private Messenger interactionHandlingMessenger;

    public DiscordAPIEventModule(DiscordSRV discordSRV) {
        super(discordSRV);
    }

    private DiscordAPIImpl api() {
        return discordSRV.discordAPI();
    }

    /**
     * See {@link Module#requiredIntents()} implementation.
     * @return no intents as these events might not be listened to
     */
    @Override
    public @NotNull Collection<DiscordGatewayIntent> requiredIntents() {
        return Collections.emptyList();
    }

    @Subscribe
    public void onMessageReceived(MessageReceivedEvent event) {
        discordSRV.eventBus().publish(new DiscordMessageReceiveEvent(
                event,
                api().getMessageChannel(event.getChannel()),
                ReceivedDiscordMessageImpl.fromJDA(discordSRV, event.getMessage())
        ));
    }

    @Subscribe
    public void onMessageUpdate(MessageUpdateEvent event) {
        discordSRV.eventBus().publish(new DiscordMessageUpdateEvent(
                event,
                api().getMessageChannel(event.getChannel()),
                ReceivedDiscordMessageImpl.fromJDA(discordSRV, event.getMessage())
        ));
    }

    @Subscribe
    public void onMessageDelete(MessageDeleteEvent event) {
        discordSRV.eventBus().publish(new DiscordMessageDeleteEvent(
                event,
                api().getMessageChannel(event.getChannel()),
                event.getMessageIdLong()
        ));
    }

    @Subscribe
    public void onGuildMemberRoleAdd(GuildMemberRoleAddEvent event) {
        discordSRV.eventBus().publish(new DiscordMemberRoleAddEvent(
                event,
                api().getGuildMember(event.getMember()),
                event.getRoles().stream().map(role -> api().getRole(role)).collect(Collectors.toList())
        ));
    }

    @Subscribe
    public void onGuildMemberRoleRemove(GuildMemberRoleRemoveEvent event) {
        discordSRV.eventBus().publish(new DiscordMemberRoleRemoveEvent(
                event,
                api().getGuildMember(event.getMember()),
                event.getRoles().stream().map(role -> api().getRole(role)).collect(Collectors.toList())
        ));
    }

    @Subscribe
    public synchronized void onDiscordSRVReloaded(DiscordSRVReloadedEvent event) {
        closeInteractionHandlingSubscription();
        clearCachedInteractions();
        ensureInteractionHandlingSubscription();
    }

    @Subscribe
    public synchronized void onDiscordSRVShuttingDown(DiscordSRVShuttingDownEvent event) {
        closeInteractionHandlingSubscription();
        clearCachedInteractions();
    }

    @Subscribe
    public void onGenericInteractionCreate(GenericInteractionCreateEvent event) {
        ensureInteractionHandlingSubscription();
        if (discordSRV.serverType() == DiscordSRV.ServerType.SERVER
                && discordSRV.connectionConfig().messaging.enabled
                && (event instanceof GenericCommandInteractionEvent || event instanceof CommandAutoCompleteInteractionEvent)) {
            cacheInteraction(event);
            return;
        }

        processGenericInteractionCreate(event);
    }

    private void processGenericInteractionCreate(GenericInteractionCreateEvent event) {
        if (event.getChannel() == null || !event.getChannel().getType().isMessage()
                || (!(event instanceof CommandAutoCompleteInteractionEvent) && !(event instanceof IDeferrableCallback))) {
            return;
        }

        Member member = event.getMember();

        DiscordUser user = api().getUser(event.getUser());
        DiscordGuildMember guildMember = member != null ? api().getGuildMember(member) : null;
        DiscordMessageChannel channel = api().getMessageChannel(event.getMessageChannel());
        if (event instanceof CommandAutoCompleteInteractionEvent autocompleteEvent) {
            DiscordCommand command = discordSRV.discordAPI().getActiveCommand(
                    autocompleteEvent.isGuildCommand() ? event.getGuild() : null,
                    CommandType.CHAT_INPUT,
                    autocompleteEvent.getName()
            ).orElse(null);
            if (command == null) {
                return;
            }
            command = mapCommand(
                    command,
                    autocompleteEvent.getSubcommandGroup(),
                    autocompleteEvent.getSubcommandName()
            );

            String focusedOptionName = autocompleteEvent.getFocusedOption().getName();
            CommandOption option = command.getOption(focusedOptionName);
            if (delegateAutocomplete(autocompleteEvent, command, focusedOptionName)) {
                return;
            }
            DiscordCommandAutoCompleteInteractionEvent autoComplete = new DiscordCommandAutoCompleteInteractionEvent(
                    autocompleteEvent, command.getId(), user, guildMember, channel, focusedOptionName);
            discordSRV.eventBus().publish(autoComplete);

            if (option != null) {
                CommandOption.AutoCompleteHandler handler = option.getAutoCompleteHandler();
                if (handler != null) {
                    handler.autoComplete(autoComplete);
                }
            }

            List<Command.Choice> choices = new ArrayList<>();
            for (Map.Entry<String, Object> entry : autoComplete.getChoices().entrySet()) {
                String name = entry.getKey();
                Object value = entry.getValue();
                if (value instanceof String) {
                    choices.add(new Command.Choice(name, (String) value));
                } else if (value instanceof Double || value instanceof Float) {
                    choices.add(new Command.Choice(name, ((Number) value).doubleValue()));
                } else {
                    choices.add(new Command.Choice(name, ((Number) value).longValue()));
                }
            }
            autocompleteEvent.replyChoices(choices).queue();
            return;
        }

        DiscordInteractionHook hook = new DiscordInteractionHookImpl(discordSRV, ((IDeferrableCallback) event).getHook());
        Event newEvent = null;
        if (event instanceof GenericCommandInteractionEvent genericCommandEvent) {
            Guild guild = genericCommandEvent.isGuildCommand() ? event.getGuild() : null;
            String name = genericCommandEvent.getName();
            if (event instanceof MessageContextInteractionEvent) {
                DiscordCommand command = discordSRV.discordAPI()
                        .getActiveCommand(guild, CommandType.MESSAGE, name).orElse(null);
                if (command == null) {
                    return;
                }

                DiscordMessageContextInteractionEvent interactionEvent = new DiscordMessageContextInteractionEventImpl(
                        discordSRV,
                        (MessageContextInteractionEvent) event,
                        command.getId(),
                        user,
                        guildMember,
                        channel,
                        hook
                );

                newEvent = interactionEvent;
                Consumer<AbstractCommandInteractionEvent<?>> eventHandler = command.getEventHandler();
                if (eventHandler != null) {
                    eventHandler.accept(interactionEvent);
                }
            } else if (event instanceof UserContextInteractionEvent userContextInteractionEvent) {
                DiscordCommand command = discordSRV.discordAPI()
                        .getActiveCommand(guild, CommandType.USER, name).orElse(null);
                if (command == null) {
                    return;
                }

                DiscordUserContextInteractionEvent interactionEvent = new DiscordUserContextInteractionEventImpl(
                        discordSRV,
                        userContextInteractionEvent,
                        command.getId(),
                        user,
                        guildMember,
                        channel,
                        hook
                );

                newEvent = interactionEvent;
                Consumer<AbstractCommandInteractionEvent<?>> eventHandler = command.getEventHandler();
                if (eventHandler != null) {
                    eventHandler.accept(interactionEvent);
                }
            } else if (event instanceof SlashCommandInteractionEvent slashCommandInteractionEvent) {
                DiscordCommand command = discordSRV.discordAPI()
                        .getActiveCommand(guild, CommandType.CHAT_INPUT, name).orElse(null);
                if (command == null) {
                    return;
                }
                command = mapCommand(
                        command,
                        slashCommandInteractionEvent.getSubcommandGroup(),
                        slashCommandInteractionEvent.getSubcommandName()
                );

                DiscordChatInputInteractionEvent interactionEvent = new DiscordChatInputInteractionEventImpl(
                        discordSRV,
                        slashCommandInteractionEvent,
                        command.getId(),
                        user,
                        guildMember,
                        channel,
                        hook
                );

                newEvent = interactionEvent;
                Consumer<AbstractCommandInteractionEvent<?>> eventHandler = command.getEventHandler();
                if (eventHandler != null) {
                    eventHandler.accept(interactionEvent);
                }
            }
        } else if (event instanceof GenericComponentInteractionCreateEvent componentInteractionCreateEvent) {
            ComponentIdentifier identifier = ComponentIdentifier.parseFromDiscord(
                    componentInteractionCreateEvent.getComponentId());
            if (identifier == null) {
                return;
            }

            if (event instanceof ButtonInteractionEvent buttonInteractionEvent) {
                newEvent = new DiscordButtonInteractionEventImpl(
                        discordSRV,
                        buttonInteractionEvent,
                        identifier,
                        user,
                        guildMember,
                        channel,
                        hook
                );
            } else if (event instanceof GenericSelectMenuInteractionEvent<?, ?> selectMenuEvent) {
                newEvent = new DiscordSelectMenuInteractionEvent(
                        selectMenuEvent, identifier, user, guildMember, channel, hook);
            }
        } else if (event instanceof ModalInteractionEvent modalEvent) {
            ComponentIdentifier identifier = ComponentIdentifier.parseFromDiscord(
                    modalEvent.getModalId());
            if (identifier == null) {
                return;
            }

            newEvent = new DiscordModalInteractionEventImpl(discordSRV, modalEvent, identifier, user, guildMember, channel, hook);

            DiscordModal modal = api().getModalById(identifier);
            if (modal != null) {
                modal.getEventHandler().accept((DiscordModalInteractionEvent) newEvent);
            }
        }
        if (newEvent != null) {
            discordSRV.eventBus().publish(newEvent);
        }
    }

    private synchronized void ensureInteractionHandlingSubscription() {
        Messenger messenger = discordSRV.messenger();
        boolean enabled = discordSRV.serverType() == DiscordSRV.ServerType.SERVER
                && discordSRV.connectionConfig().messaging.enabled
                && messenger != null;
        if (!enabled || (interactionHandlingSubscription != null && interactionHandlingMessenger != messenger)) {
            closeInteractionHandlingSubscription();
            if (!enabled) {
                clearCachedInteractions();
                return;
            }
        }
        if (interactionHandlingSubscription == null) {
            interactionHandlingSubscription = messenger.subscribe(
                    Messenger.INTERACTION_HANDLING_REQUEST_TYPE,
                    this::handleInteractionRequest
            );
            interactionHandlingMessenger = messenger;
        }
    }

    private void closeInteractionHandlingSubscription() {
        if (interactionHandlingSubscription != null) {
            interactionHandlingSubscription.close();
            interactionHandlingSubscription = null;
        }
        interactionHandlingMessenger = null;
    }

    private void clearCachedInteractions() {
        synchronized (interactionCacheLock) {
            cachedInteractions.values().forEach(DiscordAPIEventModule::cancelExpiry);
            cachedInteractions.clear();
            pendingInteractionRequests.values().forEach(DiscordAPIEventModule::cancelExpiry);
            pendingInteractionRequests.clear();
        }
    }

    private void cacheInteraction(GenericInteractionCreateEvent event) {
        String interactionId = event.getInteraction().getId();
        CachedInteraction cached = new CachedInteraction(event, System.currentTimeMillis());
        PendingInteractionRequest pending;
        synchronized (interactionCacheLock) {
            cached.expiryTask = discordSRV.scheduler().runLater(
                    () -> {
                        synchronized (interactionCacheLock) {
                            cachedInteractions.remove(interactionId, cached);
                        }
                    },
                    CACHED_INTERACTION_TTL
            );
            CachedInteraction replaced = cachedInteractions.put(interactionId, cached);
            cancelExpiry(replaced);

            if (cachedInteractions.size() > MAX_CACHED_INTERACTIONS) {
                cachedInteractions.entrySet().stream()
                        .min(Comparator.comparingLong(entry -> entry.getValue().createdAt))
                        .ifPresent(entry -> {
                            if (cachedInteractions.remove(entry.getKey(), entry.getValue())) {
                                cancelExpiry(entry.getValue());
                            }
                        });
            }

            pending = pendingInteractionRequests.remove(interactionId);
            if (pending != null) {
                cancelExpiry(pending);
                cachedInteractions.remove(interactionId, cached);
                cancelExpiry(cached);
            }
        }

        if (pending != null) {
            processRequestedInteraction(interactionId, cached);
        }
    }

    private void handleInteractionRequest(MessagingMessage message) {
        Messenger messenger = discordSRV.messenger();
        if (messenger == null || messenger != interactionHandlingMessenger
                || !discordSRV.connectionConfig().messaging.enabled
                || !messenger.isProxySource(message.source())) {
            discordSRV.logger().warning("Ignoring interaction handling request from unexpected server " + message.source());
            return;
        }

        CachedInteraction cached;
        synchronized (interactionCacheLock) {
            cached = cachedInteractions.remove(message.payload());
            if (cached == null) {
                PendingInteractionRequest pending = new PendingInteractionRequest(System.currentTimeMillis());
                pending.expiryTask = discordSRV.scheduler().runLater(
                        () -> {
                            synchronized (interactionCacheLock) {
                                pendingInteractionRequests.remove(message.payload(), pending);
                            }
                        },
                        CACHED_INTERACTION_TTL
                );
                PendingInteractionRequest replaced = pendingInteractionRequests.putIfAbsent(message.payload(), pending);
                if (replaced != null) {
                    cancelExpiry(pending);
                } else if (pendingInteractionRequests.size() > MAX_CACHED_INTERACTIONS) {
                    pendingInteractionRequests.entrySet().stream()
                            .min(Comparator.comparingLong(entry -> entry.getValue().createdAt))
                            .ifPresent(entry -> {
                                if (pendingInteractionRequests.remove(entry.getKey(), entry.getValue())) {
                                    cancelExpiry(entry.getValue());
                                }
                            });
                }
                messenger.messagingLogger().debug("Waiting for cached interaction " + message.payload());
                return;
            }
            cancelExpiry(cached);
        }

        processRequestedInteraction(message.payload(), cached);
    }

    private void processRequestedInteraction(String interactionId, CachedInteraction cached) {
        try {
            processGenericInteractionCreate(cached.event);
        } catch (RuntimeException e) {
            discordSRV.logger().error("Failed to replay Discord interaction " + interactionId, e);
        }
    }

    private boolean delegateAutocomplete(
            CommandAutoCompleteInteractionEvent event,
            DiscordCommand command,
            String focusedOptionName
    ) {
        if (discordSRV.serverType() != DiscordSRV.ServerType.PROXY
                || !discordSRV.connectionConfig().messaging.enabled) {
            return false;
        }

        Messenger messenger = discordSRV.messenger();
        if (messenger == null) {
            return false;
        }

        OptionMapping serverOption = event.getOption(CombinedCommand.BACKEND_SERVER_LABEL);
        if (CombinedCommand.BACKEND_SERVER_LABEL.equals(focusedOptionName)) {
            return false;
        }
        if (serverOption == null || serverOption.getAsString().isBlank()) {
            return false;
        }

        String handlerId = DiscordCommandRegistry.autocompleteHandlerId(command, focusedOptionName);
        String backend = serverOption.getAsString();
        if (!messenger.backendServers().contains(backend)
                || !messenger.backendAutocompleteHandlers(backend).contains(handlerId)) {
            return false;
        }

        try {
            messenger.requestInteractionHandling(backend, event.getInteraction().getId());
        } catch (RuntimeException e) {
            messenger.messagingLogger().error("Failed to delegate autocomplete interaction to backend " + backend, e);
            event.replyChoices(Collections.emptyList()).queue();
        }
        return true;
    }

    private static void cancelExpiry(CachedInteraction cached) {
        if (cached != null && cached.expiryTask != null) {
            cached.expiryTask.cancel(false);
        }
    }

    private static void cancelExpiry(PendingInteractionRequest pending) {
        if (pending != null && pending.expiryTask != null) {
            pending.expiryTask.cancel(false);
        }
    }

    private static final class CachedInteraction {
        private final GenericInteractionCreateEvent event;
        private final long createdAt;
        private Future<?> expiryTask;

        private CachedInteraction(GenericInteractionCreateEvent event, long createdAt) {
            this.event = event;
            this.createdAt = createdAt;
        }
    }

    private static final class PendingInteractionRequest {
        private final long createdAt;
        private Future<?> expiryTask;

        private PendingInteractionRequest(long createdAt) {
            this.createdAt = createdAt;
        }
    }

    private DiscordCommand mapCommand(DiscordCommand command, String subCommandGroupName, String subCommandName) {
        if (subCommandGroupName != null) {
            for (SubCommandGroup group : command.getSubCommandGroups()) {
                if (group.getName().equals(subCommandGroupName)) {
                    for (DiscordCommand subCommand : group.getCommands()) {
                        if (subCommand.getName().equals(subCommandName)) {
                            command = subCommand;
                            break;
                        }
                    }
                    break;
                }
            }
        } else if (subCommandName != null) {
            for (DiscordCommand subCommand : command.getSubCommands()) {
                if (subCommandName.equals(subCommand.getName())) {
                    command = subCommand;
                    break;
                }
            }
        }
        return command;
    }
}
