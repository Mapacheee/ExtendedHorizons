package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import io.netty.channel.Channel;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import me.mapacheee.extendedhorizons.api.ExtendedHorizonsApi.ViewDistance;
import me.mapacheee.extendedhorizons.config.Config;
import me.mapacheee.extendedhorizons.chunk.ChunkData;
import me.mapacheee.extendedhorizons.chunk.ChunkSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

public final class PlayerView {

  private final Plugin plugin;
  private final ChunkSource source;
  private final Config settings;
  private final Player player;
  private final Channel channel;
  private final ChunkStream stream;
  private final FarPlayerIndex farIndex;
  private final FarPlayerState farState;
  private final DistancePermissions permissions;
  private final IntSupplier distanceLimit;
  private final UndergroundTracker underground = new UndergroundTracker();
  private final AtomicBoolean permissionsDirty = new AtomicBoolean(true);
  private int permissionDistance = -1;
  private long nextPermissionCheck;
  private final AtomicReference<List<FarPlayerState.Snapshot>> farCandidates = new AtomicReference<>();
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile AtomicReference<ViewSnapshot> latest = new AtomicReference<>();
  private final Location location = new Location(null, 0, 0, 0);
  private volatile ScheduledTask task;
  private World lastWorld;
  private volatile ViewSnapshot lastPublished;
  private double lastX;
  private double lastZ;
  private int farTicks;
  private int undergroundTicks;
  private boolean undergroundThrottled;

  PlayerView(Plugin plugin, ChunkSource source, Config settings, Player player, ChunkStream stream, FarPlayerIndex farIndex,
    DistancePermissions permissions, IntSupplier distanceLimit) {
    this.plugin = plugin;
    this.source = source;
    this.settings = settings;
    this.player = player;
    this.farIndex = farIndex;
    this.permissions = permissions;
    this.distanceLimit = distanceLimit;
    this.farState = settings.farPlayers().enabled() ? new FarPlayerState(player, farIndex, settings.farPlayers()) : null;
    this.channel = ((CraftPlayer) player).getHandle().connection.connection.channel;
    this.stream = stream;
    if (this.farState != null) {
      this.farTicks = Math.floorMod(player.getUniqueId().hashCode(), settings.farPlayers().updateTicks());
    }
  }

  public void start() {
    this.channel.eventLoop().execute(() -> {
      if (!this.closed.get() && this.channel.isActive()) {
        this.channel.pipeline().addBefore("packet_handler", "extendedhorizons_view", this.stream);
      }
    });
    this.task = this.player.getScheduler().runAtFixedRate(this.plugin, tick -> this.tick(), this::close, 1L, 1L);
    if (this.task == null || this.closed.get()) {
      this.close();
    }
  }

  private void tick() {
    if (this.closed.get()) {
      return;
    }
    this.player.getLocation(this.location);
    World world = this.location.getWorld();
    if (world != this.lastWorld) {
      this.underground.reset();
      this.undergroundThrottled = false;
      this.undergroundTicks = 0;
    }
    if (this.permissions.enabled()) {
      boolean dirty = this.permissionsDirty.getAndSet(false);
      long now = this.permissions.eventDriven() ? 0 : System.nanoTime();
      if (dirty || world != this.lastWorld || (!this.permissions.eventDriven() && now >= this.nextPermissionCheck)) {
        boolean first = this.permissionDistance < 0;
        this.permissionDistance = this.permissions.resolve(this.player);
        long interval = this.settings.distancePermissions().refreshSeconds() * 1_000_000_000L;
        this.nextPermissionCheck = now + (first ? 1 + Math.floorMod(this.player.getUniqueId().getLeastSignificantBits(), interval) : interval);
      }
    }
    double x = this.location.getX();
    double z = this.location.getZ();
    int direction = world == this.lastWorld ? ChunkOrder.direction(x - this.lastX, z - this.lastZ) : 0;
    this.lastX = x;
    this.lastZ = z;
    this.lastWorld = world;
    int nativeDistance = this.player.getSendViewDistance();
    if (nativeDistance < 2) {
      nativeDistance = world.getViewDistance();
    }
    int client = Math.max(2, this.player.getClientViewDistance());
    nativeDistance = Math.min(nativeDistance, client);
    int distance = Math.min(this.permissions.enabled() ? this.permissionDistance : this.settings.distance(), client);
    distance = Math.min(distance, this.distanceLimit.getAsInt());
    if (this.settings.culling().undergroundThrottle().enabled()) {
      if (this.undergroundTicks == 0) {
        boolean enclosed = this.isEnclosedUnderground(world);
        this.undergroundThrottled = this.underground.update(enclosed, System.nanoTime(),
          this.settings.culling().undergroundThrottle().delayNanos());
      }
      this.undergroundTicks = (this.undergroundTicks + 1) & 3;
      if (this.undergroundThrottled) {
        distance = Math.min(distance, nativeDistance);
      }
    }
    boolean worldEnabled = (this.farState != null || distance > nativeDistance)
      && !this.settings.disabledWorlds().contains(world.getName());
    boolean enabled = distance > nativeDistance && worldEnabled;
    int quantizedY = this.location.getBlockY() & ~7;
    boolean spectator = this.player.getGameMode() == GameMode.SPECTATOR;
    ViewSnapshot next = new ViewSnapshot(world, this.location.getBlockX() >> 4, this.location.getBlockZ() >> 4,
      nativeDistance, distance, direction, enabled, quantizedY, spectator);
    boolean sampleFar = this.farState != null && ++this.farTicks >= this.settings.farPlayers().updateTicks();
    boolean nativeRemoved = this.farState != null && this.stream.consumeNativePlayerRemoval();
    if (sampleFar) {
      this.farTicks = 0;
      this.farState.capture(this.location, worldEnabled);
    }
    if (sampleFar || nativeRemoved) {
      this.farCandidates.set(this.farIndex.candidates(this.player, next, this.stream, this.settings.farPlayers().maxPerViewer() * 3));
    } else if (next.equals(this.lastPublished) && this.stream.sleeping()) {
      return;
    }
    this.lastPublished = next;
    var latestForArea = this.latest;
    if (latestForArea.getAndSet(next) == null) {
      this.channel.eventLoop().execute(() -> {
        ViewSnapshot snapshot = latestForArea.getAndSet(null);
        if (latestForArea == this.latest && snapshot != null && !this.closed.get()) {
          this.stream.tick(snapshot, this.farCandidates.getAndSet(null));
        }
      });
    }
  }

  private boolean isEnclosedUnderground(World world) {
    if (((CraftWorld) world).getHandle().dimensionType().hasCeiling()) {
      return false;
    }
    int bx = this.location.getBlockX();
    int by = this.location.getBlockY();
    int bz = this.location.getBlockZ();
    int maxY = world.getMaxHeight() - 1;
    int minY = world.getMinHeight();
    int feetY = Math.clamp(by, minY, maxY);
    int eyeY = Math.clamp(by + 1, minY, maxY);
    if (world.getBlockAt(bx, feetY, bz).getLightFromSky() > 0
      || world.getBlockAt(bx, eyeY, bz).getLightFromSky() > 0) {
      return false;
    }
    if (hasSkyLightAt(world, bx + 2, eyeY, bz) || hasSkyLightAt(world, bx - 2, eyeY, bz)
      || hasSkyLightAt(world, bx, eyeY, bz + 2) || hasSkyLightAt(world, bx, eyeY, bz - 2)) {
      return false;
    }
    return by < world.getHighestBlockYAt(bx, bz) - 4;
  }

  private static boolean hasSkyLightAt(World world, int x, int y, int z) {
    int cx = x >> 4;
    int cz = z >> 4;
    return Bukkit.isOwnedByCurrentRegion(world, cx, cz) && world.isChunkLoaded(cx, cz)
      && world.getBlockAt(x, y, z).getLightFromSky() > 0;
  }

  ViewDistance viewDistance() {
    ViewSnapshot snapshot = this.lastPublished;
    return snapshot == null || this.closed.get() ? null : new ViewDistance(snapshot.nativeDistance(),
      snapshot.enabled() ? snapshot.distance() : snapshot.nativeDistance());
  }

  public void teleport(World world, int x, int z) {
    this.permissionsChanged();
    this.underground.reset();
    this.undergroundThrottled = false;
    this.undergroundTicks = 0;
    if (this.farState != null) {
      this.farState.reset();
      this.farCandidates.set(null);
    }
    this.channel.eventLoop().execute(() -> this.stream.teleport(world, x, z));
    // A tick queued before the teleport must never consume the destination's first snapshot.
    this.latest = new AtomicReference<>();
  }

  void permissionsChanged() {
    this.permissionsDirty.set(true);
  }

  void updateChunk(World world, int x, int z, ChunkData data) {
    ViewSnapshot snapshot = this.lastPublished;
    if (!this.closed.get() && snapshot != null && snapshot.world() == world && ChunkStream.retained(snapshot, x, z)) {
      this.channel.eventLoop().execute(() -> this.stream.updateChunk(world, PacketAccess.chunkKey(x, z), data));
    }
  }

  void checkEdits(List<BulkChunkUpdates.Edit> edits) {
    ViewSnapshot snapshot = this.lastPublished;
    if (this.closed.get() || snapshot == null || !snapshot.enabled()) {
      return;
    }
    for (var edit : edits) {
      if (snapshot.world() == edit.world() && ChunkStream.retained(snapshot, ChunkPos.getX(edit.key()), ChunkPos.getZ(edit.key()))) {
        this.channel.eventLoop().execute(() -> {
          if (!this.closed.get()) {
            for (var candidate : edits) {
              if (this.stream.watchesUpdate(candidate.world(), candidate.key())) {
                candidate.request();
              }
            }
          }
        });
        return;
      }
    }
  }

  void swing(InteractionHand hand) {
    if (this.farState != null) {
      this.farState.swing(hand);
    }
  }

  void hide(UUID target, boolean hidden) {
    if (this.farState != null) {
      this.channel.eventLoop().execute(() -> this.stream.hideFar(target, hidden));
    }
  }

  void inspectFarPlayer(PlayerView target) {
    this.player.getScheduler().run(this.plugin, task -> {
      if (this.farState == null || target.farState == null) {
        this.player.sendMessage("Far players: disabled for this session.");
        return;
      }
      var snapshot = target.farState.snapshot();
      if (snapshot == null) {
        this.player.sendMessage("Far players: target has no eligible snapshot. Check the target's world, invisibility and game mode.");
        return;
      }
      boolean visible = this.player.canSee(target.player);
      boolean vanillaSent = this.player.getWorld() == snapshot.world() && this.player.isChunkSent(snapshot.chunk());
      this.channel.eventLoop().execute(() -> {
        var details = this.stream.farPlayerDetails(snapshot);
        this.player.getScheduler().run(this.plugin, result -> {
          this.player.sendMessage("Far players: target=" + snapshot.uuid() + ", can-see=" + visible + ", vanilla-sent=" + vanillaSent);
          this.player.sendMessage("Far players: " + details);
        }, null);
      });
    }, null);
  }

  public void close() {
    ScheduledTask scheduled = this.task;
    if (scheduled != null) {
      scheduled.cancel();
    }
    if (this.closed.compareAndSet(false, true)) {
      if (this.farState != null) {
        this.farState.close();
        this.farCandidates.set(null);
      }
      this.latest.set(null);
      this.channel.eventLoop().execute(() -> {
        if (this.channel.pipeline().context(this.stream) != null) {
          this.stream.restore();
          this.channel.pipeline().remove(this.stream);
        }
      });
    }
  }
}
