package me.mapacheee.extendedhorizons.hooks;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.UUID;

public final class BedrockPlayers {

  private static final long RETRY_BACKOFF_NANOS = 5_000_000_000L;

  private static volatile LookupBridge floodgateBridge;
  private static volatile LookupBridge geyserApiBridge;
  private static volatile GeyserSyncBridge geyserSyncBridge;

  private BedrockPlayers() {}

  public static boolean contains(Player player) {
    var plugins = player.getServer().getPluginManager();
    UUID id = player.getUniqueId();
    Plugin floodgate = plugins.getPlugin("floodgate");
    if (floodgate != null && floodgate.isEnabled() && lookupFloodgate(floodgate, id)) {
      return true;
    }
    Plugin geyser = plugins.getPlugin("Geyser-Spigot");
    return geyser != null && geyser.isEnabled() && lookupGeyser(geyser, id);
  }

  /**
   * Synchronizes Bedrock's NetworkChunkPublisherUpdatePacket radius on same-JVM Geyser-Spigot
   * installations when the extended view distance changes dynamically after login.
   */
  public static void syncRenderDistance(Player player, int distance) {
    Plugin geyser = player.getServer().getPluginManager().getPlugin("Geyser-Spigot");
    if (geyser == null || !geyser.isEnabled()) {
      return;
    }
    GeyserSyncBridge bridge = geyserSyncBridge;
    if (bridge == null || bridge.plugin != geyser || bridge.shouldRetry()) {
      bridge = GeyserSyncBridge.resolve(geyser);
      geyserSyncBridge = bridge;
    }
    if (!bridge.available) {
      return;
    }
    try {
      Object geyserImpl = bridge.getInstance.invoke();
      if (geyserImpl == null) {
        return;
      }
      Object session = bridge.connectionByUuid.invoke(geyserImpl, player.getUniqueId());
      if (session == null) {
        return;
      }
      SessionHandles sessionHandles = bridge.resolveSession(session.getClass());
      if (sessionHandles == null) {
        return;
      }
      int clamped = Math.min(96, Math.max(2, distance));
      sessionHandles.setServerRenderDistance.invoke(session, clamped);
      int bedrockRadius = (int) bridge.squareToCircle.invoke(clamped);
      Location loc = player.getLocation();
      Object pos = bridge.vec3iFrom.invoke(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
      Object pubPkt = bridge.newPublisherPacket.invoke();
      bridge.setPosition.invoke(pubPkt, pos);
      bridge.setRadius.invoke(pubPkt, bedrockRadius << 4);
      sessionHandles.sendUpstreamPacket.invoke(session, pubPkt);
    } catch (Throwable ignored) {
      // Cross-process Geyser (Velocity/Standalone) or incompatible Geyser internals: degrade silently.
    }
  }

  private static boolean lookupFloodgate(Plugin plugin, UUID id) {
    LookupBridge bridge = floodgateBridge;
    if (bridge == null || bridge.plugin != plugin || bridge.shouldRetry()) {
      bridge = LookupBridge.resolve(plugin, "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer");
      floodgateBridge = bridge;
    }
    return bridge.contains(id);
  }

  private static boolean lookupGeyser(Plugin plugin, UUID id) {
    LookupBridge bridge = geyserApiBridge;
    if (bridge == null || bridge.plugin != plugin || bridge.shouldRetry()) {
      bridge = LookupBridge.resolve(plugin, "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer");
      geyserApiBridge = bridge;
    }
    return bridge.contains(id);
  }

  private static final class LookupBridge {
    private final Plugin plugin;
    private final MethodHandle getInstance;
    private final MethodHandle isBedrock;
    private final long retryAfterNanos;

    private LookupBridge(Plugin plugin, MethodHandle getInstance, MethodHandle isBedrock, long retryAfterNanos) {
      this.plugin = plugin;
      this.getInstance = getInstance;
      this.isBedrock = isBedrock;
      this.retryAfterNanos = retryAfterNanos;
    }

    boolean shouldRetry() {
      return this.retryAfterNanos != 0L && System.nanoTime() >= this.retryAfterNanos;
    }

    static LookupBridge resolve(Plugin plugin, String className, String instanceMethod, String lookupMethod) {
      try {
        Class<?> api = Class.forName(className, true, plugin.getClass().getClassLoader());
        var lookup = MethodHandles.publicLookup();
        Method instanceRef = api.getMethod(instanceMethod);
        Method checkRef = api.getMethod(lookupMethod, UUID.class);
        return new LookupBridge(plugin, lookup.unreflect(instanceRef), lookup.unreflect(checkRef), 0L);
      } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        return new LookupBridge(plugin, null, null, System.nanoTime() + RETRY_BACKOFF_NANOS);
      }
    }

    boolean contains(UUID id) {
      if (this.getInstance == null || this.isBedrock == null) {
        return false;
      }
      try {
        Object api = this.getInstance.invoke();
        return api != null && (boolean) this.isBedrock.invoke(api, id);
      } catch (Throwable ignored) {
        return false;
      }
    }
  }

  private static final class SessionHandles {
    private final Class<?> sessionClass;
    private final MethodHandle setServerRenderDistance;
    private final MethodHandle sendUpstreamPacket;

    private SessionHandles(Class<?> sessionClass, MethodHandle setServerRenderDistance, MethodHandle sendUpstreamPacket) {
      this.sessionClass = sessionClass;
      this.setServerRenderDistance = setServerRenderDistance;
      this.sendUpstreamPacket = sendUpstreamPacket;
    }

    static SessionHandles tryResolve(Class<?> sessionCls, Class<?> bedrockPktCls) {
      try {
        var lookup = MethodHandles.publicLookup();
        return new SessionHandles(
          sessionCls,
          lookup.unreflect(sessionCls.getMethod("setServerRenderDistance", int.class)),
          lookup.unreflect(sessionCls.getMethod("sendUpstreamPacket", bedrockPktCls))
        );
      } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        return null;
      }
    }
  }

  private static final class GeyserSyncBridge {
    private final Plugin plugin;
    private final boolean available;
    private final long retryAfterNanos;
    private Class<?> bedrockPktCls;
    private MethodHandle getInstance;
    private MethodHandle connectionByUuid;
    private MethodHandle squareToCircle;
    private MethodHandle vec3iFrom;
    private MethodHandle newPublisherPacket;
    private MethodHandle setPosition;
    private MethodHandle setRadius;
    private volatile SessionHandles sessionHandles;

    private GeyserSyncBridge(Plugin plugin, boolean available, long retryAfterNanos) {
      this.plugin = plugin;
      this.available = available;
      this.retryAfterNanos = retryAfterNanos;
    }

    boolean shouldRetry() {
      return !this.available && System.nanoTime() >= this.retryAfterNanos;
    }

    SessionHandles resolveSession(Class<?> runtimeSessionCls) {
      SessionHandles cached = this.sessionHandles;
      if (cached != null && cached.sessionClass.isAssignableFrom(runtimeSessionCls)) {
        return cached;
      }
      SessionHandles resolved = SessionHandles.tryResolve(runtimeSessionCls, this.bedrockPktCls);
      if (resolved != null) {
        this.sessionHandles = resolved;
      }
      return resolved;
    }

    static GeyserSyncBridge resolve(Plugin plugin) {
      try {
        ClassLoader loader = plugin.getClass().getClassLoader();
        var lookup = MethodHandles.publicLookup();
        Class<?> geyserImplCls = Class.forName("org.geysermc.geyser.GeyserImpl", true, loader);
        Method getInstanceMethod = geyserImplCls.getMethod("getInstance");
        Method connectionMethod = geyserImplCls.getMethod("connectionByUuid", UUID.class);
        Class<?> chunkUtilsCls = Class.forName("org.geysermc.geyser.util.ChunkUtils", true, loader);
        Class<?> vec3iCls = Class.forName("org.cloudburstmc.math.vector.Vector3i", true, loader);
        Class<?> pubPktCls = Class.forName("org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket", true, loader);
        Class<?> bedrockPktCls = Class.forName("org.cloudburstmc.protocol.bedrock.packet.BedrockPacket", true, loader);

        GeyserSyncBridge bridge = new GeyserSyncBridge(plugin, true, 0L);
        bridge.bedrockPktCls = bedrockPktCls;
        bridge.getInstance = lookup.unreflect(getInstanceMethod);
        bridge.connectionByUuid = lookup.unreflect(connectionMethod);
        bridge.squareToCircle = lookup.unreflect(chunkUtilsCls.getMethod("squareToCircle", int.class));
        bridge.vec3iFrom = lookup.unreflect(vec3iCls.getMethod("from", int.class, int.class, int.class));
        bridge.newPublisherPacket = lookup.findConstructor(pubPktCls, MethodType.methodType(void.class));
        bridge.setPosition = lookup.unreflect(pubPktCls.getMethod("setPosition", vec3iCls));
        bridge.setRadius = lookup.unreflect(pubPktCls.getMethod("setRadius", int.class));
        // Eagerly resolve against declared return type if available; falls back to runtime session.getClass() on demand.
        bridge.sessionHandles = SessionHandles.tryResolve(connectionMethod.getReturnType(), bedrockPktCls);
        return bridge;
      } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        return new GeyserSyncBridge(plugin, false, System.nanoTime() + RETRY_BACKOFF_NANOS);
      }
    }
  }
}
