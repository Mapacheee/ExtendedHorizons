package me.mapacheee.extendedhorizons.chunk;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkCodecTest {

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
