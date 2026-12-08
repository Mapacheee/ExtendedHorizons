package me.mapacheee.extendedhorizons.compat;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class BiomeAccess {

  private BiomeAccess() {}

  public static int sectionEdge(PalettedContainerFactory factory) {
    return 1 << (Integer.numberOfTrailingZeros(factory.biomeStrategy().entryCount()) / 3);
  }

  public static LevelChunkSection withSavedNoiseBiomes(PalettedContainerFactory factory, SerializableChunkData data,
    LevelChunkSection section, int sectionY) {
    if (section == null) {
      return null;
    }
    PalettedContainerRO<Holder<Biome>> saved = NoiseBiomes.section(data, sectionY);
    if (saved == null) {
      return section;
    }
    var biomes = new PalettedContainer<>(saved.get(0, 0, 0), factory.biomeStrategy());
    if (saved.bitsPerEntry() != 0) {
      int edge = sectionEdge(factory);
      for (int y = 0; y < edge; y++) {
        for (int z = 0; z < edge; z++) {
          for (int x = 0; x < edge; x++) {
            biomes.getAndSetUnchecked(x, y, z, saved.get(x * 4 / edge, y * 4 / edge, z * 4 / edge));
          }
        }
      }
    }
    return new LevelChunkSection(section.getStates(), biomes);
  }

  private static final class NoiseBiomes {
    private static final MethodHandle GET_SECTION = resolve();

    @SuppressWarnings("unchecked")
    private static PalettedContainerRO<Holder<Biome>> section(SerializableChunkData data, int sectionY) {
      try {
        return (PalettedContainerRO<Holder<Biome>>) GET_SECTION.invokeExact(data, sectionY);
      } catch (RuntimeException | Error failure) {
        throw failure;
      } catch (Throwable failure) {
        throw new IllegalStateException("Cannot read saved noise biomes", failure);
      }
    }

    private static MethodHandle resolve() {
      try {
        var lookup = MethodHandles.publicLookup();
        var accessor = SerializableChunkData.class.getMethod("noiseBiomeChunk");
        var chunk = lookup.unreflect(accessor);
        var section = lookup.findVirtual(accessor.getReturnType(), "getSection",
          MethodType.methodType(PalettedContainerRO.class, int.class));
        return MethodHandles.filterArguments(section, 0, chunk);
      } catch (ReflectiveOperationException failure) {
        throw new IllegalStateException("Cannot resolve saved noise biomes", failure);
      }
    }
  }
}
