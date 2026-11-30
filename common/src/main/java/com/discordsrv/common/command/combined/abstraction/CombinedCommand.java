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

package com.discordsrv.common.command.combined.abstraction;

import com.discordsrv.api.discord.entity.interaction.command.CommandOption;
import com.discordsrv.api.events.discord.interaction.command.DiscordChatInputInteractionEvent;
import com.discordsrv.common.DiscordSRV;
import com.discordsrv.common.command.game.abstraction.command.GameCommand;
import com.discordsrv.common.command.game.abstraction.command.GameCommandArguments;
import com.discordsrv.common.command.game.abstraction.command.GameCommandExecutor;
import com.discordsrv.common.command.game.abstraction.command.GameCommandSuggester;
import com.discordsrv.common.command.game.abstraction.sender.ICommandSender;
import com.discordsrv.common.core.messaging.Messenger;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public abstract class CombinedCommand
        implements
        GameCommandExecutor,
        GameCommandSuggester,
        Consumer<DiscordChatInputInteractionEvent>
{

    public static final String BACKEND_SERVER_LABEL = "server";

    protected final DiscordSRV discordSRV;

    public CombinedCommand(DiscordSRV discordSRV) {
        this.discordSRV = discordSRV;
    }

    @Override
    public void execute(ICommandSender sender, GameCommandArguments arguments, GameCommand command, String rootAlias) {
        execute(new GameCommandExecution(discordSRV, sender, arguments, command));
    }

    @Override
    public void accept(DiscordChatInputInteractionEvent event) {
        execute(new DiscordCommandExecution(discordSRV, event));
    }

    public abstract void execute(CommandExecution execution);

    protected final CommandOption backendServerOption() {
        if (discordSRV.serverType() != DiscordSRV.ServerType.PROXY || !discordSRV.connectionConfig().messaging.enabled) {
            return null;
        }

        CommandOption.Builder option = CommandOption.builder(CommandOption.Type.STRING, BACKEND_SERVER_LABEL, "")
                .addDescriptionTranslations(discordSRV.getAllTranslations(config -> config.backendServerCommandParameterDescription.content()));
        option.setAutoCompleteHandler(event -> {
            Messenger messenger = discordSRV.messenger();
            if (messenger == null) {
                return;
            }
            String input = event.getOption(BACKEND_SERVER_LABEL);
            String filter = input == null ? "" : input.toLowerCase(Locale.ROOT);
            messenger.backendServers().stream()
                    .filter(server -> server.toLowerCase(Locale.ROOT).startsWith(filter))
                    .sorted(Comparator.naturalOrder())
                    .limit(25)
                    .forEach(server -> event.addChoice(server, server));
        });
        return option.setRequired(false).build();
    }

    protected final boolean executeOnBackend(CommandExecution generalExecution, String targetServer) {
        if (generalExecution instanceof GameCommandExecution) return false;

        DiscordCommandExecution execution = (DiscordCommandExecution) generalExecution;
        if (discordSRV.serverType() != DiscordSRV.ServerType.PROXY || targetServer == null || targetServer.isBlank()) {
            return false;
        }

        Messenger messenger = discordSRV.messenger();
        if (messenger == null || !messenger.backendServers().contains(targetServer)) {
            execution.send(new Text("Backend server is not currently available: " + targetServer));
            return true;
        }

        try {
            messenger.requestInteractionHandling(targetServer, execution.interactionId());
        } catch (RuntimeException e) {
            discordSRV.logger().error("Failed to request interaction handling on backend server " + targetServer, e);
            execution.send(new Text("Failed to delegate the command to backend server " + targetServer));
        }
        return true;
    }

    @Override
    public List<String> suggestValues(ICommandSender sender, GameCommandArguments previousArguments, String currentInput) {
        return suggest(new GameCommandExecution(discordSRV, sender, previousArguments, null), currentInput);
    }

    /**
     * Only for Minecraft command suggestions.
     */
    public List<String> suggest(CommandExecution execution, @NotNull String input) {
        return Collections.emptyList();
    }
}
