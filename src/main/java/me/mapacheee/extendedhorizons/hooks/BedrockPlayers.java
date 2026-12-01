package me.mapacheee.extendedhorizons.hooks;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;

public final class BedrockPlayers {

  private BedrockPlayers() {}

  public static boolean contains(Player player) {
    var plugins = player.getServer().getPluginManager();
    UUID id = player.getUniqueId();
    return contains(plugins.getPlugin("floodgate"), "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer", id)
      || contains(plugins.getPlugin("Geyser-Spigot"), "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer", id);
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
    try {
      ClassLoader loader = geyser.getClass().getClassLoader();
      Class<?> geyserImplCls = Class.forName("org.geysermc.geyser.GeyserImpl", true, loader);
      Object geyserImpl = geyserImplCls.getMethod("getInstance").invoke(null);
      if (geyserImpl == null) {
        return;
      }
      Object session = geyserImplCls.getMethod("connectionByUuid", UUID.class).invoke(geyserImpl, player.getUniqueId());
      if (session == null) {
        return;
      }
      int clamped = Math.min(96, Math.max(2, distance));
      Class<?> sessionCls = session.getClass();
      sessionCls.getMethod("setServerRenderDistance", int.class).invoke(session, clamped);

      Class<?> chunkUtilsCls = Class.forName("org.geysermc.geyser.util.ChunkUtils", true, loader);
      int bedrockRadius = (Integer) chunkUtilsCls.getMethod("squareToCircle", int.class).invoke(null, clamped);
      Class<?> vec3iCls = Class.forName("org.cloudburstmc.math.vector.Vector3i", true, loader);
      Location loc = player.getLocation();
      Object pos = vec3iCls.getMethod("from", int.class, int.class, int.class)
        .invoke(null, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());

      Class<?> pubPktCls = Class.forName("org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket", true, loader);
      Object pubPkt = pubPktCls.getDeclaredConstructor().newInstance();
      pubPktCls.getMethod("setPosition", vec3iCls).invoke(pubPkt, pos);
      pubPktCls.getMethod("setRadius", int.class).invoke(pubPkt, bedrockRadius << 4);

      Class<?> bedrockPktCls = Class.forName("org.cloudburstmc.protocol.bedrock.packet.BedrockPacket", true, loader);
      Method sendUpstream = sessionCls.getMethod("sendUpstreamPacket", bedrockPktCls);
      sendUpstream.invoke(session, pubPkt);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      // Cross-process Geyser (Velocity/Standalone) or incompatible Geyser internals: degrade silently.
    }
  }

  private static boolean contains(Plugin plugin, String className, String instance, String lookup, UUID id) {
    if (plugin == null || !plugin.isEnabled()) {
      return false;
    }
    try {
      Class<?> api = Class.forName(className, true, plugin.getClass().getClassLoader());
      return Boolean.TRUE.equals(api.getMethod(lookup, UUID.class).invoke(api.getMethod(instance).invoke(null), id));
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      return false;
    }
  }
}
