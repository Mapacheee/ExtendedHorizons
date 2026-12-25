package me.mapacheee.extendedhorizons.chunk;

import net.minecraft.util.SimpleBitStorage;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkShellTest {

  private static void setBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    grid[y][w] |= 1L << bit;
  }

  private static void clearBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    grid[y][w] &= ~(1L << bit);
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

    for (int y = 0; y <= 20; y++) {
      fillSolidLayer(opaque, y);
    }
    for (int y = 5; y <= 10; y++) {
      for (int z = 4; z <= 11; z++) {
        for (int x = 4; x <= 11; x++) {
          clearBit(opaque, x, y, z);
        }
      }
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 18);

    assertTrue(getBit(exterior, 8, 21, 8));
    assertTrue(getBit(keep, 8, 20, 8));
    assertFalse(getBit(keep, 8, 19, 8));
    assertFalse(getBit(exterior, 8, 7, 8));
    assertFalse(getBit(keep, 8, 7, 8));
    assertFalse(getBit(keep, 4, 7, 8));
    assertTrue(getBit(keep, 0, 19, 8));
    assertFalse(getBit(keep, 0, 17, 8));
  }

  @Test
  void preservesOverhangAndSideOpeningViaPerimeterSkySeed() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    for (int y = 0; y <= 24; y++) {
      fillSolidLayer(opaque, y);
    }
    for (int y = 12; y <= 15; y++) {
      for (int z = 6; z <= 9; z++) {
        for (int x = 0; x <= 10; x++) {
          clearBit(opaque, x, y, z);
        }
      }
      setBit(seeds, 0, y, 7);
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 32);

    assertTrue(getBit(exterior, 10, 13, 7));
    assertTrue(getBit(keep, 11, 13, 7));
    assertTrue(getBit(keep, 5, 16, 7));
    assertTrue(getBit(keep, 5, 11, 7));
    assertFalse(getBit(keep, 12, 13, 7));
  }

  @Test
  void penetratesTransparentGlassToPreserveVisibleRoomInterior() {
    int height = 24;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    for (int y = 0; y <= 5; y++) {
      fillSolidLayer(opaque, y);
    }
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

    assertTrue(getBit(exterior, 7, 7, 7));
    assertTrue(getBit(keep, 11, 7, 7));
    assertTrue(getBit(keep, 7, 5, 7));
    assertFalse(getBit(keep, 7, 4, 7));
  }

  @Test
  void convergesAcrossMultiTurnUpAndDownWindingCave() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    for (int y = 0; y <= 24; y++) {
      fillSolidLayer(opaque, y);
    }
    // Shaft down at (2, 24..10, 2), tunnel across at y=10 (x=2..12), then chimney UP at (12, 10..20, 2).
    for (int y = 10; y <= 24; y++) {
      clearBit(opaque, 2, y, 2);
    }
    for (int x = 2; x <= 12; x++) {
      clearBit(opaque, x, 10, 2);
    }
    for (int y = 10; y <= 20; y++) {
      clearBit(opaque, 12, y, 2);
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 32);

    // Bidirectional vertical passes must reach the top of the rising inner chimney.
    assertTrue(getBit(exterior, 12, 20, 2));
    assertTrue(getBit(keep, 12, 21, 2));
    assertFalse(getBit(keep, 8, 15, 8));
  }

  @Test
  void preservesFloatingIslandShellOnAllSidesWhileUnifyingCore() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    // Floating solid cube at x=4..11, y=10..17, z=4..11 surrounded by open air.
    for (int y = 10; y <= 17; y++) {
      for (int z = 4; z <= 11; z++) {
        for (int x = 4; x <= 11; x++) {
          setBit(opaque, x, y, z);
        }
      }
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, height, 32);

    // Top, bottom, and side faces of the floating island are preserved; its interior core is unified.
    assertTrue(getBit(keep, 7, 17, 7));
    assertTrue(getBit(keep, 7, 10, 7));
    assertTrue(getBit(keep, 4, 14, 7));
    assertFalse(getBit(keep, 7, 14, 7));
  }

  @Test
  void earlyStopAtSolidBarrierMatchesFullHeightScanExactly() {
    int height = 48; // 3 sections: s0 (0..15 cave), s1 (16..31 solid barrier), s2 (32..47 surface)
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];

    for (int y = 0; y <= 38; y++) {
      fillSolidLayer(opaque, y);
    }
    // Deep sealed cave in s0 (y = 4..11) below the solid barrier s1 (y = 16..31).
    for (int y = 4; y <= 11; y++) {
      for (int z = 3; z <= 12; z++) {
        for (int x = 3; x <= 12; x++) {
          clearBit(opaque, x, y, z);
        }
      }
    }
    for (int w = 0; w < 4; w++) {
      seeds[height - 1][w] = ~opaque[height - 1][w];
    }

    int seamGuardMinY = 32;
    long[][] fullKeep = ChunkShell.computeKeepMask(ChunkShell.floodFillExterior(opaque, seeds, 0, height), 0, height, seamGuardMinY);
    long[][] fastKeep = ChunkShell.computeKeepMask(ChunkShell.floodFillExterior(opaque, seeds, 16, height), 16, height, seamGuardMinY);

    for (int y = 0; y < height; y++) {
      assertArrayEquals(fullKeep[y], fastKeep[y], "Mismatch at y=" + y);
    }
  }

  @Test
  void preservesFlatTopLayerAtSectionCeiling() {
    int height = 32;
    long[][] opaque = new long[height][4];
    long[][] seeds = new long[height][4];
    // Completely solid flat island/rooftop flush with y == height - 1 (ly == 15 of highestSection)
    for (int y = 0; y < height; y++) {
      for (int w = 0; w < 4; w++) {
        opaque[y][w] = -1L;
      }
    }
    long[][] exterior = ChunkShell.floodFillExterior(opaque, seeds, 0, height);
    long[][] keep = ChunkShell.computeKeepMask(exterior, 0, height, height);

    // Every single voxel on y == height - 1 is exposed to open sky above and must be kept verbatim.
    for (int w = 0; w < 4; w++) {
      assertEquals(-1L, keep[height - 1][w]);
    }
    // Buried interior voxels below y == height - 1 remain culled.
    for (int w = 0; w < 4; w++) {
      assertEquals(0L, keep[height - 2][w]);
    }
  }

  @Test
  void swarFloodFillMatchesReferenceBfsOnRandomizedGrids() {
    Random rng = new Random(20261225L);
    for (int trial = 0; trial < 20; trial++) {
      int height = 16 + rng.nextInt(32);
      long[][] opaque = new long[height][4];
      long[][] seeds = new long[height][4];
      int density = 30 + rng.nextInt(50);
      for (int y = 0; y < height; y++) {
        for (int z = 0; z < 16; z++) {
          for (int x = 0; x < 16; x++) {
            if (rng.nextInt(100) < density) {
              setBit(opaque, x, y, z);
            }
          }
        }
      }
      for (int y = 0; y < height; y++) {
        for (int i = 0; i < 16; i++) {
          if (rng.nextInt(6) == 0) {
            setBit(seeds, i, y, 0);
          }
          if (rng.nextInt(6) == 0) {
            setBit(seeds, i, y, 15);
          }
          if (rng.nextInt(6) == 0) {
            setBit(seeds, 0, y, i);
          }
          if (rng.nextInt(6) == 0) {
            setBit(seeds, 15, y, i);
          }
        }
      }
      for (int w = 0; w < 4; w++) {
        seeds[height - 1][w] |= ~opaque[height - 1][w];
      }
      long[][] expected = referenceBfs(opaque, seeds, height);
      long[][] actual = ChunkShell.floodFillExterior(opaque, seeds, height);
      for (int y = 0; y < height; y++) {
        assertArrayEquals(expected[y], actual[y], "Trial " + trial + " mismatch at y=" + y);
      }
    }
  }

  @Test
  void packBitStorageMatchesSimpleBitStorageSetAcrossWidths() {
    Random rng = new Random(999L);
    int[] values = new int[4096];
    for (int bits = 1; bits <= 15; bits++) {
      int bound = 1 << bits;
      for (int i = 0; i < values.length; i++) {
        values[i] = rng.nextInt(bound);
      }
      SimpleBitStorage reference = new SimpleBitStorage(bits, 4096);
      for (int i = 0; i < values.length; i++) {
        reference.set(i, values[i]);
      }
      SimpleBitStorage packed = new SimpleBitStorage(bits, 4096);
      ChunkShell.packBitStorage(packed, values);
      assertArrayEquals(reference.getRaw(), packed.getRaw(), "Mismatch for bits=" + bits);
    }
  }

  private static long[][] referenceBfs(long[][] opaque, long[][] seeds, int height) {
    long[][] visited = new long[height][4];
    ArrayDeque<Integer> queue = new ArrayDeque<>();
    for (int y = 0; y < height; y++) {
      for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
          if (getBit(seeds, x, y, z) && !getBit(opaque, x, y, z) && !getBit(visited, x, y, z)) {
            setBit(visited, x, y, z);
            queue.add((y << 8) | (z << 4) | x);
          }
        }
      }
    }
    int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    while (!queue.isEmpty()) {
      int encoded = queue.poll();
      int x = encoded & 15;
      int z = (encoded >>> 4) & 15;
      int y = encoded >>> 8;
      for (int[] d : dirs) {
        int nx = x + d[0];
        int ny = y + d[1];
        int nz = z + d[2];
        if (nx >= 0 && nx < 16 && nz >= 0 && nz < 16 && ny >= 0 && ny < height
          && !getBit(opaque, nx, ny, nz) && !getBit(visited, nx, ny, nz)) {
          setBit(visited, nx, ny, nz);
          queue.add((ny << 8) | (nz << 4) | nx);
        }
      }
    }
    return visited;
  }
}
