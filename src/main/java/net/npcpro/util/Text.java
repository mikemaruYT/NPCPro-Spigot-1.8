package net.npcpro.util;

import org.bukkit.ChatColor;

public final class Text {
    private Text() {}
    public static String color(String s) { return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s); }
    public static String plain(String s) { return ChatColor.stripColor(color(s)); }
    public static String profileName(String s, int id) {
        String v = plain(s).trim();
        if (v.length() == 0) v = "NPC" + id;
        return v.length() > 16 ? v.substring(0, 16) : v;
    }
}