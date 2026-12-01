package net.npcpro.npc;

import net.npcpro.NPCPro;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.bukkit.util.BlockIterator;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

public final class NpcManager implements Listener {
    private final NPCPro plugin;
    private final Map<Integer, NpcData> data = new LinkedHashMap<Integer, NpcData>();
    private final List<Integer> spawnOrder = new ArrayList<Integer>();
    private final Map<Integer, NmsNpc> live = new HashMap<Integer, NmsNpc>();
    private final Map<UUID, Integer> entities = new HashMap<UUID, Integer>();
    private final Map<Integer, SkinService.Skin> skins = new HashMap<Integer, SkinService.Skin>();
    private final Map<Integer, Integer> skinTokens = new HashMap<Integer, Integer>();
    // Bound delayed retries so permanent errors (invalid names, missing API keys,
    // rejected files) cannot create an endless scheduler loop.
    private final Map<Integer, Integer> skinRetryCounts = new HashMap<Integer, Integer>();
    private final Map<Integer, String> lastSkinExpressions = new HashMap<Integer, String>();
    private final Map<Integer, String> lastNames = new HashMap<Integer, String>();
    private final Map<Integer, Long> spawnRetryAfter = new HashMap<Integer, Long>();
    private final Set<Integer> spawnFailureLogged = new HashSet<Integer>();
    private final Deque<Integer> pendingSpawnIds = new ArrayDeque<Integer>();
    private final Set<Integer> queuedSpawnIds = new HashSet<Integer>();
    private final Map<String, Set<Integer>> chunkIndex = new HashMap<String, Set<Integer>>();
    // 100 ms click-command cooldown, scoped per clicking player and NPC.
    private final Map<UUID, Map<Integer, Long>> commandCooldowns = new HashMap<UUID, Map<Integer, Long>>();

    private File file;
    private File backup;
    private int nextId = 1;
    private int spawnCursor;
    private int placeholderCursor;
    private boolean loadedFromBackup;

    public NpcManager(NPCPro plugin) {
        this.plugin = plugin;
        File npcFolder = plugin.getDataFolder();
        if (!npcFolder.exists() && !npcFolder.mkdirs()) {
            plugin.getLogger().warning("Could not create plugins/NPCPro directory");
        }
        this.file = new File(npcFolder, "npcs.yml");
        this.backup = new File(npcFolder, "npcs.yml.bak");
        // One-time migration for existing NPCPro installations. New installs can
        // simply copy npcs.yml into plugins/NPCPro/.
        File legacy = new File("plugins/NPCPro/npcs.yml");
        if (!file.exists() && legacy.isFile()) {
            try { Files.copy(legacy.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception ex) { plugin.getLogger().warning("Could not migrate legacy NPCPro data: " + ex.getMessage()); }
        }
        load();

        for (NpcData npc : data.values()) {
            if (npc.skin != null && !npc.skin.trim().isEmpty()) {
                resolveSkin(npc, nextSkinToken(npc.id));
            }
        }

        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            @Override public void run() { spawnBatch(); }
        }, 1L, 1L);
        Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            @Override public void run() { refreshPlaceholders(); }
        }, 40L, 40L);
        Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            @Override public void run() {
                for (NmsNpc npc : live.values()) npc.freezeMotion();
            }
        }, 1L, 5L);
        // PlayerMoveEvent can run before 1.8's PlayerChunkMap finishes updating its
        // watcher list. Reconcile nearby viewers periodically so a player who stops
        // immediately after crossing a chunk-view boundary is still corrected.
        Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            @Override public void run() {
                for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
                    for (Player viewer : new ArrayList<Player>(npc.world().getPlayers())) {
                        if (npc.shouldConsiderViewer(viewer)) npc.updateViewer(viewer, plugin);
                    }
                }
            }
        }, 10L, 10L);
    }

    public Collection<NpcData> all() {
        return Collections.unmodifiableCollection(data.values());
    }

    public NpcData get(int id) { return data.get(id); }

    public NpcData getByEntity(UUID uuid) {
        Integer id = entities.get(uuid);
        return id == null ? null : data.get(id);
    }

    public NmsNpc live(int id) { return live.get(id); }

    /** Selects the NPC whose actual 1.8 player-sized hitbox intersects the crosshair ray. */
    public NpcData target(Player player) {
        if (player == null || !player.isOnline()) return null;
        Location eye = player.getEyeLocation();
        Vector origin = eye.toVector();
        Vector direction = eye.getDirection().normalize();
        final double maxDistance = 6.0D;
        double obstructionDistance = firstSolidBlockDistance(player, origin, direction, maxDistance);
        double bestDistance = maxDistance + 1.0D;
        NpcData best = null;

        for (Map.Entry<Integer, NmsNpc> entry : live.entrySet()) {
            NmsNpc npc = entry.getValue();
            if (!npc.world().equals(player.getWorld())) continue;
            org.bukkit.entity.Entity entity = npc.bukkitEntity();
            if (entity == null || entity.isDead()) continue;
            Location base = entity.getLocation();
            // EntityPlayer's 1.8 bounding box is approximately 0.6 x 1.8 blocks.
            double hit = rayBox(origin, direction,
                    base.getX() - 0.30D, base.getY(), base.getZ() - 0.30D,
                    base.getX() + 0.30D, base.getY() + 1.80D, base.getZ() + 0.30D,
                    maxDistance);
            if (hit < 0.0D || hit >= bestDistance) continue;
            if (obstructionDistance >= 0.0D && obstructionDistance + 0.05D < hit) continue;
            bestDistance = hit;
            best = data.get(entry.getKey());
        }
        return best;
    }

    /** Returns the ray distance to the first solid block, or -1 when unobstructed. */
    private double firstSolidBlockDistance(Player player, Vector origin, Vector direction, double range) {
        try {
            BlockIterator iterator = new BlockIterator(player.getWorld(), origin, direction, 0.0D, (int) Math.ceil(range));
            while (iterator.hasNext()) {
                org.bukkit.block.Block block = iterator.next();
                if (block.getType() == org.bukkit.Material.AIR || !block.getType().isSolid()) continue;
                double distance = rayBox(origin, direction,
                        block.getX(), block.getY(), block.getZ(),
                        block.getX() + 1.0D, block.getY() + 1.0D, block.getZ() + 1.0D, range);
                if (distance >= 0.0D) return distance;
            }
        } catch (IllegalStateException ignored) { }
        return -1.0D;
    }

    /** Slab-based ray/AABB intersection; returns the first non-negative hit distance. */
    private double rayBox(Vector origin, Vector direction,
                          double minX, double minY, double minZ,
                          double maxX, double maxY, double maxZ, double maxDistance) {
        double near = 0.0D;
        double far = maxDistance;
        double[] o = {origin.getX(), origin.getY(), origin.getZ()};
        double[] d = {direction.getX(), direction.getY(), direction.getZ()};
        double[] min = {minX, minY, minZ};
        double[] max = {maxX, maxY, maxZ};
        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(d[axis]) < 1.0E-8D) {
                if (o[axis] < min[axis] || o[axis] > max[axis]) return -1.0D;
                continue;
            }
            double t1 = (min[axis] - o[axis]) / d[axis];
            double t2 = (max[axis] - o[axis]) / d[axis];
            if (t1 > t2) { double swap = t1; t1 = t2; t2 = swap; }
            near = Math.max(near, t1);
            far = Math.min(far, t2);
            if (near > far) return -1.0D;
        }
        return near <= maxDistance && far >= 0.0D ? Math.max(0.0D, near) : -1.0D;
    }

    public NpcData create(String name, Location location) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("NPC name cannot be empty");
        if (location == null || location.getWorld() == null) throw new IllegalArgumentException("Location/world cannot be null");
        // Reuse the lowest free ID; do not carry a stale counter after all NPCs are deleted.
        nextId = findNextAvailableId();
        NpcData npc = new NpcData(nextId++, name, location);
        data.put(npc.id, npc);
        spawnOrder.add(npc.id);
        registerChunk(npc);
        save();
        spawn(npc);
        return npc;
    }

    private int findNextAvailableId() {
        int candidate = 1;
        while (data.containsKey(candidate)) candidate++;
        return candidate;
    }

    public boolean remove(int id) {
        NpcData npc = data.get(id);
        if (npc == null) return false;
        despawn(id);
        unregisterChunk(npc);
        data.remove(id);
        spawnOrder.remove(Integer.valueOf(id));
        if (spawnCursor >= spawnOrder.size()) spawnCursor = 0;
        skins.remove(id);
        skinTokens.remove(id);
        lastSkinExpressions.remove(id);
        lastNames.remove(id);
        spawnRetryAfter.remove(id);
        spawnFailureLogged.remove(id);
        queuedSpawnIds.remove(id);
        pendingSpawnIds.remove(id);
        save();
        return true;
    }

    public void setTabListVisible(NpcData npc, boolean visible) {
        if (npc == null || npc.tabListVisible == visible) return;
        npc.tabListVisible = visible;
        NmsNpc entity = live.get(npc.id);
        if (entity != null) entity.setTabListVisible(visible, plugin);
        save();
    }

    public void rename(NpcData npc, String name) {
        if (npc == null || name == null || name.trim().isEmpty()) return;
        npc.name = name;
        lastNames.remove(npc.id);
        rebuild(npc);
        save();
    }

    public void teleport(NpcData npc, Location location) {
        if (npc == null || location == null || location.getWorld() == null) return;
        unregisterChunk(npc);
        npc.world = location.getWorld().getName();
        npc.x = location.getX();
        npc.y = location.getY();
        npc.z = location.getZ();
        npc.yaw = location.getYaw();
        npc.pitch = location.getPitch();
        registerChunk(npc);
        despawn(npc.id);
        spawnRetryAfter.remove(npc.id);
        spawn(npc);
        save();
    }

    public void setSkin(final NpcData npc, String expression) {
        if (npc == null) return;
        npc.skin = expression == null ? null : expression.trim();
        save();
        lastSkinExpressions.remove(npc.id);
        skinRetryCounts.remove(npc.id);
        int token = nextSkinToken(npc.id);
        // Remove the previous texture immediately. If the new lookup fails, the
        // NPC falls back to the default skin instead of retaining a stale texture.
        skins.remove(npc.id);
        rebuild(npc);
        if (npc.skin == null || npc.skin.isEmpty()) {
            return;
        } else {
            if (npc.skin.toLowerCase(Locale.ROOT).endsWith(".png") && !npc.skin.startsWith("file:")) {
                npc.skin = "file:" + npc.skin;
                save();
            }
            resolveSkin(npc, token);
        }
    }

    private int nextSkinToken(int id) {
        Integer old = skinTokens.get(id);
        int token = old == null ? 1 : old + 1;
        skinTokens.put(id, token);
        return token;
    }

    private void resolveSkin(final NpcData npc, int token) {
        if (npc.skin == null || npc.skin.trim().isEmpty()) return;
        final String storedExpression = npc.skin.trim();
        final boolean localFile = storedExpression.regionMatches(true, 0, "file:", 0, 5);
        final String account = localFile ? storedExpression.substring(5).trim() : expand(storedExpression).trim();
        if (account.isEmpty() || (!localFile && account.contains("%")
                && (!plugin.hasPlaceholderApi() || Bukkit.getOnlinePlayers().isEmpty()))) return;

        String previous = lastSkinExpressions.get(npc.id);
        if (account.equalsIgnoreCase(previous == null ? "" : previous)) return;
        if (previous != null) token = nextSkinToken(npc.id);
        lastSkinExpressions.put(npc.id, account.toLowerCase(Locale.ROOT));
        final int requestToken = token;


        if (localFile) {
            final File skinsFolder = new File(plugin.getDataFolder(), "skins");
            final File requested = new File(skinsFolder, account);
            try {
                if (!account.matches("[A-Za-z0-9._-]{1,64}\\.png")
                        || (!skinsFolder.exists() && !skinsFolder.mkdirs())
                        || !requested.getCanonicalFile().getParentFile().equals(skinsFolder.getCanonicalFile())
                        || !requested.isFile()) {
                    plugin.getLogger().warning("Invalid or missing NPC skin file: " + account);
                    return;
                }
            } catch (IOException ex) {
                plugin.getLogger().warning("Could not validate NPC skin file: " + ex.getMessage());
                return;
            }
            plugin.getSkinService().requestFile(requested, new java.util.function.Consumer<SkinService.Skin>() {
                @Override public void accept(SkinService.Skin skin) {
                    if (!data.containsKey(npc.id)) return;
                    Integer currentToken = skinTokens.get(npc.id);
                    if (currentToken == null || currentToken.intValue() != requestToken) return;
                    if (skin != null) {
                        skins.put(npc.id, skin);
                        rebuild(npc);
                    } else {
                        plugin.getLogger().warning("Could not apply PNG skin '" + requested.getName()
                                + "' to NPC #" + npc.id + "; retrying in about 30 seconds");
                        // MineSkin/network failures are often temporary (rate limits,
                        // timeouts or service errors). Retry without blocking the server
                        // thread, and only while this exact skin request is still active.
                        scheduleSkinRetry(npc, requestToken);
                    }
                }
            });
            return;
        }

        plugin.getSkinService().request(account, new java.util.function.Consumer<SkinService.Skin>() {
            @Override public void accept(SkinService.Skin skin) {
                if (!data.containsKey(npc.id)) return;
                Integer currentToken = skinTokens.get(npc.id);
                if (currentToken == null || currentToken.intValue() != requestToken) return;
                if (skin != null) {
                    skins.put(npc.id, skin);
                    rebuild(npc);
                } else {
                    // Permit recovery from temporary Mojang/network failures. The
                    // service's negative cache expires after 30 seconds; retry after
                    // a small safety margin and only if this is still the active request.
                    scheduleSkinRetry(npc, requestToken);
                }
            }
        });
    }

    private void scheduleSkinRetry(final NpcData npc, final int requestToken) {
        Integer previous = skinRetryCounts.get(npc.id);
        int retries = previous == null ? 1 : previous.intValue() + 1;
        if (retries > 3) {
            plugin.getLogger().warning("Stopped retrying skin lookup for NPC #" + npc.id
                    + " after 3 retries; check the skin name, PNG, API key, or service response.");
            return;
        }
        skinRetryCounts.put(npc.id, retries);
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                Integer active = skinTokens.get(npc.id);
                if (!data.containsKey(npc.id) || active == null
                        || active.intValue() != requestToken) return;
                lastSkinExpressions.remove(npc.id);
                resolveSkin(npc, requestToken);
            }
        }, 620L);
    }

    public void setEquipment(NpcData npc, int slot, ItemStack item) {
        if (npc == null) return;
        ItemStack copy = item == null || item.getType().name().equals("AIR") ? null : item.clone();
        if (copy != null && slot >= 1 && slot <= 4) copy.setAmount(1);
        switch (slot) {
            case 0: npc.hand = copy; break;
            case 1: npc.helmet = copy; break;
            case 2: npc.chestplate = copy; break;
            case 3: npc.leggings = copy; break;
            case 4: npc.boots = copy; break;
            default: return;
        }
        NmsNpc entity = live.get(npc.id);
        if (entity != null) entity.equipment(npc.hand, npc.helmet, npc.chestplate, npc.leggings, npc.boots);
        save();
    }

    public void addCommand(NpcData npc, String command) {
        if (npc == null || command == null || command.trim().isEmpty()) return;
        npc.commands.add(command.trim());
        save();
    }

    public boolean removeCommand(NpcData npc, int index) {
        if (npc == null || index < 1 || index > npc.commands.size()) return false;
        npc.commands.remove(index - 1);
        save();
        return true;
    }

    public void clearCommands(NpcData npc) {
        if (npc == null) return;
        npc.commands.clear();
        save();
    }

    public void execute(NpcData npc, Player player) {
        if (npc == null || player == null || !player.isOnline()) return;

        long now = System.currentTimeMillis();
        UUID playerId = player.getUniqueId();
        Map<Integer, Long> playerCooldowns = commandCooldowns.get(playerId);
        if (playerCooldowns == null) {
            playerCooldowns = new HashMap<Integer, Long>();
            commandCooldowns.put(playerId, playerCooldowns);
        }
        Long last = playerCooldowns.get(npc.id);
        if (last != null && now - last.longValue() < 100L) return;
        playerCooldowns.put(npc.id, now);

        // Copy the list so a command which edits NPC commands cannot cause a concurrent modification.
        for (String raw : new ArrayList<String>(npc.commands)) {
            if (raw == null) continue;
            String expanded = raw.replaceAll("(?i)<p>", java.util.regex.Matcher.quoteReplacement(player.getName())).trim();
            if (expanded.isEmpty()) continue;

            // -p is a mode prefix, not part of the command. Accept arbitrary leading
            // whitespace and both "-p command" and "-p /command".
            boolean asPlayer = expanded.matches("(?i)^-p(?:\\s+|$).*");
            String command = expanded;
            if (asPlayer) {
                command = command.replaceFirst("(?i)^-p(?:\\s+|$)", "").trim();
            }
            while (command.startsWith("/")) command = command.substring(1).trim();
            if (command.isEmpty()) {
                plugin.getLogger().warning("NPC #" + npc.id + " has an empty click command: " + raw);
                continue;
            }

            try {
                if (asPlayer) {
                    // This log intentionally mirrors Bukkit's player command log for every -p command.
                    plugin.getLogger().info(player.getName() + " issued server command: /" + command);
                    String[] parts = command.split("\\s+");
                    if (parts.length >= 2 && parts[0].equalsIgnoreCase("server")) {
                        // /server belongs to BungeeCord, not the backend Bukkit command map.
                        connectToServer(player, parts[1]);
                    } else {
                        // All normal Bukkit/plugin commands run with the clicking player's
                        // permissions, sender and command context.
                        boolean accepted = player.performCommand(command);
                        if (!accepted) {
                            plugin.getLogger().warning("NPCPro could not dispatch player command '/" + command
                                    + "' for " + player.getName() + ". Is the command registered?");
                        }
                    }
                } else {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
                }
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("NPC #" + npc.id + " click command failed (as "
                        + (asPlayer ? player.getName() : "console") + "): /" + command
                        + " (" + ex.getMessage() + ")");
                ex.printStackTrace();
            }
        }
    }

    private void connectToServer(Player player, String serverName) {
        if (serverName == null || serverName.trim().isEmpty()) {
            plugin.getLogger().warning("NPCPro received /server without a destination for " + player.getName());
            return;
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeUTF("Connect");
            out.writeUTF(serverName.trim());
            out.flush();
            player.sendPluginMessage(plugin, "BungeeCord", bytes.toByteArray());
            plugin.getLogger().info("NPCPro sent BungeeCord Connect(" + serverName.trim()
                    + ") for " + player.getName() + ". The proxy must have a server named exactly '"
                    + serverName.trim() + "'.");
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not send BungeeCord Connect message for "
                    + player.getName() + ": " + ex.getMessage());
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("BungeeCord Connect failed for " + player.getName()
                    + ": " + ex.getMessage());
        }
    }

    private void spawnBatch() {
        if (data.isEmpty()) return;
        long now = System.currentTimeMillis();
        int spawned = 0;
        int queuedProcessed = 0;
        while (!pendingSpawnIds.isEmpty() && spawned < 4 && queuedProcessed < 16) {
            Integer id = pendingSpawnIds.removeFirst();
            queuedSpawnIds.remove(id);
            queuedProcessed++;
            NpcData npc = data.get(id);
            if (npc == null || live.containsKey(id)) continue;
            Long retryAt = spawnRetryAfter.get(id);
            if (retryAt != null && now < retryAt.longValue()) continue;
            spawn(npc);
            if (live.containsKey(id)) spawned++;
        }

        // Also scan a small rotating slice for startup definitions and retries.
        // This bounds work per tick even when thousands of NPC chunks are unloaded.
        int inspected = 0;
        while (inspected < spawnOrder.size() && inspected < 32 && spawned < 4) {
            if (spawnCursor >= spawnOrder.size()) spawnCursor = 0;
            Integer id = spawnOrder.get(spawnCursor++);
            inspected++;
            NpcData npc = data.get(id);
            if (npc == null) continue;
            Long retryAt = spawnRetryAfter.get(npc.id);
            if (!live.containsKey(npc.id) && npc.location() != null
                    && (retryAt == null || now >= retryAt.longValue())) {
                spawn(npc);
                if (live.containsKey(npc.id)) spawned++;
            }
        }
    }

    private void spawn(NpcData npc) {
        if (npc == null || live.containsKey(npc.id)) return;
        Long retryAt = spawnRetryAfter.get(npc.id);
        if (retryAt != null && System.currentTimeMillis() < retryAt.longValue()) return;
        Location location = npc.location();
        if (location == null || location.getWorld() == null) return;
        // Do not force-load every chunk that contains a saved NPC. The chunk-load
        // listener below will spawn it when a player/server loads that chunk.
        if (!location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) return;
        try {
            String visibleName = expand(npc.name);
            NmsNpc entity = NmsNpc.create(location, npc.id, visibleName, skins.get(npc.id),
                    npc.hand, npc.helmet, npc.chestplate, npc.leggings, npc.boots,
                    npc.tabListVisible, plugin);
            live.put(npc.id, entity);
            spawnRetryAfter.remove(npc.id);
            spawnFailureLogged.remove(npc.id);
            UUID uuid = entity.bukkitUuid();
            if (uuid == null) {
                despawn(npc.id);
                throw new IllegalStateException("NPC Bukkit entity UUID could not be resolved");
            }
            entities.put(uuid, npc.id);
            lastNames.put(npc.id, visibleName);
        } catch (Exception ex) {
            spawnRetryAfter.put(npc.id, System.currentTimeMillis() + 5000L);
            if (spawnFailureLogged.add(npc.id)) {
                plugin.getLogger().severe("Failed to spawn NPC #" + npc.id + ": " + ex.getMessage()
                        + " (retrying in 5 seconds; repeated errors will be logged at FINE)");
                ex.printStackTrace();
            } else {
                plugin.getLogger().fine("NPC #" + npc.id + " spawn retry failed: " + ex.getMessage());
            }
        }
    }

    private void despawn(int id) {
        NmsNpc entity = live.remove(id);
        if (entity == null) return;
        UUID uuid = entity.bukkitUuid();
        if (uuid != null) entities.remove(uuid);
        for (Player viewer : entity.world().getPlayers()) entity.destroy(viewer);
        entity.remove();
    }

    private void rebuild(NpcData npc) {
        despawn(npc.id);
        spawnRetryAfter.remove(npc.id);
        spawn(npc);
    }

    private String expand(String input) {
        if (input == null || !plugin.hasPlaceholderApi()) return input;
        Player context = Bukkit.getOnlinePlayers().isEmpty() ? null : Bukkit.getOnlinePlayers().iterator().next();
        if (context == null) return input;
        try {
            Class<?> papi = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
            return (String) papi.getMethod("setPlaceholders", Player.class, String.class)
                    .invoke(null, context, input);
        } catch (Exception ex) {
            return input;
        }
    }

    private void refreshPlaceholders() {
        if (data.isEmpty() || !plugin.hasPlaceholderApi()) return;
        List<NpcData> list = new ArrayList<NpcData>(data.values());
        int examined = 0;
        int processed = 0;
        while (examined < list.size() && processed < 12) {
            if (placeholderCursor >= list.size()) placeholderCursor = 0;
            NpcData npc = list.get(placeholderCursor++);
            examined++;
            boolean dynamicName = npc.name != null && npc.name.contains("%");
            boolean dynamicSkin = npc.skin != null && npc.skin.contains("%");
            if (!dynamicName && !dynamicSkin) continue;
            processed++;

            if (dynamicSkin) resolveSkin(npc, skinTokens.containsKey(npc.id)
                    ? skinTokens.get(npc.id) : nextSkinToken(npc.id));

            if (dynamicName) {
                String expandedName = expand(npc.name);
                String previous = lastNames.get(npc.id);
                if (previous == null || !expandedName.equals(previous)) {
                    lastNames.put(npc.id, expandedName);
                    rebuild(npc);
                }
            }
        }
    }

    private void load() {
        if (!plugin.getDataFolder().exists() && !plugin.getDataFolder().mkdirs()) {
            plugin.getLogger().warning("Could not create plugin data folder");
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        if (!hasNpcSection(yaml) && backup.exists()) {
            YamlConfiguration backupYaml = YamlConfiguration.loadConfiguration(backup);
            if (hasNpcSection(backupYaml)) {
                yaml = backupYaml;
                loadedFromBackup = true;
                plugin.getLogger().warning("Primary NPC data was missing or invalid; loaded npcs.yml.bak");
            }
        }

        // Ignore legacy next-id: it can stay high even after all NPCs were removed.
        nextId = 1;
        ConfigurationSection section = yaml.getConfigurationSection("npcs");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                int id = Integer.parseInt(key);
                if (id < 1) throw new IllegalArgumentException("NPC ID must be positive");
                ConfigurationSection entry = section.getConfigurationSection(key);
                if (entry == null) throw new IllegalArgumentException("NPC entry is not a section");
                NpcData npc = new NpcData(id, entry.getString("name", "NPC"));
                npc.skin = entry.getString("skin");
                npc.tabListVisible = entry.getBoolean("tablist", false);
                npc.world = entry.getString("world");
                npc.x = entry.getDouble("x");
                npc.y = entry.getDouble("y");
                npc.z = entry.getDouble("z");
                npc.yaw = (float) entry.getDouble("yaw");
                npc.pitch = (float) entry.getDouble("pitch");
                npc.hand = cloneItem(entry.getItemStack("hand"));
                npc.helmet = singleArmorItem(entry.getItemStack("helmet"));
                npc.chestplate = singleArmorItem(entry.getItemStack("chestplate"));
                npc.leggings = singleArmorItem(entry.getItemStack("leggings"));
                npc.boots = singleArmorItem(entry.getItemStack("boots"));
                npc.commands = entry.getStringList("commands");
                data.put(id, npc);
                spawnOrder.add(id);
                registerChunk(npc);

            } catch (Exception ex) {
                plugin.getLogger().warning("Skipping invalid NPC entry '" + key + "': " + ex.getMessage());
            }
        }
        nextId = findNextAvailableId();
    }

    private boolean hasNpcSection(YamlConfiguration yaml) {
        return yaml != null && yaml.getConfigurationSection("npcs") != null;
    }

    private ItemStack cloneItem(ItemStack item) {
        return item == null ? null : item.clone();
    }

    private ItemStack singleArmorItem(ItemStack item) {
        ItemStack copy = cloneItem(item);
        if (copy != null) copy.setAmount(1);
        return copy;
    }

    public void save() {
        File temp = new File(file.getParentFile(), "npcs.yml.tmp");
        try {
            if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
                throw new IllegalStateException("Could not create NPC data folder");
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("next-id", nextId);
            // Preserve an explicit empty section. Otherwise an intentionally emptied
            // NPC list would look corrupt on next startup and could restore old backup data.
            yaml.createSection("npcs");
            for (NpcData npc : data.values()) {
                String path = "npcs." + npc.id + ".";
                yaml.set(path + "name", npc.name);
                yaml.set(path + "skin", npc.skin);
                yaml.set(path + "tablist", npc.tabListVisible);
                yaml.set(path + "world", npc.world);
                yaml.set(path + "x", npc.x);
                yaml.set(path + "y", npc.y);
                yaml.set(path + "z", npc.z);
                yaml.set(path + "yaw", npc.yaw);
                yaml.set(path + "pitch", npc.pitch);
                yaml.set(path + "hand", npc.hand);
                yaml.set(path + "helmet", npc.helmet);
                yaml.set(path + "chestplate", npc.chestplate);
                yaml.set(path + "leggings", npc.leggings);
                yaml.set(path + "boots", npc.boots);
                yaml.set(path + "commands", npc.commands);
            }
            yaml.save(temp);

            if (file.exists() && !loadedFromBackup && isValidSavedFile(file)) {
                Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicFailure) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            loadedFromBackup = false;
        } catch (Exception ex) {
            plugin.getLogger().severe("Could not save NPC data: " + ex.getMessage());
            if (temp.exists() && !temp.delete()) plugin.getLogger().warning("Could not delete temporary NPC data file");
        }
    }


    private boolean isValidSavedFile(File candidate) {
        try {
            YamlConfiguration current = new YamlConfiguration();
            current.load(candidate);
            return hasNpcSection(current);
        } catch (Exception ex) {
            plugin.getLogger().warning("Not replacing NPC backup because the current file is invalid: "
                    + ex.getMessage());
            return false;
        }
    }

    @EventHandler
    public void onJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                if (!player.isOnline()) return;
                for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
                    if (npc.world().equals(player.getWorld())) npc.resyncViewer(player, plugin);
                }
            }
        }, 2L);
    }

    @EventHandler
    public void onRespawn(final PlayerRespawnEvent event) {
        final Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                if (!player.isOnline()) return;
                for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
                    if (npc.world().equals(player.getWorld())) npc.resyncViewer(player, plugin);
                }
            }
        }, 1L);
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        boolean sameWorld = from.getWorld().equals(to.getWorld());
        if (sameWorld
                && from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ()) {
            // Tracking boundaries and client chunk visibility do not always change
            // on exact block boundaries. Reconcile after meaningful sub-block
            // movement too, while ignoring tiny position/rotation-only updates.
            double dx = to.getX() - from.getX();
            double dy = to.getY() - from.getY();
            double dz = to.getZ() - from.getZ();
            if (dx * dx + dy * dy + dz * dz < 0.25D) return;
        }
        Player player = event.getPlayer();
        for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
            if (npc.shouldConsiderViewer(player)) npc.updateViewer(player, plugin);
            else npc.markOutOfRange(player);
        }
    }

    /**
     * Duels/spectator systems often teleport a player inside the same world when
     * leaving spectate. EntityTracker can retain its viewer state while the client
     * has discarded the NPC entity, so explicitly rebuild that viewer's NPC view.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(final PlayerTeleportEvent event) {
        final Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                resyncPlayerNpcs(player);
            }
        }, 1L);
        // A few 1.8 teleport/spectator implementations apply their final client
        // entity reset one tick later. This second pass closes that race.
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                resyncPlayerNpcs(player);
            }
        }, 3L);
    }

    private void resyncPlayerNpcs(Player player) {
        if (player == null || !player.isOnline()) return;
        for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
            if (npc.world().equals(player.getWorld())) npc.resyncViewer(player, plugin);
            else npc.markOutOfRange(player);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        commandCooldowns.remove(event.getPlayer().getUniqueId());
        UUID viewerId = event.getPlayer().getUniqueId();
        for (NmsNpc npc : live.values()) npc.forgetViewer(viewerId);
    }

    @EventHandler
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        final Player player = event.getPlayer();
        for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
            if (npc.world().equals(event.getFrom())) npc.destroy(player);
        }
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                if (!player.isOnline()) return;
                for (NmsNpc npc : new ArrayList<NmsNpc>(live.values())) {
                    if (npc.world().equals(player.getWorld())) npc.resyncViewer(player, plugin);
                }
            }
        }, 1L);
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() { spawnBatch(); }
        }, 1L);
    }

    @EventHandler
    public void onChunkLoad(final ChunkLoadEvent event) {
        Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
            @Override public void run() {
                int chunkX = event.getChunk().getX();
                int chunkZ = event.getChunk().getZ();
                if (!event.getWorld().isChunkLoaded(chunkX, chunkZ)) return;
                Set<Integer> ids = chunkIndex.get(chunkKey(event.getWorld().getName(), chunkX, chunkZ));
                if (ids == null || ids.isEmpty()) return;
                for (Integer id : new ArrayList<Integer>(ids)) {
                    NmsNpc existing = live.get(id);
                    if (existing == null) {
                        if (queuedSpawnIds.add(id)) pendingSpawnIds.addLast(id);
                    } else {
                        // A chunk can be reloaded while the server-side tracker still has
                        // stale viewer state. Rebuild the client view after the chunk is ready.
                        for (Player viewer : event.getWorld().getPlayers()) {
                            existing.resyncViewer(viewer, plugin);
                        }
                    }
                }
                spawnBatch();
            }
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        int chunkX = event.getChunk().getX();
        int chunkZ = event.getChunk().getZ();
        Set<Integer> ids = chunkIndex.get(chunkKey(event.getWorld().getName(), chunkX, chunkZ));
        if (ids == null || ids.isEmpty()) return;
        for (Integer id : new ArrayList<Integer>(ids)) despawn(id);
    }

    private String chunkKey(String world, int chunkX, int chunkZ) {
        return world.length() + ":" + world + ":" + chunkX + ":" + chunkZ;
    }

    private void registerChunk(NpcData npc) {
        if (npc == null || npc.world == null || npc.world.trim().isEmpty()
                || !Double.isFinite(npc.x) || !Double.isFinite(npc.z)) return;
        int chunkX = ((int) Math.floor(npc.x)) >> 4;
        int chunkZ = ((int) Math.floor(npc.z)) >> 4;
        String key = chunkKey(npc.world, chunkX, chunkZ);
        Set<Integer> ids = chunkIndex.get(key);
        if (ids == null) {
            ids = new HashSet<Integer>();
            chunkIndex.put(key, ids);
        }
        ids.add(npc.id);
    }

    private void unregisterChunk(NpcData npc) {
        if (npc == null || npc.world == null || npc.world.trim().isEmpty()
                || !Double.isFinite(npc.x) || !Double.isFinite(npc.z)) return;
        int chunkX = ((int) Math.floor(npc.x)) >> 4;
        int chunkZ = ((int) Math.floor(npc.z)) >> 4;
        String key = chunkKey(npc.world, chunkX, chunkZ);
        Set<Integer> ids = chunkIndex.get(key);
        if (ids != null) {
            ids.remove(npc.id);
            if (ids.isEmpty()) chunkIndex.remove(key);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        List<Integer> remove = new ArrayList<Integer>();
        for (NpcData npc : data.values()) {
            if (event.getWorld().getName().equals(npc.world)) remove.add(npc.id);
        }
        for (Integer id : remove) despawn(id);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent event) {
        if (getByEntity(event.getEntity().getUniqueId()) != null) event.setCancelled(true);
    }

    // Handle our own NPC entities before region-protection listeners inspect the interaction.
    // This is deliberately limited to UUIDs owned by NPCPro; blocks and other entities remain protected.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onInteract(PlayerInteractEntityEvent event) {
        handleNpcInteract(event.getRightClicked().getUniqueId(), event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onInteractAt(PlayerInteractAtEntityEvent event) {
        handleNpcInteract(event.getRightClicked().getUniqueId(), event.getPlayer(), event);
    }

    private void handleNpcInteract(UUID entityId, Player player, PlayerInteractEntityEvent event) {
        NpcData npc = getByEntity(entityId);
        if (npc == null) return;
        // Consume only clicks on NPCPro-managed NPCs. A prior protection cancellation must not
        // suppress this NPC's explicitly configured click command.
        event.setCancelled(true);
        execute(npc, player);
    }

    public void shutdown() {
        save();
        for (Integer id : new ArrayList<Integer>(live.keySet())) despawn(id);
    }
}