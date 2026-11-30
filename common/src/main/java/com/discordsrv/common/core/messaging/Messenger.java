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

package com.discordsrv.common.core.messaging;

import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.core.logging.Logger;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.function.Consumer;

@Blocking
public interface Messenger {

    String BROADCAST_RECIPIENT = "*";
    String PROXY_HEARTBEAT_TYPE = "discordsrv:proxy-heartbeat";
    String BACKEND_HEARTBEAT_TYPE = "discordsrv:backend-heartbeat";
    String INTERACTION_HANDLING_REQUEST_TYPE = "discordsrv:interaction-handling-request";
    Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    Duration HEARTBEAT_EXPIRY = Duration.ofSeconds(45);

    DiscordSRV discordSRV();

    Logger messagingLogger();

    State messengerState();

    void publishMessage(@NotNull MessagingMessage message);

    default @NotNull String serverId() {
        return discordSRV().connectionConfig().messaging.serverId;
    }

    default void initializeMessenger() {
        State state = messengerState();
        if (!discordSRV().connectionConfig().messaging.enabled) {
            return;
        }
        if (state.proxyAvailabilityTask != null) {
            throw new IllegalStateException("Messenger is already initialized");
        }

        if (discordSRV().serverType() == DiscordSRV.ServerType.PROXY) {
            sendProxyHeartbeat();
            state.proxyHeartbeatTask = discordSRV().scheduler().runAtFixedRate(
                    this::sendProxyHeartbeat,
                    HEARTBEAT_INTERVAL,
                    HEARTBEAT_INTERVAL
            );
        } else {
            sendBackendHeartbeat();
            state.backendHeartbeatTask = discordSRV().scheduler().runAtFixedRate(
                    this::sendBackendHeartbeat,
                    HEARTBEAT_INTERVAL,
                    HEARTBEAT_INTERVAL
            );
        }
        state.proxyAvailabilityTask = discordSRV().scheduler().runAtFixedRate(
                this::updateProxyAvailability,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1)
        );
    }

    default @NotNull MessagingMessage send(@NotNull String recipient, @NotNull String type, @NotNull String payload) {
        if (!discordSRV().connectionConfig().messaging.enabled) {
            throw new IllegalStateException("Messaging is disabled");
        }
        requireMessageField(recipient, "recipient");
        requireMessageField(type, "type");
        Objects.requireNonNull(payload, "payload");
        if (recipient.length() > 128 || type.length() > 128) {
            throw new IllegalArgumentException("Messaging recipient and type must not exceed 128 characters");
        }

        MessagingMessage message = new MessagingMessage(
                UUID.randomUUID(),
                serverId(),
                recipient,
                type,
                payload,
                System.currentTimeMillis()
        );
        publishMessage(message);
        return message;
    }

    /**
     * Receives messages addressed to this server or broadcast messages of the given type.
     * Handlers are called asynchronously.
     */
    default @NotNull MessageSubscription subscribe(@NotNull String type, @NotNull MessageHandler handler) {
        if (!discordSRV().connectionConfig().messaging.enabled) {
            throw new IllegalStateException("Messaging is disabled");
        }
        requireMessageField(type, "type");
        Objects.requireNonNull(handler, "handler");
        if (type.length() > 128) {
            throw new IllegalArgumentException("Messaging type must not exceed 128 characters");
        }
        SubscriptionEntry entry = new SubscriptionEntry(type, handler);
        messengerState().messageSubscriptions.add(entry);
        return () -> messengerState().messageSubscriptions.remove(entry);
    }

    default void receive(@NotNull MessagingMessage message) {
        Objects.requireNonNull(message, "message");
        State state = messengerState();
        if (PROXY_HEARTBEAT_TYPE.equals(message.type())) {
            if (discordSRV().serverType() == DiscordSRV.ServerType.SERVER && !serverId().equals(message.source())) {
                state.lastProxyHeartbeat = System.currentTimeMillis();
                state.proxyServerId = message.source();
                updateProxyAvailability();
            }
            return;
        }
        if (BACKEND_HEARTBEAT_TYPE.equals(message.type())) {
            if (discordSRV().serverType() == DiscordSRV.ServerType.PROXY
                    && BROADCAST_RECIPIENT.equals(message.recipient())
                    && !serverId().equals(message.source())
                    && !message.source().isBlank()) {
                state.backendHeartbeats.put(message.source(), System.currentTimeMillis());
                state.backendAutocompleteHandlers.put(message.source(), deserializeBackendHeartbeat(message));
            }
            return;
        }

        if (!BROADCAST_RECIPIENT.equals(message.recipient()) && !serverId().equals(message.recipient())) {
            return;
        }
        for (SubscriptionEntry subscription : state.messageSubscriptions) {
            if (subscription.type().equals(message.type())) {
                try {
                    subscription.handler().onMessage(message);
                } catch (RuntimeException e) {
                    messagingLogger().error("A messaging handler failed for message type " + message.type(), e);
                }
            }
        }
    }

    default @NotNull Set<String> backendServers() {
        if (discordSRV().serverType() != DiscordSRV.ServerType.PROXY) {
            return Set.of();
        }
        long cutoff = System.currentTimeMillis() - HEARTBEAT_EXPIRY.toMillis();
        State state = messengerState();
        state.backendHeartbeats.entrySet().removeIf(entry -> {
            if (entry.getValue() < cutoff) {
                state.backendAutocompleteHandlers.remove(entry.getKey());
                return true;
            }
            return false;
        });
        return Set.copyOf(state.backendHeartbeats.keySet());
    }

    default @NotNull Set<String> backendAutocompleteHandlers(@NotNull String recipient) {
        if (discordSRV().serverType() != DiscordSRV.ServerType.PROXY) {
            return Set.of();
        }
        if (!backendServers().contains(recipient)) {
            return Set.of();
        }
        return messengerState().backendAutocompleteHandlers.getOrDefault(recipient, Set.of());
    }

    default void updateBackendAutocompleteHandlers(@NotNull Set<String> handlers) {
        if (discordSRV().serverType() != DiscordSRV.ServerType.SERVER) {
            return;
        }
        State state = messengerState();
        state.localAutocompleteHandlers = Set.copyOf(handlers);
        sendBackendHeartbeat();
    }

    default void requestInteractionHandling(@NotNull String recipient, @NotNull String interactionId) {
        if (discordSRV().serverType() != DiscordSRV.ServerType.PROXY) {
            throw new IllegalStateException("Only a proxy can delegate interaction handling");
        }
        if (!backendServers().contains(recipient)) {
            throw new IllegalArgumentException("Backend server is not currently available: " + recipient);
        }
        requireMessageField(interactionId, "interactionId");
        send(recipient, INTERACTION_HANDLING_REQUEST_TYPE, interactionId);
    }

    default boolean isProxySource(@NotNull String source) {
        State state = messengerState();
        return discordSRV().serverType() == DiscordSRV.ServerType.SERVER
                && source.equals(state.proxyServerId)
                && System.currentTimeMillis() - state.lastProxyHeartbeat < HEARTBEAT_EXPIRY.toMillis();
    }

    default void closeMessenger() {
        State state = messengerState();
        if (state.proxyHeartbeatTask != null) {
            state.proxyHeartbeatTask.cancel(false);
            state.proxyHeartbeatTask = null;
        }
        if (state.backendHeartbeatTask != null) {
            state.backendHeartbeatTask.cancel(false);
            state.backendHeartbeatTask = null;
        }
        if (state.proxyAvailabilityTask != null) {
            state.proxyAvailabilityTask.cancel(false);
            state.proxyAvailabilityTask = null;
        }
        state.proxyAvailable = false;
        state.backendHeartbeats.clear();
        state.backendAutocompleteHandlers.clear();
        state.messageSubscriptions.clear();
        state.proxyAvailabilityListeners.clear();
    }

    private void sendProxyHeartbeat() {
        try {
            send(BROADCAST_RECIPIENT, PROXY_HEARTBEAT_TYPE, "");
        } catch (RuntimeException e) {
            messagingLogger().error("Failed to publish proxy presence over messaging", e);
        }
    }

    private void sendBackendHeartbeat() {
        try {
            String payload = discordSRV().json().writeValueAsString(
                    new BackendHeartbeat(messengerState().localAutocompleteHandlers)
            );
            send(BROADCAST_RECIPIENT, BACKEND_HEARTBEAT_TYPE, payload);
        } catch (RuntimeException e) {
            messagingLogger().error("Failed to publish backend presence over messaging", e);
        } catch (JsonProcessingException e) {
            messagingLogger().error("Failed to serialize backend autocomplete handlers", e);
        }
    }

    private Set<String> deserializeBackendHeartbeat(MessagingMessage message) {
        if (message.payload().isBlank()) {
            return Set.of();
        }
        try {
            BackendHeartbeat heartbeat = discordSRV().json().readValue(message.payload(), BackendHeartbeat.class);
            return heartbeat.autocompleteHandlers() == null ? Set.of() : Set.copyOf(heartbeat.autocompleteHandlers());
        } catch (Exception e) {
            messagingLogger().error("Failed to deserialize backend autocomplete handlers from " + message.source(), e);
            return Set.of();
        }
    }

    private void updateProxyAvailability() {
        State state = messengerState();
        boolean available = discordSRV().connectionConfig().messaging.enabled
                && (discordSRV().serverType() == DiscordSRV.ServerType.PROXY
                || System.currentTimeMillis() - state.lastProxyHeartbeat < HEARTBEAT_EXPIRY.toMillis());
        if (state.proxyAvailable == available) {
            return;
        }
        state.proxyAvailable = available;
        for (Consumer<Boolean> listener : state.proxyAvailabilityListeners) {
            try {
                listener.accept(available);
            } catch (RuntimeException e) {
                messagingLogger().error("A proxy-availability listener failed", e);
            }
        }
    }

    private static void requireMessageField(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException("Messaging " + name + " must not be blank");
        }
    }

    final class State {
        final List<SubscriptionEntry> messageSubscriptions = new CopyOnWriteArrayList<>();
        final List<Consumer<Boolean>> proxyAvailabilityListeners = new CopyOnWriteArrayList<>();
        final ConcurrentHashMap<String, Long> backendHeartbeats = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Set<String>> backendAutocompleteHandlers = new ConcurrentHashMap<>();
        volatile Set<String> localAutocompleteHandlers = Set.of();
        Future<?> proxyHeartbeatTask;
        Future<?> backendHeartbeatTask;
        Future<?> proxyAvailabilityTask;
        volatile long lastProxyHeartbeat;
        volatile String proxyServerId;
        volatile boolean proxyAvailable;
    }

    record SubscriptionEntry(String type, MessageHandler handler) {}

    record BackendHeartbeat(Set<String> autocompleteHandlers) {}
}
