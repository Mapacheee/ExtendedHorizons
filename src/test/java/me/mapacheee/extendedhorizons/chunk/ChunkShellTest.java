package me.mapacheee.extendedhorizons.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkShellTest {

  private static void setBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    grid[y][w] |= 1L << bit;
  }

  private static boolean getBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    return ((grid[y][w] >>> bit) & 1L) != 0L;
  }

  private static void fillSolidLayer(long[][] opaque, int y) {
    for (int w = 0; w < 4; w++) {
      opaque[y][w] = -1L;
    }
  }

  @Test
  void preservesSurfaceShellAndUnifiesSealedUndergroundCave() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    // Solid ground from y = 0 to y = 20, open sky from y = 21 to y = 31.
    for (int y = 0; y <= 20; y++) {
      fillSolidLayer(opaque, y);
    }
    // Carve a sealed underground cave at y = 5..10, x = 4..11, z = 4..11.
    for (int y = 5; y <= 10; y++) {
      for (int z = 4; z <= 11; z++) {
        for (int x = 4; x <= 11; x++) {
          int w = z >>> 2;
          int bit = ((z & 3) << 4) | x;
          opaque[y][w] &= ~(1L << bit);
        }
      }
    }
    // Seed top layer open air.
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 18);

    // Sky air and top surface (y = 20) are preserved.
    assertTrue(getBit(exterior, 8, 21, 8));
    assertTrue(getBit(keep, 8, 20, 8));

    // Buried rock just 1 block below surface (y = 19) is unified.
    assertFalse(getBit(keep, 8, 19, 8));

    // Sealed cave air and cave walls are NOT exterior and NOT kept (completely unified).
    assertFalse(getBit(exterior, 8, 7, 8));
    assertFalse(getBit(keep, 8, 7, 8));
    assertFalse(getBit(keep, 4, 7, 8));

    // Conservative perimeter seam guard keeps border blocks at y >= seamGuardMinY (18), not below.
    assertTrue(getBit(keep, 0, 19, 8));
    assertFalse(getBit(keep, 0, 17, 8));
  }

  @Test
  void preservesOverhangAndSideOpeningViaPerimeterSkySeed() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    // Solid mountain from y = 0 to y = 24 with an overhang / bridge tunnel at y = 12..15 opening on x = 0.
    for (int y = 0; y <= 24; y++) {
      fillSolidLayer(opaque, y);
    }
    for (int y = 12; y <= 15; y++) {
      for (int z = 6; z <= 9; z++) {
        for (int x = 0; x <= 10; x++) {
          int w = z >>> 2;
          int bit = ((z & 3) << 4) | x;
          opaque[y][w] &= ~(1L << bit);
        }
      }
      // Perimeter sky-light seed at the tunnel entrance on x = 0.
      setBit(seeds, 0, y, 7);
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 32);

    // Tunnel interior air and its walls/ceiling/floor are preserved!
    assertTrue(getBit(exterior, 10, 13, 7));
    assertTrue(getBit(keep, 11, 13, 7)); // back wall of tunnel
    assertTrue(getBit(keep, 5, 16, 7));  // ceiling of tunnel
    assertTrue(getBit(keep, 5, 11, 7));  // floor of tunnel

    // Solid rock deep behind the back wall (x = 12) is still unified.
    assertFalse(getBit(keep, 12, 13, 7));
  }

  @Test
  void penetratesTransparentGlassToPreserveVisibleRoomInterior() {
    int height = 24;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    // Ground at y = 0..5.
    for (int y = 0; y <= 5; y++) {
      fillSolidLayer(opaque, y);
    }
    // Build a room at y = 6..10, x = 4..11, z = 4..11 with a solid roof at y = 10,
    // and a glass window (non-opaque) at x = 4, y = 7..8, z = 7..8.
    for (int y = 6; y <= 10; y++) {
      for (int z = 4; z <= 11; z++) {
        for (int x = 4; x <= 11; x++) {
          boolean border = y == 10 || x == 4 || x == 11 || z == 4 || z == 11;
          boolean window = x == 4 && (y == 7 || y == 8) && (z == 7 || z == 8);
          if (border && !window) {
            setBit(opaque, x, y, z);
          }
        }
      }
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 24);

    // Exterior flood passes through the glass window and preserves the room's inner back wall and floor.
    assertTrue(getBit(exterior, 7, 7, 7));
    assertTrue(getBit(keep, 11, 7, 7));
    assertTrue(getBit(keep, 7, 5, 7));

    // Underground below the room floor (y = 4) is still unified.
    assertFalse(getBit(keep, 7, 4, 7));
  }
}
