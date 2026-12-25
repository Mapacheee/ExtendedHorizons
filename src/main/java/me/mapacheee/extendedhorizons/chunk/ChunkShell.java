package me.mapacheee.extendedhorizons.chunk;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import me.mapacheee.extendedhorizons.compat.RegistryLookup;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * 3D exterior shell extraction for ground-based Overworld chunks.
 *
 * <p>Uses a 256-bit (4 x long) per-layer bitboard flood-fill seeded from the chunk top and
 * sky-lit perimeter voxels to identify exterior space (including air, water, glass, leaves,
 * and all non-occluding blocks). Every exterior voxel and every 1-block-thick solid shell voxel
 * touching exterior space is preserved verbatim; only completely sealed interior voxels
 * (buried rock, sealed underground caves, and sealed rooms) are unified into a single opaque
 * filler block so client face-culling stays intact and underground sections collapse.
 */
final class ChunkShell {

  private static final long NOT_X0 = 0xFFFE_FFFE_FFFE_FFFEL;
  private static final long NOT_X15 = 0x7FFF_7FFF_7FFF_7FFFL;
  private static final long[] EDGE_MASK = {
    0x8001_8001_8001_FFFFL,
    0x8001_8001_8001_8001L,
    0x8001_8001_8001_8001L,
    0xFFFF_8001_8001_8001L
  };
  private static final long FOUR_BIT_SPREAD = 0x1111_1111_1111_1111L;
  private static volatile byte[] occluderCache;
  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
  // BlockEntity types whose visual appearance is rendered purely by their BlockState model
  // (no client BlockEntityRenderer and no visual update tag), so omitting them from distant
  // chunk packets has zero visual effect even under zoom.
  private static final List<String> NON_RENDERED_ENTITY_IDS = List.of(
    "barrel",
    "furnace",
    "blast_furnace",
    "smoker",
    "hopper",
    "dispenser",
    "dropper",
    "crafter",
    "brewing_stand",
    "chiseled_bookshelf",
    "jukebox",
    "comparator",
    "daylight_detector",
    "beehive",
    "sculk_sensor",
    "calibrated_sculk_sensor",
    "sculk_catalyst",
    "sculk_shrieker",
    "creaking_heart",
    "command_block",
    "jigsaw"
  );
  private static final Set<String> NON_RENDERED_ID_STRINGS = Set.copyOf(
    NON_RENDERED_ENTITY_IDS.stream().map(id -> "minecraft:" + id).toList());
  private static volatile Set<BlockEntityType<?>> nonRenderedEntities;

  private ChunkShell() {
  }

  static boolean supported(ServerLevel level) {
    // A dimension can reuse the Overworld type (including its skylight) while
    // generating islands. Sky-lit edges cannot identify the underside of those islands.
    return level.dimension() == Level.OVERWORLD && level.dimensionType().hasSkyLight()
      && !level.dimensionType().hasCeiling() && level.getWorld().getGenerator() == null;
  }

  /**
   * Returns true for BlockEntity types whose visual appearance is rendered purely by their
   * BlockState model (no client BlockEntityRenderer), so omitting the BlockEntity record from
   * distant chunk packets has zero visual effect even under zoom.
   */
  static boolean isNonRenderedContainerId(String id) {
    return NON_RENDERED_ID_STRINGS.contains(id);
  }

  static boolean isNonRenderedContainer(BlockEntityType<?> type) {
    Set<BlockEntityType<?>> types = nonRenderedEntities;
    if (types == null) {
      ReferenceOpenHashSet<BlockEntityType<?>> resolved = new ReferenceOpenHashSet<>(NON_RENDERED_ENTITY_IDS.size());
      for (String path : NON_RENDERED_ENTITY_IDS) {
        RegistryLookup.getOptional(BuiltInRegistries.BLOCK_ENTITY_TYPE, "minecraft:" + path).ifPresent(resolved::add);
      }
      resolved.trim();
      nonRenderedEntities = resolved;
      types = resolved;
    }
    return types.contains(type);
  }

  static Result apply(ServerLevel level, LevelChunkSection[] sections, DataLayer[] skyLight, DataLayer[] blockLight) {
    if (!supported(level) || sections.length == 0 || sections[0].hasOnlyAir()) {
      return Result.NONE;
    }
    int highestSection = -1;
    for (int i = sections.length - 1; i >= 0; i--) {
      if (!sections[i].hasOnlyAir()) {
        highestSection = i;
        break;
      }
    }
    if (highestSection < 0) {
      return Result.NONE;
    }
    int activeSections = highestSection + 1;
    int height = activeSections * 16;
    int minSectionY = level.getMinSectionY();
    int minY = minSectionY * 16;
    int seamGuardMinY = Math.max(0, (level.getSeaLevel() - 16) - minY);

    Scratch scratch = SCRATCH.get();
    scratch.ensureCapacity(height, activeSections);

    // Precompute whether any section strictly below s has non-empty skyLight.
    boolean[] hasSkyBelow = scratch.hasSkyBelow;
    boolean seenSky = false;
    for (int s = 0; s < activeSections; s++) {
      hasSkyBelow[s] = seenSky;
      if (skyLight != null && skyLight[s + 1] != null && !skyLight[s + 1].isEmpty()) {
        seenSky = true;
      }
    }

    long[][] opaque = scratch.opaque;
    long[][] seeds = scratch.seeds;
    boolean[] hasUnpacked = scratch.hasUnpacked;
    Arrays.fill(hasUnpacked, 0, activeSections, false);

    // Scan top-down and early-stop at the first all-opaque barrier below seamGuardMinY with no skyLight below.
    int scanFloorSection = 0;
    for (int s = highestSection; s >= 0; s--) {
      LevelChunkSection section = sections[s];
      DataLayer skyLayer = skyLight != null ? skyLight[s + 1] : null;
      int baseY = s * 16;
      boolean allOpaque;
      if (section.hasOnlyAir()) {
        clearSection(opaque, seeds, baseY);
        seedAllLayerEdges(seeds, baseY, skyLayer);
        allOpaque = false;
      } else {
        allOpaque = fillOpaqueAndSeeds(section, s, scratch, baseY, skyLayer);
      }
      if (allOpaque && baseY <= seamGuardMinY && !hasSkyBelow[s]) {
        scanFloorSection = s;
        break;
      }
    }

    // Seed the top layer of the active region (above highestSection is pure air).
    int topLayer = height - 1;
    for (int w = 0; w < 4; w++) {
      seeds[topLayer][w] |= ~opaque[topLayer][w];
    }

    int floorY = scanFloorSection * 16;
    long[][] exterior = floodFillExterior(opaque, seeds, scratch.exterior, floorY, height);
    long[][] keep = computeKeepMask(exterior, scratch.keep, floorY, height, seamGuardMinY);

    BlockState upperFiller = level.dimension() == Level.END ? Blocks.END_STONE.defaultBlockState() : Blocks.STONE.defaultBlockState();
    BlockState lowerFiller = level.dimension() == Level.END ? upperFiller : Blocks.DEEPSLATE.defaultBlockState();

    boolean modified = scanFloorSection > 0;
    boolean[] fullyUnified = scratch.fullyUnified;
    Arrays.fill(fullyUnified, 0, activeSections, false);
    for (int s = 0; s < scanFloorSection; s++) {
      int sectionY = minSectionY + s;
      sections[s] = singleValueSection(level, sections[s], sectionY < 0 ? lowerFiller : upperFiller);
      fullyUnified[s] = true;
    }

    for (int s = scanFloorSection; s < activeSections; s++) {
      int baseY = s * 16;
      boolean anyKept = false;
      boolean allKept = true;
      for (int ly = 0; ly < 16; ly++) {
        long[] layer = keep[baseY + ly];
        long orAll = layer[0] | layer[1] | layer[2] | layer[3];
        long andAll = layer[0] & layer[1] & layer[2] & layer[3];
        if (orAll != 0L) {
          anyKept = true;
        }
        if (andAll != -1L) {
          allKept = false;
        }
      }
      if (allKept) {
        continue;
      }
      int sectionY = minSectionY + s;
      BlockState filler = sectionY < 0 ? lowerFiller : upperFiller;
      modified = true;
      if (!anyKept) {
        sections[s] = singleValueSection(level, sections[s], filler);
        fullyUnified[s] = true;
      } else {
        int[] cachedIndices = hasUnpacked[s] ? scratch.unpacked[s] : null;
        sections[s] = applyKeepMask(level, sections[s], keep, baseY, filler, cachedIndices, scratch);
      }
    }

    // Strip light layers only for fully unified interior sections whose neighbors are also fully unified.
    for (int s = 0; s < activeSections; s++) {
      if (!fullyUnified[s]) {
        continue;
      }
      boolean belowUnified = s == 0 || fullyUnified[s - 1];
      boolean aboveUnified = s + 1 < activeSections && fullyUnified[s + 1];
      if (belowUnified && aboveUnified) {
        int lightIndex = s + 1;
        if (skyLight != null && lightIndex < skyLight.length) {
          skyLight[lightIndex] = null;
        }
        if (blockLight != null && lightIndex < blockLight.length) {
          blockLight[lightIndex] = null;
        }
      }
    }

    int surfaceMaxY = minY + height - 1;
    return new Result(keep, minY, floorY, height, modified, surfaceMaxY);
  }

  private static void clearSection(long[][] opaque, long[][] seeds, int baseY) {
    for (int ly = 0; ly < 16; ly++) {
      long[] o = opaque[baseY + ly];
      o[0] = 0L;
      o[1] = 0L;
      o[2] = 0L;
      o[3] = 0L;
      long[] sd = seeds[baseY + ly];
      sd[0] = 0L;
      sd[1] = 0L;
      sd[2] = 0L;
      sd[3] = 0L;
    }
  }

  private static void seedAllLayerEdges(long[][] seeds, int baseY, DataLayer skyLayer) {
    if (skyLayer == null || skyLayer.isEmpty()) {
      return;
    }
    byte[] raw = skyLayer.getData();
    for (int ly = 0; ly < 16; ly++) {
      seedPerimeterRaw(seeds[baseY + ly], raw, ly);
    }
  }

  /**
   * Populates the opaque bitboard and sky-lit perimeter seeds for one section.
   * Returns true if every voxel in the 16x16x16 section is a full opaque occluder.
   */
  private static boolean fillOpaqueAndSeeds(LevelChunkSection section, int sectionIndex, Scratch scratch,
    int baseY, DataLayer skyLayer) {
    long[][] opaque = scratch.opaque;
    long[][] seeds = scratch.seeds;
    PalettedContainer<BlockState> states = section.getStates();
    var data = states.data;
    var palette = data.palette();
    if (!(palette instanceof GlobalPalette<?>)) {
      int paletteSize = palette.getSize();
      long[] opaqueBit = scratch.ensureOpaqueBit(paletteSize);
      boolean anyOpaque = false;
      boolean anyTransparent = false;
      for (int id = 0; id < paletteSize; id++) {
        boolean occluder = isFullOccluder(palette.valueFor(id));
        opaqueBit[id] = occluder ? 1L : 0L;
        if (occluder) {
          anyOpaque = true;
        } else {
          anyTransparent = true;
        }
      }
      if (!anyOpaque) {
        clearSection(opaque, seeds, baseY);
        seedAllLayerEdges(seeds, baseY, skyLayer);
        return false;
      }
      if (!anyTransparent) {
        for (int ly = 0; ly < 16; ly++) {
          long[] layerOpaque = opaque[baseY + ly];
          layerOpaque[0] = -1L;
          layerOpaque[1] = -1L;
          layerOpaque[2] = -1L;
          layerOpaque[3] = -1L;
          long[] sd = seeds[baseY + ly];
          sd[0] = 0L;
          sd[1] = 0L;
          sd[2] = 0L;
          sd[3] = 0L;
        }
        return true;
      }
      int[] indices = scratch.unpacked[sectionIndex];
      data.storage().unpack(indices);
      scratch.hasUnpacked[sectionIndex] = true;
      boolean allOpaque = true;
      byte[] rawSky = (skyLayer != null && !skyLayer.isEmpty()) ? skyLayer.getData() : null;
      for (int ly = 0; ly < 16; ly++) {
        long[] layerOpaque = opaque[baseY + ly];
        layerOpaque[0] = 0L;
        layerOpaque[1] = 0L;
        layerOpaque[2] = 0L;
        layerOpaque[3] = 0L;
        long[] layerSeeds = seeds[baseY + ly];
        layerSeeds[0] = 0L;
        layerSeeds[1] = 0L;
        layerSeeds[2] = 0L;
        layerSeeds[3] = 0L;
        int yOffset = ly << 8;
        for (int z = 0; z < 16; z++) {
          int row = yOffset | (z << 4);
          long rowBits = opaqueBit[indices[row]]
            | (opaqueBit[indices[row + 1]] << 1)
            | (opaqueBit[indices[row + 2]] << 2)
            | (opaqueBit[indices[row + 3]] << 3)
            | (opaqueBit[indices[row + 4]] << 4)
            | (opaqueBit[indices[row + 5]] << 5)
            | (opaqueBit[indices[row + 6]] << 6)
            | (opaqueBit[indices[row + 7]] << 7)
            | (opaqueBit[indices[row + 8]] << 8)
            | (opaqueBit[indices[row + 9]] << 9)
            | (opaqueBit[indices[row + 10]] << 10)
            | (opaqueBit[indices[row + 11]] << 11)
            | (opaqueBit[indices[row + 12]] << 12)
            | (opaqueBit[indices[row + 13]] << 13)
            | (opaqueBit[indices[row + 14]] << 14)
            | (opaqueBit[indices[row + 15]] << 15);
          layerOpaque[z >>> 2] |= rowBits << ((z & 3) << 4);
        }
        if ((layerOpaque[0] & layerOpaque[1] & layerOpaque[2] & layerOpaque[3]) != -1L) {
          allOpaque = false;
        }
        if (rawSky != null && !isPerimeterOpaque(layerOpaque)) {
          seedPerimeterRaw(layerSeeds, rawSky, ly);
        }
      }
      return allOpaque;
    }

    boolean allOpaque = true;
    byte[] rawSky = (skyLayer != null && !skyLayer.isEmpty()) ? skyLayer.getData() : null;
    for (int ly = 0; ly < 16; ly++) {
      long[] layerOpaque = opaque[baseY + ly];
      layerOpaque[0] = 0L;
      layerOpaque[1] = 0L;
      layerOpaque[2] = 0L;
      layerOpaque[3] = 0L;
      long[] layerSeeds = seeds[baseY + ly];
      layerSeeds[0] = 0L;
      layerSeeds[1] = 0L;
      layerSeeds[2] = 0L;
      layerSeeds[3] = 0L;
      for (int z = 0; z < 16; z++) {
        int w = z >>> 2;
        int shiftBase = (z & 3) << 4;
        long rowBits = 0L;
        for (int x = 0; x < 16; x++) {
          if (isFullOccluder(section.getBlockState(x, ly, z))) {
            rowBits |= 1L << x;
          }
        }
        layerOpaque[w] |= rowBits << shiftBase;
      }
      if ((layerOpaque[0] & layerOpaque[1] & layerOpaque[2] & layerOpaque[3]) != -1L) {
        allOpaque = false;
      }
      if (rawSky != null && !isPerimeterOpaque(layerOpaque)) {
        seedPerimeterRaw(layerSeeds, rawSky, ly);
      }
    }
    return allOpaque;
  }

  private static void seedPerimeterRaw(long[] seed, byte[] raw, int ly) {
    // DataLayer nibble layout: byteIndex = (y << 7) | (z << 3) | (x >> 1), low nibble for even x, high nibble for odd x.
    int yBase = ly << 7;
    long z0Bits = 0L;
    long z15Bits = 0L;
    int z15Base = yBase | (15 << 3);
    for (int b = 0; b < 8; b++) {
      int v0 = raw[yBase | b];
      if ((v0 & 0x0F) != 0) {
        z0Bits |= 1L << (b << 1);
      }
      if ((v0 & 0xF0) != 0) {
        z0Bits |= 1L << ((b << 1) | 1);
      }
      int v15 = raw[z15Base | b];
      if ((v15 & 0x0F) != 0) {
        z15Bits |= 1L << (b << 1);
      }
      if ((v15 & 0xF0) != 0) {
        z15Bits |= 1L << ((b << 1) | 1);
      }
    }
    seed[0] |= z0Bits;
    seed[3] |= z15Bits << 48;
    for (int z = 1; z < 15; z++) {
      int rowBase = yBase | (z << 3);
      int w = z >>> 2;
      int shiftBase = (z & 3) << 4;
      if ((raw[rowBase] & 0x0F) != 0) {
        seed[w] |= 1L << shiftBase;
      }
      if ((raw[rowBase | 7] & 0xF0) != 0) {
        seed[w] |= 1L << (shiftBase + 15);
      }
    }
  }

  private static boolean isFullOccluder(BlockState state) {
    int id = Block.BLOCK_STATE_REGISTRY.getId(state);
    if (id < 0) {
      return state.canOcclude() && state.isSolidRender();
    }
    byte[] cache = occluderCache;
    if (cache == null || id >= cache.length) {
      int size = Block.BLOCK_STATE_REGISTRY.size();
      if (id >= size) {
        return state.canOcclude() && state.isSolidRender();
      }
      byte[] next = new byte[size];
      if (cache != null) {
        System.arraycopy(cache, 0, next, 0, Math.min(cache.length, size));
      }
      occluderCache = next;
      cache = next;
    }
    byte cached = cache[id];
    if (cached != 0) {
      return cached == 2;
    }
    boolean occluder = state.canOcclude() && state.isSolidRender();
    cache[id] = (byte) (occluder ? 2 : 1);
    return occluder;
  }

  private static boolean isPerimeterOpaque(long[] layerOpaque) {
    return (layerOpaque[0] & EDGE_MASK[0]) == EDGE_MASK[0]
      && (layerOpaque[1] & EDGE_MASK[1]) == EDGE_MASK[1]
      && (layerOpaque[2] & EDGE_MASK[2]) == EDGE_MASK[2]
      && (layerOpaque[3] & EDGE_MASK[3]) == EDGE_MASK[3];
  }

  @SuppressWarnings("unchecked")
  private static PalettedContainer<Holder<Biome>> reuseBiomes(LevelChunkSection source) {
    PalettedContainerRO<Holder<Biome>> biomes = source.getBiomes();
    if (biomes instanceof PalettedContainer<?> mutable) {
      return (PalettedContainer<Holder<Biome>>) mutable;
    }
    return biomes.copy();
  }

  private static LevelChunkSection singleValueSection(ServerLevel level, LevelChunkSection source, BlockState filler) {
    var states = new PalettedContainer<>(filler, level.palettedContainerFactory().blockStatesStrategy());
    return new LevelChunkSection(states, reuseBiomes(source));
  }

  private static LevelChunkSection applyKeepMask(ServerLevel level, LevelChunkSection source,
    long[][] keep, int baseY, BlockState filler, int[] cachedIndices, Scratch scratch) {
    PalettedContainer<BlockState> sourceStates = source.getStates();
    if (!(sourceStates.data.palette() instanceof GlobalPalette<?>)) {
      PalettedContainer<BlockState> target = remapKeepMask(level, sourceStates, keep, baseY, filler, cachedIndices, scratch);
      // LevelChunkSection constructor calls recalcBlockCounts() automatically.
      return new LevelChunkSection(target, reuseBiomes(source));
    }
    LevelChunkSection result = new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(),
      reuseBiomes(source));
    for (int ly = 0; ly < 16; ly++) {
      long[] layerKeep = keep[baseY + ly];
      for (int z = 0; z < 16; z++) {
        long rowMask = (layerKeep[z >>> 2] >>> ((z & 3) << 4)) & 0xFFFFL;
        for (int x = 0; x < 16; x++) {
          BlockState state = ((rowMask >>> x) & 1L) != 0L ? source.getBlockState(x, ly, z) : filler;
          result.setBlockState(x, ly, z, state, false);
        }
      }
    }
    return result;
  }

  private static PalettedContainer<BlockState> remapKeepMask(ServerLevel level, PalettedContainer<BlockState> source,
    long[][] keep, int baseY, BlockState filler, int[] cachedIndices, Scratch scratch) {
    var data = source.data;
    var palette = data.palette();
    int paletteSize = palette.getSize();
    int needed = paletteSize + 1;
    int[] indices;
    if (cachedIndices != null) {
      indices = cachedIndices;
    } else {
      indices = scratch.indices;
      data.storage().unpack(indices);
    }

    int[] freq = scratch.ensureFreq(needed);
    Arrays.fill(freq, 0, needed, 0);

    for (int ly = 0; ly < 16; ly++) {
      long[] layerKeep = keep[baseY + ly];
      int yOffset = ly << 8;
      for (int z = 0; z < 16; z++) {
        long rowMask = (layerKeep[z >>> 2] >>> ((z & 3) << 4)) & 0xFFFFL;
        if (rowMask == 0L) {
          freq[paletteSize] += 16;
          continue;
        }
        int rowOffset = yOffset | (z << 4);
        if (rowMask == 0xFFFFL) {
          for (int x = 0; x < 16; x++) {
            freq[indices[rowOffset | x]]++;
          }
        } else {
          for (int x = 0; x < 16; x++) {
            if (((rowMask >>> x) & 1L) != 0L) {
              freq[indices[rowOffset | x]]++;
            } else {
              freq[paletteSize]++;
            }
          }
        }
      }
    }

    int fillerAlias = -1;
    if (freq[paletteSize] > 0) {
      for (int id = 0; id < paletteSize; id++) {
        if (freq[id] > 0 && palette.valueFor(id) == filler) {
          freq[id] += freq[paletteSize];
          freq[paletteSize] = 0;
          fillerAlias = id;
          break;
        }
      }
    }

    int[] order = scratch.ensureOrder(needed);
    int activeCount = 0;
    for (int id = 0; id < needed; id++) {
      if (freq[id] > 0) {
        int count = freq[id];
        int pos = activeCount++;
        while (pos > 0 && freq[order[pos - 1]] < count) {
          order[pos] = order[pos - 1];
          pos--;
        }
        order[pos] = id;
      }
    }

    BlockState primaryState = order[0] == paletteSize ? filler : palette.valueFor(order[0]);
    var target = new PalettedContainer<>(primaryState, level.palettedContainerFactory().blockStatesStrategy());
    if (activeCount <= 1) {
      return target;
    }

    for (int slot = 1; slot < activeCount; slot++) {
      int entry = order[slot];
      BlockState state = entry == paletteSize ? filler : palette.valueFor(entry);
      target.getAndSetUnchecked(slot & 15, slot >> 8, (slot >> 4) & 15, state);
    }

    int[] remap = scratch.ensureRemap(needed);
    var storage = target.data.storage();
    remap[order[0]] = 0;
    for (int slot = 1; slot < activeCount; slot++) {
      remap[order[slot]] = storage.get(slot);
      storage.set(slot, 0);
    }
    int fillerId = fillerAlias >= 0 ? remap[fillerAlias] : remap[paletteSize];

    if (storage instanceof SimpleBitStorage simple && simple.getBits() == 4) {
      packFourBitMasked(simple.getRaw(), keep, baseY, indices, remap, fillerId);
      return target;
    }

    int[] remapped = scratch.remapped;
    for (int ly = 0; ly < 16; ly++) {
      long[] layerKeep = keep[baseY + ly];
      int yOffset = ly << 8;
      for (int z = 0; z < 16; z++) {
        long rowMask = (layerKeep[z >>> 2] >>> ((z & 3) << 4)) & 0xFFFFL;
        int rowOffset = yOffset | (z << 4);
        if (rowMask == 0L) {
          Arrays.fill(remapped, rowOffset, rowOffset + 16, fillerId);
        } else if (rowMask == 0xFFFFL) {
          for (int x = 0; x < 16; x++) {
            int idx = rowOffset | x;
            remapped[idx] = remap[indices[idx]];
          }
        } else {
          for (int x = 0; x < 16; x++) {
            int idx = rowOffset | x;
            remapped[idx] = ((rowMask >>> x) & 1L) != 0L ? remap[indices[idx]] : fillerId;
          }
        }
      }
    }
    packBitStorage(storage, remapped);
    return target;
  }

  private static void packFourBitMasked(long[] raw, long[][] keep, int baseY, int[] indices, int[] remap, int fillerId) {
    long fillerWord = fillerId * FOUR_BIT_SPREAD;
    for (int ly = 0; ly < 16; ly++) {
      long[] layerKeep = keep[baseY + ly];
      int yOffset = ly << 8;
      int yWord = ly << 4;
      for (int z = 0; z < 16; z++) {
        long rowMask = (layerKeep[z >>> 2] >>> ((z & 3) << 4)) & 0xFFFFL;
        if (rowMask == 0L) {
          raw[yWord | z] = fillerWord;
        } else if (rowMask == 0xFFFFL) {
          int r = yOffset | (z << 4);
          raw[yWord | z] = (remap[indices[r]] & 0xFL)
            | ((remap[indices[r + 1]] & 0xFL) << 4)
            | ((remap[indices[r + 2]] & 0xFL) << 8)
            | ((remap[indices[r + 3]] & 0xFL) << 12)
            | ((remap[indices[r + 4]] & 0xFL) << 16)
            | ((remap[indices[r + 5]] & 0xFL) << 20)
            | ((remap[indices[r + 6]] & 0xFL) << 24)
            | ((remap[indices[r + 7]] & 0xFL) << 28)
            | ((remap[indices[r + 8]] & 0xFL) << 32)
            | ((remap[indices[r + 9]] & 0xFL) << 36)
            | ((remap[indices[r + 10]] & 0xFL) << 40)
            | ((remap[indices[r + 11]] & 0xFL) << 44)
            | ((remap[indices[r + 12]] & 0xFL) << 48)
            | ((remap[indices[r + 13]] & 0xFL) << 52)
            | ((remap[indices[r + 14]] & 0xFL) << 56)
            | ((remap[indices[r + 15]] & 0xFL) << 60);
        } else {
          int r = yOffset | (z << 4);
          long word = 0L;
          for (int x = 0; x < 16; x++) {
            int mapped = ((rowMask >>> x) & 1L) != 0L ? remap[indices[r + x]] : fillerId;
            word |= (mapped & 0xFL) << (x << 2);
          }
          raw[yWord | z] = word;
        }
      }
    }
  }

  /**
   * Bulk-packs {@code values} directly into a {@link SimpleBitStorage}'s backing {@code long[]}
   * array, avoiding per-voxel divide/multiply overhead. Package-private for reuse and testing.
   */
  static void packBitStorage(BitStorage storage, int[] values) {
    if (!(storage instanceof SimpleBitStorage simple)) {
      for (int i = 0; i < values.length; i++) {
        storage.set(i, values[i]);
      }
      return;
    }
    int bits = simple.getBits();
    if (bits <= 0) {
      return;
    }
    long[] raw = simple.getRaw();
    int length = values.length;
    if (bits == 4) {
      int words = length >>> 4;
      for (int w = 0; w < words; w++) {
        int i = w << 4;
        raw[w] = (values[i] & 0xFL)
          | ((values[i + 1] & 0xFL) << 4)
          | ((values[i + 2] & 0xFL) << 8)
          | ((values[i + 3] & 0xFL) << 12)
          | ((values[i + 4] & 0xFL) << 16)
          | ((values[i + 5] & 0xFL) << 20)
          | ((values[i + 6] & 0xFL) << 24)
          | ((values[i + 7] & 0xFL) << 28)
          | ((values[i + 8] & 0xFL) << 32)
          | ((values[i + 9] & 0xFL) << 36)
          | ((values[i + 10] & 0xFL) << 40)
          | ((values[i + 11] & 0xFL) << 44)
          | ((values[i + 12] & 0xFL) << 48)
          | ((values[i + 13] & 0xFL) << 52)
          | ((values[i + 14] & 0xFL) << 56)
          | ((values[i + 15] & 0xFL) << 60);
      }
      int rem = words << 4;
      if (rem < length) {
        long word = 0L;
        for (int j = 0; rem + j < length; j++) {
          word |= (values[rem + j] & 0xFL) << (j << 2);
        }
        raw[words] = word;
      }
      return;
    }
    long mask = (1L << bits) - 1L;
    int valuesPerLong = 64 / bits;
    int idx = 0;
    int fullWords = length / valuesPerLong;
    for (int w = 0; w < fullWords; w++) {
      long word = 0L;
      int shift = 0;
      for (int j = 0; j < valuesPerLong; j++) {
        word |= ((long) values[idx++] & mask) << shift;
        shift += bits;
      }
      raw[w] = word;
    }
    if (idx < length) {
      long word = 0L;
      int shift = 0;
      while (idx < length) {
        word |= ((long) values[idx++] & mask) << shift;
        shift += bits;
      }
      raw[fullWords] = word;
    }
  }

  /**
   * Pure 3D bitboard flood-fill for exterior space. Package-private for direct unit testing.
   */
  static long[][] floodFillExterior(long[][] opaque, long[][] seeds, int height) {
    return floodFillExterior(opaque, seeds, 0, height);
  }

  static long[][] floodFillExterior(long[][] opaque, long[][] seeds, int floorY, int height) {
    return floodFillExterior(opaque, seeds, new long[height][4], floorY, height);
  }

  private static long[][] floodFillExterior(long[][] opaque, long[][] seeds, long[][] exterior, int floorY, int height) {
    for (int y = floorY; y < height; y++) {
      long[] ext = exterior[y];
      long[] sd = seeds[y];
      long[] op = opaque[y];
      ext[0] = sd[0] & ~op[0];
      ext[1] = sd[1] & ~op[1];
      ext[2] = sd[2] & ~op[2];
      ext[3] = sd[3] & ~op[3];
    }

    // Pass 1 (top-down): every layer becomes horizontally closed.
    boolean changed = false;
    for (int y = height - 1; y >= floorY; y--) {
      if (y + 1 < height) {
        changed |= mergeVertical(exterior[y], exterior[y + 1], opaque[y]);
      }
      changed |= expandHorizontal(exterior[y], opaque[y]);
    }
    if (!changed) {
      return exterior;
    }

    // Subsequent passes only re-expand layers that actually received new vertical seeds.
    while (changed) {
      changed = false;
      for (int y = floorY + 1; y < height; y++) {
        if (mergeVertical(exterior[y], exterior[y - 1], opaque[y])) {
          expandHorizontal(exterior[y], opaque[y]);
          changed = true;
        }
      }
      if (!changed) {
        break;
      }
      changed = false;
      for (int y = height - 2; y >= floorY; y--) {
        if (mergeVertical(exterior[y], exterior[y + 1], opaque[y])) {
          expandHorizontal(exterior[y], opaque[y]);
          changed = true;
        }
      }
    }
    return exterior;
  }

  /**
   * Computes which voxels must be kept verbatim: exterior voxels, 6-neighbor solid shell voxels
   * adjacent to exterior space, and conservative perimeter blocks above seamGuardMinY.
   */
  static long[][] computeKeepMask(long[][] exterior, int height, int seamGuardMinY) {
    return computeKeepMask(exterior, 0, height, seamGuardMinY);
  }

  static long[][] computeKeepMask(long[][] exterior, int floorY, int height, int seamGuardMinY) {
    return computeKeepMask(exterior, new long[height][4], floorY, height, seamGuardMinY);
  }

  private static long[][] computeKeepMask(long[][] exterior, long[][] keep, int floorY, int height, int seamGuardMinY) {
    for (int y = floorY; y < height; y++) {
      long[] cur = exterior[y];
      long w0 = cur[0];
      long w1 = cur[1];
      long w2 = cur[2];
      long w3 = cur[3];

      long k0 = w0 | ((w0 << 1) & NOT_X0) | ((w0 >>> 1) & NOT_X15) | (w0 << 16) | (w0 >>> 16) | (w1 << 48);
      long k1 = w1 | ((w1 << 1) & NOT_X0) | ((w1 >>> 1) & NOT_X15) | (w1 << 16) | (w0 >>> 48) | (w1 >>> 16) | (w2 << 48);
      long k2 = w2 | ((w2 << 1) & NOT_X0) | ((w2 >>> 1) & NOT_X15) | (w2 << 16) | (w1 >>> 48) | (w2 >>> 16) | (w3 << 48);
      long k3 = w3 | ((w3 << 1) & NOT_X0) | ((w3 >>> 1) & NOT_X15) | (w3 << 16) | (w2 >>> 48) | (w3 >>> 16);

      if (y + 1 < height) {
        long[] up = exterior[y + 1];
        k0 |= up[0];
        k1 |= up[1];
        k2 |= up[2];
        k3 |= up[3];
      } else {
        // Above highestSection (y == height) is pure air / open sky, so the entire top layer is exposed.
        k0 = -1L;
        k1 = -1L;
        k2 = -1L;
        k3 = -1L;
      }
      if (y > floorY) {
        long[] down = exterior[y - 1];
        k0 |= down[0];
        k1 |= down[1];
        k2 |= down[2];
        k3 |= down[3];
      }
      if (y >= seamGuardMinY) {
        k0 |= EDGE_MASK[0];
        k1 |= EDGE_MASK[1];
        k2 |= EDGE_MASK[2];
        k3 |= EDGE_MASK[3];
      }

      long[] dst = keep[y];
      dst[0] = k0;
      dst[1] = k1;
      dst[2] = k2;
      dst[3] = k3;
    }
    return keep;
  }

  private static boolean mergeVertical(long[] target, long[] neighbor, long[] opaque) {
    long t0 = target[0];
    long t1 = target[1];
    long t2 = target[2];
    long t3 = target[3];
    long n0 = t0 | (neighbor[0] & ~opaque[0]);
    long n1 = t1 | (neighbor[1] & ~opaque[1]);
    long n2 = t2 | (neighbor[2] & ~opaque[2]);
    long n3 = t3 | (neighbor[3] & ~opaque[3]);
    if (n0 == t0 && n1 == t1 && n2 == t2 && n3 == t3) {
      return false;
    }
    target[0] = n0;
    target[1] = n1;
    target[2] = n2;
    target[3] = n3;
    return true;
  }

  /**
   * Branchless SWAR Kogge-Stone prefix-fill along X within all four 16-bit rows of one word.
   */
  private static long saturateX(long w, long o) {
    long p = o & NOT_X0;
    long x = w;
    x |= (x << 1) & p;
    p &= p << 1;
    x |= (x << 2) & p;
    p &= p << 2;
    x |= (x << 4) & p;
    p &= p << 4;
    x |= (x << 8) & p;

    long q = o & NOT_X15;
    x |= (x >>> 1) & q;
    q &= q >>> 1;
    x |= (x >>> 2) & q;
    q &= q >>> 2;
    x |= (x >>> 4) & q;
    q &= q >>> 4;
    x |= (x >>> 8) & q;
    return x;
  }

  private static boolean expandHorizontal(long[] layer, long[] opaque) {
    long s0 = layer[0];
    long s1 = layer[1];
    long s2 = layer[2];
    long s3 = layer[3];
    if ((s0 | s1 | s2 | s3) == 0L) {
      return false;
    }
    long o0 = ~opaque[0];
    long o1 = ~opaque[1];
    long o2 = ~opaque[2];
    long o3 = ~opaque[3];
    if (s0 == o0 && s1 == o1 && s2 == o2 && s3 == o3) {
      return false;
    }
    if ((o0 & o1 & o2 & o3) == -1L) {
      layer[0] = -1L;
      layer[1] = -1L;
      layer[2] = -1L;
      layer[3] = -1L;
      return true;
    }
    long w0 = saturateX(s0, o0);
    long w1 = saturateX(s1, o1);
    long w2 = saturateX(s2, o2);
    long w3 = saturateX(s3, o3);
    while (true) {
      long n0 = (w0 | (w0 << 16) | (w0 >>> 16) | (w1 << 48)) & o0;
      long n1 = (w1 | (w1 << 16) | (w0 >>> 48) | (w1 >>> 16) | (w2 << 48)) & o1;
      long n2 = (w2 | (w2 << 16) | (w1 >>> 48) | (w2 >>> 16) | (w3 << 48)) & o2;
      long n3 = (w3 | (w3 << 16) | (w2 >>> 48) | (w3 >>> 16)) & o3;
      if (n0 == w0 && n1 == w1 && n2 == w2 && n3 == w3) {
        break;
      }
      w0 = n0 != w0 ? saturateX(n0, o0) : w0;
      w1 = n1 != w1 ? saturateX(n1, o1) : w1;
      w2 = n2 != w2 ? saturateX(n2, o2) : w2;
      w3 = n3 != w3 ? saturateX(n3, o3) : w3;
    }
    if (w0 == s0 && w1 == s1 && w2 == s2 && w3 == s3) {
      return false;
    }
    layer[0] = w0;
    layer[1] = w1;
    layer[2] = w2;
    layer[3] = w3;
    return true;
  }

  private static final class Scratch {
    long[][] opaque = new long[384][4];
    long[][] seeds = new long[384][4];
    long[][] exterior = new long[384][4];
    long[][] keep = new long[384][4];
    int[][] unpacked = new int[24][4096];
    boolean[] hasUnpacked = new boolean[24];
    boolean[] hasSkyBelow = new boolean[24];
    boolean[] fullyUnified = new boolean[24];
    int[] indices = new int[4096];
    int[] remapped = new int[4096];
    long[] opaqueBit = new long[257];
    int[] freq = new int[257];
    int[] order = new int[257];
    int[] remap = new int[257];

    void ensureCapacity(int height, int sectionCount) {
      if (this.opaque.length < height) {
        this.opaque = new long[height][4];
        this.seeds = new long[height][4];
        this.exterior = new long[height][4];
        this.keep = new long[height][4];
      }
      if (this.unpacked.length < sectionCount) {
        int[][] next = new int[sectionCount][];
        System.arraycopy(this.unpacked, 0, next, 0, this.unpacked.length);
        for (int i = this.unpacked.length; i < sectionCount; i++) {
          next[i] = new int[4096];
        }
        this.unpacked = next;
        this.hasUnpacked = new boolean[sectionCount];
        this.hasSkyBelow = new boolean[sectionCount];
        this.fullyUnified = new boolean[sectionCount];
      }
    }

    long[] ensureOpaqueBit(int size) {
      if (this.opaqueBit.length < size) {
        this.opaqueBit = new long[size];
      }
      return this.opaqueBit;
    }

    int[] ensureFreq(int size) {
      if (this.freq.length < size) {
        this.freq = new int[size];
      }
      return this.freq;
    }

    int[] ensureOrder(int size) {
      if (this.order.length < size) {
        this.order = new int[size];
      }
      return this.order;
    }

    int[] ensureRemap(int size) {
      if (this.remap.length < size) {
        this.remap = new int[size];
      }
      return this.remap;
    }
  }

  static final class Result {
    static final Result NONE = new Result(null, 0, 0, 0, false, Integer.MAX_VALUE);

    private final long[][] keep;
    private final int minY;
    private final int floorY;
    private final int height;
    private final boolean modified;
    private final int surfaceMaxY;

    private Result(long[][] keep, int minY, int floorY, int height, boolean modified, int surfaceMaxY) {
      this.keep = keep;
      this.minY = minY;
      this.floorY = floorY;
      this.height = height;
      this.modified = modified;
      this.surfaceMaxY = surfaceMaxY;
    }

    boolean modified() {
      return this.modified;
    }

    int surfaceMaxY() {
      return this.surfaceMaxY;
    }

    boolean keepBlock(int x, int y, int z) {
      if (this.keep == null) {
        return true;
      }
      int localY = y - this.minY;
      if (localY < 0 || localY >= this.height) {
        return true;
      }
      if (localY < this.floorY) {
        return false;
      }
      int lx = x & 15;
      int lz = z & 15;
      int w = lz >>> 2;
      int bit = ((lz & 3) << 4) | lx;
      return ((this.keep[localY][w] >>> bit) & 1L) != 0L;
    }
  }
}
