package me.mapacheee.extendedhorizons.chunk;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkCodecTest {

  @Test
  void acceptsSavedStarlightMatchingRuntimeVersion() {
    int expected = SaveUtil.getLightVersion();
    CompoundTag tag = new CompoundTag();
    tag.putBoolean("isLightOn", false);
    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, expected);
    assertTrue(ChunkCodec.hasCompatibleStarlight(tag));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, false));
  }

  @Test
  void rejectsMismatchedOrMissingStarlightVersionEvenWhenLightCorrectIsTrue() {
    int expected = SaveUtil.getLightVersion();
    CompoundTag tag = new CompoundTag();
    tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, expected);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag));
    assertFalse(ChunkCodec.hasValidDiskLight(tag, true));

    tag.putString("isLightOn", "false");
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag));
    assertFalse(ChunkCodec.hasValidDiskLight(tag, true));

    tag.putBoolean("isLightOn", true);
    for (int version : new int[]{expected - 1, expected + 1}) {
      tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, version);
      assertFalse(ChunkCodec.hasCompatibleStarlight(tag));
      assertFalse(ChunkCodec.hasValidDiskLight(tag, true));
    }

    tag.remove(SaveUtil.STARLIGHT_VERSION_TAG);
    assertFalse(ChunkCodec.hasCompatibleStarlight(tag));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, false));
    tag.putBoolean("isLightOn", false);
    assertFalse(ChunkCodec.hasValidDiskLight(tag, false));
    assertTrue(ChunkCodec.hasValidDiskLight(tag, true));
  }
}
