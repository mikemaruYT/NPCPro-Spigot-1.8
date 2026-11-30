package net.npcpro.gui;

import net.npcpro.NPCPro;
import net.npcpro.npc.NpcData;
import net.npcpro.npc.NpcManager;
import net.npcpro.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import java.util.*;

public class EquipGui implements Listener {
    private final NPCPro plugin; private final NpcManager manager;
    private final Map<UUID,Integer> sessions=new HashMap<UUID,Integer>();
    private final Map<UUID,Inventory> inventories=new HashMap<UUID,Inventory>();
    // Click an equipment slot first, then click an item in the player inventory.
    private final Map<UUID,Integer> selectedSlots=new HashMap<UUID,Integer>();
    public EquipGui(NPCPro plugin,NpcManager manager){this.plugin=plugin;this.manager=manager;Bukkit.getPluginManager().registerEvents(this,plugin);}
    public void open(Player p,NpcData d){Inventory inv=Bukkit.createInventory(null,27,Text.color("&8NPC Equipment #"+d.id));inv.setItem(4,icon(Material.BOOK,"&eEquipment editor",Arrays.asList("&7Click an equipment slot, then", "&7click an item in your inventory.", "&7You can also drag items onto slots.")));
        inv.setItem(10,slot(d.helmet,Material.IRON_HELMET,"&bHelmet"));inv.setItem(12,slot(d.chestplate,Material.IRON_CHESTPLATE,"&bChestplate"));inv.setItem(14,slot(d.leggings,Material.IRON_LEGGINGS,"&bLeggings"));inv.setItem(16,slot(d.boots,Material.IRON_BOOTS,"&bBoots"));inv.setItem(22,slot(d.hand,Material.IRON_SWORD,"&bMain hand"));
        sessions.put(p.getUniqueId(),d.id);inventories.put(p.getUniqueId(),inv);p.openInventory(inv);
    }
    private ItemStack slot(ItemStack stored,Material hint,String name){if(stored!=null)return stored.clone();return icon(hint,name,Arrays.asList("&7Empty", "&eClick to place an item"));}
    private ItemStack icon(Material m,String name,List<String> lore){ItemStack i=new ItemStack(m);ItemMeta meta=i.getItemMeta();meta.setDisplayName(Text.color(name));List<String> l=new ArrayList<String>();for(String s:lore)l.add(Text.color(s));meta.setLore(l);i.setItemMeta(meta);return i;}
    @EventHandler public void click(InventoryClickEvent e){if(!(e.getWhoClicked() instanceof Player))return;Player p=(Player)e.getWhoClicked();Inventory top=e.getView().getTopInventory();if(inventories.get(p.getUniqueId())!=top)return;Integer id=sessions.get(p.getUniqueId());NpcData d=id==null?null:manager.get(id);if(d==null){e.setCancelled(true);p.closeInventory();return;}
        int raw=e.getRawSlot();if(raw<0)return;
        if(raw>=top.getSize()){
            if(e.isShiftClick()){e.setCancelled(true);return;}
            Integer selectedSlot=selectedSlots.get(p.getUniqueId());
            if(selectedSlot!=null && e.getClickedInventory()==p.getInventory()
                    && (e.getClick()==ClickType.LEFT||e.getClick()==ClickType.RIGHT)){
                e.setCancelled(true);
                ItemStack clicked=e.getCurrentItem();
                if(clicked==null||clicked.getType()==Material.AIR)return;
                ItemStack equipped=clicked.clone();
                int amount=selectedSlot==0?(e.getClick()==ClickType.RIGHT?1:clicked.getAmount()):1;
                equipped.setAmount(amount);
                ItemStack previous=stored(d,selectedSlot);
                manager.setEquipment(d,selectedSlot,equipped);
                if(clicked.getAmount()<=amount)e.setCurrentItem(null);
                else {ItemStack remainder=clicked.clone();remainder.setAmount(clicked.getAmount()-amount);e.setCurrentItem(remainder);}
                if(previous!=null)giveBack(p,previous);
                selectedSlots.remove(p.getUniqueId());
                refresh(top,d);
            }
            return;
        }
        e.setCancelled(true);
        if(e.getClick()!=ClickType.LEFT&&e.getClick()!=ClickType.RIGHT)return;
        int slot=raw==22?0:raw==10?1:raw==12?2:raw==14?3:raw==16?4:-1;
        if(slot<0)return;
        ItemStack cursor=e.getCursor();ItemStack current=stored(d,slot);
        if(cursor==null||cursor.getType()==Material.AIR){
            if(current!=null && e.getClick()==ClickType.LEFT){
                manager.setEquipment(d,slot,null);
                e.setCursor(current.clone());
                selectedSlots.remove(p.getUniqueId());
                refresh(top,d);
            }else{
                selectedSlots.put(p.getUniqueId(),slot);
                p.sendMessage(Text.color("&8[&bNPCPro&8] &7Selected equipment slot. Click an item in your inventory to equip it."));
            }
            return;
        }
        if(cursor!=null&&cursor.getType()!=Material.AIR){
            if(slot==0&&e.getClick()==ClickType.LEFT){
                manager.setEquipment(d,slot,cursor);
                e.setCursor(current==null?null:current.clone());
            }else{
                ItemStack equipped=cursor.clone();
                int amount=(slot==0&&e.getClick()==ClickType.LEFT)?cursor.getAmount():1;
                equipped.setAmount(amount);
                manager.setEquipment(d,slot,equipped);
                if(cursor.getAmount()>amount){
                    ItemStack remaining=cursor.clone();remaining.setAmount(cursor.getAmount()-amount);e.setCursor(remaining);
                    if(current!=null)giveBack(p,current);
                }else{
                    e.setCursor(current==null?null:current.clone());
                }
            }
        }else if(current!=null){manager.setEquipment(d,slot,null);e.setCursor(current.clone());}
        refresh(top,d);
    }
    private void giveBack(Player player,ItemStack item){
        Map<Integer,ItemStack> leftovers=player.getInventory().addItem(item.clone());
        for(ItemStack leftover:leftovers.values())player.getWorld().dropItemNaturally(player.getLocation(),leftover);
    }
    private ItemStack stored(NpcData d,int s){switch(s){case 0:return d.hand;case 1:return d.helmet;case 2:return d.chestplate;case 3:return d.leggings;default:return d.boots;}}
    private void refresh(Inventory inv,NpcData d){inv.setItem(10,slot(d.helmet,Material.IRON_HELMET,"&bHelmet"));inv.setItem(12,slot(d.chestplate,Material.IRON_CHESTPLATE,"&bChestplate"));inv.setItem(14,slot(d.leggings,Material.IRON_LEGGINGS,"&bLeggings"));inv.setItem(16,slot(d.boots,Material.IRON_BOOTS,"&bBoots"));inv.setItem(22,slot(d.hand,Material.IRON_SWORD,"&bMain hand"));}
    @EventHandler public void drag(InventoryDragEvent e){Inventory inv=inventories.get(e.getWhoClicked().getUniqueId());if(inv==e.getView().getTopInventory())for(Integer raw:e.getRawSlots())if(raw<inv.getSize()){e.setCancelled(true);return;}}
    @EventHandler public void close(InventoryCloseEvent e){UUID u=e.getPlayer().getUniqueId();if(inventories.get(u)==e.getInventory()){inventories.remove(u);sessions.remove(u);selectedSlots.remove(u);}}
    @EventHandler public void quit(PlayerQuitEvent e){UUID u=e.getPlayer().getUniqueId();inventories.remove(u);sessions.remove(u);selectedSlots.remove(u);}
}