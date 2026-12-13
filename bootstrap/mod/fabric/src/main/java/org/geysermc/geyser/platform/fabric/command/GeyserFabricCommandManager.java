/*
 * Copyright (c) 2024 Incendo
 * Copyright (c) 2026 GeyserMC
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.geysermc.geyser.platform.fabric.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.incendo.cloud.Command;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.SenderMapper;
import org.incendo.cloud.SenderMapperHolder;
import org.incendo.cloud.brigadier.BrigadierManagerHolder;
import org.incendo.cloud.brigadier.CloudBrigadierCommand;
import org.incendo.cloud.brigadier.CloudBrigadierManager;
import org.incendo.cloud.brigadier.suggestion.TooltipSuggestion;
import org.incendo.cloud.execution.ExecutionCoordinator;
import org.incendo.cloud.internal.CommandRegistrationHandler;
import org.incendo.cloud.suggestion.SuggestionFactory;

import java.util.Set;
import java.util.Map;
import java.util.IdentityHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import static org.incendo.cloud.brigadier.util.BrigadierUtil.buildRedirect;

/**
 * Binds Cloud commands to Fabric without the pre-26.4 shared suggestion source.
 * Registration and permission handling are adapted from Incendo's MIT-licensed
 * cloud-minecraft-modded Fabric command managers (revision f0000cae46482292fed08c696c06b535e1b6e7a7).
 */
public final class GeyserFabricCommandManager<C> extends CommandManager<C>
    implements BrigadierManagerHolder<C, CommandSourceStack>, SenderMapperHolder<CommandSourceStack, C> {
    private final SenderMapper<CommandSourceStack, C> senderMapper;
    private final CloudBrigadierManager<C, CommandSourceStack> brigadierManager;
    private final SuggestionFactory<C, ? extends TooltipSuggestion> suggestionFactory;

    public GeyserFabricCommandManager(ExecutionCoordinator<C> coordinator, SenderMapper<CommandSourceStack, C> senderMapper) {
        this(coordinator, senderMapper, new RegistrationHandler<>());
    }

    private GeyserFabricCommandManager(ExecutionCoordinator<C> coordinator, SenderMapper<CommandSourceStack, C> senderMapper,
                                       RegistrationHandler<C> registrationHandler) {
        super(coordinator, registrationHandler);
        this.senderMapper = senderMapper;
        this.suggestionFactory = super.suggestionFactory().mapped(TooltipSuggestion::tooltipSuggestion);
        this.brigadierManager = new CloudBrigadierManager<>(this, senderMapper);

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
            lockRegistration();
            for (Command<C> command : registrationHandler.commands) {
                var component = command.rootComponent();
                CommandNode<CommandSourceStack> node = brigadierManager.literalBrigadierNodeFactory().createNode(
                    component.name(), command, new CloudBrigadierCommand<>(this, brigadierManager));
                node = nativeNode(node);
                dispatcher.getRoot().addChild(node);
                for (String alias : component.alternativeAliases()) {
                    dispatcher.getRoot().addChild(buildRedirect(alias, node));
                }
            }
        });
    }

    private static <T> ArgumentType<T> nativeArgument(ArgumentType<T> argument) {
        ArgumentType<?> converted = switch (argument) {
            case StringArgumentType string -> switch (string.getType()) {
                case SINGLE_WORD -> StringArgument.word();
                case QUOTABLE_PHRASE -> StringArgument.string();
                case GREEDY_PHRASE -> StringArgument.greedyString();
            };
            case IntegerArgumentType integer -> IntegerArgument.integer(integer.getMinimum(), integer.getMaximum());
            case LongArgumentType number -> LongArgument.longArg(number.getMinimum(), number.getMaximum());
            case FloatArgumentType number -> FloatArgument.floatArg(number.getMinimum(), number.getMaximum());
            case DoubleArgumentType number -> DoubleArgument.doubleArg(number.getMinimum(), number.getMaximum());
            case BoolArgumentType ignored -> BooleanArgument.bool();
            case SerializableArgument.BrigadierWrapper<?> ignored -> argument;
            default -> throw new IllegalArgumentException("Unsupported command argument: " + argument);
        };
        @SuppressWarnings("unchecked")
        ArgumentType<T> result = (ArgumentType<T>) converted;
        return result;
    }

    private static CommandNode<CommandSourceStack> nativeNode(CommandNode<CommandSourceStack> node) {
        return nativeNode(node, new IdentityHashMap<>());
    }

    private static CommandNode<CommandSourceStack> nativeNode(CommandNode<CommandSourceStack> node,
                                                              Map<CommandNode<CommandSourceStack>, CommandNode<CommandSourceStack>> converted) {
        CommandNode<CommandSourceStack> existing = converted.get(node);
        if (existing != null) {
            return existing;
        }
        ArgumentBuilder<CommandSourceStack, ?> builder;
        if (node instanceof ArgumentCommandNode<CommandSourceStack, ?> argument) {
            var nativeBuilder = RequiredArgumentBuilder.<CommandSourceStack, Object>argument(
                argument.getName(), nativeArgument(castArgument(argument.getType())));
            var suggestions = argument.getCustomSuggestions();
            if (suggestions != null) {
                ServerOnlyCustomSuggestion serverSuggestions = (server, context, output) -> {
                    CommandSourceStack source = context.getSource().entity() instanceof ServerPlayer player
                        ? player.createCommandSourceStack() : server.createCommandSourceStack();
                    source = source.withPermission(context.getSource().permissions())
                        .withPosition(context.getSource().position());
                    return suggestions.getSuggestions(copySource(context, source), output);
                };
                nativeBuilder.suggests(serverSuggestions.toBrigadier());
            }
            nativeBuilder.executes(argument.getCommand());
            builder = nativeBuilder;
        } else {
            builder = node.createBuilder();
        }
        builder.requires(nativeRequirement(node.getRequirement()));
        if (node.getRedirect() != null) {
            builder.forward(nativeNode(node.getRedirect(), converted), node.getRedirectModifier(), node.isFork());
        }
        CommandNode<CommandSourceStack> result = builder.build();
        converted.put(node, result);
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            result.addChild(nativeNode(child, converted));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static ArgumentType<Object> castArgument(ArgumentType<?> argument) {
        return (ArgumentType<Object>) argument;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Predicate<CommandSourceStack> nativeRequirement(Predicate<CommandSourceStack> requirement) {
        // Fabric carries the original source through execution, parsing, and suggestion contexts.
        return (Predicate) PermissionPredicates.custom(context -> {
            CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
            return source != null && requirement.test(source);
        }, false);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static CommandContext<CommandSourceStack> copySource(CommandContext<?> context, CommandSourceStack source) {
        return ((CommandContext) context).copyFor(source);
    }

    @Override
    public boolean hasPermission(@NonNull C sender, @NonNull String permission) {
        if (permission.isEmpty()) {
            return true;
        }
        CommandSourceStack source = senderMapper.reverse(sender);
        if (source.getServer() == null) {
            return false;
        }
        if (FabricLoader.getInstance().isModLoaded("fabric-permissions-api-v0")) {
            return Permissions.check(source, permission, source.getServer().operatorUserPermissions().level());
        }
        return source.permissions().hasPermission(
            new Permission.HasCommandLevel(source.getServer().operatorUserPermissions().level()));
    }

    @Override
    public @NonNull SenderMapper<CommandSourceStack, C> senderMapper() {
        return senderMapper;
    }

    @Override
    public @NonNull SuggestionFactory<C, ? extends TooltipSuggestion> suggestionFactory() {
        return suggestionFactory;
    }

    @Override
    public boolean hasBrigadierManager() {
        return true;
    }

    @Override
    public @NonNull CloudBrigadierManager<C, CommandSourceStack> brigadierManager() {
        return brigadierManager;
    }

    private static final class RegistrationHandler<C> implements CommandRegistrationHandler<C> {
        private final Set<Command<C>> commands = ConcurrentHashMap.newKeySet();

        @Override
        public boolean registerCommand(@NonNull Command<C> command) {
            return commands.add(command);
        }
    }
}
