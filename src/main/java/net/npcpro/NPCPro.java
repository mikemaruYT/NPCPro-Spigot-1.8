package net.npcpro;

import net.npcpro.command.NpcCommand;
import net.npcpro.gui.EquipGui;
import net.npcpro.npc.NpcManager;
import net.npcpro.npc.SkinService;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.File;

/** Standalone NPCPro plugin containing the NPC implementation extracted from ASC. */
public final class NPCPro extends JavaPlugin {
    private NpcManager manager;
    private SkinService skinService;
    private boolean placeholderApi;

    @Override
    public void onEnable() {
        org.bukkit.plugin.Plugin papi = getServer().getPluginManager().getPlugin("PlaceholderAPI");
        placeholderApi = papi != null && papi.isEnabled();
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Could not create NPCPro data folder.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        saveDefaultConfig();
        File skinsFolder = new File(getDataFolder(), "skins");
        if (!skinsFolder.exists() && !skinsFolder.mkdirs()) {
            getLogger().warning("Could not create NPCPro/skins directory.");
        }
        skinService = new SkinService(this);
        try {
            manager = new NpcManager(this);
            EquipGui gui = new EquipGui(this, manager);
            NpcCommand command = new NpcCommand(this, manager, gui);
            PluginCommand npcCommand = getCommand("npc");
            if (npcCommand == null) {
                throw new IllegalStateException("The 'npc' command is missing from plugin.yml");
            }
            npcCommand.setExecutor(command);
            npcCommand.setTabCompleter(command);
            getServer().getPluginManager().registerEvents(command, this);
            getLogger().info("NPCPro enabled. Loaded " + manager.all().size() + " NPC definitions.");
        } catch (Exception ex) {
            getLogger().severe("NPCPro could not initialize: " + ex.getMessage());
            ex.printStackTrace();
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (skinService != null) skinService.shutdown();
        if (manager != null) manager.shutdown();
    }

    public SkinService getSkinService() { return skinService; }
    public boolean hasPlaceholderApi() { return placeholderApi; }
}