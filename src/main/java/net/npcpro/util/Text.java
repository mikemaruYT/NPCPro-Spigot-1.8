package net.npcpro.util;

import org.bukkit.ChatColor;

public final class Text {
    private Text() {}
    public static String color(String s) { return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s); }
    public static String plain(String s) { return ChatColor.stripColor(color(s)); }
    public static String profileName(String s, int id) {
        String v = plain(s).trim();
        // NPC identity is the numeric NPC ID, not its display name. Keep an
        // intentionally blank display name blank instead of showing "NPC<id>".
        if (v.length() == 0) v = " ";
        return v.length() > 16 ? v.substring(0, 16) : v;
    }
}