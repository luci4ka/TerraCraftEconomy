package ru.terracraft.economy.command;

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
import ru.terracraft.economy.util.NotificationManager;
import ru.terracraft.economy.util.PlayerResolver;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public class BalanceCommandNode {

    private static final String PERM_OTHERS = "terracraft.economy.balance.others";

    private final TerrEconomyPlugin plugin;

    public BalanceCommandNode(TerrEconomyPlugin plugin) {
        this.plugin = plugin;
    }

    public void register(Commands commands) {
        LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("balance")
                .executes(ctx -> showSelf(ctx))
                .then(Commands.argument("target", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            plugin.onlineNames().forEach(builder::suggest);
                            return builder.buildFuture();
                        })
                        .executes(this::showOther));

        commands.register(node.build(), "balance", List.of("bal", "money"));
    }

    private int showSelf(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(lang().msg(LangKey.GENERAL_ONLY_PLAYERS));
            return 0;
        }
        if (!tryAcquireCooldown(player)) return 0;

        BigDecimal balance = plugin.getEconomyService().getBalance(player.getUniqueId());
        plugin.getNotifier().showSelfBalance(player, balance);
        return 1;
    }

    private int showOther(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player viewer)) {
            sender.sendMessage(lang().msg(LangKey.GENERAL_ONLY_PLAYERS));
            return 0;
        }
        if (!tryAcquireCooldown(viewer)) return 0;

        if (!viewer.hasPermission(PERM_OTHERS)) {
            viewer.sendMessage(lang().msg(viewer, LangKey.GENERAL_NO_PERMISSION));
            return 0;
        }

        String targetName = StringArgumentType.getString(ctx, "target");
        OfflinePlayer target = PlayerResolver.resolve(targetName);
        if (target == null) {
            viewer.sendMessage(lang().msg(viewer, LangKey.GENERAL_PLAYER_NOT_FOUND,
                    Map.of("target", targetName)));
            return 0;
        }

        BigDecimal balance = plugin.getEconomyService().getBalance(target.getUniqueId());
        NotificationManager notifier = plugin.getNotifier();

        if (target.getUniqueId().equals(viewer.getUniqueId())) {
            notifier.showSelfBalance(viewer, balance);
            return 1;
        }

        String displayName = target.getName() != null ? target.getName() : targetName;
        notifier.showOtherBalance(viewer, displayName, balance);
        return 1;
    }

    private boolean tryAcquireCooldown(Player player) {
        long cooldownMs = plugin.getPluginConfig().rateLimit.balanceCooldownMs;
        if (plugin.getCooldownManager().tryAcquire(player.getUniqueId(), "balance", cooldownMs)) {
            return true;
        }
        long remaining = plugin.getCooldownManager().remaining(player.getUniqueId(), "balance");
        player.sendMessage(lang().msg(player, LangKey.GENERAL_RATE_LIMIT,
                Map.of("seconds", String.valueOf(Math.max(1, remaining / 1000)))));
        return false;
    }

    private LangManager lang() {
        return plugin.getLangManager();
    }
}
