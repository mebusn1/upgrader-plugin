package com.example.upgrader;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.*;

import java.util.*;

/** Ціни предметів: базова таблиця + розрахунок із рецептів + свої ціни з конфігу. */
public class ItemValues {
    private static final Map<Material, Double> BASE = new HashMap<>();
    private static final String[] EXCLUDE = {
            "SPAWN_EGG", "COMMAND_BLOCK", "BEDROCK", "BARRIER", "STRUCTURE_", "JIGSAW", "DEBUG_STICK",
            "KNOWLEDGE_BOOK", "END_PORTAL", "SPAWNER", "REINFORCED_DEEPSLATE", "INFESTED_",
            "BUDDING_AMETHYST", "CHORUS_PLANT", "FARMLAND", "PETRIFIED", "TEST_", "VAULT"
    };

    private static void base(String name, double v) {
        Material m = Material.matchMaterial(name);
        if (m != null) BASE.put(m, v);
    }

    static {
        for (Material m : Material.values()) {
            String n = m.name();
            if (n.startsWith("LEGACY_")) continue;
            if (n.endsWith("_LOG") || n.endsWith("_STEM")) BASE.put(m, 2.0);
        }
        base("COBBLESTONE", 1); base("COBBLED_DEEPSLATE", 1); base("STONE", 1);
        base("DIRT", 0.5); base("SAND", 0.5); base("RED_SAND", 0.5); base("GRAVEL", 0.5);
        base("CLAY_BALL", 2); base("NETHERRACK", 0.5); base("END_STONE", 2); base("OBSIDIAN", 10);
        base("COAL", 4); base("CHARCOAL", 4); base("COPPER_INGOT", 5); base("IRON_INGOT", 10);
        base("GOLD_INGOT", 20); base("DIAMOND", 100); base("EMERALD", 60); base("LAPIS_LAZULI", 5);
        base("REDSTONE", 3); base("QUARTZ", 8); base("NETHERITE_SCRAP", 150); base("AMETHYST_SHARD", 10);
        base("STRING", 2); base("LEATHER", 8); base("FEATHER", 2); base("BONE", 3); base("SLIME_BALL", 10);
        base("BLAZE_ROD", 30); base("ENDER_PEARL", 40); base("NETHER_STAR", 2000); base("GHAST_TEAR", 60);
        base("GUNPOWDER", 4); base("SUGAR_CANE", 1); base("WHEAT", 2); base("WHEAT_SEEDS", 0.5);
        base("PRISMARINE_SHARD", 6); base("PRISMARINE_CRYSTALS", 8); base("NAUTILUS_SHELL", 40);
        base("HEART_OF_THE_SEA", 300); base("ECHO_SHARD", 80); base("DRAGON_BREATH", 120);
        base("PHANTOM_MEMBRANE", 15); base("ENDER_EYE", 50); base("TOTEM_OF_UNDYING", 300);
        base("ELYTRA", 800); base("SHULKER_SHELL", 80); base("DRAGON_EGG", 3000);
        base("WITHER_SKELETON_SKULL", 400); base("ANCIENT_DEBRIS", 160); base("BREEZE_ROD", 25);
    }

    private final Map<Material, Double> overrides = new HashMap<>();
    private final Set<Material> blacklist = new HashSet<>();
    private final Map<Material, Double> cache = new HashMap<>();
    private double global = 1.0;

    public void reload(Map<String, Double> ov, List<String> black, double globalMultiplier) {
        overrides.clear();
        blacklist.clear();
        cache.clear();
        global = globalMultiplier <= 0 ? 1.0 : globalMultiplier;
        for (Map.Entry<String, Double> e : ov.entrySet()) {
            Material m = Material.matchMaterial(e.getKey());
            if (m != null && e.getValue() > 0) overrides.put(m, e.getValue());
        }
        for (String s : black) {
            Material m = Material.matchMaterial(s);
            if (m != null) blacklist.add(m);
        }
    }

    public boolean allowed(Material m) {
        if (m == null || !m.isItem() || m.isAir() || m.name().startsWith("LEGACY_")) return false;
        if (blacklist.contains(m) || m.name().equals("LIGHT")) return false;
        String n = m.name();
        for (String x : EXCLUDE) if (n.contains(x)) return false;
        return true;
    }

    /** Ціна предмета або -1, якщо його не можна використовувати. */
    public double value(Material m) {
        if (!allowed(m)) return -1;
        double v = raw(m, new HashSet<>());
        if (v <= 0) return -1;
        return Math.max(0.01, v * global);
    }

    public List<Material> catalog(String search) {
        String q = search == null ? "" : search.trim().toUpperCase().replace(' ', '_');
        List<Material> out = new ArrayList<>();
        for (Material m : Material.values()) {
            if (!allowed(m)) continue;
            if (!q.isEmpty() && !m.name().contains(q)) continue;
            if (value(m) > 0) out.add(m);
        }
        out.sort(Comparator.comparingDouble(this::value).thenComparing(Material::name));
        return out;
    }

    private double raw(Material m, Set<Material> stack) {
        Double c = cache.get(m);
        if (c != null) return c;
        Double o = overrides.get(m);
        if (o != null) return o;
        Double b = BASE.get(m);
        if (b != null) return b;
        if (!stack.add(m)) return -1;
        double best = -1;
        for (Recipe r : Bukkit.getRecipesFor(new ItemStack(m))) {
            double v = recipeCost(r, stack);
            if (v > 0 && (best < 0 || v < best)) best = v;
        }
        String n = m.name();
        if (best < 0 && n.startsWith("NETHERITE_") && !n.equals("NETHERITE_INGOT")) {
            Material d = Material.matchMaterial("DIAMOND_" + n.substring("NETHERITE_".length()));
            if (d != null) {
                double dv = raw(d, stack);
                double iv = raw(Material.NETHERITE_INGOT, stack);
                if (dv > 0 && iv > 0) best = dv + iv;
            }
        }
        if (best < 0) best = 5;
        stack.remove(m);
        best = Math.round(best * 100.0) / 100.0;
        cache.put(m, best);
        return best;
    }

    private double recipeCost(Recipe r, Set<Material> stack) {
        double total = 0;
        int amount = Math.max(1, r.getResult().getAmount());
        if (r instanceof ShapedRecipe sr) {
            Map<Character, RecipeChoice> map = sr.getChoiceMap();
            for (String row : sr.getShape()) {
                for (char ch : row.toCharArray()) {
                    RecipeChoice rc = map.get(ch);
                    if (rc == null) continue;
                    double v = choiceValue(rc, stack);
                    if (v < 0) return -1;
                    total += v;
                }
            }
        } else if (r instanceof ShapelessRecipe sl) {
            for (RecipeChoice rc : sl.getChoiceList()) {
                double v = choiceValue(rc, stack);
                if (v < 0) return -1;
                total += v;
            }
        } else if (r instanceof CookingRecipe<?> cr) {
            double v = choiceValue(cr.getInputChoice(), stack);
            if (v < 0) return -1;
            total = v + 1;
        } else if (r instanceof StonecuttingRecipe st) {
            double v = choiceValue(st.getInputChoice(), stack);
            if (v < 0) return -1;
            total = v + 0.5;
        } else {
            return -1;
        }
        return total / amount;
    }

    private double choiceValue(RecipeChoice rc, Set<Material> stack) {
        if (rc instanceof RecipeChoice.MaterialChoice mc) {
            double best = -1;
            for (Material x : mc.getChoices()) {
                double v = raw(x, stack);
                if (v > 0 && (best < 0 || v < best)) best = v;
            }
            return best;
        }
        if (rc instanceof RecipeChoice.ExactChoice ec) {
            for (ItemStack s : ec.getChoices()) {
                double v = raw(s.getType(), stack);
                if (v > 0) return v;
            }
        }
        return -1;
    }
}
