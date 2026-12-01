package net.npcpro.npc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;

/** Asynchronous Mojang profile/texture lookup with request coalescing and bounded workers. */
public final class SkinService {
    public static final class Skin {
        public final String value;
        public final String signature;
        Skin(String value, String signature) {
            this.value = value;
            this.signature = signature;
        }
    }

    private final JavaPlugin plugin;
    private final ExecutorService workers;
    private final Map<String, Skin> cache = new HashMap<String, Skin>();
    private final Map<String, Long> failedUntil = new HashMap<String, Long>();
    private final Map<String, List<Consumer<Skin>>> pending = new HashMap<String, List<Consumer<Skin>>>();
    private volatile boolean closed;

    public SkinService(JavaPlugin plugin) {
        this.plugin = plugin;
        this.workers = Executors.newFixedThreadPool(2, new ThreadFactory() {
            private int number;
            @Override public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "NPCPro-SkinLookup-" + (++number));
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    public void request(final String username, final Consumer<Skin> callback) {
        if (callback == null) return;
        if (closed || username == null || !username.matches("[A-Za-z0-9_]{1,16}")) {
            dispatch(callback, null);
            return;
        }

        final String key = username.toLowerCase(Locale.ROOT);
        synchronized (this) {
            if (closed) {
                dispatch(callback, null);
                return;
            }
            Skin cached = cache.get(key);
            if (cached != null) {
                dispatch(callback, cached);
                return;
            }
            Long until = failedUntil.get(key);
            if (until != null && System.currentTimeMillis() < until.longValue()) {
                dispatch(callback, null);
                return;
            }
            List<Consumer<Skin>> waiting = pending.get(key);
            if (waiting != null) {
                waiting.add(callback);
                return;
            }
            waiting = new ArrayList<Consumer<Skin>>();
            waiting.add(callback);
            pending.put(key, waiting);
        }

        try {
            workers.execute(new Runnable() {
                @Override public void run() { lookup(key, username); }
            });
        } catch (RuntimeException rejected) {
            List<Consumer<Skin>> callbacks;
            synchronized (SkinService.this) { callbacks = pending.remove(key); }
            dispatchAll(callbacks, null);
        }
    }


    /** Uploads a local PNG to MineSkin and obtains its signed texture property. */
    public void requestFile(final File file, final Consumer<Skin> callback) {
        if (callback == null) return;
        if (closed || file == null) { dispatch(callback, null); return; }
        try {
            workers.execute(new Runnable() {
                @Override public void run() {
                    Skin result = null;
                    try {
                        result = uploadPngWithRetry(file);
                    } catch (Exception ex) {
                        if (!closed) plugin.getLogger().warning("PNG skin upload failed: " + ex.getMessage());
                    }
                    dispatch(callback, result);
                }
            });
        } catch (RuntimeException rejected) {
            dispatch(callback, null);
        }
    }

    /** Retries only temporary MineSkin/network failures; permanent 4xx errors stop immediately. */
    private Skin uploadPngWithRetry(File file) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return uploadPng(file);
            } catch (Exception ex) {
                last = ex;
                String message = ex.getMessage() == null ? "" : ex.getMessage();
                boolean transientHttp = message.contains("MineSkin HTTP 408")
                        || message.contains("MineSkin HTTP 425")
                        || message.contains("MineSkin HTTP 429")
                        || message.contains("MineSkin HTTP 500")
                        || message.contains("MineSkin HTTP 502")
                        || message.contains("MineSkin HTTP 503")
                        || message.contains("MineSkin HTTP 504")
                        || message.contains("MineSkin HTTP 520")
                        || message.contains("MineSkin HTTP 521")
                        || message.contains("MineSkin HTTP 522")
                        || message.contains("MineSkin HTTP 523")
                        || message.contains("MineSkin HTTP 524");
                boolean transientNetwork = ex instanceof java.io.IOException;
                if ((!transientHttp && !transientNetwork) || attempt == 2) throw ex;
                try {
                    Thread.sleep(attempt == 0 ? 750L : 2000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
        }
        throw last == null ? new IllegalStateException("PNG skin upload failed") : last;
    }

    private Skin uploadPng(File file) throws Exception {
        if (!file.isFile() || !file.getName().toLowerCase(Locale.ROOT).endsWith(".png"))
            throw new IllegalArgumentException("Skin file must be a PNG in plugins/NPCPro/skins");
        if (file.length() <= 0L || file.length() > 1024L * 1024L)
            throw new IllegalArgumentException("PNG must be between 1 byte and 1 MB");
        BufferedImage image = ImageIO.read(file);
        if (image == null || !((image.getWidth() == 64 && image.getHeight() == 64)
                || (image.getWidth() == 64 && image.getHeight() == 32)))
            throw new IllegalArgumentException("Skin image must be a 64x64 or 64x32 PNG");
        image.flush();

        final String boundary = "----NPCPro" + Long.toHexString(System.nanoTime());
        HttpURLConnection connection = (HttpURLConnection) new URL("https://api.mineskin.org/v2/generate").openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        connection.setDoOutput(true);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "NPCPro/1.1 (Spigot 1.8.8)");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        String apiKey = plugin.getConfig().getString("mineskin.api-key", "").trim();
        if (apiKey.isEmpty()) {
            connection.disconnect();
            throw new IllegalStateException("Set mineskin.api-key in plugins/NPCPro/config.yml before uploading PNG skins");
        }
        connection.setRequestProperty("Authorization", "Bearer " + apiKey);

        try {
            OutputStream out = connection.getOutputStream();
            try {
                writePart(out, boundary, "variant", "unknown");
                writePart(out, boundary, "visibility", "public");
                String header = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\n"
                        + "Content-Type: image/png\r\n\r\n";
                out.write(header.getBytes("UTF-8"));
                FileInputStream input = new FileInputStream(file);
                try {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) out.write(buffer, 0, read);
                } finally { input.close(); }
                out.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
                out.flush();
            } finally { out.close(); }

            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            if (stream == null) throw new IllegalStateException("MineSkin returned HTTP " + status);
            String body;
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
            try {
                StringBuilder json = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) json.append(line);
                body = json.toString();
            } finally { reader.close(); }
            if (status < 200 || status >= 300)
                throw new IllegalStateException("MineSkin HTTP " + status + ": " + body);
            JsonObject root = parseObject(body);
            JsonObject skinData = child(child(child(root, "skin"), "texture"), "data");
            if (skinData == null || !skinData.has("value"))
                throw new IllegalStateException("MineSkin response did not contain a signed skin");
            String value = skinData.get("value").getAsString();
            String signature = skinData.has("signature") && !skinData.get("signature").isJsonNull()
                    ? skinData.get("signature").getAsString() : null;
            if (value.isEmpty() || signature == null || signature.isEmpty())
                throw new IllegalStateException("MineSkin response did not contain a signed texture");
            return new Skin(value, signature);
        } finally {
            connection.disconnect();
        }
    }

    private void writePart(OutputStream out, String boundary, String name, String value) throws Exception {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        out.write(part.getBytes("UTF-8"));
    }

    private JsonObject child(JsonObject object, String key) {
        if (object == null || !object.has(key) || !object.get(key).isJsonObject()) return null;
        return object.getAsJsonObject(key);
    }

    private void lookup(String key, String username) {
        Skin result = null;
        try {
            JsonObject user = parseObject(getWithRetry("https://api.mojang.com/users/profiles/minecraft/" + username));
            if (user == null || !user.has("id")) throw new IllegalStateException("Mojang returned no profile UUID");
            String uuid = user.get("id").getAsString();
            if (!uuid.matches("[0-9a-fA-F]{32}")) throw new IllegalStateException("Mojang returned an invalid UUID");

            JsonObject profile = parseObject(getWithRetry("https://sessionserver.mojang.com/session/minecraft/profile/" + uuid + "?unsigned=false"));
            if (profile == null) throw new IllegalStateException("Session server returned an empty profile");
            JsonArray properties = profile.getAsJsonArray("properties");
            if (properties != null) {
                for (JsonElement element : properties) {
                    if (element == null || !element.isJsonObject()) continue;
                    JsonObject property = element.getAsJsonObject();
                    if (!property.has("name") || !"textures".equals(property.get("name").getAsString())) continue;
                    if (!property.has("value")) continue;
                    String value = property.get("value").getAsString();
                    String signature = property.has("signature") && !property.get("signature").isJsonNull()
                            ? property.get("signature").getAsString() : null;
                    if (!value.isEmpty()) result = new Skin(value, signature);
                    break;
                }
            }
            if (result == null) throw new IllegalStateException("Mojang profile has no textures property");
        } catch (Exception ex) {
            if (!closed) plugin.getLogger().warning("Skin lookup failed for '" + username + "': " + ex.getMessage());
        }

        List<Consumer<Skin>> callbacks;
        synchronized (this) {
            callbacks = pending.remove(key);
            if (result != null) {
                cache.put(key, result);
                failedUntil.remove(key);
            } else {
                failedUntil.put(key, System.currentTimeMillis() + 30000L);
            }
        }
        dispatchAll(callbacks, result);
    }

    private JsonObject parseObject(String json) {
        JsonElement element = new JsonParser().parse(json);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    /**
     * Retries transient Mojang/network failures on the worker thread. Rate limits
     * and server-side errors are temporary; invalid usernames and other 4xx
     * responses are not retried.
     */
    private String getWithRetry(String address) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return get(address);
            } catch (Exception ex) {
                last = ex;
                String message = ex.getMessage() == null ? "" : ex.getMessage();
                boolean transientHttp = message.contains("HTTP 408")
                        || message.contains("HTTP 425") || message.contains("HTTP 429")
                        || message.contains("HTTP 500") || message.contains("HTTP 502")
                        || message.contains("HTTP 503") || message.contains("HTTP 504")
                        || message.contains("HTTP 520") || message.contains("HTTP 521")
                        || message.contains("HTTP 522") || message.contains("HTTP 523")
                        || message.contains("HTTP 524");
                boolean transientNetwork = ex instanceof java.io.IOException;
                if ((!transientHttp && !transientNetwork) || attempt == 2) throw ex;
                try {
                    Thread.sleep(attempt == 0 ? 500L : 1500L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
        }
        throw last == null ? new IllegalStateException("Skin lookup failed") : last;
    }

    private String get(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(7000);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "NPCPro/1.0 (Spigot 1.8.8)");
        connection.setRequestProperty("Accept", "application/json");
        try {
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            if (stream == null) throw new IllegalStateException("HTTP " + status + " from Mojang");
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
            try {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("HTTP " + status + " from Mojang: " + body);
                }
                return body.toString();
            } finally {
                reader.close();
            }
        } finally {
            connection.disconnect();
        }
    }

    private void dispatch(final Consumer<Skin> callback, final Skin skin) {
        if (closed || !plugin.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(plugin, new Runnable() {
                @Override public void run() {
                    if (!closed && plugin.isEnabled()) callback.accept(skin);
                }
            });
        } catch (IllegalStateException ignored) {
            // Server scheduler is shutting down.
        } catch (RuntimeException ignored) {
            // Plugin was disabled between the enabled check and scheduling.
        }
    }

    private void dispatchAll(List<Consumer<Skin>> callbacks, Skin skin) {
        if (callbacks == null || callbacks.isEmpty()) return;
        for (final Consumer<Skin> callback : callbacks) dispatch(callback, skin);
    }

    public synchronized void shutdown() {
        closed = true;
        pending.clear();
        workers.shutdownNow();
    }
}