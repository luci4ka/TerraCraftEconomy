package ru.terracraft.economy.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import ru.terracraft.economy.TerrEconomyPlugin;
import ru.terracraft.economy.lang.LangKey;
import ru.terracraft.economy.lang.LangManager;
import ru.terracraft.economy.util.Amounts;
import ru.terracraft.economy.util.PlayerResolver;
import ru.terracraft.economy.util.Schedulers;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class TerrEcoAdminCommandNode {

    private static final String ADMIN_PERMISSION = "terracraft.economy.admin";

    private final TerrEconomyPlugin plugin;

    public TerrEcoAdminCommandNode(TerrEconomyPlugin plugin) {
        this.plugin = plugin;
    }

    public void register(Commands commands) {
        LiteralArgumentBuilder<CommandSourceStack> eco = Commands.literal("eco")
                .requires(src -> src.getSender().hasPermission(ADMIN_PERMISSION))
                .then(buildAmountSub("give", this::give))
                .then(buildAmountSub("take", this::take))
                .then(buildAmountSub("set", this::set))
                .then(buildReset())
                .then(buildCleanup())
                .then(buildReload());

        commands.register(eco.build(), "eco");
    }

    private interface AmountHandler {
        int handle(CommandContext<CommandSourceStack> ctx, CommandSender sender,
                   OfflinePlayer target, BigDecimal value);
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAmountSub(String name, AmountHandler handler) {
        return Commands.literal(name)
                .requires(src -> src.getSender().hasPermission(ADMIN_PERMISSION))
                .then(Commands.argument("target", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            plugin.onlineNames().forEach(builder::suggest);
                            return builder.buildFuture();
                        })
                        .then(Commands.argument("amount", StringArgumentType.word())
                                .suggests((ctx, builder) -> {
                                    Amounts.suggestions().forEach(builder::suggest);
                                    return builder.buildFuture();
                                })
                                .executes(ctx -> {
                                    CommandSender sender = ctx.getSource().getSender();
                                    String targetName = StringArgumentType.getString(ctx, "target");
                                    OfflinePlayer target = PlayerResolver.resolve(targetName);
                                    if (target == null) {
                                        send(sender, LangKey.GENERAL_PLAYER_NOT_FOUND, Map.of("target", targetName));
                                        return 0;
                                    }
                                    Optional<BigDecimal> parsed = Amounts.parse(
                                            StringArgumentType.getString(ctx, "amount"),
                                            plugin.getPluginConfig().economy.fractionalDigits);
                                    if (parsed.isEmpty()) {
                                        send(sender, LangKey.GENERAL_INVALID_AMOUNT, null);
                                        return 0;
                                    }
                                    BigDecimal value = parsed.get();
                                    if (value.signum() <= 0) {
                                        send(sender, value.signum() == 0
                                                ? LangKey.GENERAL_INVALID_AMOUNT
                                                : LangKey.GENERAL_NEGATIVE_AMOUNT, null);
                                        return 0;
                                    }
                                    if (value.compareTo(plugin.getPluginConfig().economy.maxBalance) > 0) {
                                        send(sender, LangKey.GENERAL_INVALID_AMOUNT, null);
                                        return 0;
                                    }
                                    return handler.handle(ctx, sender, target, value);
                                })));
    }

    private int give(CommandContext<CommandSourceStack> ctx, CommandSender sender,
                     OfflinePlayer target, BigDecimal value) {
        BigDecimal newBalance = plugin.getEconomyService().deposit(target.getUniqueId(), value);
        logAdminAction(sender, target, "GIVE", value);
        Map<String, String> vars = new HashMap<>();
        vars.put("target", displayName(target));
        vars.put("amount", value.toPlainString());
        vars.put("balance", newBalance.toPlainString());
        send(sender, LangKey.ECO_GIVE, vars);
        return 1;
    }

    private int take(CommandContext<CommandSourceStack> ctx, CommandSender sender,
                     OfflinePlayer target, BigDecimal value) {
        BigDecimal newBalance = plugin.getEconomyService().withdraw(target.getUniqueId(), value);
        if (newBalance == null) {
            BigDecimal current = plugin.getEconomyService().getBalance(target.getUniqueId());
            send(sender, LangKey.ECO_TAKE_INSUFFICIENT, Map.of("balance", current.toPlainString()));
            return 0;
        }
        logAdminAction(sender, target, "TAKE", value);
        Map<String, String> vars = new HashMap<>();
        vars.put("target", displayName(target));
        vars.put("amount", value.toPlainString());
        vars.put("balance", newBalance.toPlainString());
        send(sender, LangKey.ECO_TAKE, vars);
        return 1;
    }

    private int set(CommandContext<CommandSourceStack> ctx, CommandSender sender,
                    OfflinePlayer target, BigDecimal value) {
        BigDecimal newBalance = plugin.getEconomyService().set(target.getUniqueId(), value);
        logAdminAction(sender, target, "SET", value);
        Map<String, String> vars = new HashMap<>();
        vars.put("target", displayName(target));
        vars.put("amount", value.toPlainString());
        vars.put("balance", newBalance.toPlainString());
        send(sender, LangKey.ECO_SET, vars);
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildReset() {
        return Commands.literal("reset")
                .requires(src -> src.getSender().hasPermission(ADMIN_PERMISSION))
                .then(Commands.argument("target", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            plugin.onlineNames().forEach(builder::suggest);
                            return builder.buildFuture();
                        })
                        .executes(ctx -> {
                            CommandSender sender = ctx.getSource().getSender();
                            String targetName = StringArgumentType.getString(ctx, "target");
                            OfflinePlayer target = PlayerResolver.resolve(targetName);
                            if (target == null) {
                                send(sender, LangKey.GENERAL_PLAYER_NOT_FOUND, Map.of("target", targetName));
                                return 0;
                            }
                            var cfg = plugin.getPluginConfig().economy;
                            BigDecimal resetValue = cfg.giveStartingBalance ? cfg.startingBalance : BigDecimal.ZERO;
                            plugin.getEconomyService().set(target.getUniqueId(), resetValue);
                            logAdminAction(sender, target, "RESET", resetValue);
                            send(sender, LangKey.ECO_RESET, Map.of("target", displayName(target)));
                            return 1;
                        }));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildCleanup() {
        return Commands.literal("cleanup")
                .requires(src -> src.getSender().hasPermission(ADMIN_PERMISSION))
                .then(Commands.argument("days", IntegerArgumentType.integer(1))
                        .executes(ctx -> {
                            CommandSender sender = ctx.getSource().getSender();
                            int days = IntegerArgumentType.getInteger(ctx, "days");
                            plugin.getPlayerRepository().deleteInactiveAccountsAsync(days)
                                    .thenAccept(removed -> Schedulers.runFor(plugin, sender, () ->
                                            send(sender, LangKey.ECO_CLEANUP,
                                                    Map.of("count", String.valueOf(removed)))));
                            return 1;
                        }));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildReload() {
        return Commands.literal("reload")
                .requires(src -> src.getSender().hasPermission(ADMIN_PERMISSION))
                .executes(ctx -> {
                    CommandSender sender = ctx.getSource().getSender();
                    plugin.reloadPlugin();
                    send(sender, LangKey.GENERAL_RELOADED, null);
                    return 1;
                });
    }

    private String displayName(OfflinePlayer target) {
        String name = target.getName();
        return name != null ? name : target.getUniqueId().toString();
    }

    private void logAdminAction(CommandSender sender, OfflinePlayer target, String op, BigDecimal amount) {
        plugin.getSLF4JLogger().info("Admin {} выполнил ECO_{} для {} ({}) на сумму {}",
                sender.getName(), op, displayName(target), target.getUniqueId(), amount.toPlainString());
        var actor = sender instanceof Player p ? p.getUniqueId() : null;
        String type = "ADMIN_" + op;
        boolean outgoing = "TAKE".equals(op);
        plugin.getPlayerRepository().logTransactionAsync(
                actor,
                outgoing ? target.getUniqueId() : null,
                outgoing ? null : target.getUniqueId(),
                amount, type);
    }

    private void send(CommandSender sender, LangKey key, Map<String, String> placeholders) {
        if (sender instanceof Player player) {
            sender.sendMessage(plugin.getLangManager().msg(player, key, placeholders));
        } else {
            LangManager lang = plugin.getLangManager();
            sender.sendMessage(lang.msg(key, placeholders));
        }
    }
}
