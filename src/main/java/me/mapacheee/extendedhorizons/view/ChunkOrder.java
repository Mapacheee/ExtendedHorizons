package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ChunkOrder {

  private static final int MAX_RADIUS = 128;
  private static final int MAX_CACHED_ORDERS = 32;
  private static final int MAX_CACHED_MOVE_ORDERS = 64;
  private static final int[] DIRECTION_X = {0, 1, 1, 0, -1, -1, -1, 0, 1};
  private static final int[] DIRECTION_Z = {0, 0, 1, 1, 1, 0, -1, -1, -1};
  private static final long COORD_BIAS = 256L;
  private static final long COORD_MASK = 0x3FFL;
  private static final long DOT_BIAS = 258L;
  private static final Map<Integer, long[]> ORDERS = new LinkedHashMap<>(16, 0.75f, true);
  private static final Map<Integer, long[]> MOVE_ORDERS = new LinkedHashMap<>(32, 0.75f, true);

  private ChunkOrder() {
  }

  public static synchronized long[] offsets(int radius, int direction) {
    if (radius < 0 || radius > MAX_RADIUS || direction < 0 || direction > 8) {
      throw new IllegalArgumentException("Invalid chunk radius or direction");
    }
    int key = radius * 9 + direction;
    long[] cached = ORDERS.get(key);
    if (cached != null) {
      return cached;
    }

    int width = radius * 2 + 1;
    long[] packed = new long[width * width];
    int directionX = DIRECTION_X[direction];
    int directionZ = DIRECTION_Z[direction];
    int count = 0;
    for (int z = -radius; z <= radius; z++) {
      for (int x = -radius; x <= radius; x++) {
        if (!ChunkTrackingView.isWithinDistance(0, 0, radius, x, z, false)) {
          continue;
        }
        long distSq = (long) (x * x + z * z);
        long base = (distSq << 20) | ((z + COORD_BIAS) << 10) | (x + COORD_BIAS);
        if (direction != 0) {
          long ring = Math.max(Math.abs(x), Math.abs(z));
          long dotKey = DOT_BIAS - (x * directionX + z * directionZ);
          packed[count++] = (ring << 46) | (dotKey << 36) | base;
        } else {
          packed[count++] = base;
        }
      }
    }
    Arrays.sort(packed, 0, count);

    long[] result = new long[count];
    for (int i = 0; i < count; i++) {
      long value = packed[i];
      int x = (int) (value & COORD_MASK) - (int) COORD_BIAS;
      int z = (int) ((value >>> 10) & COORD_MASK) - (int) COORD_BIAS;
      result[i] = PacketAccess.chunkKey(x, z);
    }
    if (ORDERS.size() >= MAX_CACHED_ORDERS) {
      ORDERS.remove(ORDERS.keySet().iterator().next());
    }
    ORDERS.put(key, result);
    return result;
  }

  public static synchronized long[] moveOffsets(int radius, int dx, int dz, boolean nativeDisk) {
    int key = ((radius * 2 + (nativeDisk ? 1 : 0)) * 9) + ((dx + 1) * 3 + (dz + 1));
    long[] cached = MOVE_ORDERS.get(key);
    if (cached != null) {
      return cached;
    }
    int span = nativeDisk ? radius + 1 : radius;
    long[] packed = new long[span * 8 + 16];
    int count = 0;
    // Relative to 'from' = (0, 0), 'subtract' = (-dx, -dz)
    for (int z = -span; z <= span; z++) {
      int width = ChunkPlan.extent(radius, z, nativeDisk);
      if (width < 0) {
        continue;
      }
      int other = ChunkPlan.extent(radius, z + dz, nativeDisk);
      int first = -width;
      int last = width;
      if (other < 0) {
        for (int x = first; x <= last; x++) {
          packed = appendMoveKey(packed, count, x, z);
          count++;
        }
      } else {
        int leftEnd = Math.min(last, -dx - other - 1);
        for (int x = first; x <= leftEnd; x++) {
          packed = appendMoveKey(packed, count, x, z);
          count++;
        }
        int rightStart = Math.max(first, -dx + other + 1);
        for (int x = rightStart; x <= last; x++) {
          packed = appendMoveKey(packed, count, x, z);
          count++;
        }
      }
    }
    Arrays.sort(packed, 0, count);

    long[] result = new long[count];
    for (int i = 0; i < count; i++) {
      long value = packed[i];
      int x = (int) (value & COORD_MASK) - (int) COORD_BIAS;
      int z = (int) ((value >>> 10) & COORD_MASK) - (int) COORD_BIAS;
      result[i] = PacketAccess.chunkKey(x, z);
    }
    if (MOVE_ORDERS.size() >= MAX_CACHED_MOVE_ORDERS) {
      MOVE_ORDERS.remove(MOVE_ORDERS.keySet().iterator().next());
    }
    MOVE_ORDERS.put(key, result);
    return result;
  }

  private static long[] appendMoveKey(long[] packed, int index, int x, int z) {
    if (index == packed.length) {
      packed = Arrays.copyOf(packed, packed.length * 2);
    }
    long distSq = (long) (x * x + z * z);
    packed[index] = (distSq << 20) | ((z + COORD_BIAS) << 10) | (x + COORD_BIAS);
    return packed;
  }

  public static int direction(double dx, double dz) {
    if (!Double.isFinite(dx) || !Double.isFinite(dz) || dx * dx + dz * dz < 0.000001) {
      return 0;
    }
    int sector = (int) Math.floor(Math.atan2(dz, dx) * 4.0 / Math.PI + 0.5);
    return Math.floorMod(sector, 8) + 1;
  }
}
