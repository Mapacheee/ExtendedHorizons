package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class FarPlayerIndex {

  private static final int CELL_SHIFT = 3;
  private static final Comparator<Candidate> NEAREST = Comparator.comparingLong(Candidate::distance)
    .thenComparingInt(candidate -> candidate.snapshot().id());
  private static final Comparator<Candidate> FURTHEST = NEAREST.reversed();

  private final ConcurrentHashMap<World, WorldBucket> worlds = new ConcurrentHashMap<>();

  Cell cell(World world, int x, int z) {
    return new Cell(world, x >> CELL_SHIFT, z >> CELL_SHIFT);
  }

  void move(FarPlayerState player, Cell previous, Cell next) {
    if (previous != null) {
      long prevKey = PacketAccess.chunkKey(previous.x(), previous.z());
      this.worlds.computeIfPresent(previous.world(), (world, bucket) -> {
        bucket.cells.computeIfPresent(prevKey, (k, players) -> {
          players.remove(player);
          return players.isEmpty() ? null : players;
        });
        if (next == null || next.world() != previous.world()) {
          bucket.all.remove(player);
        }
        return bucket.all.isEmpty() && bucket.cells.isEmpty() ? null : bucket;
      });
    }
    if (next != null) {
      long nextKey = PacketAccess.chunkKey(next.x(), next.z());
      this.worlds.compute(next.world(), (world, bucket) -> {
        if (bucket == null) {
          bucket = new WorldBucket();
        }
        bucket.all.add(player);
        bucket.cells.compute(nextKey, (k, players) -> {
          if (players == null) {
            players = ConcurrentHashMap.newKeySet();
          }
          players.add(player);
          return players;
        });
        return bucket;
      });
    }
  }

  List<FarPlayerState.Snapshot> candidates(Player viewer, ViewSnapshot view, ChunkStream stream, int limit) {
    if (!view.enabled()) {
      return List.of();
    }
    WorldBucket bucket = this.worlds.get(view.world());
    if (bucket == null || bucket.all.isEmpty()) {
      return List.of();
    }
    int radius = view.distance();
    int minX = (view.x() - radius) >> CELL_SHIFT;
    int maxX = (view.x() + radius) >> CELL_SHIFT;
    int minZ = (view.z() - radius) >> CELL_SHIFT;
    int maxZ = (view.z() + radius) >> CELL_SHIFT;
    int cellCount = (maxX - minX + 1) * (maxZ - minZ + 1);
    PriorityQueue<Candidate> nearest = null;

    if (bucket.all.size() <= cellCount) {
      // Zero-allocation direct scan when player count is smaller than grid cell count.
      for (FarPlayerState state : bucket.all) {
        nearest = consider(viewer, view, stream, radius, limit, state, nearest);
      }
    } else {
      for (int x = minX; x <= maxX; x++) {
        for (int z = minZ; z <= maxZ; z++) {
          var players = bucket.cells.get(PacketAccess.chunkKey(x, z));
          if (players == null) {
            continue;
          }
          for (FarPlayerState state : players) {
            var target = state.snapshot();
            if (target == null || (ChunkPos.getX(target.chunk()) >> CELL_SHIFT) != x
              || (ChunkPos.getZ(target.chunk()) >> CELL_SHIFT) != z) {
              continue;
            }
            nearest = consider(viewer, view, stream, radius, limit, state, nearest);
          }
        }
      }
    }
    if (nearest == null || nearest.isEmpty()) {
      return List.of();
    }
    var sorted = new ArrayList<>(nearest);
    sorted.sort(NEAREST);
    var result = new ArrayList<FarPlayerState.Snapshot>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      result.add(sorted.get(i).snapshot());
    }
    return result;
  }

  private static PriorityQueue<Candidate> consider(Player viewer, ViewSnapshot view, ChunkStream stream,
    int radius, int limit, FarPlayerState state, PriorityQueue<Candidate> nearest) {
    var target = state.snapshot();
    if (target == null || target.world() != view.world() || state.player() == viewer) {
      return nearest;
    }
    int targetX = ChunkPos.getX(target.chunk());
    int targetZ = ChunkPos.getZ(target.chunk());
    if (!ChunkTrackingView.isWithinDistance(view.x(), view.z(), radius, targetX, targetZ, false)
      || stream.tracksNativePlayer(target.nativeId()) || !viewer.canSee(state.player())) {
      return nearest;
    }
    long dx = targetX - (long) view.x();
    long dz = targetZ - (long) view.z();
    Candidate candidate = new Candidate(target, dx * dx + dz * dz);
    if (nearest == null) {
      nearest = new PriorityQueue<>(limit, FURTHEST);
    }
    if (nearest.size() < limit) {
      nearest.add(candidate);
    } else if (NEAREST.compare(candidate, nearest.element()) < 0) {
      nearest.remove();
      nearest.add(candidate);
    }
    return nearest;
  }

  private static final class WorldBucket {
    private final Set<FarPlayerState> all = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, Set<FarPlayerState>> cells = new ConcurrentHashMap<>();
  }

  record Cell(World world, int x, int z) {}

  private record Candidate(FarPlayerState.Snapshot snapshot, long distance) {}
}
