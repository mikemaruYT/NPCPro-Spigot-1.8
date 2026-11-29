package net.npcpro.command;

import net.npcpro.NPCPro;
import net.npcpro.gui.EquipGui;
import net.npcpro.npc.NpcData;
import net.npcpro.npc.NpcManager;
import net.npcpro.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerQuitEvent;
import java.util.*;

public class NpcCommand implements CommandExecutor, TabCompleter, Listener {
    private final NPCPro plugin; private final NpcManager manager; private final EquipGui gui;
    private final Map<UUID,Integer> selected=new HashMap<UUID,Integer>();
    public NpcCommand(NPCPro p,NpcManager m,EquipGui g){plugin=p;manager=m;gui=g;}
    private void msg(CommandSender s,String text){s.sendMessage(Text.color("&8[&bNPCPro&8] &f"+text));}
    private Player player(CommandSender s){if(s instanceof Player)return (Player)s;msg(s,"This command requires a player.");return null;}
    private NpcData selected(Player p){Integer id=selected.get(p.getUniqueId());return id==null?null:manager.get(id);}
    private NpcData require(Player p){NpcData d=selected(p);if(d==null)msg(p,"Select an NPC first with &e/npc sel&f.");return d;}
    private String join(String[] a,int from){StringBuilder b=new StringBuilder();for(int i=from;i<a.length;i++){if(i>from)b.append(' ');b.append(a[i]);}return b.toString();}
    public boolean onCommand(CommandSender sender,Command command,String label,String[] a){if(!sender.hasPermission("npcpro.admin")){msg(sender,"You do not have permission.");return true;}if(a.length==0){help(sender);return true;}String sub=a[0].toLowerCase(Locale.ROOT);
        if(sub.equals("list")){if(manager.all().isEmpty()){msg(sender,"No NPCs exist.");return true;}msg(sender,"NPCs:");for(NpcData d:manager.all())msg(sender,"&e#"+d.id+" &f"+Text.color(d.name));return true;}
        if(sub.equals("remove")){Player p=player(sender);if(p==null)return true;NpcData chosen=require(p);if(chosen==null)return true;int id=chosen.id;if(manager.remove(id)){selected.values().removeAll(Collections.singleton(id));msg(p,"Removed selected NPC #"+id+".");}else{selected.remove(p.getUniqueId());msg(p,"Selected NPC was not found.");}return true;}
        Player p=player(sender);if(p==null)return true;
        if(sub.equals("create")){if(a.length<2){msg(p,"Usage: /npc create <name>");return true;}NpcData d=manager.create(join(a,1),p.getLocation());selected.put(p.getUniqueId(),d.id);msg(p,"Created and selected NPC #"+d.id+".");return true;}
        if(sub.equals("sel")||sub.equals("select")){NpcData d=manager.target(p);if(d==null){msg(p,"No NPC found in your line of sight (6 blocks).");return true;}selected.put(p.getUniqueId(),d.id);msg(p,"Selected NPC #"+d.id+" (&f"+Text.color(d.name)+"&f).");return true;}
        NpcData d=require(p);if(d==null)return true;
        if(sub.equals("skin")){if(a.length<2){msg(p,"Usage: /npc skin <player|file.png|reset>");return true;}if(a[1].equalsIgnoreCase("reset")){manager.setSkin(d,null);msg(p,"NPC skin reset to the default skin.");}else if(a.length==2 && a[1].toLowerCase(Locale.ROOT).endsWith(".png")){manager.setSkin(d,a[1]);msg(p,"PNG skin upload requested: &e"+a[1]);}else{manager.setSkin(d,join(a,1));msg(p,"Player skin lookup requested.");}}
        else if(sub.equals("rename")){if(a.length<2){msg(p,"Usage: /npc rename <new-name>");return true;}manager.rename(d,join(a,1));msg(p,"NPC renamed.");}
        else if(sub.equals("tphere")){manager.teleport(d,p.getLocation());msg(p,"NPC moved to your location.");}
        else if(sub.equals("online")){boolean visible=!d.tabListVisible;manager.setTabListVisible(d,visible);msg(p,"NPC tab list visibility: "+(visible?"&aON":"&cOFF")+".");}
        else if(sub.equals("equip")){gui.open(p,d);}
        else if(sub.equals("cmd")){commands(p,d,a);}
        else help(p);
        return true;
    }
    private void commands(Player p,NpcData d,String[] a){if(a.length==1||a[1].equalsIgnoreCase("list")){if(d.commands.isEmpty()){msg(p,"No click commands configured.");return;}for(int i=0;i<d.commands.size();i++)msg(p,"&e"+(i+1)+". &f"+d.commands.get(i));return;}String op=a[1].toLowerCase(Locale.ROOT);if(op.equals("add")){if(a.length<3){msg(p,"Usage: /npc cmd add <command>");return;}manager.addCommand(d,join(a,2));msg(p,"Added click command #"+d.commands.size()+".");}else if(op.equals("remove")){if(a.length<3){msg(p,"Usage: /npc cmd remove <number>");return;}try{if(manager.removeCommand(d,Integer.parseInt(a[2])))msg(p,"Command removed.");else msg(p,"Invalid command number.");}catch(NumberFormatException e){msg(p,"Number must be numeric.");}}else if(op.equals("clear")){manager.clearCommands(d);msg(p,"All click commands cleared.");}else msg(p,"Usage: /npc cmd [list|add|remove|clear]");}
    @EventHandler public void onQuit(PlayerQuitEvent e){selected.remove(e.getPlayer().getUniqueId());}
    private void help(CommandSender s){msg(s,"&e/npc create <name> &7- Create NPC at your location");msg(s,"&e/npc sel &7- Select the NPC you are looking at");msg(s,"&e/npc skin <player|file.png|reset> &7- Apply a player or PNG skin");msg(s,"&e/npc rename <name> &7- Rename selected NPC");msg(s,"&e/npc equip &7- Edit equipment");msg(s,"&e/npc tphere &7- Move selected NPC here");msg(s,"&e/npc online &7- Toggle NPC tab-list visibility");msg(s,"&e/npc cmd [list|add|remove|clear] &7- Click commands");msg(s,"&e/npc list / remove &7- Remove selected NPC");}
    public List<String> onTabComplete(CommandSender s,Command c,String a,String[] args){if(!s.hasPermission("npcpro.admin"))return Collections.emptyList();List<String> out=new ArrayList<String>();if(args.length==1){for(String v:Arrays.asList("create","sel","skin","rename","equip","tphere","online","cmd","list","remove"))if(v.startsWith(args[0].toLowerCase(Locale.ROOT)))out.add(v);}else if(args.length==2&&args[0].equalsIgnoreCase("skin")){if("reset".startsWith(args[1].toLowerCase(Locale.ROOT)))out.add("reset");}else if(args.length==2&&args[0].equalsIgnoreCase("cmd")){for(String v:Arrays.asList("list","add","remove","clear"))if(v.startsWith(args[1].toLowerCase(Locale.ROOT)))out.add(v);}else if(args.length==3&&args[0].equalsIgnoreCase("cmd")&&args[1].equalsIgnoreCase("remove")){Player p=s instanceof Player?(Player)s:null;NpcData d=p==null?null:selected(p);if(d!=null)for(int i=1;i<=d.commands.size();i++)if(String.valueOf(i).startsWith(args[2]))out.add(String.valueOf(i));}return out;}
}