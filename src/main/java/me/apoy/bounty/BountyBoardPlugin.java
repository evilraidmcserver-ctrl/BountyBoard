package me.apoy.bounty;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class BountyBoardPlugin extends JavaPlugin implements Listener {
    /** Absolute ceiling regardless of config, so a bad max-amount cannot re-open minting. */
    private static final double HARD_MAX_AMOUNT = 100_000_000.0;
    private static final double DEFAULT_MAX_AMOUNT = 1_000_000.0;
    private static final double DEFAULT_MIN_AMOUNT = 100.0;

    private Economy economy;
    private final Map<UUID, Double> bounties = new HashMap<>();
    private final Map<UUID, String> names = new HashMap<>();
    private final Map<UUID, Long> setCooldowns = new HashMap<>();
    private File dataFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "bounties.yml");
        loadData();
        refreshEconomy();
        getServer().getPluginManager().registerEvents(this, this);
        if (economy == null) {
            getLogger().warning("BountyBoard enabled WITHOUT an economy provider: "
                    + "/bounty set and bounty payouts are disabled until one registers. "
                    + "Existing bounties are kept, not paid out.");
        } else {
            getLogger().info("BountyBoard enabled. Economy: available");
        }
    }

    @Override
    public void onDisable() { saveData(); }

    /**
     * (Re)resolve the Vault economy provider. Called again on use when missing,
     * because an economy plugin may register after this plugin enables.
     * Returns true only when a provider is actually available.
     */
    private boolean refreshEconomy() {
        if (economy != null) return true;
        try {
            if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
            RegisteredServiceProvider<Economy> rsp =
                    getServer().getServicesManager().getRegistration(Economy.class);
            if (rsp != null) economy = rsp.getProvider();
        } catch (Throwable t) {
            economy = null;
            getLogger().warning("Economy lookup failed: " + t);
        }
        return economy != null;
    }

    // --- config sanitising -------------------------------------------------

    private double maxAmount() {
        double max = getConfig().getDouble("max-amount", DEFAULT_MAX_AMOUNT);
        if (!Double.isFinite(max) || max <= 0) max = DEFAULT_MAX_AMOUNT;
        return Math.min(max, HARD_MAX_AMOUNT);
    }

    private double minAmount() {
        double min = getConfig().getDouble("min-amount", DEFAULT_MIN_AMOUNT);
        if (!Double.isFinite(min) || min <= 0) min = DEFAULT_MIN_AMOUNT;
        return Math.min(min, maxAmount());
    }

    private double taxRate() {
        double tax = getConfig().getDouble("tax-rate", 0.0);
        if (!Double.isFinite(tax)) return 0.0;
        return Math.max(0.0, Math.min(1.0, tax));
    }

    private long setCooldownMillis() {
        long seconds = getConfig().getLong("set-cooldown-seconds", 30);
        if (seconds < 0) seconds = 0;
        if (seconds > 3600) seconds = 3600;
        return seconds * 1000L;
    }

    /** Quantise down to cents: never charge/credit more than the typed/computed amount. */
    private static double quantise(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.DOWN).doubleValue();
    }

    private boolean isValidAmount(double amount) {
        return Double.isFinite(amount) && amount > 0 && amount <= maxAmount();
    }

    // --- messages ----------------------------------------------------------

    private static final Map<String, String> MESSAGE_DEFAULTS = Map.ofEntries(
            Map.entry("no-permission", "&c你沒有權限使用通緝指令。"),
            Map.entry("economy-unavailable", "&c經濟系統目前不可用，無法懸賞。"),
            Map.entry("too-large", "&c懸賞金額不可超過 %max%。"),
            Map.entry("cooldown", "&c懸賞冷卻中，請再等 %seconds% 秒。"),
            Map.entry("claim-failed", "&c賞金發放失敗，通緝令已保留，請聯絡管理員。"));

    private String msg(String key) {
        return ChatColor.translateAlternateColorCodes('&',
                getConfig().getString("messages.prefix", "")
                        + getConfig().getString("messages." + key,
                                MESSAGE_DEFAULTS.getOrDefault(key, key)));
    }

    private String fmt(double amount) {
        return economy != null ? economy.format(amount) : String.format("%,.0f", amount);
    }

    // --- commands ----------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        boolean admin = sender.hasPermission("bounty.admin");
        if (!admin && !sender.hasPermission("bounty.use")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        if (args.length == 0) { sender.sendMessage(msg("usage")); return true; }
        switch (args[0].toLowerCase()) {
            case "set" -> {
                if (!(sender instanceof Player player)) { sender.sendMessage("只有玩家可以使用。"); return true; }
                if (args.length < 3) { sender.sendMessage(msg("usage")); return true; }
                // No economy => no bounty. Never record a bounty that was not paid for.
                if (!refreshEconomy()) { sender.sendMessage(msg("economy-unavailable")); return true; }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) { sender.sendMessage(ChatColor.translateAlternateColorCodes('&', getConfig().getString("messages.prefix","") + "&c找不到玩家 " + args[1] + "，對方必須在線上。")); return true; }
                if (target.getUniqueId().equals(player.getUniqueId())) { sender.sendMessage(msg("self")); return true; }
                double amount;
                try { amount = Double.parseDouble(args[2]); } catch (NumberFormatException e) { sender.sendMessage(msg("usage")); return true; }
                if (!Double.isFinite(amount) || amount <= 0) { sender.sendMessage(msg("usage")); return true; }
                amount = quantise(amount);
                double min = minAmount();
                if (amount < min) { sender.sendMessage(msg("too-small").replace("%min%", fmt(min))); return true; }
                double max = maxAmount();
                double existing = bounties.getOrDefault(target.getUniqueId(), 0.0);
                if (amount > max || existing + amount > max) {
                    sender.sendMessage(msg("too-large").replace("%max%", fmt(max)));
                    return true;
                }
                long cooldown = setCooldownMillis();
                if (!admin && cooldown > 0) {
                    long last = setCooldowns.getOrDefault(player.getUniqueId(), 0L);
                    long remaining = last + cooldown - System.currentTimeMillis();
                    if (remaining > 0) {
                        sender.sendMessage(msg("cooldown")
                                .replace("%seconds%", String.valueOf((remaining + 999) / 1000)));
                        return true;
                    }
                }
                try {
                    if (!economy.has(player, amount)
                            || !economy.withdrawPlayer(player, amount).transactionSuccess()) {
                        sender.sendMessage(msg("not-enough"));
                        return true;
                    }
                } catch (Exception e) {
                    getLogger().warning("Bounty withdraw failed for " + player.getName() + ": " + e);
                    sender.sendMessage(msg("not-enough"));
                    return true;
                }
                // Only reached after a successful withdraw of exactly `amount`.
                bounties.put(target.getUniqueId(), quantise(existing + amount));
                names.put(target.getUniqueId(), target.getName());
                setCooldowns.put(player.getUniqueId(), System.currentTimeMillis());
                saveData();
                String text = msg("set").replace("%player%", player.getName())
                        .replace("%target%", target.getName()).replace("%amount%", fmt(bounties.get(target.getUniqueId())));
                Bukkit.broadcastMessage(text);
                sendDiscordEmbed("🎯 通緝令", "誰能拿下他的人頭？", 0xE74C3C,
                        new String[][]{{"懸賞者", player.getName()}, {"被通緝者", target.getName()}, {"賞金", fmt(bounties.get(target.getUniqueId()))}},
                        target.getUniqueId());
                return true;
            }
            case "list", "top" -> {
                if (bounties.isEmpty()) { sender.sendMessage(msg("list-empty")); return true; }
                sender.sendMessage(msg("list-header"));
                bounties.entrySet().stream().sorted(Map.Entry.<UUID, Double>comparingByValue().reversed()).limit(10)
                        .forEach(e -> sender.sendMessage(msg("list-entry")
                                .replace("%target%", names.getOrDefault(e.getKey(), "?"))
                                .replace("%amount%", fmt(e.getValue()))));
                return true;
            }
            default -> { sender.sendMessage(msg("usage")); return true; }
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        if (killer == null || killer.getUniqueId().equals(victim.getUniqueId())) return;
        Double amount = bounties.get(victim.getUniqueId());
        if (amount == null) return;
        if (!isValidAmount(amount)) {
            // Corrupt/legacy entry that loadData would now reject: drop it, never pay it.
            getLogger().warning("Dropping invalid bounty for " + victim.getName() + ": " + amount);
            bounties.remove(victim.getUniqueId());
            names.remove(victim.getUniqueId());
            saveData();
            return;
        }
        double payout = quantise(amount * (1.0 - taxRate()));
        if (payout > 0) {
            if (!refreshEconomy()) {
                getLogger().warning("Bounty payout skipped (no economy); bounty kept for " + victim.getName());
                killer.sendMessage(msg("claim-failed"));
                return; // keep the bounty
            }
            boolean paid;
            try {
                paid = economy.depositPlayer(killer, payout).transactionSuccess();
            } catch (Exception e) {
                getLogger().warning("Bounty deposit failed for " + killer.getName() + ": " + e);
                paid = false;
            }
            if (!paid) {
                getLogger().warning("Bounty deposit rejected for " + killer.getName()
                        + " (" + payout + "); bounty kept for " + victim.getName());
                killer.sendMessage(msg("claim-failed"));
                return; // keep the bounty; do not broadcast a claim that did not happen
            }
        }
        // Only clear the bounty after the payout succeeded (or tax made it zero).
        bounties.remove(victim.getUniqueId());
        names.remove(victim.getUniqueId());
        saveData();
        String text = msg("claimed").replace("%killer%", killer.getName())
                .replace("%target%", victim.getName()).replace("%amount%", fmt(payout));
        Bukkit.broadcastMessage(text);
        sendDiscordEmbed("💰 賞金領取", "通緝令已完成！", 0xF1C40F,
                        new String[][]{{"擊殺者", killer.getName()}, {"被通緝者", victim.getName()}, {"賞金", fmt(payout)}},
                        killer.getUniqueId());
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private void sendDiscordEmbed(String title, String description, int color, String[][] fields, UUID thumbnailPlayer) {
        String url = getConfig().getString("discord-webhook-url", "");
        if (url == null || url.isBlank()) return;
        StringBuilder json = new StringBuilder();
        json.append("{\"username\":\"通緝公告\",\"embeds\":[{");
        json.append("\"title\":\"").append(jsonEscape(title)).append("\",");
        json.append("\"description\":\"").append(jsonEscape(description)).append("\",");
        json.append("\"color\":").append(color).append(",");
        json.append("\"thumbnail\":{\"url\":\"https://heads.discordsrv.com/")
            .append(thumbnailPlayer).append("/helm/100\"},");
        json.append("\"fields\":[");
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) json.append(",");
            json.append("{\"name\":\"").append(jsonEscape(fields[i][0]))
                .append("\",\"value\":\"").append(jsonEscape(fields[i][1]))
                .append("\",\"inline\":true}");
        }
        json.append("],");
        json.append("\"footer\":{\"text\":\"EVIL RAID\"},");
        json.append("\"timestamp\":\"").append(java.time.Instant.now()).append("\"");
        json.append("}]}");
        String payload = json.toString();
        getServer().getAsyncScheduler().runNow(this, task -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) { os.write(payload.getBytes(StandardCharsets.UTF_8)); }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) getLogger().warning("Discord webhook returned HTTP " + code);
                conn.disconnect();
            } catch (Exception e) {
                getLogger().warning("Discord webhook failed: " + e.getMessage());
            }
        });
    }

    private void loadData() {
        if (!dataFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        for (String key : yml.getKeys(false)) {
            UUID id;
            try {
                id = UUID.fromString(key);
            } catch (IllegalArgumentException e) {
                getLogger().warning("Skipping bounty with invalid UUID key: " + key);
                continue;
            }
            double raw = yml.getDouble(key + ".amount", 0.0);
            double amount = Double.isFinite(raw) ? quantise(raw) : raw;
            if (!isValidAmount(amount)) {
                getLogger().warning("Skipping invalid bounty for " + key + ": " + yml.get(key + ".amount"));
                continue;
            }
            String name = yml.getString(key + ".name", "?");
            if (name == null || name.isBlank()) name = "?";
            name = name.replaceAll("[\\u00A7\\p{Cntrl}]", "");
            if (name.length() > 32) name = name.substring(0, 32);
            bounties.put(id, amount);
            names.put(id, name);
        }
    }

    private void saveData() {
        YamlConfiguration yml = new YamlConfiguration();
        bounties.forEach((id, amount) -> {
            if (!isValidAmount(amount)) return;
            yml.set(id + ".amount", amount);
            yml.set(id + ".name", names.getOrDefault(id, "?"));
        });
        try { yml.save(dataFile); } catch (Exception e) { getLogger().warning("Save failed: " + e.getMessage()); }
    }
}
