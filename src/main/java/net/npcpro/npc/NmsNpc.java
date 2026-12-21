package net.npcpro.npc;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.Queue;

/** Isolated Spigot 1.8.8 v1_8_R3 player-entity bridge. */
public final class NmsNpc {
    private static final String NMS = "net.minecraft.server.v1_8_R3.";
    private static volatile boolean chunkWatchLookupWarningLogged;
    // Resolve Spigot's effective player tracking range before preparing profile packets.
    private final Object handle;
    private final Object worldHandle;
    private final Object dummyNetworkManager;
    private final Field[] dummyQueueFields;
    private final org.bukkit.World bukkitWorld;
    private final String profileName;
    private final String teamName;
    private final String nameColor;
    private boolean tabListVisible;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private final double entityTrackRange;
    private final Set<UUID> nearbyViewers = Collections.synchronizedSet(new HashSet<UUID>());
    private final Set<UUID> profileEntries = Collections.synchronizedSet(new HashSet<UUID>());
    // Remembers that the client has already received this NPC's profile. OFF-mode
    // removes it from the visible tab list, but must not add it again on every move.
    private final Set<UUID> profilePrepared = Collections.synchronizedSet(new HashSet<UUID>());
    // Applying a scoreboard team on every movement causes needless team packets and
    // flicker when another plugin also refreshes the viewer's scoreboard.
    private final Set<UUID> nameTeamViewers = Collections.synchronizedSet(new HashSet<UUID>());
    // Avoid repeatedly clearing tracker state for far-away viewers on every move.
    private final Set<UUID> outOfRangeViewers = Collections.synchronizedSet(new HashSet<UUID>());
    // Tracks the server's per-player chunk watch state for this NPC's chunk.
    // EntityTrackerEntry in 1.8 can retain a viewer after the client unloads that chunk.
    private final Set<UUID> chunkWatchers = Collections.synchronizedSet(new HashSet<UUID>());
    private final java.util.Map<UUID, Integer> profileTokens = new java.util.HashMap<UUID, Integer>();
    // Prevent repeated reflective tracker updates when a viewer is inside the
    // profile-preparation radius but EntityTracker has not started tracking yet.
    private final java.util.Map<UUID, Long> trackerRetryAfter = new java.util.HashMap<UUID, Long>();
    // PlayerChunkMap's watcher method is resolved once per NPC instead of scanning
    // the NMS method table for every movement/reconciliation pass.
    private Method playerChunkWatchMethod;
    private int nextProfileToken;
    private boolean removed;

    private NmsNpc(Object entity, Object world, Object dummyNetworkManager, String profileName,
                   Location location, int id, String displayName, boolean tabListVisible,
                   double entityTrackRange) {
        this.handle = entity;
        this.worldHandle = world;
        this.dummyNetworkManager = dummyNetworkManager;
        this.dummyQueueFields = findDummyQueueFields(dummyNetworkManager.getClass());
        this.profileName = profileName;
        this.bukkitWorld = location.getWorld();
        this.x = location.getX();
        this.y = location.getY();
        this.z = location.getZ();
        this.yaw = location.getYaw();
        this.pitch = location.getPitch();
        this.entityTrackRange = entityTrackRange > 0.0D ? entityTrackRange : 512.0D;
        this.teamName = "npcpro" + Integer.toString(id, 36);
        this.nameColor = firstColor(displayName);
        this.tabListVisible = tabListVisible;
    }

    public Object handle() { return handle; }
    public String profileName() { return profileName; }
    public org.bukkit.World world() { return bukkitWorld; }

    public UUID bukkitUuid() {
        try {
            return (UUID) invoke(handle, "getUniqueID");
        } catch (Exception ex) {
            org.bukkit.entity.Entity entity = bukkitEntity();
            return entity == null ? null : entity.getUniqueId();
        }
    }

    public org.bukkit.entity.Entity bukkitEntity() {
        try {
            return (org.bukkit.entity.Entity) invoke(handle, "getBukkitEntity");
        } catch (Exception ex) {
            return null;
        }
    }

    public static NmsNpc create(Location location, int id, String displayName,
                                SkinService.Skin skin, ItemStack hand, ItemStack helmet,
                                ItemStack chest, ItemStack legs, ItemStack boots,
                                boolean tabListVisible, JavaPlugin plugin) throws Exception {
        if (location == null || location.getWorld() == null) {
            throw new IllegalArgumentException("NPC location or world is null");
        }

        Object server = invoke(Bukkit.getServer(), "getServer");
        Object world = invoke(location.getWorld(), "getHandle");
        Class<?> gameProfileClass = Class.forName("com.mojang.authlib.GameProfile");
        String profileName = net.npcpro.util.Text.profileName(displayName, id);
        String textureKey = skin == null || skin.value == null ? "default" : skin.value;
        // The Minecraft client caches skin textures by profile UUID. A changed
        // texture therefore receives a new UUID instead of reusing stale skin data.
        UUID profileId = UUID.nameUUIDFromBytes(("NPCPro:" + id + ":" + textureKey).getBytes("UTF-8"));
        Object profile = gameProfileClass.getConstructor(UUID.class, String.class)
                .newInstance(profileId, profileName);

        if (skin != null && skin.value != null && !skin.value.isEmpty()) {
            Object properties = invoke(profile, "getProperties");
            Class<?> propertyClass = Class.forName("com.mojang.authlib.properties.Property");
            Object texture = (skin.signature == null || skin.signature.isEmpty())
                    ? propertyClass.getConstructor(String.class, String.class)
                        .newInstance("textures", skin.value)
                    : propertyClass.getConstructor(String.class, String.class, String.class)
                        .newInstance("textures", skin.value, skin.signature);
            invoke(properties, "put", "textures", texture);
        }

        Class<?> managerClass = Class.forName(NMS + "PlayerInteractManager");
        Object interactManager = managerClass.getConstructor(Class.forName(NMS + "World"))
                .newInstance(world);
        Class<?> entityPlayerClass = Class.forName(NMS + "EntityPlayer");
        Object entity = entityPlayerClass.getConstructor(
                Class.forName(NMS + "MinecraftServer"),
                Class.forName(NMS + "WorldServer"), gameProfileClass, managerClass)
                .newInstance(server, world, profile, interactManager);

        invoke(entity, "setLocation", location.getX(), location.getY(), location.getZ(),
                location.getYaw(), location.getPitch());
        applyRotation(entity, location.getYaw(), location.getPitch());
        enableAllSkinLayers(entity);
        freeze(entity);
        Object dummyNetworkManager = installDummyConnection(server, entity);

        double trackingRange = resolveTrackingRange(world, entity);
        NmsNpc npc = new NmsNpc(entity, world, dummyNetworkManager, profileName,
                location, id, displayName, tabListVisible, trackingRange);
        // Populate PlayerInventory before the tracker creates the initial spawn packet,
        // so the first equipment packets already contain the configured items.
        npc.writeEquipment(hand, helmet, chest, legs, boots);
        // Important: send ADD_PLAYER before addEntity. WorldServer's entity tracker
        // automatically sends NamedEntitySpawn and equipment packets to viewers.
        // Sending a second manual spawn here creates duplicate client entities.
        for (Player viewer : location.getWorld().getPlayers()) npc.show(viewer, plugin);
        try {
            addToWorld(world, entity);
            removeFromEntityTrackersAsViewer(world, entity);
            removeFromOnlinePlayerList(world, entity);
            npc.refreshTrackedViewers();
            // EntityTracker creates the initial NamedEntitySpawn packet while the
            // fake player is being added to the world. Some 1.8.8 builds retain
            // the constructor's body rotation in the client even though the NMS
            // fields were set before tracking. Send an authoritative entity
            // teleport/look update after tracking so the body yaw is applied.
            npc.syncRotation();
            // Citizens also applies body yaw after the NPC has entered the tracker.
            // On 1.8.8 the initial NamedEntitySpawn can be followed by a tracker
            // rotation using the constructor's stale interpolation state. Re-send
            // the authoritative body/head angles after the tracker has completed
            // its first update (and once more to cover viewers added immediately).
            Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
                @Override public void run() { npc.syncRotation(); }
            }, 1L);
            Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
                @Override public void run() { npc.syncRotation(); }
            }, 3L);
            npc.syncSkinLayers();
        } catch (Exception ex) {
            for (Player viewer : location.getWorld().getPlayers()) npc.destroy(viewer);
            npc.remove();
            throw ex;
        }
        return npc;
    }

    /**
     * EntityPlayer's tracker can broadcast metadata/attributes to its own connection.
     * A normal EntityPlayer constructor leaves playerConnection null, which can crash
     * the server during tracker updates. Give the NPC an unconnected NetworkManager:
     * outbound packets are safely queued and discarded with the NPC, never sent to a
     * real player's connection and never registered as an online player.
     */
    private static Object installDummyConnection(Object server, Object entity) throws Exception {
        Class<?> directionClass = Class.forName(NMS + "EnumProtocolDirection");
        Object serverbound = Enum.valueOf((Class<Enum>) directionClass, "SERVERBOUND");
        Class<?> networkClass = Class.forName(NMS + "NetworkManager");
        Object network = networkClass.getConstructor(directionClass).newInstance(serverbound);
        Class<?> connectionClass = Class.forName(NMS + "PlayerConnection");
        connectionClass.getConstructor(Class.forName(NMS + "MinecraftServer"), networkClass,
                Class.forName(NMS + "EntityPlayer")).newInstance(server, network, entity);
        return network;
    }

    /** Prevents this fake player from being treated as a viewer of every other entity. */
    private static void removeFromEntityTrackersAsViewer(Object world, Object entity) {
        try {
            Object tracker = invoke(world, "getTracker");
            invoke(tracker, "untrackPlayer", entity);
        } catch (Exception ex) {
            Bukkit.getLogger().warning("[NPCPro] Could not clear fake-player tracker subscriptions: "
                    + ex.getMessage());
        }
    }

    /**
     * CraftBukkit adds EntityPlayer instances to WorldServer.players as part of
     * addEntity. An NPC must stay in the entity list/tracker, but must not count as
     * a real world player (sleep checks, world player lists, and other plugins).
     */
    @SuppressWarnings("unchecked")
    private static void removeFromOnlinePlayerList(Object world, Object entity) {
        try {
            Object players = getField(world, "players");
            if (players instanceof java.util.List) ((java.util.List<Object>) players).remove(entity);
        } catch (Exception ex) {
            Bukkit.getLogger().warning("[NPCPro] Could not remove fake player from WorldServer.players: "
                    + ex.getMessage());
        }
    }

    /** Mirrors EntityTracker.track/addEntity range calculation for this EntityPlayer. */
    private static double resolveTrackingRange(Object world, Object entity) {
        double range = 512.0D;
        try {
            Class<?> trackingRange = Class.forName("org.spigotmc.TrackingRange");
            for (Method method : trackingRange.getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (!method.getName().equals("getEntityTrackingRange") || types.length != 2
                        || !types[0].isAssignableFrom(entity.getClass())
                        || types[1] != int.class) continue;
                Object value = method.invoke(null, entity, 512);
                if (value instanceof Number && ((Number) value).intValue() > 0) {
                    range = ((Number) value).doubleValue();
                }
                break;
            }
            // EntityTracker caps per-entity ranges to its configured maximum.
            Object tracker = invoke(world, "getTracker");
            Object maximum = getField(tracker, "e");
            if (maximum instanceof Number && ((Number) maximum).intValue() > 0) {
                range = Math.min(range, ((Number) maximum).doubleValue());
            }
        } catch (Exception ignored) {
            // 512 is the vanilla v1_8_R3 player tracking default.
        }
        return Math.max(1.0D, range);
    }

    private static void addToWorld(Object world, Object entity) throws Exception {
        Class<?> spawnReason = Class.forName("org.bukkit.event.entity.CreatureSpawnEvent$SpawnReason");
        Method add = null;
        for (Method method : world.getClass().getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (method.getName().equals("addEntity") && types.length == 2
                    && types[1].equals(spawnReason) && types[0].isAssignableFrom(entity.getClass())) {
                add = method;
                break;
            }
        }
        if (add == null) throw new NoSuchMethodException("WorldServer.addEntity(Entity, SpawnReason)");
        Object result = add.invoke(world, entity, Enum.valueOf((Class<Enum>) spawnReason, "CUSTOM"));
        if (result instanceof Boolean && !((Boolean) result)) {
            throw new IllegalStateException("WorldServer rejected the NPC entity");
        }
    }

    /**
     * Prepares a viewer's profile entry. EntityTracker handles the actual spawn,
     * equipment and head-rotation packets when the viewer tracks this entity.
     */
    public void show(final Player viewer, final JavaPlugin plugin) {
        if (removed || viewer == null || !viewer.isOnline() || !viewer.getWorld().equals(bukkitWorld)
                || !inProfileRange(viewer)) return;
        UUID viewerId = viewer.getUniqueId();
        // Set up the name team once per viewer/NPC visibility session. Re-sending
        // scoreboard team updates on every PlayerMoveEvent makes colored names flicker
        // and can fight plugins which maintain their own scoreboard teams.
        nameTeamViewers.add(viewerId);
        // Scoreboard plugins may replace a viewer's scoreboard while the NPC remains tracked.
        // Re-apply the team idempotently so the NPC name color cannot silently revert to white.
        applyNameTeam(viewer);
        // OFF mode still needs one short profile preparation for the skin, but after
        // that the profile must never be re-added just because the viewer moved.
        if (!isTrackerViewer(viewer)
                && (tabListVisible || !profilePrepared.contains(viewerId))) {
            sendProfileAdd(viewer, plugin);
        }
    }

    private void sendProfileAdd(final Player viewer, final JavaPlugin plugin) {
        if (removed || viewer == null || !viewer.isOnline()) return;
        final UUID viewerId = viewer.getUniqueId();
        if (!profileEntries.add(viewerId)) return;
        final int token = ++nextProfileToken;
        profileTokens.put(viewerId, token);
        try {
            send(viewer, playerInfoPacket(handle, "ADD_PLAYER"));
            profilePrepared.add(viewerId);
            // Keep the profile entry indefinitely when tab-list visibility is enabled.
            if (tabListVisible) return;
            Bukkit.getScheduler().runTaskLater(plugin, new Runnable() {
                @Override public void run() {
                    Integer current = profileTokens.get(viewerId);
                    if (removed || current == null || current.intValue() != token
                            || !profileEntries.remove(viewerId)) return;
                    profileTokens.remove(viewerId);
                    if (!viewer.isOnline()) return;
                    try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
                    catch (Exception ignored) { }
                }
            }, 40L);
        } catch (Exception ex) {
            nearbyViewers.remove(viewerId);
            profileEntries.remove(viewerId);
            profilePrepared.remove(viewerId);
            invalidateProfileToken(viewerId);
            removeNameTeam(viewer);
            plugin.getLogger().warning("Could not prepare NPC profile " + profileName
                    + " for " + viewer.getName() + ": " + ex.getMessage());
        }
    }

    /** Toggle persistent tab-list membership for viewers currently in profile range. */
    public void setTabListVisible(boolean visible, JavaPlugin plugin) {
        if (removed || tabListVisible == visible) return;
        tabListVisible = visible;
        for (Player viewer : bukkitWorld.getPlayers()) {
            if (!viewer.isOnline() || !inProfileRange(viewer)) continue;
            UUID viewerId = viewer.getUniqueId();
            if (profileEntries.remove(viewerId)) {
                invalidateProfileToken(viewerId);
                try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
                catch (Exception ex) {
                    plugin.getLogger().fine("Could not refresh NPC tab-list entry for "
                            + viewer.getName() + ": " + ex.getMessage());
                }
            }
            if (visible) {
                profilePrepared.remove(viewerId);
                sendProfileAdd(viewer, plugin);
            } else {
                // OFF is authoritative: suppress future movement-triggered ADD packets.
                profilePrepared.add(viewerId);
            }
        }
    }

    /** Used after join/world-change events, where EntityTracker may have sent spawn first. */
    public void resyncViewer(Player viewer, JavaPlugin plugin) {
        if (removed || viewer == null || !viewer.isOnline() || !viewer.getWorld().equals(bukkitWorld)
                || !inProfileRange(viewer)) return;
        UUID viewerId = viewer.getUniqueId();
        outOfRangeViewers.remove(viewerId);
        // Do not send a player entity outside the effective entity tracking range.
        // The larger profile range is only used to prepare the skin before spawn.
        if (!inEntityRange(viewer)) {
            markOutOfRange(viewer);
            return;
        }
        if (!isViewerWatchingNpcChunk(viewer)) {
            chunkWatchers.remove(viewerId);
            try { clearTrackerViewer(viewer); }
            catch (Exception ignored) { nearbyViewers.remove(viewerId); }
            trackerRetryAfter.remove(viewerId);
            return;
        }
        chunkWatchers.add(viewerId);
        // A respawn can clear the client's cached player-info profile. Re-add it
        // before asking EntityTrackerEntry to send the named-player spawn again.
        if (profileEntries.remove(viewerId)) {
            invalidateProfileToken(viewerId);
            try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
            catch (Exception ignored) { }
        }
        // Respawn/world resync can clear the client's profile cache, so allow one
        // fresh preparation. In OFF mode it is removed on the next server tick.
        profilePrepared.remove(viewerId);
        nameTeamViewers.add(viewerId);
        applyNameTeam(viewer);
        sendProfileAdd(viewer, plugin);
        try {
            syncTrackerViewer(viewer, true);
            syncRotation(viewer);
            Object metadata = skinLayersPacket();
            send(viewer, metadata);
        } catch (Exception ex) {
            // Fallback for unexpected tracker mappings. The normal v1_8_R3 path
            // uses EntityTrackerEntry.clear/updatePlayer and does not double-spawn.
            try {
                if (!inEntityRange(viewer)) {
                    nearbyViewers.remove(viewer.getUniqueId());
                    return;
                }
                int entityId = ((Number) invoke(handle, "getId")).intValue();
                send(viewer, packet("PacketPlayOutEntityDestroy", new Class<?>[]{int[].class}, new int[]{entityId}));
                send(viewer, namedSpawnPacket());
                sendEquipment(viewer);
                send(viewer, headPacket());
                send(viewer, skinLayersPacket());
                nearbyViewers.add(viewer.getUniqueId());
            } catch (Exception fallback) {
                plugin.getLogger().warning("Could not resync NPC " + profileName + " for "
                        + viewer.getName() + ": " + fallback.getMessage());
            }
        }
    }

    /** Called when a player crosses into or out of the NPC tracking area. */
    public void updateViewer(Player viewer, JavaPlugin plugin) {
        if (viewer == null || !viewer.isOnline() || !viewer.getWorld().equals(bukkitWorld)) return;
        if (!inProfileRange(viewer)) {
            markOutOfRange(viewer);
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        outOfRangeViewers.remove(viewerId);
        boolean cachedTracked = nearbyViewers.contains(viewerId);
        boolean trackerTracked = isTrackerViewer(viewer);
        // In 1.8, EntityTrackerEntry.updatePlayerEntity() only removes a viewer
        // when the entity tracking-distance check fails. It does not remove the
        // viewer merely because PlayerChunkMap stopped watching the NPC's chunk.
        // The client unloads that chunk and forgets the NPC, while trackedPlayers
        // can still contain the viewer. Clear that stale membership explicitly.
        if (!isViewerWatchingNpcChunk(viewer)) {
            chunkWatchers.remove(viewerId);
            show(viewer, plugin);
            if (trackerTracked || cachedTracked) {
                try { clearTrackerViewer(viewer); }
                catch (Exception ignored) { nearbyViewers.remove(viewerId); }
            }
            trackerRetryAfter.remove(viewerId);
            return;
        }
        // A new chunk-watch session must be treated as a fresh client visibility
        // session even if the server-side tracker still reports the viewer.
        boolean enteredChunkWatch = chunkWatchers.add(viewerId);
        // The client can discard an entity at a view-distance/chunk boundary while
        // EntityTrackerEntry still retains its viewer set (or the reverse). Treat
        // either disagreement as a new visibility session and rebuild the profile
        // before the tracker sends another NamedEntitySpawn.
        boolean trackerStateMismatch = cachedTracked != trackerTracked || enteredChunkWatch;
        if (trackerStateMismatch) {
            profilePrepared.remove(viewerId);
            if (profileEntries.remove(viewerId)) {
                invalidateProfileToken(viewerId);
                try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
                catch (Exception ignored) { }
            }
        }
        show(viewer, plugin);
        try {
            // EntityTracker must not be poked while the viewer is outside the
            // actual entity range. The wider profile range only prepares the skin.
            // Inside the entity range, retry missing tracker membership at a bounded
            // rate instead of reflecting on every PlayerMoveEvent.
            if (!inEntityRange(viewer)) {
                // A stale tracker entry must not survive beyond the entity range,
                // but keep the prepared profile so skin data is ready on approach.
                if (trackerTracked) {
                    try { clearTrackerViewer(viewer); }
                    catch (Exception ignored) { nearbyViewers.remove(viewerId); }
                }
                trackerRetryAfter.remove(viewerId);
                return;
            }
            if (trackerTracked) {
                if (trackerStateMismatch) {
                    // The client may have unloaded the NPC while EntityTrackerEntry
                    // still retained this viewer. Restore the tab profile first, then
                    // clear/update the tracker entry so it sends a fresh spawn packet.
                    sendProfileAdd(viewer, plugin);
                    syncTrackerViewer(viewer, true);
                }
                trackerRetryAfter.remove(viewerId);
            } else {
                long now = System.currentTimeMillis();
                Long retryAt = trackerRetryAfter.get(viewerId);
                if (trackerStateMismatch || retryAt == null || now >= retryAt.longValue()) {
                    trackerRetryAfter.put(viewerId, now + 250L);
                    syncTrackerViewer(viewer, trackerStateMismatch);
                    if (isTrackerViewer(viewer)) trackerRetryAfter.remove(viewerId);
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().fine("Could not refresh tracker state for NPC " + profileName
                    + " and " + viewer.getName() + ": " + ex.getMessage());
        }
    }

    private boolean inEntityRange(Player viewer) {
        if (viewer == null || !viewer.getWorld().equals(bukkitWorld)) return false;
        Location location = viewer.getLocation();
        return Math.abs(location.getX() - x) <= entityTrackRange
                && Math.abs(location.getZ() - z) <= entityTrackRange;
    }

    /**
     * Returns whether this viewer is currently subscribed to the NPC's chunk.
     * Spigot 1.8.8 exposes PlayerChunkMap.a(EntityPlayer, int, int); some forks
     * retain the descriptive isPlayerWatchingChunk name instead.
     */
    private boolean isViewerWatchingNpcChunk(Player viewer) {
        try {
            Object playerChunkMap = invoke(worldHandle, "getPlayerChunkMap");
            Object viewerHandle = invoke(viewer, "getHandle");
            int chunkX = ((int) Math.floor(x)) >> 4;
            int chunkZ = ((int) Math.floor(z)) >> 4;
            Method watcherMethod = playerChunkWatchMethod;
            if (watcherMethod == null) {
                Method fallback = null;
                for (Method method : playerChunkMap.getClass().getMethods()) {
                    Class<?>[] types = method.getParameterTypes();
                    if (types.length != 3 || !types[0].isAssignableFrom(viewerHandle.getClass())
                            || types[1] != int.class || types[2] != int.class
                            || (method.getReturnType() != boolean.class && method.getReturnType() != Boolean.class)) {
                        continue;
                    }
                    if (method.getName().equals("isPlayerWatchingChunk") || method.getName().equals("a")) {
                        watcherMethod = method;
                        break;
                    }
                    if (fallback == null) fallback = method;
                }
                if (watcherMethod == null) watcherMethod = fallback;
                if (watcherMethod == null) {
                    throw new NoSuchMethodException("PlayerChunkMap.isPlayerWatchingChunk(EntityPlayer, int, int)");
                }
                playerChunkWatchMethod = watcherMethod;
            }
            return Boolean.TRUE.equals(watcherMethod.invoke(playerChunkMap, viewerHandle, chunkX, chunkZ));
        } catch (Exception ex) {
            if (!chunkWatchLookupWarningLogged) {
                chunkWatchLookupWarningLogged = true;
                Bukkit.getLogger().warning("[NPCPro] Could not inspect PlayerChunkMap watcher state; "
                        + "chunk-boundary NPC recovery will use the normal tracker path: " + ex.getMessage());
            }
            // Do not hide NPCs if a fork changes this internal API. The standard
            // tracker path remains available as a safe fallback.
            return true;
        }
    }

    private boolean inProfileRange(Player viewer) {
        if (viewer == null || !viewer.getWorld().equals(bukkitWorld)) return false;
        Location location = viewer.getLocation();
        double dx = location.getX() - x;
        double dz = location.getZ() - z;
        double profileRange = entityTrackRange + 32.0D;
        return Math.abs(dx) <= profileRange && Math.abs(dz) <= profileRange;
    }

    public void markOutOfRange(Player viewer) {
        if (viewer == null) return;
        UUID id = viewer.getUniqueId();
        chunkWatchers.remove(id);
        if (!outOfRangeViewers.add(id)) return;
        try { clearTrackerViewer(viewer); } catch (Exception ignored) { nearbyViewers.remove(id); }
        if (profileEntries.remove(id)) {
            invalidateProfileToken(id);
            try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
            catch (Exception ignored) { }
        }
        profilePrepared.remove(id);
        trackerRetryAfter.remove(id);
        removeNameTeam(viewer);
    }

    /** Cheap pre-filter used by PlayerMoveEvent before any reflective tracker access. */
    public boolean shouldConsiderViewer(Player viewer) {
        return viewer != null && viewer.isOnline() && viewer.getWorld().equals(bukkitWorld)
                && (nearbyViewers.contains(viewer.getUniqueId())
                    || chunkWatchers.contains(viewer.getUniqueId()) || inProfileRange(viewer));
    }

    public void destroy(Player viewer) {
        if (viewer == null) return;
        UUID id = viewer.getUniqueId();
        chunkWatchers.remove(id);
        if (!viewer.isOnline()) {
            forgetViewer(id);
            return;
        }
        try { clearTrackerViewer(viewer); } catch (Exception ignored) { nearbyViewers.remove(id); }
        if (profileEntries.remove(id)) {
            invalidateProfileToken(id);
            try { send(viewer, playerInfoPacket(handle, "REMOVE_PLAYER")); }
            catch (Exception ignored) { }
        }
        profilePrepared.remove(id);
        trackerRetryAfter.remove(id);
        outOfRangeViewers.remove(id);
        removeNameTeam(viewer);
    }

    private Object trackerEntry() throws Exception {
        Object tracker = invoke(worldHandle, "getTracker");
        Object trackedEntities = getField(tracker, "trackedEntities");
        int entityId = ((Number) invoke(handle, "getId")).intValue();
        Object entry = invoke(trackedEntities, "get", entityId);
        if (entry == null) throw new IllegalStateException("NPC has no EntityTrackerEntry");
        return entry;
    }

    private boolean isTrackerViewer(Player viewer) {
        try {
            Object entry = trackerEntry();
            Object tracked = getField(entry, "trackedPlayers");
            Object viewerHandle = invoke(viewer, "getHandle");
            return tracked instanceof Set && ((Set<?>) tracked).contains(viewerHandle);
        } catch (Exception ignored) {
            return nearbyViewers.contains(viewer.getUniqueId());
        }
    }

    private void syncTrackerViewer(Player viewer, boolean forceResync) throws Exception {
        Object entry = trackerEntry();
        Object viewerHandle = invoke(viewer, "getHandle");
        if (forceResync) invoke(entry, "clear", viewerHandle);
        invoke(entry, "updatePlayer", viewerHandle);
        Object tracked = getField(entry, "trackedPlayers");
        UUID viewerId = viewer.getUniqueId();
        if (tracked instanceof Set && ((Set<?>) tracked).contains(viewerHandle)) {
            nearbyViewers.add(viewerId);
        } else {
            nearbyViewers.remove(viewerId);
        }
    }

    private void clearTrackerViewer(Player viewer) throws Exception {
        Object entry = trackerEntry();
        Object viewerHandle = invoke(viewer, "getHandle");
        invoke(entry, "clear", viewerHandle);
        nearbyViewers.remove(viewer.getUniqueId());
    }

    private void refreshTrackedViewers() {
        nearbyViewers.clear();
        chunkWatchers.clear();
        try {
            Object entry = trackerEntry();
            Object tracked = getField(entry, "trackedPlayers");
            if (!(tracked instanceof Set)) return;
            Set<?> trackedPlayers = (Set<?>) tracked;
            for (Player viewer : bukkitWorld.getPlayers()) {
                if (!viewer.isOnline()) continue;
                try {
                    Object viewerHandle = invoke(viewer, "getHandle");
                    if (trackedPlayers.contains(viewerHandle)) nearbyViewers.add(viewer.getUniqueId());
                    if (isViewerWatchingNpcChunk(viewer)) chunkWatchers.add(viewer.getUniqueId());
                } catch (Exception ignored) { }
            }
        } catch (Exception ex) {
            Bukkit.getLogger().warning("[NPCPro] Could not inspect NPC tracker viewers for "
                    + profileName + ": " + ex.getMessage());
        }
    }

    public void forgetViewer(UUID viewerId) {
        nearbyViewers.remove(viewerId);
        chunkWatchers.remove(viewerId);
        profileEntries.remove(viewerId);
        profilePrepared.remove(viewerId);
        nameTeamViewers.remove(viewerId);
        trackerRetryAfter.remove(viewerId);
        outOfRangeViewers.remove(viewerId);
        invalidateProfileToken(viewerId);
    }

    private void invalidateProfileToken(UUID viewerId) {
        // The monotonically increasing global token prevents an old scheduled
        // removal from matching a later profile entry after this map entry is gone.
        profileTokens.remove(viewerId);
    }

    /** Keeps an unconnected server-side player entity stationary. */
    public void freezeMotion() {
        if (removed) return;
        try {
            double currentX = ((Number) getField(handle, "locX")).doubleValue();
            double currentY = ((Number) getField(handle, "locY")).doubleValue();
            double currentZ = ((Number) getField(handle, "locZ")).doubleValue();
            float currentYaw = ((Number) getField(handle, "yaw")).floatValue();
            float currentPitch = ((Number) getField(handle, "pitch")).floatValue();
            if (Math.abs(currentX - x) > 0.01D || Math.abs(currentY - y) > 0.01D
                    || Math.abs(currentZ - z) > 0.01D || Math.abs(currentYaw - yaw) > 0.1F
                    || Math.abs(currentPitch - pitch) > 0.1F) {
                invoke(handle, "setLocation", x, y, z, yaw, pitch);
                applyRotation(handle, yaw, pitch);
            }
        } catch (Exception ignored) { }
        // Keep head and body yaw aligned even if EntityLiving changed its render
        // interpolation fields during a tracker update.
        applyRotation(handle, yaw, pitch);
        freeze(handle);
        clearDummyPackets();
    }

    private static Field[] findDummyQueueFields(Class<?> type) {
        java.util.List<Field> fields = new java.util.ArrayList<Field>();
        Class<?> current = type;
        while (current != null) {
            for (Field field : current.getDeclaredFields()) {
                if (!Queue.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    fields.add(field);
                } catch (Exception ignored) { }
            }
            current = current.getSuperclass();
        }
        return fields.toArray(new Field[fields.size()]);
    }

    private void clearDummyPackets() {
        // The dummy NetworkManager is stationary. Cache its queue fields once
        // instead of repeating reflective class scans every five ticks per NPC.
        for (Field field : dummyQueueFields) {
            try {
                Object value = field.get(dummyNetworkManager);
                if (value instanceof Queue) ((Queue<?>) value).clear();
            } catch (Exception ignored) { }
        }
    }

    /**
     * Re-sends the NPC's authoritative body and head rotation to a viewer.
     * PacketPlayOutEntityTeleport carries Entity.yaw/pitch (the body rotation),
     * while PacketPlayOutEntityHeadRotation carries EntityLiving's independent
     * head yaw. Sending both is important for 1.8 clients and avoids relying on
     * the initial tracker packet to initialize the render-yaw interpolation.
     */
    private void syncRotation(Player viewer) {
        if (removed || viewer == null || !viewer.isOnline()) return;
        try {
            applyRotation(handle, yaw, pitch);
            freeze(handle);
            send(viewer, packet("PacketPlayOutEntityTeleport",
                    new Class<?>[]{Class.forName(NMS + "Entity")}, handle));
            send(viewer, headPacket());
        } catch (Exception ex) {
            Bukkit.getLogger().fine("Could not synchronize NPC rotation for "
                    + profileName + " and " + viewer.getName() + ": " + ex.getMessage());
        }
    }

    private void syncRotation() {
        for (Player viewer : bukkitWorld.getPlayers()) {
            if (nearbyViewers.contains(viewer.getUniqueId())) syncRotation(viewer);
        }
    }

    public void teleport(Location location) throws Exception {
        if (location == null || location.getWorld() == null || !location.getWorld().equals(bukkitWorld)) {
            throw new IllegalArgumentException("Use NpcManager.teleport for cross-world teleports");
        }
        invoke(handle, "setLocation", location.getX(), location.getY(), location.getZ(),
                location.getYaw(), location.getPitch());
        applyRotation(handle, location.getYaw(), location.getPitch());
        this.x = location.getX();
        this.y = location.getY();
        this.z = location.getZ();
        this.yaw = location.getYaw();
        this.pitch = location.getPitch();
        freeze(handle);
        Object teleport = packet("PacketPlayOutEntityTeleport",
                new Class<?>[]{Class.forName(NMS + "Entity")}, handle);
        Object head = headPacket();
        Object metadata = skinLayersPacket();
        for (Player viewer : bukkitWorld.getPlayers()) {
            if (nearbyViewers.contains(viewer.getUniqueId())) {
                send(viewer, teleport);
                send(viewer, head);
                send(viewer, metadata);
            }
        }
    }

    public void equipment(ItemStack hand, ItemStack helmet, ItemStack chest,
                          ItemStack legs, ItemStack boots) {
        try {
            writeEquipment(hand, helmet, chest, legs, boots);
            // EntityTracker sends initial equipment during spawn. This packet updates
            // viewers that already have the NPC without forcing a despawn/respawn.
            for (Player viewer : bukkitWorld.getPlayers()) {
                if (nearbyViewers.contains(viewer.getUniqueId())) sendEquipment(viewer);
            }
        } catch (Exception ex) {
            Bukkit.getLogger().warning("[NPCPro] Equipment update failed for "
                    + profileName + ": " + ex.getMessage());
        }
    }

    private void writeEquipment(ItemStack hand, ItemStack helmet, ItemStack chest,
                                ItemStack legs, ItemStack boots) throws Exception {
        Object inventory = getField(handle, "inventory");
        Object[] items = (Object[]) getField(inventory, "items");
        int selected = ((Number) getField(inventory, "itemInHandIndex")).intValue();
        items[selected] = toNms(hand);
        Object[] armor = (Object[]) getField(inventory, "armor");
        armor[0] = toNms(boots);
        armor[1] = toNms(legs);
        armor[2] = toNms(chest);
        armor[3] = toNms(helmet);
    }

    private void sendEquipment(Player viewer) throws Exception {
        int entityId = ((Number) invoke(handle, "getId")).intValue();
        Object inventory = getField(handle, "inventory");
        Object[] items = (Object[]) getField(inventory, "items");
        int selected = ((Number) getField(inventory, "itemInHandIndex")).intValue();
        Object[] armor = (Object[]) getField(inventory, "armor");
        // 1.8 packet slot order: hand, boots, leggings, chestplate, helmet.
        Object[] values = {items[selected], armor[0], armor[1], armor[2], armor[3]};
        Class<?> nmsItem = Class.forName(NMS + "ItemStack");
        for (int slot = 0; slot < values.length; slot++) {
            send(viewer, packet("PacketPlayOutEntityEquipment",
                    new Class<?>[]{int.class, int.class, nmsItem}, entityId, slot, values[slot]));
        }
    }

    public void remove() {
        if (removed) return;
        removed = true;
        nearbyViewers.clear();
        profileEntries.clear();
        profileTokens.clear();
        trackerRetryAfter.clear();
        outOfRangeViewers.clear();
        chunkWatchers.clear();
        try {
            // Explicitly untrack first so EntityTracker stops sending packets for a
            // removed NPC even if the server's WorldServer removal path is delayed.
            try {
                Object tracker = invoke(worldHandle, "getTracker");
                invoke(tracker, "untrackEntity", handle);
            } catch (Exception ignored) { }
            invoke(worldHandle, "removeEntity", handle);
        } catch (Exception ex) {
            try { invoke(handle, "die"); } catch (Exception ignored) { }
        }
        // Keep the null-channel sink attached until the server has fully removed the
        // dead entity; a final tracker tick must never dereference a null connection.
        clearDummyPackets();
    }

    private static void freeze(Object entity) {
        setFieldIfPresent(entity, "motX", 0.0D);
        setFieldIfPresent(entity, "motY", 0.0D);
        setFieldIfPresent(entity, "motZ", 0.0D);
        setFieldIfPresent(entity, "fallDistance", 0.0F);
        setFieldIfPresent(entity, "onGround", true);
        // Spigot 1.8 exposes this flag on EntityPlayer; prevent players/mobs from
        // physically pushing the stationary NPC away from its saved coordinates.
        setFieldIfPresent(entity, "collidesWithEntities", false);
    }

    private Object namedSpawnPacket() throws Exception {
        return packet("PacketPlayOutNamedEntitySpawn",
                new Class<?>[]{Class.forName(NMS + "EntityHuman")}, handle);
    }

    private Object headPacket() throws Exception {
        Class<?> entityClass = Class.forName(NMS + "Entity");
        Class<?> packetClass = Class.forName(NMS + "PacketPlayOutEntityHeadRotation");
        Constructor<?> constructor = packetClass.getConstructor(entityClass, byte.class);
        float yaw;
        try {
            yaw = ((Number) invoke(handle, "getRotationYawHead")).floatValue();
        } catch (Exception ignored) {
            try { yaw = ((Number) getField(handle, "aI")).floatValue(); }
            catch (Exception ignoredAgain) { yaw = ((Number) getField(handle, "yaw")).floatValue(); }
        }
        return constructor.newInstance(handle, (byte) (yaw * 256.0F / 360.0F));
    }

    /**
     * In 1.8 EntityLiving keeps body yaw and head yaw separately from Entity.yaw.
     * Setting only Entity.yaw makes a freshly-created player NPC render with its
     * head/body at the old default angle (often facing backwards).
     */
    private static void applyRotation(Object entity, float yaw, float pitch) {
        setFieldIfPresent(entity, "yaw", yaw);
        setFieldIfPresent(entity, "pitch", pitch);
        setFieldIfPresent(entity, "lastYaw", yaw);
        setFieldIfPresent(entity, "lastPitch", pitch);
        // v1_8_R3 EntityLiving: aK/aL = current/previous body yaw,
        // aI/aJ = current/previous head yaw.
        setFieldIfPresent(entity, "aK", yaw);
        setFieldIfPresent(entity, "aL", yaw);
        setFieldIfPresent(entity, "aI", yaw);
        setFieldIfPresent(entity, "aJ", yaw);
        // Keep the head and render/body yaw separate but aligned. In 1.8.8,
        // func_181013_g(float) writes EntityLivingBase.renderYawOffset; merely
        // setting Entity.yaw is not sufficient for the player model's torso.
        try { invoke(entity, "setRotationYawHead", yaw); } catch (Exception ignored) { }
        try { invoke(entity, "func_181013_g", yaw); } catch (Exception ignored) { }
    }

    /** Enables the cape, jacket, sleeves, pants overlays and hat (second skin layer). */
    private static void enableAllSkinLayers(Object entity) throws Exception {
        Object watcher = invoke(entity, "getDataWatcher");
        // DataWatcher index 10 is EntityHuman's skin-parts bit mask in 1.8.x.
        // Spigot's v1_8_R3 runtime may expose the obfuscated method name "b"
        // instead of the MCP name "watch", so resolve by signature and aliases.
        Byte flags = Byte.valueOf((byte) 0x7F);
        for (String methodName : new String[]{"watch", "b"}) {
            for (Method method : watcher.getClass().getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (!method.getName().equals(methodName) || types.length != 2
                        || types[0] != int.class
                        || !(types[1] == Object.class || types[1].isAssignableFrom(Byte.class))) continue;
                method.invoke(watcher, 10, flags);
                return;
            }
        }
        throw new NoSuchMethodException("DataWatcher.watch(int, Object) was not found in v1_8_R3");
    }

    private Object skinLayersPacket() throws Exception {
        enableAllSkinLayers(handle);
        Class<?> watcherClass = Class.forName(NMS + "DataWatcher");
        return packet("PacketPlayOutEntityMetadata",
                new Class<?>[]{int.class, watcherClass, boolean.class},
                ((Number) invoke(handle, "getId")).intValue(),
                invoke(handle, "getDataWatcher"), true);
    }

    /** Explicitly sends the skin-parts metadata after the entity has entered the tracker. */
    private void syncSkinLayers() {
        if (removed) return;
        try {
            Object metadata = skinLayersPacket();
            for (Player viewer : bukkitWorld.getPlayers()) {
                if (nearbyViewers.contains(viewer.getUniqueId())) send(viewer, metadata);
            }
        } catch (Exception ex) {
            Bukkit.getLogger().warning("[NPCPro] Could not synchronize skin layers for "
                    + profileName + ": " + ex.getMessage());
        }
    }

    private static Object playerInfoPacket(Object entity, String action) throws Exception {
        Class<?> packetClass = Class.forName(NMS + "PacketPlayOutPlayerInfo");
        Class<?> actionClass = Class.forName(NMS + "PacketPlayOutPlayerInfo$EnumPlayerInfoAction");
        Object actionValue = Enum.valueOf((Class<Enum>) actionClass, action);
        Object array = Array.newInstance(Class.forName(NMS + "EntityPlayer"), 1);
        Array.set(array, 0, entity);
        for (Constructor<?> constructor : packetClass.getConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 2 && types[0].equals(actionClass) && types[1].isArray()) {
                return constructor.newInstance(actionValue, array);
            }
        }
        throw new NoSuchMethodException("PacketPlayOutPlayerInfo constructor was not found");
    }

    private static Object toNms(ItemStack item) throws Exception {
        if (item == null || item.getType().name().equals("AIR")) return null;
        Class<?> craft = Class.forName("org.bukkit.craftbukkit.v1_8_R3.inventory.CraftItemStack");
        return craft.getMethod("asNMSCopy", ItemStack.class).invoke(null, item);
    }

    private static Object packet(String name, Class<?>[] types, Object... args) throws Exception {
        return Class.forName(NMS + name).getConstructor(types).newInstance(args);
    }

    private static void send(Player player, Object packet) throws Exception {
        Object entityPlayer = invoke(player, "getHandle");
        Object connection = getField(entityPlayer, "playerConnection");
        for (Method method : connection.getClass().getMethods()) {
            if (method.getName().equals("sendPacket") && method.getParameterTypes().length == 1) {
                method.invoke(connection, packet);
                return;
            }
        }
        throw new NoSuchMethodException("PlayerConnection.sendPacket(Packet)");
    }

    private void applyNameTeam(Player viewer) {
        try {
            Scoreboard scoreboard = viewer.getScoreboard();
            Team current = scoreboard.getEntryTeam(profileName);
            // Do not steal an entry owned by another plugin's scoreboard team.
            if (current != null && !current.getName().equals(teamName)) return;
            Team team = scoreboard.getTeam(teamName);
            if (team == null) team = scoreboard.registerNewTeam(teamName);
            // Bukkit broadcasts a team-info packet when the prefix is set. Avoid
            // sending it repeatedly when the value is already correct.
            if (!nameColor.equals(team.getPrefix())) team.setPrefix(nameColor);
            if (!team.getEntries().contains(profileName)) team.addEntry(profileName);
        } catch (Exception ignored) { }
    }

    private void removeNameTeam(Player viewer) {
        nameTeamViewers.remove(viewer.getUniqueId());
        try {
            Scoreboard scoreboard = viewer.getScoreboard();
            Team team = scoreboard.getTeam(teamName);
            if (team != null) {
                team.removeEntry(profileName);
                if (team.getEntries().isEmpty()) team.unregister();
            }
        } catch (Exception ignored) { }
    }

    private static String firstColor(String name) {
        if (name == null) return "";
        String colored = ChatColor.translateAlternateColorCodes('&', name);
        StringBuilder formatting = new StringBuilder();
        for (int i = 0; i + 1 < colored.length(); i++) {
            if (colored.charAt(i) != ChatColor.COLOR_CHAR) continue;
            char code = Character.toLowerCase(colored.charAt(i + 1));
            // Style codes such as bold/italic are formatting, not colors.
            if ("0123456789abcdef".indexOf(code) >= 0) {
                return new StringBuilder().append(ChatColor.COLOR_CHAR).append(code)
                        .append(formatting).toString();
            }
            if (code == 'r') {
                formatting.setLength(0);
            } else if ("klmno".indexOf(code) >= 0) {
                formatting.append(ChatColor.COLOR_CHAR).append(code);
            }
            i++;
        }
        return formatting.toString();
    }

    private static Object invoke(Object target, String name, Object... args) throws Exception {
        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterTypes().length != args.length) continue;
            try {
                return method.invoke(target, args);
            } catch (IllegalArgumentException ignored) { }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name);
    }

    private static Object getField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ex) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setFieldIfPresent(Object target, String name, Object value) {
        try {
            Class<?> type = target.getClass();
            while (type != null) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    field.set(target, value);
                    return;
                } catch (NoSuchFieldException ex) {
                    type = type.getSuperclass();
                }
            }
        } catch (Exception ignored) { }
    }
}