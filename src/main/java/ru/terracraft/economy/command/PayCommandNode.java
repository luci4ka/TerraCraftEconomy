package ru.terracraft.economy.command;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import ru.terracraft.economy.TerrEconomyPlugin;
import ru.terracraft.economy.config.PluginConfig;
import ru.terracraft.economy.economy.EconomyService;
import ru.terracraft.economy.lang.LangKey;
import ru.terracraft.economy.lang.LangManager;
import ru.terracraft.economy.util.Amounts;
import ru.terracraft.economy.util.CooldownManager;
import ru.terracraft.economy.util.NotificationManager;
import ru.terracraft.economy.util.PendingPayConfirm;
import ru.terracraft.economy.util.PlayerResolver;
import ru.terracraft.economy.util.Schedulers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public class PayCommandNode {

    private final TerrEconomyPlugin plugin;

    public PayCommandNode(TerrEconomyPlugin plugin) {
        this.plugin = plugin;
    }

    public void register(Commands commands) {
        LiteralArgumentBuilder<CommandSourceStack> pay = Commands.literal("pay")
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
                                .executes(this::onPay)));

        commands.register(pay.build(), "pay");

        LiteralArgumentBuilder<CommandSourceStack> confirm = Commands.literal("payconfirm")
                .executes(this::onConfirm);

        commands.register(confirm.build(), "payconfirm");
    }

    private int onPay(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(lang().msg(LangKey.GENERAL_ONLY_PLAYERS));
            return 0;
        }

        PluginConfig config = plugin.getPluginConfig();
        CooldownManager cooldowns = plugin.getCooldownManager();
        if (!cooldowns.tryAcquire(player.getUniqueId(), "pay", config.rateLimit.payCooldownMs)) {
            long remaining = cooldowns.remaining(player.getUniqueId(), "pay");
            player.sendMessage(lang().msg(player, LangKey.GENERAL_RATE_LIMIT,
                    Map.of("seconds", String.valueOf(Math.max(1, remaining / 1000)))));
            return 0;
        }

        String targetName = StringArgumentType.getString(ctx, "target");
        String rawAmount = StringArgumentType.getString(ctx, "amount");

        var parsed = Amounts.parse(rawAmount, config.economy.fractionalDigits);
        if (parsed.isEmpty()) {
            player.sendMessage(lang().msg(player, LangKey.GENERAL_INVALID_AMOUNT));
            return 0;
        }
        BigDecimal amount = parsed.get();

        if (amount.signum() == 0) {
            player.sendMessage(lang().msg(player, LangKey.GENERAL_INVALID_AMOUNT));
            return 0;
        }
        if (amount.signum() < 0) {
            player.sendMessage(lang().msg(player, LangKey.GENERAL_NEGATIVE_AMOUNT));
            return 0;
        }
        if (amount.compareTo(config.economy.maxBalance) > 0) {
            player.sendMessage(lang().msg(player, LangKey.GENERAL_INVALID_AMOUNT));
            return 0;
        }

        if (config.pay.confirmThreshold.signum() > 0
                && amount.compareTo(config.pay.confirmThreshold) >= 0) {
            PendingPayConfirm previous = plugin.getPendingPayManager()
                    .createAndReturnPrevious(player.getUniqueId(), targetName, amount);

            // Нативный диалог Paper Dialog API (если включён и доступен).
            if (config.pay.useDialogConfirm && showConfirmDialog(player, targetName, amount)) {
                return 1;
            }

            boolean replaced = previous != null
                    && (previous.amount().compareTo(amount) != 0
                    || !previous.targetName().equalsIgnoreCase(targetName));

            if (replaced) {
                player.sendMessage(lang().msg(player, LangKey.GENERAL_PAYCONFIRM_REPLACED, Map.of(
                        "old_target", previous.targetName(),
                        "old_amount", previous.amount().toPlainString(),
                        "target", targetName,
                        "amount", amount.toPlainString(),
                        "symbol", config.economy.currencySymbol,
                        "timeout", String.valueOf(config.pay.confirmTimeout)
                )));
            } else {
                player.sendMessage(lang().msg(player, LangKey.GENERAL_PAYCONFIRM, Map.of(
                        "target", targetName,
                        "amount", amount.toPlainString(),
                        "symbol", config.economy.currencySymbol,
                        "timeout", String.valueOf(config.pay.confirmTimeout)
                )));
            }
            return 1;
        }

        return executePayment(player, targetName, amount);
    }

    private int onConfirm(CommandContext<CommandSourceStack> ctx) {        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(lang().msg(LangKey.GENERAL_ONLY_PLAYERS));
            return 0;
        }
        PendingPayConfirm pending = plugin.getPendingPayManager().consume(player.getUniqueId());
        if (pending == null) {
            player.sendMessage(lang().msg(player, LangKey.GENERAL_PAYCONFIRM_TIMEOUT));
            return 0;
        }
        return executePayment(player, pending.targetName(), pending.amount());
    }

    /**
     * Показывает нативный диалог подтверждения перевода (Paper Dialog API).
     *
     * @return {@code true}, если диалог успешно показан; {@code false} — нужен fallback на /payconfirm.
     */
    private boolean showConfirmDialog(Player player, String targetName, BigDecimal amount) {
        PluginConfig config = plugin.getPluginConfig();
        LangManager lang = lang();
        Map<String, String> ph = Map.of(
                "target", targetName,
                "amount", amount.toPlainString(),
                "symbol", config.economy.currencySymbol,
                "timeout", String.valueOf(config.pay.confirmTimeout));

        try {
            Component title = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_TITLE, ph);
            Component bodyText = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_BODY, ph);
            Component yesLabel = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_CONFIRM, ph);
            Component yesTooltip = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_CONFIRM_TOOLTIP, ph);
            Component noLabel = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_CANCEL, ph);
            Component noTooltip = lang.msgNoPrefix(player, LangKey.DIALOG_PAY_CANCEL_TOOLTIP, ph);

            ClickCallback.Options options = ClickCallback.Options.builder()
                    .uses(1)
                    .lifetime(Duration.ofSeconds(Math.max(1, config.pay.confirmTimeout)))
                    .build();

            ActionButton yesButton = ActionButton.builder(yesLabel)
                    .tooltip(yesTooltip)
                    .width(150)
                    .action(DialogAction.customClick((response, audience) -> {
                        Schedulers.runFor(plugin, player, () -> {
                            if (!player.isOnline()) return;
                            PendingPayConfirm pending = plugin.getPendingPayManager()
                                    .consume(player.getUniqueId());
                            if (pending == null
                                    || pending.amount().compareTo(amount) != 0
                                    || !pending.targetName().equalsIgnoreCase(targetName)) {
                                player.sendMessage(lang.msg(player, LangKey.GENERAL_PAYCONFIRM_TIMEOUT));
                                return;
                            }
                            executePayment(player, targetName, amount);
                        });
                    }, options))
                    .build();

            ActionButton noButton = ActionButton.builder(noLabel)
                    .tooltip(noTooltip)
                    .width(150)
                    .action(DialogAction.customClick((response, audience) -> {
                        Schedulers.runFor(plugin, player, () -> {
                            if (!player.isOnline()) return;
                            plugin.getPendingPayManager().consume(player.getUniqueId());
                            player.sendMessage(lang.msg(player, LangKey.GENERAL_PAYCONFIRM_CANCELLED));
                        });
                    }, options))
                    .build();

            Dialog dialog = Dialog.create(builder -> builder.empty()
                    .base(DialogBase.builder(title)
                            .body(List.of(DialogBody.plainMessage(bodyText, 320)))
                            .canCloseWithEscape(true)
                            .pause(false)
                            .afterAction(DialogBase.DialogAfterAction.CLOSE)
                            .build())
                    .type(DialogType.confirmation(yesButton, noButton)));

            player.showDialog(dialog);
            return true;
        } catch (Throwable t) {
            plugin.getSLF4JLogger().debug("Dialog confirm недоступен, fallback на /payconfirm: {}", t.toString());
            return false;
        }
    }

    private int executePayment(Player sender, String targetName, BigDecimal amount) {
        PluginConfig config = plugin.getPluginConfig();
        EconomyService economyService = plugin.getEconomyService();
        NotificationManager notifier = plugin.getNotifier();

        if (amount.signum() <= 0) {
            sender.sendMessage(lang().msg(sender, amount.signum() == 0
                    ? LangKey.GENERAL_INVALID_AMOUNT
                    : LangKey.GENERAL_NEGATIVE_AMOUNT));
            return 0;
        }

        OfflinePlayer target = PlayerResolver.resolve(targetName);
        if (target == null) {
            sender.sendMessage(lang().msg(sender, LangKey.GENERAL_PLAYER_NEVER_JOINED,
                    Map.of("target", targetName)));
            return 0;
        }

        if (target.getUniqueId().equals(sender.getUniqueId())) {
            sender.sendMessage(lang().msg(sender, LangKey.GENERAL_SELF_ACTION));
            return 0;
        }

        Player onlineTarget = target.isOnline() ? (Player) target : null;

        if (onlineTarget == null && !config.pay.allowOffline) {
            sender.sendMessage(lang().msg(sender, LangKey.GENERAL_PLAYER_NOT_FOUND,
                    Map.of("target", targetName)));
            return 0;
        }

        BigDecimal senderBalance = economyService.getBalance(sender.getUniqueId());
        if (senderBalance.compareTo(amount) < 0) {
            sender.sendMessage(lang().msg(sender, LangKey.PAY_INSUFFICIENT_FUNDS,
                    Map.of("balance", senderBalance.toPlainString())));
            return 0;
        }

        BigDecimal tax = calculateTax(amount, config);
        BigDecimal netAmount = amount.subtract(tax)
                .setScale(config.economy.fractionalDigits, RoundingMode.HALF_UP);

        String targetDisplayName = target.getName() != null ? target.getName() : targetName;

        BigDecimal targetBalance = economyService.getBalance(target.getUniqueId());
        BigDecimal maxBalance = config.economy.maxBalance;
        if (targetBalance.add(netAmount).compareTo(maxBalance) > 0) {
            sender.sendMessage(lang().msg(sender, LangKey.PAY_TARGET_MAX_BALANCE, Map.of(
                    "target", targetDisplayName,
                    "max", maxBalance.toPlainString(),
                    "symbol", config.economy.currencySymbol
            )));
            return 0;
        }

        if (onlineTarget != null) {
            var outcome = economyService.transferWithTaxDetailed(
                    sender.getUniqueId(), onlineTarget.getUniqueId(), amount, tax);

            return switch (outcome) {
                case SUCCESS -> {
                    economyService.creditTaxToTreasury(tax);
                    notifier.paymentSent(sender, targetDisplayName, amount, tax, netAmount);
                    notifier.paymentReceived(onlineTarget, sender.getName(), amount, tax, netAmount);
                    yield 1;
                }
                case INSUFFICIENT -> {
                    BigDecimal current = economyService.getBalance(sender.getUniqueId());
                    sender.sendMessage(lang().msg(sender, LangKey.PAY_INSUFFICIENT_FUNDS,
                            Map.of("balance", current.toPlainString())));
                    yield 0;
                }
                case TARGET_OVERFLOW -> {
                    sender.sendMessage(lang().msg(sender, LangKey.PAY_TARGET_MAX_BALANCE, Map.of(
                            "target", targetDisplayName,
                            "max", config.economy.maxBalance.toPlainString(),
                            "symbol", config.economy.currencySymbol
                    )));
                    yield 0;
                }
                case SAME_ACCOUNT -> {
                    sender.sendMessage(lang().msg(sender, LangKey.GENERAL_SELF_ACTION));
                    yield 0;
                }
            };
        }

        // Офлайн: списание в кэше, затем одна атомарная DB-транзакция
        // (баланс отправителя + pending + аудит). При сбое — откат и возврат средств.
        BigDecimal balanceBefore = economyService.getBalance(sender.getUniqueId());
        BigDecimal newSenderBalance = economyService.withdrawForOfflinePayment(sender.getUniqueId(), amount);
        if (newSenderBalance == null) {
            BigDecimal current = economyService.getBalance(sender.getUniqueId());
            sender.sendMessage(lang().msg(sender, LangKey.PAY_INSUFFICIENT_FUNDS,
                    Map.of("balance", current.toPlainString())));
            return 0;
        }

        String finalSenderName = sender.getName();
        economyService.queueOfflinePayment(
                sender.getUniqueId(), newSenderBalance,
                target.getUniqueId(), amount, tax, netAmount)
                .thenAccept(ok -> Schedulers.runFor(plugin, sender, () -> {
                    if (!sender.isOnline()) return;
                    if (ok) {
                        economyService.creditTaxToTreasury(tax);
                        notifier.paymentQueued(sender, targetDisplayName, amount, tax, netAmount);
                    } else {
                        boolean refunded = economyService.refundOfflinePayment(
                                sender.getUniqueId(), newSenderBalance, balanceBefore);
                        plugin.getSLF4JLogger().warn(
                                "Не удалось записать офлайн-платёж {} → {} на {} (возврат: {})",
                                finalSenderName, targetDisplayName, amount.toPlainString(), refunded);
                        sender.sendMessage(lang().msg(sender, LangKey.PAY_FAILED_REFUNDED, Map.of(
                                "amount", amount.toPlainString(),
                                "symbol", config.economy.currencySymbol
                        )));
                    }
                }));
        return 1;
    }

    private BigDecimal calculateTax(BigDecimal amount, PluginConfig config) {
        double percent = config.pay.taxPercent;
        if (percent <= 0) return BigDecimal.ZERO;

        BigDecimal percentBd = BigDecimal.valueOf(percent);
        BigDecimal minTaxAmount = config.pay.minTaxAmount;
        BigDecimal maxTaxAmount = config.pay.maxTaxAmount;

        if (minTaxAmount != null && amount.compareTo(minTaxAmount) < 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal tax = amount
                .multiply(percentBd)
                .divide(BigDecimal.valueOf(100), config.economy.fractionalDigits, RoundingMode.HALF_UP);

        if (maxTaxAmount != null && maxTaxAmount.signum() > 0 && tax.compareTo(maxTaxAmount) > 0) {
            tax = maxTaxAmount;
        }
        return tax;
    }

    private LangManager lang() {
        return plugin.getLangManager();
    }
}
