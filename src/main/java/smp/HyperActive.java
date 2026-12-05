package smp;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;

public class HyperActive implements ModInitializer {
    private final Properties homes = new Properties();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("hyper-homes.properties");

    // Hyper Level & XP tuning constants
    private static final int PLAY_SECONDS_PER_XP = 300;           // 1 XP per 5 active minutes
    private static final int XP_PER_KILL = 10;
    private static final long KILL_XP_COOLDOWN_MS = 15 * 60_000L; // same victim: no XP for 15 min
    private static final int MAX_XP_KILLS_PER_HOUR = 5;
    private static final long AFK_AFTER_MS = 120_000L;            // no movement for 2 min = AFK

    // Advent calendar constants
    private static final ZoneId UK = ZoneId.of("Europe/London");
    private static final boolean ADVENT_CATCH_UP = false;         // true = players can claim days they missed

    // A teleport waiting for its countdown. target is null for homes.
    private static final class Warmup {
        final ServerPlayer player;
        final String command;
        final UUID target;
        final double x, y, z;
        int ticks = 100;

        Warmup(ServerPlayer p, String command, UUID target) {
            this.player = p;
            this.command = command;
            this.target = target;
            this.x = p.getX();
            this.y = p.getY();
            this.z = p.getZ();
        }
    }

    private record Request(UUID from, long expires) {}
    private record Tag(UUID attacker, long until) {}
    private record SignSearch(ServerLevel level, BlockPos pos, long started) {}

    private final Map<UUID, Warmup> warmups = new HashMap<>();
    private final Map<UUID, Request> requests = new HashMap<>();
    private final Map<UUID, Tag> tags = new HashMap<>();
    private final Map<UUID, SignSearch> signSearches = new HashMap<>();
    private final Map<UUID, BlockPos> lastPos = new HashMap<>();
    private final Map<UUID, Long> lastMoved = new HashMap<>();
    private final Map<UUID, Integer> activeSeconds = new HashMap<>();
    private final Map<String, Long> killCooldowns = new HashMap<>();
    private final Map<UUID, long[]> killWindow = new HashMap<>();
    private final Map<UUID, Integer> adventPrompted = new HashMap<>();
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

        // Bounties on player death
        ServerLivingEntityEvents.AFTER_DEATH.register((dead, source) -> {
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

        // Kills, deaths, and kill XP on player death
        ServerLivingEntityEvents.AFTER_DEATH.register((dead, source) -> {
            if (!(dead instanceof ServerPlayer victim)) {
                return;
            }
            this.bump("deaths." + victim.getStringUUID());
            if (source.getEntity() instanceof ServerPlayer killer && killer != victim) {
                this.bump("kills." + killer.getStringUUID());
                long now = System.currentTimeMillis();
                String pair = killer.getStringUUID() + ">" + victim.getStringUUID();
                Long last = this.killCooldowns.get(pair);
                long[] window = this.killWindow.computeIfAbsent(killer.getUUID(), k -> new long[]{now, 0});
                if (now - window[0] > 3_600_000L) {
                    window[0] = now;
                    window[1] = 0;
                }
                if (last != null && now - last < KILL_XP_COOLDOWN_MS) {
                    say(killer.createCommandSourceStack(), "No XP: you killed that player recently.");
                } else if (window[1] >= MAX_XP_KILLS_PER_HOUR) {
                    say(killer.createCommandSourceStack(), "No XP: kill XP limit reached for this hour.");
                } else {
                    this.killCooldowns.put(pair, now);
                    window[1]++;
                    this.addXp(killer, XP_PER_KILL);
                    say(killer.createCommandSourceStack(), "+" + XP_PER_KILL + " XP for the kill");
                }
            }
            this.save();
        });

        // Once-per-second sidebar and player updates
        ServerTickEvents.END_SERVER_TICK.register(s -> {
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
                line(p, "hyper.money", 10, Component.literal("Money: $" + money(s, p, 0)).withStyle(ChatFormatting.GREEN));
                line(p, "hyper.gems", 9, Component.literal("Gems: " + g).withStyle(ChatFormatting.AQUA));
                int ticks = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("time")).get();
                int seconds = Math.max(0, (1200 - ticks + 19) / 20);
                line(p, "hyper.timer", 8, Component.literal("Next gem: " + seconds + "s").withStyle(ChatFormatting.YELLOW));
                if (this.tickLevel(p)) {
                    this.save();
                }
                this.adventLine(p);
            }
        });

        // Teleport warmups
        ServerTickEvents.END_SERVER_TICK.register(s -> {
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
// Sign search editor poller
ServerTickEvents.END_SERVER_TICK.register(s -> this.pollSignSearches(s));
// Discord invite broadcast every 5 minutes (6000 ticks)
ServerTickEvents.END_SERVER_TICK.register(s -> {
if (s.getTickCount() % 6000 != 0 || s.getPlayerList().getPlayers().isEmpty()) {
return;
}
console(s,
"tellraw @a [{text:"Join our Discord: ",color:"yellow"},"
+ "{text:"discord.gg",color:"aqua",underlined:true,"
+ "click_event:{action:"open_url",url:"discord.gg"}}]");
});
// Combat tagger
ServerLivingEntityEvents.AFTER_DAMAGE.register((hurt, source, base, taken, blocked) -> {
if (!(hurt instanceof ServerPlayer victim) || !(source.getEntity() instanceof ServerPlayer attacker)
|| victim == attacker || !victim.isAlive()) return;
long until = System.currentTimeMillis() + 15000;
if (!tagged(victim)) say(victim.createCommandSourceStack(), "You're in combat! Don't log out for 15 seconds.");
if (!tagged(attacker)) say(attacker.createCommandSourceStack(), "You're in combat! Don't log out for 15 seconds.");
tags.put(victim.getUUID(), new Tag(attacker.getUUID(), until));
tags.put(attacker.getUUID(), new Tag(victim.getUUID(), until));
});
ServerLivingEntityEvents.AFTER_DEATH.register((dead, source) ->
tags.remove(dead.getUUID()));
ServerLifecycleEvents.SERVER_STARTING.register(s -> stopping = false);
ServerLifecycleEvents.SERVER_STOPPING.register(s -> stopping = true);
ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> {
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
d.register(Commands.literal("shop").executes(c ->
ShopCategories.openMain(c.getSource().getPlayerOrException())));
this.registerAuction(d, "ah");
this.registerAuction(d, "auction");
d.register(Commands.literal("gemshop").executes(c -> {
ServerPlayer p = c.getSource().getPlayerOrException();
var items = new SimpleContainer(27);
String[] commands = new String[27];
button(items, commands, 10, Items.TOTEM_OF_UNDYING, "Totem of Undying - 5 gems", "totembuy");
button(items, commands, 11, Items.NETHERITE_PICKAXE, "Gem Pickaxe - 60 gems", "gembuy");
button(items, commands, 12, Items.SPAWNER, "Skeleton Spawner - 300 gems", "spawnerbuy skeleton");
button(items, commands, 13, Items.FISHING_ROD, "Stab Shot rod - 40 gems", "stabbuy");
button(items, commands, 14, Items.TNT, "Nuke Shot rod - 150 gems", "nukebuy");
button(items, commands, 15, Items.SPAWNER, "Zombie Spawner - 225 gems", "spawnerbuy zombie");
button(items, commands, 16, Items.CHEST, "Extra home slot - 30 gems", "gemhome");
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
var items = new SimpleContainer(27);
for (int i = 0; i < top.size(); i++) {
button(items, new String[27], i, Items.PLAYER_HEAD,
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
for (String cmd : new String[]{"givegems", "removegems"}) {
d.register(Commands.literal(cmd)
.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
.then(Commands.argument("player", EntityArgument.player())
.then(Commands.argument("amount", IntegerArgumentType.integer(1))
.executes(c -> {
ServerPlayer target = EntityArgument.getPlayer(c, "player");
int amount = IntegerArgumentType.getInteger(c, "amount");
ServerScoreboard board = c.getSource().getServer().getScoreboard();
Objective gems = board.getObjective("gems");
if (gems == null) {
return say(c.getSource(), "The gems objective doesn't exist yet.");
}
ScoreAccess score = board.getOrCreatePlayerScore(
ScoreHolder.forNameOnly(target.getScoreboardName()), gems);
int change = cmd.equals("givegems")
? Math.min(amount, Integer.MAX_VALUE - score.get())
: -Math.min(amount, score.get());
score.set(score.get() + change);
return say(c.getSource(),
target.getScoreboardName() + " now has " + score.get() + " gems");
}))));
}
d.register(Commands.literal("spawn").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
.then(Commands.literal("stash").executes(c -> {
String name = c.getSource().getPlayerOrException().getScoreboardName();
for (int x = 2; x <= 4; x++) {
console(c.getSource().getServer(), "execute at " + name + " run setblock ~" + x
+ " ~ ~ minecraft:chest{Items:[{Slot:13b,id:"minecraft:cobblestone",count:1}]} keep");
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
Container items = inventory ? target.getInventory() : target.getEnderChestInventory();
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
String text = StringArgumentType.getString(c, "message").replace("\", "\\").replace(""", "\"");
MinecraftServer s = c.getSource().getServer();
console(s, "bossbar add hyper:announce "Announcement"");
console(s, "bossbar set hyper:announce name {text:"" + text + "",color:"yellow",bold:true}");
console(s, "bossbar set hyper:announce players @a");
console(s, "bossbar set hyper:announce visible true");
console(s, "schedule function hyper:announce_end 10s replace");
return say(c.getSource(), "Announcement sent.");
})));
d.register(Commands.literal("playvideo")
.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
.then(Commands.argument("link", StringArgumentType.greedyString())
.executes(c -> {
String link = StringArgumentType.getString(c, "link").trim();
if (!isYoutubeLink(link)) {
return say(c.getSource(), "That isn't a valid YouTube link.");
}
String who = c.getSource().getTextName();
console(c.getSource().getServer(),
"tellraw @a [{text:"" + who + " shared a video: ",color:"yellow"},"
+ "{text:"[Click to watch]",color:"aqua",underlined:true,"
+ "click_event:{action:"open_url",url:"" + link + ""}}]");
return 1;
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
d.register(Commands.literal("spawnerbuy")
.then(Commands.argument("mob", StringArgumentType.word()).executes(c -> {
ServerPlayer p = c.getSource().getPlayerOrException();
String mob = StringArgumentType.getString(c, "mob");
int cost = switch (mob) {
case "skeleton" -> 300;
case "zombie" -> 225;
default -> -1;
};
if (cost < 0) {
return say(c.getSource(), "That spawner isn't for sale.");
}
ServerScoreboard board = c.getSource().getServer().getScoreboard();
ScoreAccess gems = board.getOrCreatePlayerScore(
ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("gems"));
if (gems.get() < cost) {
return say(c.getSource(), "You need " + cost + " gems.");
}
gems.set(gems.get() - cost);
console(c.getSource().getServer(),
"give " + p.getScoreboardName() + " spawner[block_entity_data={id:"minecraft:mob_spawner","
+ "SpawnData:{entity:{id:"minecraft:" + mob + ""}}},"
+ "item_name={text:"" + (mob.equals("zombie") ? "Zombie" : "Skeleton") + " Spawner"}]");
return say(c.getSource(), "Bought a " + mob + " spawner for " + cost + " gems.");
})));
d.register(Commands.literal("advent")
.executes(c -> this.openAdvent(c.getSource().getPlayerOrException()))
.then(Commands.literal("claim")
.then(Commands.argument("day", IntegerArgumentType.integer(1, 25))
.executes(c -> this.claimAdvent(c.getSource().getPlayerOrException(),
IntegerArgumentType.getInteger(c, "day"))))));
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
// ---------------------------------------------------------------- YouTube link validation
private static boolean isYoutubeLink(String link) {
if (link.length() > 200 || !link.matches("[A-Za-z0-9:/?=&._%#+~-]+")) {
return false;
}
try {
URI uri = URI.create(link);
String host = uri.getHost();
if (!"https".equals(uri.getScheme()) || host == null) {
return false;
}
host = host.toLowerCase(Locale.ROOT);
return host.equals("youtu.be") || host.equals("youtube.com")
|| host.equals("youtube.com") || host.equals("youtube.com")
|| host.equals("youtube.com");
} catch (IllegalArgumentException e) {
return false;
}
}
// ---------------------------------------------------------------- Hyper Level & XP
private void bump(String key) {
this.homes.setProperty(key, String.valueOf(this.number(key) + 1));
}
private void addXp(ServerPlayer p, int amount) {
String key = "xp." + p.getStringUUID();
int before = this.number(key);
int after = (int) Math.min((long) before + amount, Integer.MAX_VALUE);
this.homes.setProperty(key, String.valueOf(after));
if (after / 100 > before / 100) {
say(p.createCommandSourceStack(), "You reached Hyper Level " + after / 100 + "!");
}
}
private boolean tickLevel(ServerPlayer p) {
UUID id = p.getUUID();
long now = System.currentTimeMillis();
BlockPos pos = p.blockPosition();
if (!pos.equals(this.lastPos.put(id, pos))) {
this.lastMoved.put(id, now);
}
boolean awarded = false;
if (now - this.lastMoved.getOrDefault(id, now) < AFK_AFTER_MS) {
int secs = this.activeSeconds.merge(id, 1, Integer::sum);
if (secs >= PLAY_SECONDS_PER_XP) {
this.activeSeconds.put(id, 0);
this.addXp(p, 1);
awarded = true;
}
}
String uuid = p.getStringUUID();
int xp = this.number("xp." + uuid);
int level = xp / 100;
int progress = xp % 100;
int filled = progress / 10;
Component bar = Component.literal("█".repeat(filled)).withStyle(ChatFormatting.GREEN)
.append(Component.literal("░".repeat(10 - filled)).withStyle(ChatFormatting.DARK_GRAY))
.append(Component.literal(" " + progress + "/100").withStyle(ChatFormatting.GRAY));
line(p, "hyper.kills", 2,
Component.literal("Kills: " + this.number("kills." + uuid)).withStyle(ChatFormatting.RED));
line(p, "hyper.deaths", 1,
Component.literal("Deaths: " + this.number("deaths." + uuid)).withStyle(ChatFormatting.GRAY));
line(p, "hyper.level", 0,
Component.literal("Hyper Level " + level).withStyle(ChatFormatting.LIGHT_PURPLE));
line(p, "hyper.xp", -1, bar);
return awarded;
}
// ---------------------------------------------------------------- Advent Calendar (UK Time)
private static int adventToday() {
LocalDate d = LocalDate.now(UK);
return d.getMonthValue() == 12 ? d.getDayOfMonth() : 0;
}
private static int adventGems(int day) {
return 5 + day / 2;
}
private static int adventMoney(int day) {
return 1000 + 500 * day;
}
private String adventKey(ServerPlayer p) {
return "advent." + LocalDate.now(UK).getYear() + "." + p.getStringUUID();
}
private boolean adventClaimed(ServerPlayer p, int day) {
return (this.number(this.adventKey(p)) & (1 << (day - 1))) != 0;
}
private boolean adventClaimable(ServerPlayer p, int day) {
if (day < 1 || day > 25 || this.adventClaimed(p, day)) {
return false;
}
int today = adventToday();
return ADVENT_CATCH_UP ? day <= today : day == today;
}
private int claimAdvent(ServerPlayer p, int day) {
CommandSourceStack src = p.createCommandSourceStack();
if (!this.adventClaimable(p, day)) {
return say(src, this.adventClaimed(p, day)
? "You already claimed day " + day + "."
: "Day " + day + " can't be claimed right now.");
}
MinecraftServer s = p.level().getServer();
ServerScoreboard board = s.getScoreboard();
if (board.getObjective("gems") == null || board.getObjective("money") == null) {
return say(src, "The advent calendar isn't ready yet, try again in a moment.");
}
String key = this.adventKey(p);
this.homes.setProperty(key, String.valueOf(this.number(key) | (1 << (day - 1))));
this.save();
if (day == 25) {
console(s, "give " + p.getScoreboardName()
+ " spawner[block_entity_data={id:"minecraft:mob_spawner","
+ "SpawnData:{entity:{id:"minecraft:skeleton"}}},"
+ "item_name={text:"Skeleton Spawner"}]");
s.getPlayerList().broadcastSystemMessage(Component.literal(
p.getScoreboardName() + " opened day 25 of the advent calendar and got a Skeleton Spawner. Merry Christmas!"), false);
} else {
int gems = adventGems(day);
int money = adventMoney(day);
ScoreAccess g = board.getOrCreatePlayerScore(
ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("gems"));
g.set((int) Math.min((long) g.get() + gems, Integer.MAX_VALUE));
money(s, p, money);
say(src, "Advent day " + day + ": +" + gems + " gems and +$" + money);
}
return this.openAdvent(p);
}
private int openAdvent(ServerPlayer p) {
int today = adventToday();
SimpleContainer items = new SimpleContainer(27);
String[] commands = new String[27];
for (int day = 1; day <= 25; day++) {
boolean christmas = day == 25;
String reward = christmas ? "1 Skeleton Spawner"
: adventGems(day) + " gems + $" + adventMoney(day);
Item icon;
ChatFormatting color;
String status;
if (this.adventClaimed(p, day)) {
icon = Items.LIME_STAINED_GLASS_PANE;
color = ChatFormatting.GREEN;
status = "Claimed";
} else if (this.adventClaimable(p, day)) {
icon = christmas ? Items.SKELETON_SKULL : Items.CHEST;
color = ChatFormatting.GOLD;
status = "Click to claim!";
commands[day - 1] = "advent claim " + day;
} else if (day < today) {
icon = Items.RED_STAINED_GLASS_PANE;
color = ChatFormatting.RED;
status = "Missed";
} else {
icon = Items.GRAY_STAINED_GLASS_PANE;
color = ChatFormatting.GRAY;
status = "Opens " + day + " December";
}
ItemStack stack = new ItemStack((ItemLike) icon, day);
stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
Component.literal("Day " + day + (christmas ? " - Christmas" : "")).withStyle(color));
stack.set(net.minecraft.core.component.DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(List.of(
Component.literal(status).withStyle(color),
Component.literal("Reward: " + reward).withStyle(ChatFormatting.WHITE))));
items.setItem(day - 1, stack);
}
ItemStack info = new ItemStack((ItemLike) Items.PAPER);
info.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal("Advent Calendar").withStyle(ChatFormatting.AQUA));
info.set(net.minecraft.core.component.DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(List.of(
Component.literal("UK time: " + ZonedDateTime.now(UK)
.format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.UK))),
Component.literal("A new day opens at midnight UK time"))));
items.setItem(25, info);
menu(p, "Advent Calendar", items, commands);
return 1;
}
private void adventLine(ServerPlayer p) {
int today = adventToday();
boolean any = false;
for (int day = 1; day <= 25 && !any; day++) {
any = this.adventClaimable(p, day);
}
Component text;
if (any) {
text = Component.literal("Advent: /advent to claim").withStyle(ChatFormatting.YELLOW);
Integer last = this.adventPrompted.get(p.getUUID());
if (last == null || last != today) {
this.adventPrompted.put(p.getUUID(), today);
console(p.level().getServer(), "tellraw " + p.getScoreboardName()
+ " [{text:"Advent Calendar: ",color:"gold"},"
+ "{text:"[Claim advent]",color:"green",underlined:true,"
+ "click_event:{action:"suggest_command",command:"/advent"}}]");
}
} else if (today >= 1 && today <= 25) {
text = Component.literal("Advent: day " + today + " claimed").withStyle(ChatFormatting.GREEN);
} else if (today == 0) {
text = Component.literal("Advent: starts 1 Dec").withStyle(ChatFormatting.GRAY);
} else {
text = Component.literal("Advent: ended").withStyle(ChatFormatting.GRAY);
}
line(p, "hyper.advent", -2, text);
}
// ---------------------------------------------------------------- Homes
private int homeCommand(CommandSourceStack source, String cmd, String name)
throws com.mojang.brigadier.exceptions.CommandSyntaxException {
ServerPlayer p = source.getPlayerOrException();
String prefix = p.getStringUUID() + "/";
String key = prefix + name.toLowerCase(Locale.ROOT);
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
Optional.of(text),
Optional.of(net.minecraft.network.chat.numbers.BlankFormat.INSTANCE)));
}
private static void button(SimpleContainer items, String[] commands, int slot,
Item icon, String label, String command) {
var stack = new ItemStack(icon);
stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal(label));
items.setItem(slot, stack);
commands[slot] = command;
}
// A look-only chest: clicks never move items, they only run the button's command.
private static void menu(ServerPlayer p, String title, SimpleContainer items, String[] commands) {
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
public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int slot) {
return ItemStack.EMPTY;
}
}, Component.literal(title)));
}
// ---------------------------------------------------------------- Sell GUI & Prices
// Sell price by rarity. Anything not listed is common and sells for $1.
private static int value(ItemStack stack) {
String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
return switch (id) {
case "nether_star", "dragon_egg", "elytra", "heavy_core", "mace", "enchanted_golden_apple", "netherite_block", "beacon", "dragon_head" -> 5000;
case "netherite_ingot", "netherite_upgrade_smithing_template", "trident" -> 1500;
case "diamond_block" -> 900;
case "netherite_scrap", "ancient_debris", "heart_of_the_sea", "shulker_box" -> 500;
case "emerald_block" -> 450;
case "echo_shard" -> 250;
case "gold_block" -> 180;
case "diamond", "diamond_ore", "deepslate_diamond_ore", "totem_of_undying", "golden_apple", "sponge", "wet_sponge" -> 100;
case "iron_block" -> 90;
case "emerald", "emerald_ore", "deepslate_emerald_ore" -> 50;
case "coal_block" -> 27;
case "gold_ingot", "raw_gold", "experience_bottle" -> 20;
case "iron_ingot", "raw_iron", "obsidian" -> 10;
case "lapis_lazuli", "redstone", "quartz", "amethyst_shard", "copper_ingot" -> 5;
case "cooked_beef", "cooked_porkchop", "oak_log", "spruce_log", "birch_log", "jungle_log", "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log", "pale_oak_log" -> 4;
case "coal", "charcoal" -> 3;
case "bread", "wheat", "carrot", "potato", "sugar_cane" -> 2;
case "rotten_flesh", "bone", "string", "spider_eye", "gunpowder", "arrow", "leather",
"feather", "ender_pearl", "slime_ball", "phantom_membrane", "blaze_rod", "ghast_tear",
"breeze_rod", "magma_cream", "ink_sac", "glow_ink_sac", "prismarine_shard",
"prismarine_crystals", "rabbit_hide", "rabbit_foot", "scute", "armadillo_scute",
"shulker_shell", "nautilus_shell", "wither_skeleton_skull", "poisonous_potato" -> 10;
default -> 1;
};
}
private void openSell(ServerPlayer p) {
var items = new SimpleContainer(27);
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
private static void lore(ItemStack stack, String text) {
stack.set(net.minecraft.core.component.DataComponents.LORE,
new net.minecraft.world.item.component.ItemLore(List.of(Component.literal(text))));
}
// ---------------------------------------------------------------- Auction House & Sign Search
private static com.mojang.serialization.DynamicOps<com.google.gson.JsonElement> ops(ServerPlayer p) {
return p.level().getServer().registryAccess().createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
}
private static ItemStack decode(ServerPlayer p, String json) {
return ItemStack.CODEC.parse(ops(p), com.google.gson.JsonParser.parseString(json))
.result().orElse(ItemStack.EMPTY);
}
private void registerAuction(CommandDispatcher d, String name) {
d.register(Commands.literal(name)
.executes(c -> this.openAuctions(c.getSource().getPlayerOrException(), 0))
.then(Commands.literal("sell")
.then(Commands.argument("price", IntegerArgumentType.integer(1))
.executes(c -> this.listItem(c.getSource().getPlayerOrException(),
IntegerArgumentType.getInteger(c, "price"))))
.then(Commands.argument("item", StringArgumentType.word())
.suggests((c, b) -> {
String typed = b.getRemaining().toLowerCase(Locale.ROOT);
for (Item i : BuiltInRegistries.ITEM) {
String id = BuiltInRegistries.ITEM.getKey(i).getPath();
if (id.startsWith(typed)) {
b.suggest(id);
}
}
return b.buildFuture();
})
.then(Commands.argument("amount", IntegerArgumentType.integer(1, 99))
.then(Commands.argument("priceper", IntegerArgumentType.integer(1))
.executes(c -> this.listMany(c.getSource().getPlayerOrException(),
StringArgumentType.getString(c, "item"),
IntegerArgumentType.getInteger(c, "amount"),
IntegerArgumentType.getInteger(c, "priceper")))))))
.then(Commands.literal("page")
.then(Commands.argument("page", IntegerArgumentType.integer(0))
.executes(c -> this.openAuctions(c.getSource().getPlayerOrException(),
IntegerArgumentType.getInteger(c, "page")))))
.then(Commands.literal("search")
.then(Commands.argument("query", StringArgumentType.greedyString())
.executes(c -> this.openAuctions(c.getSource().getPlayerOrException(), 0,
StringArgumentType.getString(c, "query")))))
.then(Commands.literal("searchpage")
.then(Commands.argument("page", IntegerArgumentType.integer(0))
.then(Commands.argument("query", StringArgumentType.greedyString())
.executes(c -> this.openAuctions(c.getSource().getPlayerOrException(),
IntegerArgumentType.getInteger(c, "page"),
StringArgumentType.getString(c, "query"))))))
.then(Commands.literal("searchprompt")
.executes(c -> {
ServerPlayer p = c.getSource().getPlayerOrException();
p.closeContainer();
this.openSearchSign(p);
return 1;
}))
.then(Commands.literal("buy")
.then(Commands.argument("id", StringArgumentType.word())
.executes(c -> this.buyListing(c.getSource().getPlayerOrException(),
StringArgumentType.getString(c, "id"))))));
}
private int listMany(ServerPlayer p, String itemName, int amount, int each) {
CommandSourceStack src = p.createCommandSourceStack();
Item item = null;
for (Item i : BuiltInRegistries.ITEM) {
if (BuiltInRegistries.ITEM.getKey(i).getPath().equals(itemName.toLowerCase(Locale.ROOT))) {
item = i;
break;
}
}
if (item == null || item == Items.AIR) {
return say(src, "Unknown item: " + itemName);
}
ItemStack listing = new ItemStack((ItemLike) item, amount);
if (amount > listing.getMaxStackSize()) {
return say(src, "You can list at most " + listing.getMaxStackSize() + " of that per listing.");
}
long total = (long) each * amount;
if (total > Integer.MAX_VALUE) {
return say(src, "That total price is too high.");
}
long mine = this.homes.stringPropertyNames().stream()
.filter(k -> k.startsWith("ah.") && this.homes.getProperty(k).startsWith(p.getStringUUID())).count();
if (mine >= 5L) {
return say(src, "You can only have 5 listings.");
}
Optional json = ItemStack.CODEC.encodeStart(ops(p), (Object) listing).result();
if (json.isEmpty()) {
return say(src, "That item can't be listed.");
}
ItemStack probe = new ItemStack((ItemLike) item);
Container inv = p.getInventory();
int have = 0;
for (int i = 0; i < 36; i++) {
ItemStack s = inv.getItem(i);
if (ItemStack.isSameItemSameComponents(s, probe)) {
have += s.getCount();
}
}
if (have < amount) {
return say(src, "You only have " + have + " of that (plain items only).");
}
int left = amount;
for (int i = 0; i < 36 && left > 0; i++) {
ItemStack s = inv.getItem(i);
if (ItemStack.isSameItemSameComponents(s, probe)) {
int take = Math.min(left, s.getCount());
s.shrink(take);
left -= take;
}
}
this.homes.setProperty("ah." + System.currentTimeMillis() + "-" + p.getStringUUID().substring(0, 8),
p.getStringUUID() + " " + p.getScoreboardName() + " " + total + " " + json.get());
this.save();
return say(src, "Listed " + amount + " for $" + total + " ($" + each + " each)");
}
private int listItem(ServerPlayer p, int price) {
var held = p.getMainHandItem();
if (held.isEmpty()) return say(p.createCommandSourceStack(), "Hold the item you want to sell.");
long mine = homes.stringPropertyNames().stream()
.filter(k -> k.startsWith("ah.") && homes.getProperty(k).startsWith(p.getStringUUID())).count();
if (mine >= 5) return say(p.createCommandSourceStack(), "You can only have 5 listings.");
var json = ItemStack.CODEC.encodeStart(ops(p), held).result();
if (json.isEmpty()) return say(p.createCommandSourceStack(), "That item can't be listed.");
homes.setProperty("ah." + System.currentTimeMillis() + "-" + p.getStringUUID().substring(0, 8),
p.getStringUUID() + " " + p.getScoreboardName() + " " + price + " " + json.get());
p.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, ItemStack.EMPTY);
save();
return say(p.createCommandSourceStack(), "Listed for $" + price);
}
private int openAuctions(ServerPlayer p, int page) {
return this.openAuctions(p, page, "");
}
private boolean matchesSearch(ServerPlayer p, String key, String q) {
String[] v = this.homes.getProperty(key).split(" ", 4);
ItemStack stack = decode(p, v[3]);
if (stack.isEmpty()) {
return false;
}
String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
return v[1].toLowerCase(Locale.ROOT).contains(q)
|| id.contains(q.replace(' ', '_'))
|| stack.getHoverName().getString().toLowerCase(Locale.ROOT).contains(q);
}
private int openAuctions(ServerPlayer p, int page, String query) {
String q = query.toLowerCase(Locale.ROOT).trim();
List keys = this.homes.stringPropertyNames().stream()
.filter(k -> k.startsWith("ah."))
.filter(k -> q.isEmpty() || this.matchesSearch(p, k, q))
.sorted().toList();
SimpleContainer items = new SimpleContainer(27);
String[] commands = new String[27];
int start = (int) Math.min((long) page * 25L, (long) keys.size());
for (int i = 0; i < 25 && start + i < keys.size(); ++i) {
String key = keys.get(start + i);
String[] v = this.homes.getProperty(key).split(" ", 4);
ItemStack stack = decode(p, v[3]);
if (stack.isEmpty()) continue;
lore(stack, v[0].equals(p.getStringUUID())
? "Your listing - click to take back"
: "$" + v[2] + " - sold by " + v[1]);
items.setItem(i, stack);
commands[i] = "ah buy " + key.substring(3);
}
button(items, commands, 25, Items.COMPASS,
q.isEmpty() ? "Search" : "Searching: " + q + " (click to search again)", "ah searchprompt");
if (keys.size() > 25) {
int next = start + 25 < keys.size() ? page + 1 : 0;
button(items, commands, 26, Items.ARROW, "Next page",
q.isEmpty() ? "ah page " + next : "ah searchpage " + next + " " + q);
}
menu(p, q.isEmpty() ? "Auction House" : "Auction House - " + q, items, commands);
return 1;
}
private void chatSearchPrompt(ServerPlayer p) {
console(p.level().getServer(), "tellraw " + p.getScoreboardName()
+ " {text:"[Click here, then type what to search for]",color:"aqua","
+ "click_event:{action:"suggest_command",command:"/ah search "}}");
}
private void openSearchSign(ServerPlayer p) {
if (this.signSearches.containsKey(p.getUUID())) {
return;
}
ServerLevel level = (ServerLevel) p.level();
BlockPos pos = null;
for (int dy = 2; dy <= 4; dy++) {
BlockPos t = p.blockPosition().above(dy);
if (level.getBlockState(t).isAir()) {
pos = t;
break;
}
}
if (pos == null) {
this.chatSearchPrompt(p);
return;
}
level.setBlock(pos, Blocks.OAK_SIGN.defaultBlockState(), 2);
BlockEntity be = level.getBlockEntity(pos);
if (!(be instanceof SignBlockEntity sign)) {
level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
this.chatSearchPrompt(p);
return;
}
sign.updateText(t -> t.setMessage(2, Component.literal("Search the"))
.setMessage(3, Component.literal("auction house")), true);
sign.setAllowedPlayerEditor(p.getUUID());
p.openTextEdit(sign, true);
this.signSearches.put(p.getUUID(), new SignSearch(level, pos, level.getServer().getTickCount()));
}
private void pollSignSearches(MinecraftServer s) {
if (this.signSearches.isEmpty()) {
return;
}
Iterator<Map.Entry<UUID, SignSearch>> it = this.signSearches.entrySet().iterator();
while (it.hasNext()) {
Map.Entry<UUID, SignSearch> e = it.next();
SignSearch ss = e.getValue();
long age = s.getTickCount() - ss.started();
if (age < 5) {
continue;
}
BlockEntity be = ss.level().getBlockEntity(ss.pos());
ServerPlayer p = s.getPlayerList().getPlayer(e.getKey());
String query = "";
boolean finished = !(be instanceof SignBlockEntity) || age > 1200;
if (be instanceof SignBlockEntity sign && sign.getPlayerWhoMayEdit() == null) {
finished = true;
SignText text = sign.getFrontText();
query = (text.getMessage(0, false).getString() + " " + text.getMessage(1, false).getString()).trim();
}
if (!finished) {
continue;
}
it.remove();
ss.level().setBlock(ss.pos(), Blocks.AIR.defaultBlockState(), 2);
if (p != null) {
this.openAuctions(p, 0, query);
}
}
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
// ---------------------------------------------------------------- Utilities
private static void giveBack(ServerPlayer p, ItemStack stack) {
p.getInventory().add(stack);
if (!stack.isEmpty()) {
p.level().addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
p.level(), p.getX(), p.getY(), p.getZ(), stack));
}
}
private void run(CommandDispatcher d, String name, String command) {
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

---

### 2. `ShopCategories.java`
Create this new file at `src/main/java/smp/ShopCategories.java`:

```java
package smp;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;

/**
 * Category shop: /shop opens a menu with Food, Combat, Miscellaneous, Building,
 * Enchanted Books and Potions. Each category is a paged 6-row GUI.
 * Left click = buy 1, right click = buy a full stack (books and potions don't stack, so 1).
 */
public final class ShopCategories {
    public enum Category {
        FOOD("Food", Items.COOKED_BEEF),
        COMBAT("Combat", Items.DIAMOND_SWORD),
        MISC("Miscellaneous", Items.FIREWORK_ROCKET),
        BUILDING("Building", Items.BRICKS),
        BOOKS("Enchanted Books", Items.ENCHANTED_BOOK),
        POTIONS("Potions", Items.POTION);

        final String label;
        final Item icon;

        Category(String label, Item icon) {
            this.label = label;
            this.icon = icon;
        }
    }

    /** One thing for sale: the item (with its components), the price for ONE, and a name for chat. */
    private record Entry(ItemStack stack, int price, String label) {}

    private record Ench(String id, int max) {}

    private record Form(String item, double mult, String suffix) {}

    private static final int PAGE_SIZE = 45; // rows 0-4, bottom row is navigation

    // Admin / unobtainable things that should never be sold, plus the items that are sold
    // as variants in the Enchanted Books / Potions categories instead.
    private static final Set<String> BLOCKED = Set.of(
        "air", "bedrock", "barrier", "light", "command_block", "chain_command_block",
        "repeating_command_block", "command_block_minecart", "structure_block", "structure_void",
        "jigsaw", "test_block", "test_instance_block", "spawner", "trial_spawner", "vault",
        "end_portal_frame", "reinforced_deepslate", "budding_amethyst", "farmland",
        "petrified_oak_slab", "chorus_plant", "debug_stick", "knowledge_book",
        "potion", "splash_potion", "lingering_potion", "tipped_arrow", "enchanted_book");

    // id and max level. Unknown ids on your game version are skipped automatically.
    private static final List<Ench> ENCHANTS = List.of(
        new Ench("sharpness", 5), new Ench("smite", 5), new Ench("bane_of_arthropods", 5),
        new Ench("knockback", 2), new Ench("fire_aspect", 2), new Ench("looting", 3),
        new Ench("sweeping_edge", 3), new Ench("efficiency", 5), new Ench("silk_touch", 1),
        new Ench("unbreaking", 3), new Ench("fortune", 3), new Ench("power", 5),
        new Ench("punch", 2), new Ench("flame", 1), new Ench("infinity", 1),
        new Ench("luck_of_the_sea", 3), new Ench("lure", 3), new Ench("loyalty", 3),
        new Ench("impaling", 5), new Ench("riptide", 3), new Ench("channeling", 1),
        new Ench("multishot", 1), new Ench("quick_charge", 3), new Ench("piercing", 4),
        new Ench("density", 5), new Ench("breach", 4), new Ench("wind_burst", 3),
        new Ench("lunge", 3), new Ench("mending", 1), new Ench("protection", 4),
        new Ench("fire_protection", 4), new Ench("blast_protection", 4),
        new Ench("projectile_protection", 4), new Ench("feather_falling", 4),
        new Ench("respiration", 3), new Ench("aqua_affinity", 1), new Ench("thorns", 3),
        new Ench("depth_strider", 3), new Ench("frost_walker", 2), new Ench("soul_speed", 3),
        new Ench("swift_sneaking", 3), new Ench("binding_curse", 1), new Ench("vanishing_curse", 1));

    private static final List<String> POTION_TYPES = List.of(
        "night_vision", "long_night_vision", "invisibility", "long_invisibility",
        "leaping", "long_leaping", "strong_leaping", "fire_resistance", "long_fire_resistance",
        "swiftness", "long_swiftness", "strong_swiftness", "slowness", "long_slowness",
        "strong_slowness", "turtle_master", "long_turtle_master", "strong_turtle_master",
        "water_breathing", "long_water_breathing", "healing", "strong_healing",
        "harming", "strong_harming", "poison", "long_poison", "strong_poison",
        "regeneration", "long_regeneration", "strong_regeneration", "strength",
        "long_strength", "strong_strength", "weakness", "long_weakness", "luck",
        "slow_falling", "long_slow_falling", "wind_charged", "weaving", "oozing", "infested");

    private static final List<Form> FORMS = List.of(
        new Form("potion", 1.0, ""),
        new Form("splash_potion", 1.5, " (Splash)"),
        new Form("lingering_potion", 2.5, " (Lingering)"));

    private static Map<Category, List<Entry>> catalog;

    private ShopCategories() {}

    // ---------------------------------------------------------------- building the catalog

    private static String id(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    private static String pretty(String id) {
        StringBuilder sb = new StringBuilder();
        for (String word : id.split("_")) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return sb.toString();
    }

    private static boolean isCombat(String p) {
        return p.endsWith("_sword") || p.endsWith("_axe") || p.endsWith("_pickaxe")
            || p.endsWith("_shovel") || p.endsWith("_hoe") || p.endsWith("_spear")
            || p.endsWith("_helmet") || p.endsWith("_chestplate") || p.endsWith("_leggings")
            || p.endsWith("_boots") || p.endsWith("_armor")
            || p.equals("mace") || p.equals("bow") || p.equals("crossbow") || p.equals("trident")
            || p.equals("shield") || p.equals("shears") || p.equals("fishing_rod")
            || p.equals("flint_and_steel") || p.equals("brush")
            || p.equals("arrow") || p.equals("spectral_arrow");
    }

    private static ItemStack decode(MinecraftServer s, String json) {
        return ItemStack.CODEC
            .parse(s.registryAccess().createSerializationContext(JsonOps.INSTANCE), JsonParser.parseString(json))
            .result().orElse(ItemStack.EMPTY);
    }

    private static ItemStack book(MinecraftServer s, String enchant, int level) {
        String id = "minecraft:" + enchant;
        // Current format first, then the older {"levels": {...}} wrapper as a fallback.
        ItemStack st = decode(s, "{\"id\":\"minecraft:enchanted_book\",\"count\":1,\"components\":"
            + "{\"minecraft:stored_enchantments\":{\"" + id + "\":" + level + "}}}");
        if (st.isEmpty()) {
            st = decode(s, "{\"id\":\"minecraft:enchanted_book\",\"count\":1,\"components\":"
                + "{\"minecraft:stored_enchantments\":{\"levels\":{\"" + id + "\":" + level + "}}}}");
        }
        return st;
    }

    private static ItemStack potion(MinecraftServer s, String form, String type) {
        return decode(s, "{\"id\":\"minecraft:" + form + "\",\"count\":1,\"components\":"
            + "{\"minecraft:potion_contents\":{\"potion\":\"minecraft:" + type + "\"}}}");
    }

    private static String roman(int n) {
        return switch (n) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            default -> String.valueOf(n);
        };
    }

    private static synchronized void build(MinecraftServer s) {
        if (catalog != null) {
            return;
        }
        Map<Category, List<Entry>> c = new EnumMap<>(Category.class);
        for (Category cat : Category.values()) {
            c.put(cat, new ArrayList<>());
        }
        for (Item item : BuiltInRegistries.ITEM) {
            String p = id(item);
            if (BLOCKED.contains(p) || p.startsWith("infested_") || p.endsWith("_spawn_egg")) {
                continue;
            }
            ItemStack stack = new ItemStack((ItemLike) item);
            Category cat;
            if (stack.has(DataComponents.FOOD)) {
                cat = Category.FOOD;
            } else if (isCombat(p)) {
                cat = Category.COMBAT;
            } else if (item instanceof BlockItem) {
                cat = Category.BUILDING;
            } else {
                cat = Category.MISC;
            }
            c.get(cat).add(new Entry(stack, price(item, cat), pretty(p)));
        }
        for (Ench e : ENCHANTS) {
            for (int level = 1; level <= e.max(); level++) {
                ItemStack b = book(s, e.id(), level);
                if (!b.isEmpty()) {
                    c.get(Category.BOOKS).add(new Entry(b, enchantPrice(e.id(), level),
                        pretty(e.id()) + " " + roman(level) + " book"));
                }
            }
        }
        for (Form f : FORMS) {
for (String type : POTION_TYPES) {
ItemStack st = potion(s, f.item(), type);
if (!st.isEmpty()) {
c.get(Category.POTIONS).add(new Entry(st, potionPrice(type, f.mult()),
pretty(type) + f.suffix()));
}
}
}
catalog = c;
}
// ---------------------------------------------------------------- pricing (price for ONE item)
private static int enchantPrice(String id, int level) {
int base = switch (id) {
case "mending" -> 5000;
case "infinity" -> 2000;
case "silk_touch" -> 1000;
case "binding_curse", "vanishing_curse" -> 100;
case "unbreaking", "fortune", "protection" -> 400;
case "soul_speed", "swift_sneaking", "wind_burst", "density", "breach", "frost_walker" -> 450;
default -> 300;
};
return base * level * (level + 1) / 2; // 1x, 3x, 6x, 10x, 15x
}
private static int potionPrice(String type, double formMult) {
String root = type.replace("long_", "").replace("strong_", "");
int base = switch (root) {
case "healing", "regeneration", "strength", "swiftness", "fire_resistance", "turtle_master" -> 150;
case "luck", "wind_charged", "weaving", "oozing", "infested" -> 120;
default -> 100;
};
double mod = (type.startsWith("long_") || type.startsWith("strong_")) ? 1.5 : 1.0;
return (int) Math.round(base * mod * formMult);
}
static int price(Item item, Category cat) {
String p = id(item);
int tier = tier(p);
if (p.equals("mace")) return 7500;
if (p.equals("trident")) return 2250;
if (p.equals("elytra")) return 7500;
if (cat == Category.COMBAT) {
if (p.endsWith("_helmet") || p.endsWith("_chestplate") || p.endsWith("_leggings") || p.endsWith("_boots")) {
return Math.max(40, (int) (tier * 1.3));
}
if (tier > 0) return tier;
return switch (p) {
case "bow" -> 100;
case "crossbow" -> 150;
case "shield" -> 120;
case "arrow" -> 3;
case "spectral_arrow" -> 8;
default -> 60;
};
}
int base = (int) Math.ceil(value(p) * 1.5);
return switch (cat) {
case FOOD -> Math.max(5, base);
case MISC -> Math.max(10, base);
default -> Math.max(2, base);
};
}
// Same per-item base values as the /sell GUI in HyperActive.value(); buy price = value x 1.5.
private static int value(String id) {
return switch (id) {
case "nether_star", "dragon_egg", "elytra", "heavy_core", "mace", "enchanted_golden_apple", "netherite_block", "beacon", "dragon_head" -> 5000;
case "netherite_ingot", "netherite_upgrade_smithing_template", "trident" -> 1500;
case "diamond_block" -> 900;
case "netherite_scrap", "ancient_debris", "heart_of_the_sea", "shulker_box" -> 500;
case "emerald_block" -> 450;
case "echo_shard" -> 250;
case "gold_block" -> 180;
case "diamond", "diamond_ore", "deepslate_diamond_ore", "totem_of_undying", "golden_apple", "sponge", "wet_sponge" -> 100;
case "iron_block" -> 90;
case "emerald", "emerald_ore", "deepslate_emerald_ore" -> 50;
case "coal_block" -> 27;
case "gold_ingot", "raw_gold", "experience_bottle" -> 20;
case "iron_ingot", "raw_iron", "obsidian" -> 10;
case "lapis_lazuli", "redstone", "quartz", "amethyst_shard", "copper_ingot" -> 5;
case "cooked_beef", "cooked_porkchop", "oak_log", "spruce_log", "birch_log", "jungle_log", "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log", "pale_oak_log" -> 4;
case "coal", "charcoal" -> 3;
case "bread", "wheat", "carrot", "potato", "sugar_cane" -> 2;
case "rotten_flesh", "bone", "string", "spider_eye", "gunpowder", "arrow", "leather",
"feather", "ender_pearl", "slime_ball", "phantom_membrane", "blaze_rod", "ghast_tear",
"breeze_rod", "magma_cream", "ink_sac", "glow_ink_sac", "prismarine_shard",
"prismarine_crystals", "rabbit_hide", "rabbit_foot", "scute", "armadillo_scute",
"shulker_shell", "nautilus_shell", "wither_skeleton_skull", "poisonous_potato" -> 10;
default -> 1;
};
}
private static int tier(String p) {
if (p.startsWith("netherite_")) return 3000;
if (p.startsWith("diamond_")) return 900;
if (p.startsWith("iron_")) return 300;
if (p.startsWith("chainmail_")) return 250;
if (p.startsWith("golden_")) return 150;
if (p.startsWith("copper_")) return 120;
if (p.startsWith("stone_")) return 60;
if (p.startsWith("leather_")) return 50;
if (p.startsWith("wooden_")) return 40;
if (p.startsWith("turtle_")) return 300;
return 0;
}
// ---------------------------------------------------------------- menus
public static int openMain(ServerPlayer p) {
build(p.level().getServer());
SimpleContainer inv = new SimpleContainer(27);
Category[] cats = Category.values();
int[] slots = {10, 11, 12, 14, 15, 16};
for (int i = 0; i < cats.length; i++) {
ItemStack icon = new ItemStack((ItemLike) cats[i].icon);
icon.set(DataComponents.CUSTOM_NAME, Component.literal(cats[i].label));
icon.set(DataComponents.LORE, new ItemLore(List.of(
Component.literal(catalog.get(cats[i]).size() + " items"))));
inv.setItem(slots[i], icon);
}
p.openMenu(new SimpleMenuProvider((id, own, viewer) -> new ChestMenu(MenuType.GENERIC_9x3, id, own, (Container) inv, 3) {
@Override
public void clicked(int slot, int button, ContainerInput input, Player player) {
if (input == ContainerInput.PICKUP) {
for (int i = 0; i < slots.length; i++) {
if (slot == slots[i]) {
openCategory(p, cats[i], 0);
return;
}
}
}
this.sendAllDataToRemote();
}
@Override
public ItemStack quickMoveStack(Player player, int slot) {
return ItemStack.EMPTY;
}
}, Component.literal("Shop")));
return 1;
}
public static void openCategory(ServerPlayer p, Category cat, int page) {
build(p.level().getServer());
List all = catalog.get(cat);
int pages = Math.max(1, (all.size() + PAGE_SIZE - 1) / PAGE_SIZE);
int pg = Math.max(0, Math.min(page, pages - 1));
int start = pg * PAGE_SIZE;
SimpleContainer inv = new SimpleContainer(54);
Entry[] bySlot = new Entry[54];
for (int i = 0; i < PAGE_SIZE && start + i < all.size(); i++) {
Entry e = all.get(start + i);
ItemStack shown = e.stack().copy();
int max = shown.getMaxStackSize();
List lore = new ArrayList<>();
lore.add(Component.literal("$" + e.price() + " each"));
if (max > 1) {
lore.add(Component.literal("Left click: buy 1"));
lore.add(Component.literal("Right click: buy " + max));
} else {
lore.add(Component.literal("Click to buy"));
}
shown.set(DataComponents.LORE, new ItemLore(lore));
inv.setItem(i, shown);
bySlot[i] = e;
}
nav(inv, 45, Items.BARRIER, "Back to categories");
if (pg > 0) nav(inv, 48, Items.ARROW, "Previous page");
nav(inv, 49, Items.PAPER, cat.label + " - page " + (pg + 1) + "/" + pages);
if (pg < pages - 1) nav(inv, 50, Items.ARROW, "Next page");
p.openMenu(new SimpleMenuProvider((id, own, viewer) -> new ChestMenu(MenuType.GENERIC_9x6, id, own, (Container) inv, 6) {
@Override
public void clicked(int slot, int button, ContainerInput input, Player player) {
if (input == ContainerInput.PICKUP && slot >= 0 && slot < 54) {
if (bySlot[slot] != null) {
int max = bySlot[slot].stack().getMaxStackSize();
buy(p, bySlot[slot], button == 1 ? max : 1);
} else if (slot == 45) {
openMain(p);
return;
} else if (slot == 48 && pg > 0) {
openCategory(p, cat, pg - 1);
return;
} else if (slot == 50 && pg < pages - 1) {
openCategory(p, cat, pg + 1);
return;
}
}
this.sendAllDataToRemote();
}
@Override
public ItemStack quickMoveStack(Player player, int slot) {
return ItemStack.EMPTY;
}
}, Component.literal("Shop - " + cat.label)));
}
private static void nav(SimpleContainer inv, int slot, Item icon, String label) {
ItemStack s = new ItemStack((ItemLike) icon);
s.set(DataComponents.CUSTOM_NAME, Component.literal(label));
inv.setItem(slot, s);
}
// ---------------------------------------------------------------- buying
private static void buy(ServerPlayer p, Entry e, int amount) {
long total = (long) e.price() * amount;
MinecraftServer s = p.level().getServer();
ServerScoreboard board = s.getScoreboard();
ScoreAccess score = board.getOrCreatePlayerScore(
ScoreHolder.forNameOnly(p.getScoreboardName()), board.getObjective("money"));
if (score.get() < total) {
p.sendSystemMessage(Component.literal("Not enough money. You need $" + total + "."));
return;
}
score.set((int) (score.get() - total));
ItemStack give = e.stack().copy();
give.setCount(amount);
p.getInventory().add(give);
if (!give.isEmpty()) {
p.level().addFreshEntity(new ItemEntity(p.level(), p.getX(), p.getY(), p.getZ(), give));
}
p.sendSystemMessage(Component.literal("Bought " + amount + " x "
+ e.label().toLowerCase(Locale.ROOT) + " for $" + total));
}
}
