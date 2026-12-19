package me.apoy.bounty;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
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
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class BountyBoardPlugin extends JavaPlugin implements Listener {
    private Economy economy;
    private final Map<UUID, Double> bounties = new HashMap<>();
    private final Map<UUID, String> names = new HashMap<>();
    private File dataFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "bounties.yml");
        loadData();
        if (getServer().getPluginManager().getPlugin("Vault") != null) {
            RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
            if (rsp != null) economy = rsp.getProvider();
        }
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("BountyBoard enabled. Economy: " + (economy != null ? "available" : "unavailable"));
    }

    @Override
    public void onDisable() { saveData(); }

    private String msg(String key) {
        return ChatColor.translateAlternateColorCodes('&',
                getConfig().getString("messages.prefix", "") + getConfig().getString("messages." + key, key));
    }

    private String fmt(double amount) {
        return economy != null ? economy.format(amount) : String.format("%,.0f", amount);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) { sender.sendMessage(msg("usage")); return true; }
        switch (args[0].toLowerCase()) {
            case "set" -> {
                if (!(sender instanceof Player player)) { sender.sendMessage("只有玩家可以使用。"); return true; }
                if (args.length < 3) { sender.sendMessage(msg("usage")); return true; }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) { sender.sendMessage(ChatColor.translateAlternateColorCodes('&', getConfig().getString("messages.prefix","") + "&c找不到玩家 " + args[1] + "，對方必須在線上。")); return true; }
                if (target.getUniqueId().equals(player.getUniqueId())) { sender.sendMessage(msg("self")); return true; }
                double amount;
                try { amount = Double.parseDouble(args[2]); } catch (NumberFormatException e) { sender.sendMessage(msg("usage")); return true; }
                if (!Double.isFinite(amount) || amount <= 0) { sender.sendMessage(msg("usage")); return true; }
                double min = getConfig().getDouble("min-amount", 100);
                if (amount < min) { sender.sendMessage(msg("too-small").replace("%min%", fmt(min))); return true; }
                if (economy != null) {
                    if (!economy.has(player, amount)) { sender.sendMessage(msg("not-enough")); return true; }
                    if (!economy.withdrawPlayer(player, amount).transactionSuccess()) { sender.sendMessage(msg("not-enough")); return true; }
                }
                bounties.merge(target.getUniqueId(), amount, Double::sum);
                names.put(target.getUniqueId(), target.getName());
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
        Double amount = bounties.remove(victim.getUniqueId());
        if (amount == null || amount <= 0) return;
        names.remove(victim.getUniqueId());
        saveData();
        double payout = amount * (1.0 - getConfig().getDouble("tax-rate", 0.0));
        if (economy != null) economy.depositPlayer(killer, payout);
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
            try {
                UUID id = UUID.fromString(key);
                bounties.put(id, yml.getDouble(key + ".amount"));
                names.put(id, yml.getString(key + ".name", "?"));
            } catch (IllegalArgumentException ignored) {}
        }
    }

    private void saveData() {
        YamlConfiguration yml = new YamlConfiguration();
        bounties.forEach((id, amount) -> {
            yml.set(id + ".amount", amount);
            yml.set(id + ".name", names.getOrDefault(id, "?"));
        });
        try { yml.save(dataFile); } catch (Exception e) { getLogger().warning("Save failed: " + e.getMessage()); }
    }
}
