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
                if (!st.isEmpty()) {c.get(Category.POTIONS).add(new Entry(st, potionPrice(type, f.mult()),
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