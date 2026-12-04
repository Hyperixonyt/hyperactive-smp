package smp;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.io.*;
import java.nio.file.*;
import java.util.Properties;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.ScoreHolder;

public class HyperActive implements ModInitializer {
    private final Properties homes = new Properties();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("hyper-homes.properties");

    @Override
    public void onInitialize() {
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file)) { homes.load(r); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
        net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents.AFTER_DEATH.register((dead, source) -> {
            if (!(dead instanceof ServerPlayer victim) || !(source.getEntity() instanceof ServerPlayer killer)
                    || killer == victim) return;
            String key = "bounty." + victim.getStringUUID();
            int reward = number(key);
            if (reward == 0) return;
            MinecraftServer s = killer.level().getServer();
            int paid = Math.min(reward, Integer.MAX_VALUE - money(s, killer, 0));
            money(s, killer, paid);
            homes.remove(key);
            save();
            s.getPlayerList().broadcastSystemMessage(Component.literal(killer.getScoreboardName()
                    + " claimed the $" + paid + " bounty on " + victim.getScoreboardName()), false);
        });
        CommandRegistrationCallback.EVENT.register((d, access, env) -> {
            run(d, "sell", "function hyper:sell");
            run(d, "gemshop", "function hyper:shop");
            run(d, "gembuy", "function hyper:buy_pick");

            for (String cmd : new String[] {"sethome", "home", "delhome"}) {
                d.register(Commands.literal(cmd)
                    .executes(c -> homeCommand(c.getSource(), cmd, "home"))
                    .then(Commands.argument("name", StringArgumentType.word())
                    .executes(c -> homeCommand(c.getSource(), cmd, StringArgumentType.getString(c, "name")))));
            }
            d.register(Commands.literal("homes").executes(c -> {
                String prefix = c.getSource().getPlayerOrException().getStringUUID() + "/";
                String names = homes.stringPropertyNames().stream().filter(k -> k.startsWith(prefix))
                        .map(k -> k.substring(prefix.length())).sorted().collect(java.util.stream.Collectors.joining(", "));
                return say(c.getSource(), names.isEmpty() ? "You have no homes." : "Your homes: " + names);
            }));
            d.register(Commands.literal("buyhome").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                MinecraftServer s = c.getSource().getServer();
                if (money(s, p, 0) < 100000) return say(c.getSource(), "An extra home costs $100000.");
                money(s, p, -100000);
                String key = "slots." + p.getStringUUID();
                homes.setProperty(key, String.valueOf(number(key) + 1));
                save();
                return say(c.getSource(), "You can now have " + (5 + number(key)) + " homes.");
            }));
            d.register(Commands.literal("bounty")
                .then(Commands.argument("player", EntityArgument.player())
                .then(Commands.argument("amount", IntegerArgumentType.integer(100))
                .executes(c -> {
                    ServerPlayer from = c.getSource().getPlayerOrException();
                    ServerPlayer target = EntityArgument.getPlayer(c, "player");
                    int amount = IntegerArgumentType.getInteger(c, "amount");
                    MinecraftServer s = c.getSource().getServer();
                    String key = "bounty." + target.getStringUUID();
                    if (from == target) return say(c.getSource(), "You can't put a bounty on yourself.");
                    if (money(s, from, 0) < amount) return say(c.getSource(), "Not enough money.");
                    long total = (long) number(key) + amount;
                    if (total > Integer.MAX_VALUE) return say(c.getSource(), "That bounty is too big.");
                    money(s, from, -amount);
                    homes.setProperty(key, String.valueOf(total));
                    homes.setProperty("name." + target.getStringUUID(), target.getScoreboardName());
                    save();
                    s.getPlayerList().broadcastSystemMessage(Component.literal(
                            "Bounty on " + target.getScoreboardName() + " is now $" + total), false);
                    return 1;
                }))));
            d.register(Commands.literal("bounties").executes(c -> {
                String list = homes.stringPropertyNames().stream().filter(k -> k.startsWith("bounty."))
                        .map(k -> homes.getProperty("name." + k.substring(7)) + ": $" + homes.getProperty(k))
                        .collect(java.util.stream.Collectors.joining(", "));
                return say(c.getSource(), list.isEmpty() ? "There are no bounties." : "Bounties: " + list);
            }));
            d.register(Commands.literal("baltop").executes(c -> {
                var board = c.getSource().getServer().getScoreboard();
                var top = board.listPlayerScores(board.getObjective("money")).stream()
                        .sorted((x, y) -> Integer.compare(y.value(), x.value())).limit(10).toList();
                say(c.getSource(), "--- Richest players ---");
                int place = 1;
                for (var e : top) say(c.getSource(), place++ + ". " + e.owner() + " - $" + e.value());
                return 1;
            }));
            d.register(Commands.literal("gem").then(Commands.literal("top").executes(c -> {
                var board = c.getSource().getServer().getScoreboard();
                var top = board.listPlayerScores(board.getObjective("gems")).stream()
                        .sorted((x, y) -> Integer.compare(y.value(), x.value())).limit(10).toList();
                say(c.getSource(), "--- Most gems ---");
                int place = 1;
                for (var e : top) say(c.getSource(), place++ + ". " + e.owner() + " - " + e.value() + " gems");
                return 1;
            })));
            d.register(Commands.literal("gempay")
                .then(Commands.argument("player", EntityArgument.player())
                .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                .executes(c -> {
                    ServerPlayer from = c.getSource().getPlayerOrException();
                    ServerPlayer to = EntityArgument.getPlayer(c, "player");
                    int amount = IntegerArgumentType.getInteger(c, "amount");
                    var board = c.getSource().getServer().getScoreboard();
                    var gems = board.getObjective("gems");
                    var mine = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(from.getScoreboardName()), gems);
                    var theirs = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(to.getScoreboardName()), gems);
                    if (from == to) return say(c.getSource(), "You can't pay yourself.");
                    if (mine.get() < amount) return say(c.getSource(), "Not enough gems.");
                    if (theirs.get() > Integer.MAX_VALUE - amount) return say(c.getSource(), "Their balance is full.");
                    mine.set(mine.get() - amount);
                    theirs.set(theirs.get() + amount);
                    to.sendSystemMessage(Component.literal(from.getScoreboardName() + " paid you " + amount + " gems"));
                    return say(c.getSource(), "Paid " + amount + " gems");
                }))));
            for (String cmd : new String[] {"givemoney", "removemoney"}) {
                d.register(Commands.literal(cmd).requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.argument("player", EntityArgument.player())
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                    .executes(c -> {
                        ServerPlayer target = EntityArgument.getPlayer(c, "player");
                        int amount = IntegerArgumentType.getInteger(c, "amount");
                        MinecraftServer s = c.getSource().getServer();
                        int balance = money(s, target, 0);
                        int change = cmd.equals("givemoney")
                                ? Math.min(amount, Integer.MAX_VALUE - balance) : -Math.min(amount, balance);
                        return say(c.getSource(), target.getScoreboardName() + " now has $" + money(s, target, change));
                    }))));
            }
            d.register(Commands.literal("spawn").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("stash").executes(c -> {
                    String name = c.getSource().getPlayerOrException().getScoreboardName();
                    for (int x = 2; x <= 4; x++) {
                        console(c.getSource().getServer(), "execute at " + name + " run setblock ~" + x
                                + " ~ ~ minecraft:chest{Items:[{Slot:13b,id:\"minecraft:cobblestone\",count:1}]} keep");
                    }
                    return say(c.getSource(), "Fake stash placed where there was empty space.");
                })));
            for (String cmd : new String[] {"invsee", "echest"}) {
                d.register(Commands.literal(cmd).requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.argument("player", EntityArgument.player()).executes(c -> {
                        ServerPlayer admin = c.getSource().getPlayerOrException();
                        ServerPlayer target = EntityArgument.getPlayer(c, "player");
                        if (admin == target) return say(c.getSource(), "Pick another player.");
                        boolean inventory = cmd.equals("invsee");
                        net.minecraft.world.Container items = inventory ? target.getInventory() : target.getEnderChestInventory();
                        var type = inventory ? net.minecraft.world.inventory.MenuType.GENERIC_9x4
                                : net.minecraft.world.inventory.MenuType.GENERIC_9x3;
                        int rows = inventory ? 4 : 3;
                        admin.openMenu(new net.minecraft.world.SimpleMenuProvider((id, own, viewer) ->
                            new net.minecraft.world.inventory.ChestMenu(type, id, own, items, rows) {
                                @Override
                                public boolean stillValid(net.minecraft.world.entity.player.Player player) {
                                    return !target.hasDisconnected() && !target.isRemoved();
                                }
                            }, Component.literal(target.getScoreboardName())));
                        return 1;
                    })));
            }
            d.register(Commands.literal("announcement").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.argument("message", StringArgumentType.greedyString()).executes(c -> {
                    String text = StringArgumentType.getString(c, "message").replace("\\", "\\\\").replace("\"", "\\\"");
                    MinecraftServer s = c.getSource().getServer();
                    console(s, "bossbar add hyper:announce \"Announcement\"");
                    console(s, "bossbar set hyper:announce name {text:\"" + text + "\",color:\"yellow\",bold:true}");
                    console(s, "bossbar set hyper:announce players @a");
                    console(s, "bossbar set hyper:announce visible true");
                    console(s, "schedule function hyper:announce_end 10s replace");
                    return say(c.getSource(), "Announcement sent.");
                })));
            d.register(Commands.literal("bal").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                return say(c.getSource(), "Money: $" + money(c.getSource().getServer(), p, 0));
            }));
            d.register(Commands.literal("pay")
                .then(Commands.argument("player", EntityArgument.player())
                .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                .executes(c -> {
                    ServerPlayer from = c.getSource().getPlayerOrException();
                    ServerPlayer to = EntityArgument.getPlayer(c, "player");
                    int amount = IntegerArgumentType.getInteger(c, "amount");
                    MinecraftServer s = c.getSource().getServer();
                    if (from == to) return say(c.getSource(), "You can't pay yourself.");
                    if (money(s, from, 0) < amount) return say(c.getSource(), "Not enough money.");
                    if (money(s, to, 0) > Integer.MAX_VALUE - amount) return say(c.getSource(), "Their balance is full.");
                    money(s, from, -amount);
                    money(s, to, amount);
                    to.sendSystemMessage(Component.literal(from.getScoreboardName() + " paid you $" + amount));
                    return say(c.getSource(), "Paid $" + amount);
                }))));
        });
    }

    private int homeCommand(CommandSourceStack source, String cmd, String name)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer p = source.getPlayerOrException();
        String prefix = p.getStringUUID() + "/";
        String key = prefix + name.toLowerCase(java.util.Locale.ROOT);
        String home = homes.getProperty(key);
        if (cmd.equals("sethome")) {
            long count = homes.stringPropertyNames().stream().filter(k -> k.startsWith(prefix)).count();
            if (home == null && count >= 5 + number("slots." + p.getStringUUID())) return say(source, "Home limit reached. Use /delhome or /buyhome ($100000).");
            homes.setProperty(key, p.level().dimension().identifier()
                    + " " + p.getX() + " " + p.getY() + " " + p.getZ());
            save();
            return say(source, "Home set: " + name);
        }
        if (home == null) return say(source, "No home called " + name + ". Use /homes to see yours.");
        if (cmd.equals("delhome")) {
            homes.remove(key);
            save();
            return say(source, "Home deleted: " + name);
        }
        String[] h = home.split(" ");
        console(source.getServer(), "execute in " + h[0] + " run tp "
                + p.getScoreboardName() + " " + h[1] + " " + h[2] + " " + h[3]);
        return say(source, "Teleported to " + name);
    }

    private int number(String key) {
        return Integer.parseInt(homes.getProperty(key, "0"));
    }

    private void run(com.mojang.brigadier.CommandDispatcher<CommandSourceStack> d, String name, String command) {
        d.register(Commands.literal(name).executes(c -> {
            ServerPlayer p = c.getSource().getPlayerOrException();
            console(c.getSource().getServer(), "execute as " + p.getScoreboardName() + " at @s run " + command);
            return 1;
        }));
    }

    private static void console(MinecraftServer s, String command) {
        s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private static int money(MinecraftServer s, ServerPlayer p, int change) {
        var board = s.getScoreboard();
        var score = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("money"));
        score.set(score.get() + change);
        return score.get();
    }

    private static int say(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text));
        return 1;
    }

    private void save() {
        try (Writer w = Files.newBufferedWriter(file)) { homes.store(w, "homes"); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
