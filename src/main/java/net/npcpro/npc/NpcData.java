package net.npcpro.npc;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import java.util.ArrayList;
import java.util.List;

public class NpcData {
    public int id;
    public String name;
    public String skin;
    /** Whether this NPC keeps a player-info entry in viewers' tab lists. */
    public boolean tabListVisible = false;
    public String world;
    public double x, y, z;
    public float yaw, pitch;
    public ItemStack hand, helmet, chestplate, leggings, boots;
    public List<String> commands = new ArrayList<String>();
    public NpcData(int id, String name, Location l) {
        this(id,name); this.world=l.getWorld().getName(); this.x=l.getX(); this.y=l.getY(); this.z=l.getZ(); this.yaw=l.getYaw(); this.pitch=l.getPitch();
    }
    public NpcData(int id, String name) { this.id=id; this.name=name; }
    public Location location() {
        if (world == null || world.trim().isEmpty()
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) return null;
        World w = Bukkit.getWorld(world);
        return w == null ? null : new Location(w, x, y, z, yaw, pitch);
    }
}