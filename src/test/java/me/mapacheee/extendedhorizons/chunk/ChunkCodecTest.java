package me.mapacheee.extendedhorizons.chunk;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkCodecTest {

  @Test
  void emptyTemplateKeepsFullEmptyAndOmittedLightLayersDistinct() {
    byte[] full = new byte[2048];
    Arrays.fill(full, (byte) 0xff);
    DataLayer[] sky = {null, new DataLayer(), new DataLayer(full)};
    DataLayer[] block = {new DataLayer(), null, null};
    var layout = ChunkCodec.emptyLayout(null, sky, block);
    assertEquals(4L, layout.fullSky());
    assertEquals(2L, layout.emptySky());
    assertEquals(1L, layout.emptyBlock());
    sky[0] = sky[2];
    assertNotEquals(layout, ChunkCodec.emptyLayout(null, sky, block));
    sky[0] = null;
    block[0] = null;
    assertNotEquals(layout, ChunkCodec.emptyLayout(null, sky, block));
  }

  @Test
  void complexLightAndTallDimensionsUseTheFullEncoder() {
    DataLayer partial = new DataLayer();
    partial.set(3, 4, 5, 8);
    DataLayer[] light = {partial};
    DataLayer[] missing = {null};
    assertNull(ChunkCodec.emptyLayout(null, light, missing));
    assertNull(ChunkCodec.emptyLayout(null, missing, light));
    assertNull(ChunkCodec.emptyLayout(null, new DataLayer[65], new DataLayer[65]));
  }

  @Test
  void acceptsOnlyBiomeRetrogenOfPreviouslyFullTerrain() {
    CompoundTag tag = new CompoundTag();
    CompoundTag retrogen = new CompoundTag();
    ListTag statuses = new ListTag();
    statuses.add(StringTag.valueOf("minecraft:biomes"));
    retrogen.put("statuses_to_rerun", statuses);
    retrogen.putString("target_status", "minecraft:full");
    tag.put("retrogen", retrogen);
    tag.putString("status", "minecraft:noise_biomes");

    assertTrue(ChunkCodec.isBiomeOnlyRetrogen(tag));
    retrogen.putBoolean("has_below_zero_retrogen", true);
    assertFalse(ChunkCodec.isBiomeOnlyRetrogen(tag));
    retrogen.putBoolean("has_below_zero_retrogen", false);
    retrogen.putString("target_status", "minecraft:light");
    assertFalse(ChunkCodec.isBiomeOnlyRetrogen(tag));
    retrogen.putString("target_status", "minecraft:full");
    statuses.add(StringTag.valueOf("minecraft:light"));
    assertFalse(ChunkCodec.isBiomeOnlyRetrogen(tag));
  }

  @Test
  void acceptsVersionTenOnVersionElevenOnlyForFullChunksWithSavedLight() {
    CompoundTag tag = new CompoundTag();
    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, 10);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, 11, true));

    tag.putBoolean("isLightOn", false);
    assertTrue(ChunkCodec.hasCompatibleStarlight(tag, 11, true));
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, 11, false));
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, 12, true));

    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, 11);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, 10, true));
  }

  @Test
  void acceptsSavedStarlightMatchingRuntimeVersion() {
    int expected = SaveUtil.getLightVersion();
    CompoundTag tag = new CompoundTag();
    tag.putBoolean("isLightOn", false);
    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, expected);
    assertTrue(ChunkCodec.hasCompatibleStarlight(tag, expected, false));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, false, false));
  }

  @Test
  void rejectsMismatchedOrMissingStarlightVersionEvenWhenLightCorrectIsTrue() {
    int expected = SaveUtil.getLightVersion();
    CompoundTag tag = new CompoundTag();
    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, expected);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, expected, false));
    assertFalse(ChunkCodec.hasValidDiskLight(tag, true, false));

    tag.putString("isLightOn", "false");
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, expected, false));
    assertFalse(ChunkCodec.hasValidDiskLight(tag, true, false));

    tag.putBoolean("isLightOn", true);
    for (int version : new int[]{expected - 1, expected + 1}) {
      tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, version);
      assertFalse(ChunkCodec.hasCompatibleStarlight(tag, expected, false));
      assertFalse(ChunkCodec.hasValidDiskLight(tag, true, false));
    }

    tag.remove(SaveUtil.STARLIGHT_VERSION_TAG);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag, expected, false));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, false, false));
    tag.putBoolean("isLightOn", false);
    assertFalse(ChunkCodec.hasValidDiskLight(tag, false, false));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, true, false));
  }
}
