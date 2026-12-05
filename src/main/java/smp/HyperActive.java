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

    // A teleport waiting for its countdown. target is null for homes.
    private static final class Warmup {
        final ServerPlayer player;
        final String command;
        final java.util.UUID target;
        final double x, y, z;
        int ticks = 100;

        Warmup(ServerPlayer p, String command, java.util.UUID target) {
            this.player = p;
            this.command = command;
            this.target = target;
            this.x = p.getX();
            this.y = p.getY();
            this.z = p.getZ();
        }
    }

    private record Request(java.util.UUID from, long expires) {}

    private final java.util.Map<java.util.UUID, Warmup> warmups = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, Request> requests = new java.util.HashMap<>();

    private record Tag(java.util.UUID attacker, long until) {}

    private final java.util.Map<java.util.UUID, Tag> tags = new java.util.HashMap<>();
    private boolean stopping;

    private boolean tagged(ServerPlayer p) {
        Tag t = tags.get(p.getUUID());
        return t != null && t.until() > System.currentTimeMillis();
    }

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
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (s.getTickCount() % 20 != 0) return;
            var board = s.getScoreboard();
            var gems = board.getObjective("gems");
            if (gems == null || board.getObjective("money") == null) return;
            for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                int g = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(p.getScoreboardName()), gems).get();
                if (tagged(p)) {
                    long left = (tags.get(p.getUUID()).until() - System.currentTimeMillis() + 999) / 1000;
                    console(s, "title " + p.getScoreboardName() + " actionbar {text:\"Combat: " + left
                            + "s - don't log out!\",color:\"red\"}");
                } else if (tags.remove(p.getUUID()) != null) {
                    console(s, "title " + p.getScoreboardName()
                            + " actionbar {text:\"You are out of combat.\",color:\"green\"}");
                }
                line(p, "hyper.money", 10, Component.literal("Money: $" + money(s, p, 0)).withStyle(net.minecraft.ChatFormatting.GREEN));
                line(p, "hyper.gems", 9, Component.literal("Gems: " + g).withStyle(net.minecraft.ChatFormatting.AQUA));
                int ticks = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("time")).get();
                int seconds = Math.max(0, (1200 - ticks + 19) / 20);
                line(p, "hyper.timer", 8, Component.literal("Next gem: " + seconds + "s").withStyle(net.minecraft.ChatFormatting.YELLOW));
            }
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(s -> {
            var it = warmups.values().iterator();
            while (it.hasNext()) {
                Warmup w = it.next();
                ServerPlayer p = w.player;
                String name = p.getScoreboardName();
                if (p.hasDisconnected() || p.isRemoved()) {
                    it.remove();
                    continue;
                }
                if (tagged(p)) {
                    say(p.createCommandSourceStack(), "You can't teleport while in combat.");
                    it.remove();
                    continue;
                }
                if (p.distanceToSqr(w.x, w.y, w.z) > 0.25) {
                    say(p.createCommandSourceStack(), "Teleport cancelled because you moved.");
                    it.remove();
                    continue;
                }
                if (w.ticks > 0) {
                    if (w.ticks % 20 == 0) console(s, "title " + name + " actionbar {text:\"Teleporting in "
                            + (w.ticks / 20) + "...\",color:\"yellow\"}");
                    w.ticks--;
                    continue;
                }
                if (w.target != null && s.getPlayerList().getPlayer(w.target) == null) {
                    say(p.createCommandSourceStack(), "That player left.");
                } else {
                    console(s, w.command);
                }
                it.remove();
            }
        });
        net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents.AFTER_DAMAGE.register((hurt, source, base, taken, blocked) -> {
            if (!(hurt instanceof ServerPlayer victim) || !(source.getEntity() instanceof ServerPlayer attacker)
                    || victim == attacker || !victim.isAlive()) return;
            long until = System.currentTimeMillis() + 15000;
            if (!tagged(victim)) say(victim.createCommandSourceStack(), "You're in combat! Don't log out for 15 seconds.");
            if (!tagged(attacker)) say(attacker.createCommandSourceStack(), "You're in combat! Don't log out for 15 seconds.");
            tags.put(victim.getUUID(), new Tag(attacker.getUUID(), until));
            tags.put(attacker.getUUID(), new Tag(victim.getUUID(), until));
        });
        net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents.AFTER_DEATH.register((dead, source) ->
                tags.remove(dead.getUUID()));
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(s -> stopping = false);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(s -> stopping = true);
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> {
            ServerPlayer p = handler.getPlayer();
            if (stopping || !tagged(p) || !p.isAlive()) return;
            ServerPlayer attacker = s.getPlayerList().getPlayer(tags.remove(p.getUUID()).attacker());
            String name = p.getScoreboardName();
            // Credit the attacker so any bounty is paid; /kill covers totems or an attacker who left.
            if (attacker != null) console(s, "damage " + name + " 1000000 minecraft:player_attack by "
                    + attacker.getScoreboardName());
            if (p.isAlive()) console(s, "kill " + name);
            s.getPlayerList().broadcastSystemMessage(Component.literal(name + " combat logged!"), false);
        });
        CommandRegistrationCallback.EVENT.register((d, access, env) -> {
            d.register(Commands.literal("sell").executes(c -> {
                openSell(c.getSource().getPlayerOrException());
                return 1;
            }));
            d.register(Commands.literal("shop")
                .executes(c -> openShop(c.getSource().getPlayerOrException()))
                .then(Commands.argument("slot", IntegerArgumentType.integer(0, 26))
                .executes(c -> buyShop(c.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(c, "slot")))));
            d.register(Commands.literal("ah")
                .executes(c -> openAuctions(c.getSource().getPlayerOrException(), 0))
                .then(Commands.literal("sell").then(Commands.argument("price", IntegerArgumentType.integer(1))
                    .executes(c -> listItem(c.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(c, "price")))))
                .then(Commands.literal("page").then(Commands.argument("page", IntegerArgumentType.integer(0))
                    .executes(c -> openAuctions(c.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(c, "page")))))
                .then(Commands.literal("buy").then(Commands.argument("id", StringArgumentType.word())
                    .executes(c -> buyListing(c.getSource().getPlayerOrException(), StringArgumentType.getString(c, "id"))))));
            d.register(Commands.literal("gemshop").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                var items = new net.minecraft.world.SimpleContainer(27);
                String[] commands = new String[27];
                button(items, commands, 10, net.minecraft.world.item.Items.TOTEM_OF_UNDYING, "Totem of Undying - 5 gems", "totembuy");
                button(items, commands, 11, net.minecraft.world.item.Items.NETHERITE_PICKAXE, "Gem Pickaxe - 60 gems", "gembuy");
                button(items, commands, 13, net.minecraft.world.item.Items.FISHING_ROD, "Stab Shot rod - 40 gems", "stabbuy");
                button(items, commands, 14, net.minecraft.world.item.Items.TNT, "Nuke Shot rod - 150 gems", "nukebuy");
                button(items, commands, 16, net.minecraft.world.item.Items.CHEST, "Extra home slot - 30 gems", "gemhome");
                menu(p, "Gem Shop", items, commands);
                return 1;
            }));
            run(d, "gembuy", "function hyper:buy_pick");
            run(d, "totembuy", "function hyper:buy_totem");
            run(d, "stabbuy", "function hyper:buy_stab");
            run(d, "nukebuy", "function hyper:buy_nuke");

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
                var items = new net.minecraft.world.SimpleContainer(27);
                for (int i = 0; i < top.size(); i++) {
                    button(items, new String[27], i, net.minecraft.world.item.Items.PLAYER_HEAD,
                            (i + 1) + ". " + top.get(i).owner() + " - $" + top.get(i).value(), null);
                }
                menu(c.getSource().getPlayerOrException(), "Richest players", items, new String[27]);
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
            d.register(Commands.literal("gemhome").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                var board = c.getSource().getServer().getScoreboard();
                var gems = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("gems"));
                if (gems.get() < 30) return say(c.getSource(), "You need 30 gems.");
                gems.set(gems.get() - 30);
                String key = "slots." + p.getStringUUID();
                homes.setProperty(key, String.valueOf(number(key) + 1));
                save();
                return say(c.getSource(), "You can now have " + (5 + number(key)) + " homes.");
            }));
            d.register(Commands.literal("tpa")
                .then(Commands.argument("player", EntityArgument.player()).executes(c -> {
                    ServerPlayer from = c.getSource().getPlayerOrException();
                    ServerPlayer to = EntityArgument.getPlayer(c, "player");
                    if (from == to) return say(c.getSource(), "You can't teleport to yourself.");
                    requests.put(to.getUUID(), new Request(from.getUUID(), System.currentTimeMillis() + 60000));
                    say(to.createCommandSourceStack(), from.getScoreboardName()
                            + " wants to teleport to you. /tpaccept or /tpdeny (60 seconds)");
                    return say(c.getSource(), "Request sent.");
                })));
            for (String cmd : new String[] {"tpaccept", "tpdeny"}) {
                d.register(Commands.literal(cmd).executes(c -> {
                    ServerPlayer to = c.getSource().getPlayerOrException();
                    Request r = requests.remove(to.getUUID());
                    ServerPlayer from = r == null || r.expires() < System.currentTimeMillis()
                            ? null : c.getSource().getServer().getPlayerList().getPlayer(r.from());
                    if (from == null) return say(c.getSource(), "You have no teleport request.");
                    if (cmd.equals("tpdeny")) {
                        say(from.createCommandSourceStack(), "Your teleport request was denied.");
                        return say(c.getSource(), "Request denied.");
                    }
                    warmups.put(from.getUUID(), new Warmup(from,
                            "tp " + from.getScoreboardName() + " " + to.getScoreboardName(), to.getUUID()));
                    say(from.createCommandSourceStack(), "Request accepted. Don't move for 5 seconds.");
                    return say(c.getSource(), "Request accepted.");
                }));
            }
            for (String mode : new String[] {"creative", "spectator", "survival"}) {
                d.register(Commands.literal(mode).requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .executes(c -> {
                        String name = c.getSource().getPlayerOrException().getScoreboardName();
                        console(c.getSource().getServer(), "gamemode " + mode + " " + name);
                        return say(c.getSource(), "Game mode: " + mode);
                    }));
            }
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
            if (home == null && count >= 5 + number("slots." + p.getStringUUID())) return say(source, "Home limit reached. Use /delhome, /buyhome ($100000) or /gemhome (30 gems).");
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
        String command = "execute in " + h[0] + " run tp "
                + p.getScoreboardName() + " " + h[1] + " " + h[2] + " " + h[3];
        warmups.put(p.getUUID(), new Warmup(p, command, null));
        return say(source, "Teleporting to " + name + " in 5 seconds. Don't move.");
    }

    private int number(String key) {
        return Integer.parseInt(homes.getProperty(key, "0"));
    }

    private static void line(ServerPlayer p, String id, int order, Component text) {
        p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetScorePacket(id, "side", order,
                java.util.Optional.of(text),
                java.util.Optional.of(net.minecraft.network.chat.numbers.BlankFormat.INSTANCE)));
    }

    private static void button(net.minecraft.world.SimpleContainer items, String[] commands, int slot,
            net.minecraft.world.item.Item icon, String label, String command) {
        var stack = new net.minecraft.world.item.ItemStack(icon);
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal(label));
        items.setItem(slot, stack);
        commands[slot] = command;
    }

    // A look-only chest: clicks never move items, they only run the button's command.
    private static void menu(ServerPlayer p, String title, net.minecraft.world.SimpleContainer items, String[] commands) {
        p.openMenu(new net.minecraft.world.SimpleMenuProvider((id, own, viewer) ->
            new net.minecraft.world.inventory.ChestMenu(net.minecraft.world.inventory.MenuType.GENERIC_9x3, id, own, items, 3) {
                @Override
                public void clicked(int slot, int button, net.minecraft.world.inventory.ContainerInput input,
                        net.minecraft.world.entity.player.Player player) {
                    if (input == net.minecraft.world.inventory.ContainerInput.PICKUP
                            && slot >= 0 && slot < commands.length && commands[slot] != null) {
                        p.level().getServer().getCommands()
                                .performPrefixedCommand(p.createCommandSourceStack(), commands[slot]);
                    }
                    sendAllDataToRemote();
                }

                @Override
                public net.minecraft.world.item.ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int slot) {
                    return net.minecraft.world.item.ItemStack.EMPTY;
                }
            }, Component.literal(title)));
    }

    // Shop stock: item, amount, price. Prices stay well above what /sell pays.
    private record Offer(net.minecraft.world.item.Item item, int amount, int price) {}

    private static java.util.List<Offer> offers() {
        return java.util.List.of(
                new Offer(net.minecraft.world.item.Items.BREAD, 16, 48),
                new Offer(net.minecraft.world.item.Items.COOKED_BEEF, 16, 96),
                new Offer(net.minecraft.world.item.Items.GOLDEN_APPLE, 1, 150),
                new Offer(net.minecraft.world.item.Items.OAK_LOG, 32, 300),
                new Offer(net.minecraft.world.item.Items.STONE, 64, 150),
                new Offer(net.minecraft.world.item.Items.OBSIDIAN, 16, 240),
                new Offer(net.minecraft.world.item.Items.ARROW, 32, 96),
                new Offer(net.minecraft.world.item.Items.ENDER_PEARL, 4, 90),
                new Offer(net.minecraft.world.item.Items.EXPERIENCE_BOTTLE, 16, 480),
                new Offer(net.minecraft.world.item.Items.IRON_INGOT, 16, 240),
                new Offer(net.minecraft.world.item.Items.DIAMOND, 1, 150));
    }

    private int openShop(ServerPlayer p) {
        var items = new net.minecraft.world.SimpleContainer(27);
        String[] commands = new String[27];
        var offers = offers();
        for (int i = 0; i < offers.size(); i++) {
            Offer o = offers.get(i);
            var stack = new net.minecraft.world.item.ItemStack(o.item(), o.amount());
            lore(stack, "Buy " + o.amount() + " for $" + o.price());
            items.setItem(i, stack);
            commands[i] = "shop " + i;
        }
        menu(p, "Shop", items, commands);
        return 1;
    }

    private int buyShop(ServerPlayer p, int slot) {
        var offers = offers();
        if (slot >= offers.size()) return 0;
        Offer o = offers.get(slot);
        MinecraftServer s = p.level().getServer();
        if (money(s, p, 0) < o.price()) return say(p.createCommandSourceStack(), "Not enough money.");
        money(s, p, -o.price());
        giveBack(p, new net.minecraft.world.item.ItemStack(o.item(), o.amount()));
        return say(p.createCommandSourceStack(), "Bought for $" + o.price());
    }

    // Sell price by rarity. Anything not listed is common and sells for $1.
    private static int value(net.minecraft.world.item.ItemStack stack) {
        String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        return switch (id) {
            case "nether_star", "dragon_egg", "elytra", "heavy_core", "mace", "enchanted_golden_apple", "netherite_block", "beacon", "dragon_head" -> 5000;
            case "netherite_ingot", "netherite_upgrade_smithing_template", "trident" -> 1500;
            case "diamond_block" -> 900;
            case "netherite_scrap", "ancient_debris", "heart_of_the_sea", "wither_skeleton_skull", "shulker_box" -> 500;
            case "emerald_block" -> 450;
            case "shulker_shell", "echo_shard" -> 250;
            case "gold_block" -> 180;
            case "diamond", "diamond_ore", "deepslate_diamond_ore", "totem_of_undying", "golden_apple", "nautilus_shell", "sponge", "wet_sponge" -> 100;
            case "iron_block" -> 90;
            case "emerald", "emerald_ore", "deepslate_emerald_ore", "ghast_tear", "breeze_rod" -> 50;
            case "coal_block" -> 27;
            case "gold_ingot", "raw_gold", "experience_bottle", "blaze_rod" -> 20;
            case "ender_pearl" -> 15;
            case "iron_ingot", "raw_iron", "obsidian", "slime_ball", "phantom_membrane" -> 10;
            case "lapis_lazuli", "redstone", "quartz", "amethyst_shard", "copper_ingot", "gunpowder", "leather" -> 5;
            case "cooked_beef", "cooked_porkchop", "oak_log", "spruce_log", "birch_log", "jungle_log", "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log", "pale_oak_log", "string", "bone" -> 4;
            case "coal", "charcoal" -> 3;
            case "bread", "wheat", "carrot", "potato", "sugar_cane", "arrow" -> 2;
            default -> 1;
        };
    }

    private void openSell(ServerPlayer p) {
        var items = new net.minecraft.world.SimpleContainer(27);
        p.openMenu(new net.minecraft.world.SimpleMenuProvider((id, own, viewer) ->
            new net.minecraft.world.inventory.ChestMenu(net.minecraft.world.inventory.MenuType.GENERIC_9x3, id, own, items, 3) {
                @Override
                public void removed(net.minecraft.world.entity.player.Player player) {
                    super.removed(player);
                    long total = 0;
                    for (int i = 0; i < items.getContainerSize(); i++) {
                        var stack = items.removeItemNoUpdate(i);
                        if (stack.isEmpty()) continue;
                        // Enchanted, renamed, damaged or filled items are handed back, not sold.
                        if (stack.getComponentsPatch().isEmpty()) total += (long) value(stack) * stack.getCount();
                        else giveBack(p, stack);
                    }
                    if (total == 0) return;
                    MinecraftServer s = p.level().getServer();
                    int paid = (int) Math.min(total, Integer.MAX_VALUE - money(s, p, 0));
                    money(s, p, paid);
                    say(p.createCommandSourceStack(), "Sold for $" + paid);
                }
            }, Component.literal("Put items in, then close")));
    }

    private static void lore(net.minecraft.world.item.ItemStack stack, String text) {
        stack.set(net.minecraft.core.component.DataComponents.LORE,
                new net.minecraft.world.item.component.ItemLore(java.util.List.of(Component.literal(text))));
    }

    // Auction listings are saved as "ah.<id>" = "sellerUUID sellerName price itemJson".
    private static com.mojang.serialization.DynamicOps<com.google.gson.JsonElement> ops(ServerPlayer p) {
        return p.level().getServer().registryAccess().createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
    }

    private static net.minecraft.world.item.ItemStack decode(ServerPlayer p, String json) {
        return net.minecraft.world.item.ItemStack.CODEC.parse(ops(p), com.google.gson.JsonParser.parseString(json))
                .result().orElse(net.minecraft.world.item.ItemStack.EMPTY);
    }

    private int listItem(ServerPlayer p, int price) {
        var held = p.getMainHandItem();
        if (held.isEmpty()) return say(p.createCommandSourceStack(), "Hold the item you want to sell.");
        long mine = homes.stringPropertyNames().stream()
                .filter(k -> k.startsWith("ah.") && homes.getProperty(k).startsWith(p.getStringUUID())).count();
        if (mine >= 5) return say(p.createCommandSourceStack(), "You can only have 5 listings.");
        var json = net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops(p), held).result();
        if (json.isEmpty()) return say(p.createCommandSourceStack(), "That item can't be listed.");
        homes.setProperty("ah." + System.currentTimeMillis() + "-" + p.getStringUUID().substring(0, 8),
                p.getStringUUID() + " " + p.getScoreboardName() + " " + price + " " + json.get());
        p.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.ItemStack.EMPTY);
        save();
        return say(p.createCommandSourceStack(), "Listed for $" + price);
    }

    private int openAuctions(ServerPlayer p, int page) {
        var keys = homes.stringPropertyNames().stream().filter(k -> k.startsWith("ah.")).sorted().toList();
        var items = new net.minecraft.world.SimpleContainer(27);
        String[] commands = new String[27];
        int start = (int) Math.min((long) page * 26, keys.size());
        for (int i = 0; i < 26 && start + i < keys.size(); i++) {
            String key = keys.get(start + i);
            String[] v = homes.getProperty(key).split(" ", 4);
            var stack = decode(p, v[3]);
            if (stack.isEmpty()) continue;
            lore(stack, v[0].equals(p.getStringUUID()) ? "Your listing - click to take back"
                    : "$" + v[2] + " - sold by " + v[1]);
            items.setItem(i, stack);
            commands[i] = "ah buy " + key.substring(3);
        }
        if (keys.size() > 26) {
            button(items, commands, 26, net.minecraft.world.item.Items.ARROW, "Next page",
                    "ah page " + (start + 26 < keys.size() ? page + 1 : 0));
        }
        menu(p, "Auction House", items, commands);
        return 1;
    }

    private int buyListing(ServerPlayer p, String id) {
        String entry = homes.getProperty("ah." + id);
        if (entry == null) return say(p.createCommandSourceStack(), "That item has gone.");
        String[] v = entry.split(" ", 4);
        var stack = decode(p, v[3]);
        if (stack.isEmpty()) return say(p.createCommandSourceStack(), "That item can't be loaded.");
        if (!v[0].equals(p.getStringUUID())) {
            MinecraftServer s = p.level().getServer();
            int price = Integer.parseInt(v[2]);
            if (money(s, p, 0) < price) return say(p.createCommandSourceStack(), "Not enough money.");
            money(s, p, -price);
            var board = s.getScoreboard();
            var seller = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(v[1]), board.getObjective("money"));
            seller.set((int) Math.min((long) seller.get() + price, Integer.MAX_VALUE));
        }
        homes.remove("ah." + id);
        save();
        giveBack(p, stack);
        p.closeContainer();
        return say(p.createCommandSourceStack(), "You got the item.");
    }

    // Puts a stack in the inventory; whatever doesn't fit is dropped at the player's feet.
    private static void giveBack(ServerPlayer p, net.minecraft.world.item.ItemStack stack) {
        p.getInventory().add(stack);
        if (!stack.isEmpty()) {
            p.level().addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
                    p.level(), p.getX(), p.getY(), p.getZ(), stack));
        }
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
