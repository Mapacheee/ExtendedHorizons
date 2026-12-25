package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkPlanTest {

  @Test
  void schedulesEveryNewlyExposedChunkIncludingTheNativeBoundary() {
    for (int radius : new int[]{3, 8, 32, 128}) {
      ViewSnapshot start = new ViewSnapshot(null, -15, 4, radius / 2, radius, 0, true);
      for (int dx : new int[]{-2, -1, 0, 1, 2}) {
        for (int dz : new int[]{-1, 0, 1}) {
          ViewSnapshot next = new ViewSnapshot(null, start.x() + dx, start.z() + dz,
            start.nativeDistance(), radius, 1, true);
          ChunkPlan plan = new ChunkPlan();
          plan.move(start, next);
          Set<Long> candidates = new HashSet<>();
          while (!plan.isEmpty()) {
            candidates.add(plan.first());
            plan.advance();
          }
          for (int z = next.z() - radius; z <= next.z() + radius; z++) {
            for (int x = next.x() - radius; x <= next.x() + radius; x++) {
              if (extended(next, x, z) && !extended(start, x, z)) {
                assertTrue(candidates.contains(PacketAccess.chunkKey(x, z)));
              }
            }
          }
        }
      }
    }
  }

  @Test
  void keepsServingTheOriginalSweepWhileCrossingChunkBoundaries() {
    ChunkPlan plan = new ChunkPlan();
    ViewSnapshot start = new ViewSnapshot(null, 0, 0, 4, 32, 0, true);
    ViewSnapshot view = start;
    plan.rebuild(view);
    Set<Long> delivered = new HashSet<>();
    for (int tick = 0; tick < 1000; tick++) {
      ViewSnapshot next = new ViewSnapshot(null, 1 - view.x(), 0, 4, 32, view.x() == 0 ? 1 : 5, true);
      plan.move(view, next);
      view = next;
      for (int slot = 0; slot < 8 && !plan.isEmpty(); slot++) {
        long key = plan.first();
        assertEquals(key, plan.first()); // A denied read must leave the candidate available.
        plan.advance();
        if (extended(view, ChunkPos.getX(key), ChunkPos.getZ(key))) {
          delivered.add(key);
        }
      }
    }
    for (int z = -32; z <= 32; z++) {
      for (int x = -32; x <= 32; x++) {
        if (extended(start, x, z) && extended(new ViewSnapshot(null, 1, 0, 4, 32, 1, true), x, z)) {
          assertTrue(delivered.contains(PacketAccess.chunkKey(x, z)));
        }
      }
    }
  }

  @Test
  void chunkOrderFiltersToViewCircleAndMatchesReferenceOrder() {
    int[] dirX = {0, 1, 1, 0, -1, -1, -1, 0, 1};
    int[] dirZ = {0, 0, 1, 1, 1, 0, -1, -1, -1};
    for (int radius : new int[]{2, 8, 32, 128}) {
      for (int direction = 0; direction <= 8; direction++) {
        long[] actual = ChunkOrder.offsets(radius, direction);
        int dx = dirX[direction];
        int dz = dirZ[direction];
        List<int[]> expectedList = new ArrayList<>();
        for (int z = -radius; z <= radius; z++) {
          for (int x = -radius; x <= radius; x++) {
            if (ChunkTrackingView.isWithinDistance(0, 0, radius, x, z, false)) {
              expectedList.add(new int[]{x, z});
            }
          }
        }
        Comparator<int[]> cmp = Comparator.comparingInt(o -> o[0] * o[0] + o[1] * o[1]);
        if (direction != 0) {
          cmp = Comparator.<int[]>comparingInt(o -> Math.max(Math.abs(o[0]), Math.abs(o[1])))
            .thenComparingInt(o -> -(o[0] * dx + o[1] * dz))
            .thenComparing(cmp);
        }
        expectedList.sort(cmp.thenComparingInt(o -> o[1]).thenComparingInt(o -> o[0]));
        long[] expected = new long[expectedList.size()];
        for (int i = 0; i < expected.length; i++) {
          int[] o = expectedList.get(i);
          expected[i] = PacketAccess.chunkKey(o[0], o[1]);
        }
        assertArrayEquals(expected, actual, "Mismatch for radius=" + radius + " dir=" + direction);
        if (radius >= 8) {
          assertTrue(actual.length < (radius * 2 + 1) * (radius * 2 + 1));
        }
      }
    }
  }

  @Test
  void moveOffsetsMatchesSortedRingDifference() {
    for (boolean nativeDisk : new boolean[]{false, true}) {
      for (int dx = -1; dx <= 1; dx++) {
        for (int dz = -1; dz <= 1; dz++) {
          if (dx == 0 && dz == 0) {
            continue;
          }
          long[] actual = ChunkOrder.moveOffsets(32, dx, dz, nativeDisk);
          Set<Long> unique = new HashSet<>();
          int prevDist = -1;
          for (long offset : actual) {
            assertTrue(unique.add(offset));
            int x = ChunkPos.getX(offset);
            int z = ChunkPos.getZ(offset);
            int dist = x * x + z * z;
            assertTrue(dist >= prevDist);
            prevDist = dist;
          }
          int span = nativeDisk ? 33 : 32;
          Set<Long> expected = new HashSet<>();
          for (int z = -span; z <= span; z++) {
            int width = ChunkPlan.extent(32, z, nativeDisk);
            int other = ChunkPlan.extent(32, z + dz, nativeDisk);
            for (int x = -width; width >= 0 && x <= width; x++) {
              if (other < 0 || Math.abs(x + dx) > other) {
                expected.add(PacketAccess.chunkKey(x, z));
              }
            }
          }
          assertEquals(expected, unique);
        }
      }
    }
  }

  private static boolean extended(ViewSnapshot view, int x, int z) {
    return !ChunkStream.inNativeRange(view, x, z)
      && ChunkTrackingView.isWithinDistance(view.x(), view.z(), view.distance(), x, z, false);
  }
}
