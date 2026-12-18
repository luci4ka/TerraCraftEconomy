package ru.terracraft.economy.command;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.command.CommandSender;
import ru.terracraft.economy.TerrEconomyPlugin;
import ru.terracraft.economy.util.Schedulers;

import java.util.List;

public class BaltopCommandNode {

    private static final int TOP_LIMIT = 10;

    private final TerrEconomyPlugin plugin;

    public BaltopCommandNode(TerrEconomyPlugin plugin) {
        this.plugin = plugin;
    }

    public void register(Commands commands) {
        commands.register(Commands.literal("baltop")
                .executes(ctx -> {
                    CommandSender sender = ctx.getSource().getSender();
                    plugin.getPlayerRepository().getTopBalancesAsync(TOP_LIMIT)
                            .thenAccept(top -> Schedulers.runFor(plugin, sender, () ->
                                    plugin.getNotifier().showTop(sender, top)));
                    return 1;
                })
                .build(), "baltop", List.of("balancetop"));
    }
}
