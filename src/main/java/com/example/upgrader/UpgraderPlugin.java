package com.example.upgrader;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public class UpgraderPlugin extends JavaPlugin implements Listener {

    static class Session {
        Material input, target;
        int inputCount = 1, targetCount = 1;
        boolean spinning, awaitSearch;
        String search = "";
        int page;
        Runnable finish;
        BukkitTask task;
    }

    static class MainHolder implements InventoryHolder {
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    static class CatalogHolder implements InventoryHolder {
        Inventory inv;
        List<Material> list = new ArrayList<>();
        @Override public Inventory getInventory() { return inv; }
    }

    private static final Material[] CYCLE = {
            Material.RED_STAINED_GLASS_PANE, Material.ORANGE_STAINED_GLASS_PANE,
            Material.YELLOW_STAINED_GLASS_PANE, Material.LIME_STAINED_GLASS_PANE,
            Material.CYAN_STAINED_GLASS_PANE, Material.BLUE_STAINED_GLASS_PANE,
            Material.PURPLE_STAINED_GLASS_PANE, Material.MAGENTA_STAINED_GLASS_PANE
    };

    private NamespacedKey key;
    private final ItemValues values = new ItemValues();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, Deque<Long>> attempts = new HashMap<>();
    private final Random rnd = new Random();
    private double houseEdge, minChance, maxChance;
    private int spinTicks, maxTargetCount, attemptLimit, attemptWindow;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        key = new NamespacedKey(this, "upgrader");
        loadSettings();
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    private void loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();
        houseEdge = c.getDouble("house-edge", 0.95);
        minChance = c.getDouble("min-chance", 0.01);
        maxChance = c.getDouble("max-chance", 0.95);
        spinTicks = Math.max(4, c.getInt("spin-ticks", 40));
        maxTargetCount = Math.max(1, c.getInt("max-target-count", 64));
        attemptLimit = c.getInt("attempt-limit", 0);
        attemptWindow = c.getInt("attempt-window-seconds", 60);
        Map<String, Double> ov = new HashMap<>();
        ConfigurationSection sec = c.getConfigurationSection("value-overrides");
        if (sec != null) for (String k : sec.getKeys(false)) ov.put(k, sec.getDouble(k));
        values.reload(ov, c.getStringList("blacklist"), c.getDouble("global-multiplier", 1.0));
    }

    // ---------- допоміжне ----------
    private static Component t(String s, NamedTextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private static String fmt(double v) {
        if (v == Math.floor(v)) return String.valueOf((long) v);
        return String.format(Locale.US, "%.2f", v);
    }

    private ItemStack pane(Material m) {
        ItemStack i = new ItemStack(m);
        ItemMeta mm = i.getItemMeta();
        mm.displayName(Component.text(" "));
        i.setItemMeta(mm);
        return i;
    }

    private ItemStack button(Material m, Component name, Component... lore) {
        ItemStack i = new ItemStack(m);
        ItemMeta mm = i.getItemMeta();
        mm.displayName(name);
        mm.lore(Arrays.asList(lore));
        i.setItemMeta(mm);
        return i;
    }

    private ItemStack makeItem() {
        ItemStack it = new ItemStack(Material.NETHER_STAR);
        ItemMeta m = it.getItemMeta();
        m.displayName(t("Апгрейдер", NamedTextColor.GOLD));
        m.lore(List.of(t("ПКМ — відкрити станцію прокачки", NamedTextColor.GRAY)));
        m.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(m);
        return it;
    }

    private boolean isUpgrader(ItemStack it) {
        return it != null && it.hasItemMeta()
                && it.getItemMeta().getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }

    private Session session(Player p) {
        return sessions.computeIfAbsent(p.getUniqueId(), k -> new Session());
    }

    private int owned(Player p, Material m) {
        ItemStack plain = new ItemStack(m);
        int n = 0;
        for (ItemStack st : p.getInventory().getStorageContents()) {
            if (st != null && st.isSimilar(plain)) n += st.getAmount();
        }
        return n;
    }

    private void take(Player p, Material m, int n) {
        ItemStack plain = new ItemStack(m);
        ItemStack[] cont = p.getInventory().getStorageContents();
        for (int i = 0; i < cont.length && n > 0; i++) {
            ItemStack st = cont[i];
            if (st == null || !st.isSimilar(plain)) continue;
            int r = Math.min(n, st.getAmount());
            st.setAmount(st.getAmount() - r);
            n -= r;
            if (st.getAmount() <= 0) cont[i] = null;
        }
        p.getInventory().setStorageContents(cont);
    }

    private void giveItems(Player p, Material m, int n) {
        int max = Math.max(1, m.getMaxStackSize());
        while (n > 0) {
            int c = Math.min(n, max);
            n -= c;
            Map<Integer, ItemStack> left = p.getInventory().addItem(new ItemStack(m, c));
            for (ItemStack l : left.values()) p.getWorld().dropItemNaturally(p.getLocation(), l);
        }
    }

    private double chance(Session s) {
        double iv = values.value(s.input) * s.inputCount;
        double tv = values.value(s.target) * s.targetCount;
        if (iv <= 0 || tv <= 0) return 0;
        return Math.max(minChance, Math.min(maxChance, houseEdge * iv / tv));
    }

    private long cooldownLeft(Player p) {
        if (attemptLimit <= 0 || attemptWindow <= 0) return 0;
        Deque<Long> d = attempts.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        long win = attemptWindow * 1000L;
        while (!d.isEmpty() && now - d.peekFirst() > win) d.removeFirst();
        if (d.size() < attemptLimit) return 0;
        return (d.peekFirst() + win - now) / 1000 + 1;
    }

    private void later(Runnable r) {
        Bukkit.getScheduler().runTask(this, r);
    }

    // ---------- меню ----------
    private void openMain(Player p) {
        Session s = session(p);
        MainHolder h = new MainHolder();
        Inventory inv = Bukkit.createInventory(h, 27, Component.text("ITEM UPGRADER", NamedTextColor.GOLD));
        h.inv = inv;
        renderMain(p, inv, s);
        p.openInventory(inv);
    }

    private void renderMain(Player p, Inventory inv, Session s) {
        for (int i = 0; i < 27; i++) inv.setItem(i, pane(Material.GRAY_STAINED_GLASS_PANE));

        if (s.input == null) {
            inv.setItem(10, button(Material.ITEM_FRAME, t("Обери предмет, який віддаєш", NamedTextColor.YELLOW),
                    t("Клікни предмет у своєму інвентарі", NamedTextColor.GRAY)));
        } else {
            ItemStack it = new ItemStack(s.input, Math.max(1, Math.min(64, s.inputCount)));
            ItemMeta mm = it.getItemMeta();
            mm.lore(List.of(
                    t("Кількість: " + s.inputCount + " (є " + owned(p, s.input) + ")", NamedTextColor.WHITE),
                    t("Ціна за шт.: " + fmt(values.value(s.input)), NamedTextColor.YELLOW),
                    t("ЛКМ — прибрати", NamedTextColor.GRAY)));
            it.setItemMeta(mm);
            inv.setItem(10, it);
        }
        inv.setItem(9, button(Material.RED_CONCRETE, t("−", NamedTextColor.RED), t("Shift: −16", NamedTextColor.GRAY)));
        inv.setItem(11, button(Material.LIME_CONCRETE, t("+", NamedTextColor.GREEN), t("Shift: +16", NamedTextColor.GRAY)));

        if (s.target == null) {
            inv.setItem(16, button(Material.ITEM_FRAME, t("Обери бажаний предмет", NamedTextColor.YELLOW),
                    t("Клік — відкрити каталог", NamedTextColor.GRAY)));
        } else {
            ItemStack it = new ItemStack(s.target, Math.max(1, Math.min(64, s.targetCount)));
            ItemMeta mm = it.getItemMeta();
            mm.lore(List.of(
                    t("Кількість: " + s.targetCount, NamedTextColor.WHITE),
                    t("Ціна за шт.: " + fmt(values.value(s.target)), NamedTextColor.YELLOW),
                    t("Клік — змінити в каталозі", NamedTextColor.GRAY)));
            it.setItemMeta(mm);
            inv.setItem(16, it);
        }
        inv.setItem(15, button(Material.RED_CONCRETE, t("−", NamedTextColor.RED), t("Shift: −16", NamedTextColor.GRAY)));
        inv.setItem(17, button(Material.LIME_CONCRETE, t("+", NamedTextColor.GREEN), t("Shift: +16", NamedTextColor.GRAY)));

        if (s.input != null && s.target != null) {
            double c = chance(s);
            inv.setItem(13, button(Material.PAPER, t("Шанс успіху: " + String.format(Locale.US, "%.1f%%", c * 100), NamedTextColor.AQUA),
                    t("Віддаєш: " + fmt(values.value(s.input) * s.inputCount), NamedTextColor.GRAY),
                    t("Хочеш: " + fmt(values.value(s.target) * s.targetCount), NamedTextColor.GRAY)));
            inv.setItem(22, button(Material.EMERALD, t("ПРОКАЧАТИ", NamedTextColor.GREEN),
                    t("У разі невдачі предмети втрачаються!", NamedTextColor.RED)));
        } else {
            inv.setItem(13, button(Material.PAPER, t("Обери обидва предмети", NamedTextColor.GRAY)));
        }
    }

    private void openCatalog(Player p, Session s) {
        List<Material> list = values.catalog(s.search);
        int pages = Math.max(1, (list.size() + 44) / 45);
        if (s.page >= pages) s.page = pages - 1;
        if (s.page < 0) s.page = 0;
        CatalogHolder h = new CatalogHolder();
        h.list = list;
        Inventory inv = Bukkit.createInventory(h, 54, Component.text("Каталог " + (s.page + 1) + "/" + pages));
        h.inv = inv;
        for (int i = 0; i < 45; i++) {
            int idx = s.page * 45 + i;
            if (idx >= list.size()) break;
            Material m = list.get(idx);
            ItemStack it = new ItemStack(m);
            ItemMeta mm = it.getItemMeta();
            if (mm != null) {
                mm.lore(List.of(t("Ціна: " + fmt(values.value(m)), NamedTextColor.YELLOW),
                        t("Клік — вибрати", NamedTextColor.GRAY)));
                it.setItemMeta(mm);
            }
            inv.setItem(i, it);
        }
        for (int i = 45; i < 54; i++) inv.setItem(i, pane(Material.GRAY_STAINED_GLASS_PANE));
        inv.setItem(45, button(Material.ARROW, t("← Назад", NamedTextColor.WHITE)));
        inv.setItem(47, button(Material.COMPASS, t("Пошук", NamedTextColor.AQUA),
                t(s.search.isEmpty() ? "Фільтра немає" : "Зараз: " + s.search, NamedTextColor.GRAY)));
        inv.setItem(49, button(Material.BARRIER, t("До станції", NamedTextColor.RED)));
        inv.setItem(51, button(Material.HOPPER, t("Скинути пошук", NamedTextColor.YELLOW)));
        inv.setItem(53, button(Material.ARROW, t("Далі →", NamedTextColor.WHITE)));
        p.openInventory(inv);
    }

    // ---------- події ----------
    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Inventory top = e.getView().getTopInventory();
        InventoryHolder h = top.getHolder();
        if (h instanceof MainHolder) {
            e.setCancelled(true);
            Session s = session(p);
            if (s.spinning) return;
            Inventory clicked = e.getClickedInventory();
            if (clicked == null) return;
            if (clicked == top) {
                handleMain(p, s, top, e.getSlot(), e.isShiftClick());
            } else {
                ItemStack c = e.getCurrentItem();
                if (c == null || c.getType().isAir()) return;
                Material m = c.getType();
                if (!c.isSimilar(new ItemStack(m))) {
                    p.sendMessage(t("Можна віддавати лише звичайні предмети (без зачарувань і назв).", NamedTextColor.RED));
                    return;
                }
                if (values.value(m) <= 0) {
                    p.sendMessage(t("Цей предмет не можна прокачувати.", NamedTextColor.RED));
                    return;
                }
                s.input = m;
                s.inputCount = Math.max(1, c.getAmount());
                renderMain(p, top, s);
            }
        } else if (h instanceof CatalogHolder ch) {
            e.setCancelled(true);
            if (e.getClickedInventory() != top) return;
            Session s = session(p);
            int slot = e.getSlot();
            if (slot < 45) {
                int idx = s.page * 45 + slot;
                if (idx < ch.list.size()) {
                    s.target = ch.list.get(idx);
                    s.targetCount = 1;
                    later(() -> openMain(p));
                }
            } else if (slot == 45) {
                if (s.page > 0) s.page--;
                later(() -> openCatalog(p, s));
            } else if (slot == 53) {
                s.page++;
                later(() -> openCatalog(p, s));
            } else if (slot == 49) {
                later(() -> openMain(p));
            } else if (slot == 51) {
                s.search = "";
                s.page = 0;
                later(() -> openCatalog(p, s));
            } else if (slot == 47) {
                s.awaitSearch = true;
                later(() -> {
                    p.closeInventory();
                    p.sendMessage(t("Напиши в чат назву предмета (або «-» щоб скасувати).", NamedTextColor.AQUA));
                });
            }
        }
    }

    private void handleMain(Player p, Session s, Inventory inv, int slot, boolean shift) {
        int step = shift ? 16 : 1;
        switch (slot) {
            case 9 -> s.inputCount = Math.max(1, s.inputCount - step);
            case 11 -> {
                if (s.input != null) s.inputCount = Math.min(Math.max(1, owned(p, s.input)), s.inputCount + step);
            }
            case 10 -> {
                s.input = null;
                s.inputCount = 1;
            }
            case 15 -> s.targetCount = Math.max(1, s.targetCount - step);
            case 17 -> s.targetCount = Math.min(maxTargetCount, s.targetCount + step);
            case 16 -> {
                later(() -> openCatalog(p, s));
                return;
            }
            case 22 -> {
                startUpgrade(p, s, inv);
                return;
            }
            default -> {
                return;
            }
        }
        renderMain(p, inv, s);
    }

    private void startUpgrade(Player p, Session s, Inventory inv) {
        if (s.input == null || s.target == null) {
            p.sendMessage(t("Обери обидва предмети.", NamedTextColor.RED));
            return;
        }
        if (s.input == s.target) {
            p.sendMessage(t("Предмети однакові.", NamedTextColor.RED));
            return;
        }
        if (owned(p, s.input) < s.inputCount) {
            p.sendMessage(t("У тебе немає стільки предметів.", NamedTextColor.RED));
            renderMain(p, inv, s);
            return;
        }
        long wait = cooldownLeft(p);
        if (wait > 0) {
            p.sendMessage(t("Кулдаун: ще " + wait + " с.", NamedTextColor.RED));
            return;
        }
        double ch = chance(s);
        boolean win = rnd.nextDouble() < ch;
        take(p, s.input, s.inputCount);
        if (attemptLimit > 0 && attemptWindow > 0) {
            attempts.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>()).addLast(System.currentTimeMillis());
        }
        s.spinning = true;
        final Material target = s.target;
        final int count = s.targetCount;

        s.finish = () -> {
            s.spinning = false;
            if (s.task != null) s.task.cancel();
            s.finish = null;
            if (win) giveItems(p, target, count);
            if (p.isOnline()) {
                if (win) {
                    p.sendMessage(t("УСПІХ! Ти отримав " + count + "× " + target.name().toLowerCase(), NamedTextColor.GREEN));
                    p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
                } else {
                    p.sendMessage(t("ПРОВАЛ. Предмети втрачено.", NamedTextColor.RED));
                    p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                }
                Inventory top = p.getOpenInventory().getTopInventory();
                if (top.getHolder() instanceof MainHolder) {
                    renderMain(p, top, s);
                    Material c = win ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE;
                    for (int i = 0; i < 9; i++) top.setItem(i, pane(c));
                    top.setItem(13, button(win ? Material.LIME_CONCRETE : Material.RED_CONCRETE,
                            t(win ? "УСПІХ!" : "ПРОВАЛ", win ? NamedTextColor.GREEN : NamedTextColor.RED)));
                }
            }
        };

        s.task = new BukkitRunnable() {
            int ticks = 0;
            @Override
            public void run() {
                ticks += 2;
                if (ticks >= spinTicks) {
                    if (s.finish != null) s.finish.run();
                    return;
                }
                if (!p.isOnline()) return;
                Inventory top = p.getOpenInventory().getTopInventory();
                if (top.getHolder() instanceof MainHolder) {
                    for (int i = 0; i < 9; i++) top.setItem(i, pane(CYCLE[(ticks / 2 + i) % CYCLE.length]));
                    top.setItem(13, button(Material.CLOCK, t("Крутиться... " + String.format(Locale.US, "%.1f%%", ch * 100), NamedTextColor.YELLOW)));
                    p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.2f);
                }
            }
        }.runTaskTimer(this, 0L, 2L);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        InventoryHolder h = e.getView().getTopInventory().getHolder();
        if (h instanceof MainHolder || h instanceof CatalogHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!isUpgrader(e.getItem())) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (!p.hasPermission("upgrader.use")) return;
        openMain(p);
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        Session s = sessions.get(p.getUniqueId());
        if (s == null || !s.awaitSearch) return;
        e.setCancelled(true);
        String q = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        s.awaitSearch = false;
        s.search = q.equals("-") || q.equalsIgnoreCase("скасувати") ? "" : q;
        s.page = 0;
        later(() -> openCatalog(p, s));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s != null && s.finish != null) s.finish.run();
    }

    // ---------- команди ----------
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "open" : args[0].toLowerCase();
        switch (sub) {
            case "open" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Лише для гравців.");
                    return true;
                }
                openMain(p);
            }
            case "give" -> {
                if (!sender.hasPermission("upgrader.admin")) {
                    sender.sendMessage(t("Немає прав.", NamedTextColor.RED));
                    return true;
                }
                Player target = args.length > 1 ? Bukkit.getPlayerExact(args[1])
                        : (sender instanceof Player pp ? pp : null);
                if (target == null) {
                    sender.sendMessage(t("Гравця не знайдено. Використання: /upgrader give [гравець]", NamedTextColor.RED));
                    return true;
                }
                Map<Integer, ItemStack> left = target.getInventory().addItem(makeItem());
                for (ItemStack l : left.values()) target.getWorld().dropItemNaturally(target.getLocation(), l);
                sender.sendMessage(t("Видано апгрейдер гравцю " + target.getName(), NamedTextColor.GREEN));
            }
            case "reload" -> {
                if (!sender.hasPermission("upgrader.admin")) {
                    sender.sendMessage(t("Немає прав.", NamedTextColor.RED));
                    return true;
                }
                loadSettings();
                sender.sendMessage(t("Конфіг перезавантажено.", NamedTextColor.GREEN));
            }
            case "price" -> {
                if (args.length < 2) {
                    sender.sendMessage(t("Використання: /upgrader price <MATERIAL> [ціна|reset]", NamedTextColor.RED));
                    return true;
                }
                Material m = Material.matchMaterial(args[1]);
                if (m == null) {
                    sender.sendMessage(t("Невідомий предмет.", NamedTextColor.RED));
                    return true;
                }
                if (args.length == 2) {
                    double v = values.value(m);
                    sender.sendMessage(t(m.name() + ": " + (v > 0 ? fmt(v) : "заборонено"), NamedTextColor.YELLOW));
                    return true;
                }
                if (!sender.hasPermission("upgrader.admin")) {
                    sender.sendMessage(t("Немає прав.", NamedTextColor.RED));
                    return true;
                }
                if (args[2].equalsIgnoreCase("reset")) {
                    getConfig().set("value-overrides." + m.name(), null);
                } else {
                    try {
                        double v = Double.parseDouble(args[2]);
                        if (v <= 0) throw new NumberFormatException();
                        getConfig().set("value-overrides." + m.name(), v);
                    } catch (NumberFormatException ex) {
                        sender.sendMessage(t("Ціна має бути числом більше 0.", NamedTextColor.RED));
                        return true;
                    }
                }
                saveConfig();
                loadSettings();
                sender.sendMessage(t("Ціну " + m.name() + " оновлено: " + fmt(values.value(m)), NamedTextColor.GREEN));
            }
            default -> sender.sendMessage(t("/upgrader <open|give|reload|price>", NamedTextColor.GRAY));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1) return List.of("open", "give", "reload", "price");
        if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            List<String> names = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
            return names;
        }
        return List.of();
    }
}
