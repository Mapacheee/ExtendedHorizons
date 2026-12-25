package me.mapacheee.extendedhorizons.chunk;

import me.mapacheee.extendedhorizons.compat.BiomeAccess;
import me.mapacheee.extendedhorizons.compat.BlockEntityAccess;
import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.google.common.collect.MapMaker;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

final class ChunkCodec {

  private static final int MAX_PACKET_BYTES = 8 * 1024 * 1024;
  private static final int STARLIGHT_STATE_NULL = 0;
  private static final int STARLIGHT_STATE_UNINIT = 1;
  private static final int STARLIGHT_STATE_INIT = 2;
  private static final int STARLIGHT_STATE_HIDDEN = 3;
  private static final long HASH_C1 = 0x87c37b91114253d5L;
  private static final long HASH_C2 = 0x4cf5ad432745937fL;
  private static final DataLayer EMPTY_LIGHT = new DataLayer();
  private static final Map<ServerLevel, EmptyTemplate> EMPTY_TEMPLATES = new MapMaker().weakKeys().makeMap();
  private static final ChunkPacketFactory CHUNK_PACKET_FACTORY = resolveChunkPacketFactory();

  private ChunkCodec() {
  }

  record EntityRecord(BlockPos pos, BlockEntityType<?> type, CompoundTag updateTag) {
  }

  record LoadedSnapshot(int x, int z, LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heights,
    List<EntityRecord> entities, DataLayer[] skyLight, DataLayer[] blockLight, boolean strippedContainers) {
  }

  static boolean needsAsyncEncode(ServerLevel level, ChunkMask mask, boolean surfaceShell) {
    return mask != null || (surfaceShell && ChunkShell.supported(level));
  }

  static ChunkData tryEmptyLoaded(ServerLevel level, ChunkAccess chunk, boolean updates) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    LevelChunkSection[] sections = chunk.getSections();
    Holder<Biome> biome = uniformAirBiome(sections);
    if (biome == null || !chunk.getBlockEntitiesPos().isEmpty()) {
      return null;
    }
    var pos = chunk.getPos();
    int chunkX = PacketAccess.x(pos);
    int chunkZ = PacketAccess.z(pos);
    var lightEngine = level.getChunkSource().getLightEngine();
    int minSection = level.getMinSectionY();
    int count = level.getSectionsCount();
    var skyListener = level.dimensionType().hasSkyLight() ? lightEngine.getLayerListener(LightLayer.SKY) : null;
    var blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
    DataLayer[] skyLight = new DataLayer[count + 2];
    DataLayer[] blockLight = new DataLayer[count + 2];
    for (int i = -1; i <= count; i++) {
      SectionPos sectionPos = SectionPos.of(chunkX, minSection + i, chunkZ);
      blockLight[i + 1] = blockListener.getDataLayerData(sectionPos);
      if (skyListener != null) {
        skyLight[i + 1] = skyListener.getDataLayerData(sectionPos);
      }
    }
    return tryEmptyFromLayers(level, chunkX, chunkZ, sections, biome, skyLight, blockLight, updates);
  }

  // Snapshot the live chunk on its owning thread before handing off to a worker.
  static LoadedSnapshot captureLoaded(ServerLevel level, ChunkAccess chunk, ChunkMask mask, boolean stripContainers) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    LevelChunkSection[] liveSections = chunk.getSections();
    LevelChunkSection[] sections = new LevelChunkSection[liveSections.length];
    for (int i = 0; i < liveSections.length; i++) {
      sections[i] = liveSections[i].copy();
    }
    var pos = chunk.getPos();
    int chunkX = PacketAccess.x(pos);
    int chunkZ = PacketAccess.z(pos);
    var lightEngine = level.getChunkSource().getLightEngine();
    int minSection = level.getMinSectionY();
    DataLayer[] skyLight = new DataLayer[sections.length + 2];
    DataLayer[] blockLight = new DataLayer[sections.length + 2];
    var skyListener = level.dimensionType().hasSkyLight() ? lightEngine.getLayerListener(LightLayer.SKY) : null;
    var blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
    for (int i = -1; i <= sections.length; i++) {
      SectionPos sectionPos = SectionPos.of(chunkX, minSection + i, chunkZ);
      if (skyListener != null) {
        DataLayer sky = skyListener.getDataLayerData(sectionPos);
        skyLight[i + 1] = sky == null ? null : (sky.isEmpty() ? EMPTY_LIGHT : sky.copy());
      }
      DataLayer block = blockListener.getDataLayerData(sectionPos);
      blockLight[i + 1] = block == null ? null : (block.isEmpty() ? EMPTY_LIGHT : block.copy());
    }
    boolean strippedContainers = false;
    List<EntityRecord> entities = new ArrayList<>();
    for (BlockEntity entity : chunk.blockEntities.values()) {
      if (stripContainers && ChunkShell.isNonRenderedContainer(entity.getType())) {
        strippedContainers = true;
        continue;
      }
      BlockPos blockPos = entity.getBlockPos();
      var state = chunk.getBlockState(blockPos);
      if ((mask != null && mask.test(state, blockPos.getY())) || !entity.isValidBlockState(state)) {
        continue;
      }
      CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
      entities.add(new EntityRecord(blockPos.immutable(), entity.getType(), update.isEmpty() ? null : update.copy()));
    }
    if (!(chunk instanceof LevelChunk)) {
      for (BlockPos blockPos : chunk.getBlockEntitiesPos()) {
        if (chunk.blockEntities.containsKey(blockPos)) {
          continue;
        }
        CompoundTag tag = chunk.getBlockEntityNbt(blockPos);
        if (tag == null) {
          continue;
        }
        if (stripContainers && ChunkShell.isNonRenderedContainerId(tag.getStringOr("id", ""))) {
          strippedContainers = true;
          continue;
        }
        var state = chunk.getBlockState(blockPos);
        if (!state.hasBlockEntity() || (mask != null && mask.test(state, blockPos.getY()))) {
          continue;
        }
        BlockEntity entity = BlockEntityAccess.load(blockPos, state, tag, level.registryAccess());
        if (entity != null && entity.isValidBlockState(state)) {
          if (stripContainers && ChunkShell.isNonRenderedContainer(entity.getType())) {
            strippedContainers = true;
            continue;
          }
          CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
          entities.add(new EntityRecord(blockPos.immutable(), entity.getType(), update.isEmpty() ? null : update));
        }
      }
    }
    Map<Heightmap.Types, long[]> heights = new EnumMap<>(Heightmap.Types.class);
    for (var entry : chunk.getHeightmaps()) {
      if (entry.getKey().sendToClient()) {
        heights.put(entry.getKey(), entry.getValue().getRawData().clone());
      }
    }
    return new LoadedSnapshot(chunkX, chunkZ, sections, heights, entities, skyLight, blockLight, strippedContainers);
  }

  static ChunkData encodeLoaded(ServerLevel level, LoadedSnapshot snapshot, ChunkMask mask,
    boolean surfaceShell, boolean updates) {
    ChunkShell.Result shellResult = surfaceShell
      ? ChunkShell.apply(level, snapshot.sections(), snapshot.skyLight(), snapshot.blockLight())
      : ChunkShell.Result.NONE;
    if (mask != null) {
      mask.apply(level, snapshot.sections());
    }
    List<EntityRecord> entities = snapshot.entities();
    if (shellResult != ChunkShell.Result.NONE && !entities.isEmpty()) {
      entities = entities.stream()
        .filter(entity -> shellResult.keepBlock(entity.pos().getX(), entity.pos().getY(), entity.pos().getZ()))
        .toList();
    }
    boolean modified = shellResult.modified() || mask != null || snapshot.strippedContainers();
    return encode(level, snapshot.x(), snapshot.z(), snapshot.sections(), snapshot.heights(), entities,
      output -> writeLight(output, snapshot.skyLight(), snapshot.blockLight()), updates, modified, shellResult.surfaceMaxY());
  }

  static ChunkData loadedDirect(ServerLevel level, LevelChunk chunk, boolean updates) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    var lightEngine = level.getChunkSource().getLightEngine();
    var packet = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null, false);
    if (!updates) {
      var readBuf = PacketAccess.chunkData(packet).getReadBuffer();
      int sectionBytes;
      try {
        sectionBytes = readBuf.readableBytes();
      } finally {
        readBuf.release();
      }
      var light = PacketAccess.lightData(packet);
      int estimatedLight = PacketAccess.lightSectionCount(light) * 2050 + 64;
      int estimatedBytes = sectionBytes + estimatedLight + 512;
      if (estimatedBytes <= MAX_PACKET_BYTES / 2 && chunk.blockEntities.size() <= 512) {
        return new ChunkData(packet, estimatedBytes);
      }
      ByteBuf measureBuffer = PooledByteBufAllocator.DEFAULT.directBuffer(Math.min(MAX_PACKET_BYTES, estimatedBytes + 4096), MAX_PACKET_BYTES * 2);
      try {
        var output = new RegistryFriendlyByteBuf(measureBuffer, level.registryAccess());
        ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
        int exactBytes = output.writerIndex();
        if (exactBytes > MAX_PACKET_BYTES) {
          throw new IllegalStateException("Chunk packet exceeds " + MAX_PACKET_BYTES + " bytes");
        }
        return new ChunkData(packet, exactBytes);
      } finally {
        measureBuffer.release();
      }
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(4096, MAX_PACKET_BYTES * 2);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
      int bytes = output.writerIndex();
      if (bytes > MAX_PACKET_BYTES) {
        throw new IllegalStateException("Chunk packet exceeds " + MAX_PACKET_BYTES + " bytes");
      }
      if (!packet.getExtraPackets().isEmpty()) {
        return new ChunkData(packet, bytes);
      }
      LightPacketAccess.write(output, PacketAccess.lightData(packet));
      int lightBytes = output.writerIndex() - bytes;
      return snapshot(packet, buffer, bytes - lightBytes, bytes, false, Integer.MAX_VALUE);
    } finally {
      buffer.release();
    }
  }

  enum DiskIssue { VERSION, POSITION, INCOMPLETE, LIGHT, RETROGEN_LIGHT, SIZE }

  record DiskResult(ChunkData data, DiskIssue issue) {
    DiskResult(DiskIssue issue) {
      this(null, issue);
    }
  }

  static DiskResult disk(ServerLevel level, int x, int z, CompoundTag tag, ChunkMask mask,
    boolean surfaceShell, boolean stripContainers, boolean updates) {
    int version = tag.getIntOr("DataVersion", -1);
    int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
    if (version < 0 || version > currentVersion) {
      return new DiskResult(DiskIssue.VERSION);
    }
    if (version != currentVersion) {
      tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag.copy());
    }
    // Older saves store their coordinates under Level until the data fixer upgrades them.
    if (tag.getIntOr("xPos", Integer.MIN_VALUE) != x || tag.getIntOr("zPos", Integer.MIN_VALUE) != z) {
      return new DiskResult(DiskIssue.POSITION);
    }
    boolean biomeRetrogen = isBiomeOnlyRetrogen(tag);
    SerializableChunkData data = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
    if (data == null || (!biomeRetrogen && !data.chunkStatus().isOrAfter(ChunkStatus.LIGHT))) {
      return new DiskResult(DiskIssue.INCOMPLETE);
    }
    boolean vanillaLight = !tag.contains(SaveUtil.STARLIGHT_VERSION_TAG) && tag.getBooleanOr("isLightOn", false);
    if (!hasValidDiskLight(tag, data.lightCorrect(), biomeRetrogen || data.chunkStatus() == ChunkStatus.FULL)) {
      return new DiskResult(biomeRetrogen ? DiskIssue.RETROGEN_LIGHT : DiskIssue.LIGHT);
    }
    int count = level.getSectionsCount();
    int minSection = level.getMinSectionY();
    LevelChunkSection[] sections = new LevelChunkSection[count];
    DataLayer[] blockLight = new DataLayer[count + 2];
    DataLayer[] skyLight = new DataLayer[count + 2];
    for (var section : data.sectionData()) {
      int index = section.y() - minSection;
      if (index >= 0 && index < count) {
        sections[index] = biomeRetrogen
          ? BiomeAccess.withSavedNoiseBiomes(level.palettedContainerFactory(), data, section.chunkSection(), section.y())
          : section.chunkSection();
      }
      int lightIndex = index + 1;
      if (lightIndex >= 0 && lightIndex < blockLight.length) {
        StarlightSectionData state = (StarlightSectionData) (Object) section;
        blockLight[lightIndex] = vanillaLight ? section.blockLight() : light(section.blockLight(), state.starlight$getBlockLightState());
        if (level.dimensionType().hasSkyLight()) {
          skyLight[lightIndex] = vanillaLight ? section.skyLight() : light(section.skyLight(), state.starlight$getSkyLightState());
        }
      }
    }
    LevelChunkSection empty = null;
    for (int i = 0; i < count; i++) {
      if (sections[i] == null) {
        if (empty == null) {
          empty = new LevelChunkSection(level.palettedContainerFactory());
        }
        sections[i] = empty;
      }
    }
    if (!biomeRetrogen && data.blockEntities().isEmpty()) {
      Holder<Biome> biome = uniformAirBiome(sections);
      if (biome != null) {
        ChunkData emptyChunk = tryEmptyFromLayers(level, x, z, sections, biome, skyLight, blockLight, updates);
        if (emptyChunk != null) {
          return new DiskResult(emptyChunk, null);
        }
      }
    }
    ChunkShell.Result shellResult = surfaceShell ? ChunkShell.apply(level, sections, skyLight, blockLight) : ChunkShell.Result.NONE;
    if (mask != null) {
      mask.apply(level, sections);
    }
    boolean[] stripped = new boolean[1];
    List<EntityRecord> entities = diskBlockEntities(level, data, sections, shellResult, stripContainers, stripped);
    boolean modified = biomeRetrogen || shellResult.modified() || mask != null || stripped[0];
    ChunkData chunk = encode(level, x, z, sections, data.heightmaps(), entities,
      output -> writeLight(output, skyLight, blockLight), updates, modified, shellResult.surfaceMaxY());
    return new DiskResult(chunk, chunk == null ? DiskIssue.SIZE : null);
  }

  static boolean isBiomeOnlyRetrogen(CompoundTag tag) {
    // 26.4 moves saved biomes to noise_biomes and queues a biome pass even on finished chunks.
    // If the saved light is valid, we can send those palettes without a server-side load.
    if (!tag.getStringOr("status", "").equals("minecraft:noise_biomes")) {
      return false;
    }
    var retrogen = tag.getCompound("retrogen").orElse(null);
    if (retrogen == null || retrogen.getBooleanOr("has_below_zero_retrogen", false)
      || !retrogen.getStringOr("target_status", "").equals("minecraft:full")) {
      return false;
    }
    var statuses = retrogen.getListOrEmpty("statuses_to_rerun");
    return statuses.size() == 1 && statuses.getString(0).orElse("").equals("minecraft:biomes");
  }

  static boolean hasValidDiskLight(CompoundTag tag, boolean lightCorrect, boolean fullChunk) {
    if (tag.contains(SaveUtil.STARLIGHT_VERSION_TAG)) {
      return hasCompatibleStarlight(tag, SaveUtil.getLightVersion(), fullChunk);
    }
    return lightCorrect || tag.getBooleanOr("isLightOn", false);
  }

  static boolean hasCompatibleStarlight(CompoundTag tag, int runtimeVersion, boolean fullChunk) {
    int version = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
    // Version 11 can still decode version 10's saved section light for full client snapshots.
    boolean migratedFullChunk = version == 10 && runtimeVersion == 11 && fullChunk;
    return (version == runtimeVersion || migratedFullChunk) && tag.get("isLightOn") instanceof ByteTag;
  }

  private record EmptyTemplate(EmptyLayout layout, ClientboundLevelChunkPacketData chunkData, ClientboundLightUpdatePacketData lightData,
    byte[] payloadSuffix, int bytes, ChunkData.Signature signature) {
  }

  private static Holder<Biome> uniformAirBiome(LevelChunkSection[] sections) {
    Holder<Biome> biome = null;
    for (LevelChunkSection section : sections) {
      if (section == null || !section.hasOnlyAir() || section.getStates().bitsPerEntry() != 0
        || !section.getBlockState(0, 0, 0).is(Blocks.AIR) || section.getBiomes().bitsPerEntry() != 0) {
        return null;
      }
      Holder<Biome> current = section.getBiomes().get(0, 0, 0);
      if (biome != null && !biome.equals(current)) {
        return null;
      }
      biome = current;
    }
    return biome;
  }

  private static boolean isFullLight(DataLayer layer) {
    byte[] data = layer.getData();
    if (data.length != 2048) {
      return false;
    }
    for (byte value : data) {
      if (value != (byte) 0xFF) {
        return false;
      }
    }
    return true;
  }

  // A missing light layer, an explicit zero and full skylight have different
  // meanings to the client. Never extend one lit section across the whole void.
  record EmptyLayout(Holder<Biome> biome, long fullSky, long emptySky, long emptyBlock) {
  }

  static EmptyLayout emptyLayout(Holder<Biome> biome, DataLayer[] skyLight, DataLayer[] blockLight) {
    if (skyLight.length != blockLight.length || skyLight.length > Long.SIZE) {
      return null;
    }
    long fullSky = 0, emptySky = 0, emptyBlock = 0;
    for (int i = 0; i < skyLight.length; i++) {
      if (blockLight[i] != null) {
        if (!blockLight[i].isEmpty()) {
          return null;
        }
        emptyBlock |= 1L << i;
      }
      DataLayer sky = skyLight[i];
      if (sky == null) {
        continue;
      }
      if (sky.isEmpty()) {
        emptySky |= 1L << i;
      } else if (isFullLight(sky)) {
        fullSky |= 1L << i;
      } else {
        return null;
      }
    }
    return new EmptyLayout(biome, fullSky, emptySky, emptyBlock);
  }

  private static ChunkData tryEmptyFromLayers(ServerLevel level, int x, int z, LevelChunkSection[] sections,
    Holder<Biome> biome, DataLayer[] skyLight, DataLayer[] blockLight, boolean updates) {
    EmptyLayout layout = emptyLayout(biome, skyLight, blockLight);
    if (layout == null) {
      return null;
    }
    // Bound the cache to one common layout per world. Encode all other chunks normally.
    EmptyTemplate template = EMPTY_TEMPLATES.computeIfAbsent(level, ignored -> {
      ChunkData built = encode(level, 0, 0, sections, Map.of(), List.of(),
        output -> writeLight(output, skyLight, blockLight), true, false, Integer.MIN_VALUE);
      byte[] suffix = CHUNK_PACKET_FACTORY != null ? null : encodePayloadSuffix(level, built.packet());
      return new EmptyTemplate(layout, PacketAccess.chunkData(built.packet()), PacketAccess.lightData(built.packet()),
        suffix, built.bytes(), built.signature());
    });
    if (!template.layout().equals(layout)) {
      return null;
    }
    var packet = CHUNK_PACKET_FACTORY != null
      ? CHUNK_PACKET_FACTORY.create(x, z, template.chunkData(), template.lightData())
      : decodeWithCoordinates(level, x, z, template.payloadSuffix());
    packet.setReady(true);
    if (!updates) {
      return new ChunkData(packet, template.bytes(), null, null, null, false, Integer.MIN_VALUE);
    }
    return new ChunkData(packet, template.bytes(), null, template.signature(),
      LightPacketAccess.packet(x, z, template.lightData()), false, Integer.MIN_VALUE);
  }

  private static byte[] encodePayloadSuffix(ServerLevel level, ClientboundLevelChunkWithLightPacket packet) {
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(1024, MAX_PACKET_BYTES);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
      int suffixLength = output.writerIndex() - 8;
      byte[] suffix = new byte[suffixLength];
      output.getBytes(8, suffix);
      return suffix;
    } finally {
      buffer.release();
    }
  }

  private static ClientboundLevelChunkWithLightPacket decodeWithCoordinates(ServerLevel level, int x, int z, byte[] suffix) {
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(8 + suffix.length, MAX_PACKET_BYTES);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      output.writeInt(x);
      output.writeInt(z);
      output.writeBytes(suffix);
      return ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(output);
    } finally {
      buffer.release();
    }
  }

  private static ChunkPacketFactory resolveChunkPacketFactory() {
    var lookup = MethodHandles.lookup();
    try {
      MethodType ctorType = MethodType.methodType(void.class, int.class, int.class,
        ClientboundLevelChunkPacketData.class, ClientboundLightUpdatePacketData.class);
      MethodHandle target = lookup.findConstructor(ClientboundLevelChunkWithLightPacket.class, ctorType);
      MethodType invoked = ctorType.changeReturnType(ClientboundLevelChunkWithLightPacket.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(ChunkPacketFactory.class),
        invoked,
        target,
        invoked
      );
      return (ChunkPacketFactory) site.getTarget().invokeExact();
    } catch (Throwable ignored) {
      return null;
    }
  }

  @FunctionalInterface
  private interface ChunkPacketFactory {
    ClientboundLevelChunkWithLightPacket create(int x, int z, ClientboundLevelChunkPacketData chunkData,
      ClientboundLightUpdatePacketData lightData);
  }

  private static ChunkData encode(ServerLevel level, int x, int z, LevelChunkSection[] sections,
    Map<Heightmap.Types, long[]> heights, List<EntityRecord> entities, Consumer<RegistryFriendlyByteBuf> writeLight,
    boolean updates, boolean modified, int surfaceMaxY) {
    int sectionBytes = 0;
    for (LevelChunkSection section : sections) {
      sectionBytes += section.getSerializedSize();
    }
    if (sectionBytes > 2 * 1024 * 1024) {
      return null;
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(Math.min(MAX_PACKET_BYTES, sectionBytes + 16384), MAX_PACKET_BYTES);
    try {
      RegistryFriendlyByteBuf output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      output.writeInt(x);
      output.writeInt(z);
      writeHeightmaps(output, level, sections, heights);
      output.writeVarInt(sectionBytes);
      for (int i = 0; i < sections.length; i++) {
        sections[i].write(output, null, i);
      }
      writeBlockEntities(output, entities);
      int lightStart = output.writerIndex();
      writeLight.accept(output);
      int bytes = buffer.readableBytes();
      var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(output);
      if (output.isReadable()) {
        throw new IllegalStateException("Chunk packet has " + output.readableBytes() + " trailing bytes of " + bytes);
      }
      packet.setReady(true);
      return updates ? snapshot(packet, buffer, lightStart, bytes, modified, surfaceMaxY)
        : new ChunkData(packet, bytes, null, null, null, modified, surfaceMaxY);
    } finally {
      buffer.release();
    }
  }

  private static ChunkData snapshot(ClientboundLevelChunkWithLightPacket packet, ByteBuf buffer, int lightStart, int bytes,
    boolean modified, int surfaceMaxY) {
    int lightBytes = bytes - lightStart;
    var signature = signature(buffer, lightStart, lightBytes);
    long key = PacketAccess.chunkKey(packet);
    return new ChunkData(packet, bytes, null, signature,
      LightPacketAccess.packet(ChunkPos.getX(key), ChunkPos.getZ(key), PacketAccess.lightData(packet)),
      modified, surfaceMaxY);
  }

  private static ChunkData.Signature signature(ByteBuf buffer, int lightStart, int lightBytes) {
    // Compute 128-bit MurmurHash3 directly over the ByteBuf without allocations or SHA-256 overhead.
    long t1 = 0L;
    long t2 = 0L;
    int tBlocks = lightStart >>> 4;
    for (int i = 0; i < tBlocks; i++) {
      int idx = i << 4;
      long k1 = buffer.getLongLE(idx);
      long k2 = buffer.getLongLE(idx + 8);
      k1 *= HASH_C1;
      k1 = Long.rotateLeft(k1, 31);
      k1 *= HASH_C2;
      t1 ^= k1;
      t1 = Long.rotateLeft(t1, 27);
      t1 += t2;
      t1 = t1 * 5 + 0x52dce729L;

      k2 *= HASH_C2;
      k2 = Long.rotateLeft(k2, 33);
      k2 *= HASH_C1;
      t2 ^= k2;
      t2 = Long.rotateLeft(t2, 31);
      t2 += t1;
      t2 = t2 * 5 + 0x38495ab5L;
    }
    int tTail = tBlocks << 4;
    long tk1 = 0L;
    long tk2 = 0L;
    switch (lightStart & 15) {
      case 15: tk2 ^= ((long) buffer.getByte(tTail + 14) & 0xffL) << 48;
      case 14: tk2 ^= ((long) buffer.getByte(tTail + 13) & 0xffL) << 40;
      case 13: tk2 ^= ((long) buffer.getByte(tTail + 12) & 0xffL) << 32;
      case 12: tk2 ^= ((long) buffer.getByte(tTail + 11) & 0xffL) << 24;
      case 11: tk2 ^= ((long) buffer.getByte(tTail + 10) & 0xffL) << 16;
      case 10: tk2 ^= ((long) buffer.getByte(tTail + 9) & 0xffL) << 8;
      case 9:  tk2 ^= ((long) buffer.getByte(tTail + 8) & 0xffL);
               tk2 *= HASH_C2;
               tk2 = Long.rotateLeft(tk2, 33);
               tk2 *= HASH_C1;
               t2 ^= tk2;
      case 8:  tk1 ^= ((long) buffer.getByte(tTail + 7) & 0xffL) << 56;
      case 7:  tk1 ^= ((long) buffer.getByte(tTail + 6) & 0xffL) << 48;
      case 6:  tk1 ^= ((long) buffer.getByte(tTail + 5) & 0xffL) << 40;
      case 5:  tk1 ^= ((long) buffer.getByte(tTail + 4) & 0xffL) << 32;
      case 4:  tk1 ^= ((long) buffer.getByte(tTail + 3) & 0xffL) << 24;
      case 3:  tk1 ^= ((long) buffer.getByte(tTail + 2) & 0xffL) << 16;
      case 2:  tk1 ^= ((long) buffer.getByte(tTail + 1) & 0xffL) << 8;
      case 1:  tk1 ^= ((long) buffer.getByte(tTail) & 0xffL);
               tk1 *= HASH_C1;
               tk1 = Long.rotateLeft(tk1, 31);
               tk1 *= HASH_C2;
               t1 ^= tk1;
    }
    t1 ^= lightStart;
    t2 ^= lightStart;
    t1 += t2;
    t2 += t1;
    t1 = fmix64(t1);
    t2 = fmix64(t2);
    t1 += t2;
    t2 += t1;

    long l1 = 0L;
    long l2 = 0L;
    int lBlocks = lightBytes >>> 4;
    for (int i = 0; i < lBlocks; i++) {
      int idx = lightStart + (i << 4);
      long k1 = buffer.getLongLE(idx);
      long k2 = buffer.getLongLE(idx + 8);
      k1 *= HASH_C1;
      k1 = Long.rotateLeft(k1, 31);
      k1 *= HASH_C2;
      l1 ^= k1;
      l1 = Long.rotateLeft(l1, 27);
      l1 += l2;
      l1 = l1 * 5 + 0x52dce729L;

      k2 *= HASH_C2;
      k2 = Long.rotateLeft(k2, 33);
      k2 *= HASH_C1;
      l2 ^= k2;
      l2 = Long.rotateLeft(l2, 31);
      l2 += l1;
      l2 = l2 * 5 + 0x38495ab5L;
    }
    int lTail = lightStart + (lBlocks << 4);
    long lk1 = 0L;
    long lk2 = 0L;
    switch (lightBytes & 15) {
      case 15: lk2 ^= ((long) buffer.getByte(lTail + 14) & 0xffL) << 48;
      case 14: lk2 ^= ((long) buffer.getByte(lTail + 13) & 0xffL) << 40;
      case 13: lk2 ^= ((long) buffer.getByte(lTail + 12) & 0xffL) << 32;
      case 12: lk2 ^= ((long) buffer.getByte(lTail + 11) & 0xffL) << 24;
      case 11: lk2 ^= ((long) buffer.getByte(lTail + 10) & 0xffL) << 16;
      case 10: lk2 ^= ((long) buffer.getByte(lTail + 9) & 0xffL) << 8;
      case 9:  lk2 ^= ((long) buffer.getByte(lTail + 8) & 0xffL);
               lk2 *= HASH_C2;
               lk2 = Long.rotateLeft(lk2, 33);
               lk2 *= HASH_C1;
               l2 ^= lk2;
      case 8:  lk1 ^= ((long) buffer.getByte(lTail + 7) & 0xffL) << 56;
      case 7:  lk1 ^= ((long) buffer.getByte(lTail + 6) & 0xffL) << 48;
      case 6:  lk1 ^= ((long) buffer.getByte(lTail + 5) & 0xffL) << 40;
      case 5:  lk1 ^= ((long) buffer.getByte(lTail + 4) & 0xffL) << 32;
      case 4:  lk1 ^= ((long) buffer.getByte(lTail + 3) & 0xffL) << 24;
      case 3:  lk1 ^= ((long) buffer.getByte(lTail + 2) & 0xffL) << 16;
      case 2:  lk1 ^= ((long) buffer.getByte(lTail + 1) & 0xffL) << 8;
      case 1:  lk1 ^= ((long) buffer.getByte(lTail) & 0xffL);
               lk1 *= HASH_C1;
               lk1 = Long.rotateLeft(lk1, 31);
               lk1 *= HASH_C2;
               l1 ^= lk1;
    }
    l1 ^= lightBytes;
    l2 ^= lightBytes;
    l1 += l2;
    l2 += l1;
    l1 = fmix64(l1);
    l2 = fmix64(l2);
    l1 += l2;
    l2 += l1;

    return new ChunkData.Signature(t1, t2, l1, l2, lightBytes);
  }

  private static long fmix64(long k) {
    k ^= k >>> 33;
    k *= 0xff51afd7ed558ccdL;
    k ^= k >>> 33;
    k *= 0xc4ceb9fe1a85ec53L;
    k ^= k >>> 33;
    return k;
  }

  private static DataLayer light(DataLayer data, int state) {
    return switch (state) {
      case STARLIGHT_STATE_NULL, STARLIGHT_STATE_HIDDEN -> null;
      case STARLIGHT_STATE_UNINIT -> EMPTY_LIGHT;
      case STARLIGHT_STATE_INIT -> data != null ? data
        : new SWMRNibbleArray(null, state).toVanillaNibble();
      default -> state < 0 ? null : new SWMRNibbleArray(data == null ? null : data.getData(), state).toVanillaNibble();
    };
  }

  private static void writeHeightmaps(RegistryFriendlyByteBuf output, ServerLevel level,
    LevelChunkSection[] sections, Map<Heightmap.Types, long[]> stored) {
    Map<Heightmap.Types, long[]> maps = new EnumMap<>(Heightmap.Types.class);
    int bits = Mth.ceillog2(level.getHeight() + 1);
    int expectedLength = (256 + (64 / bits) - 1) / (64 / bits);
    for (Heightmap.Types type : Heightmap.Types.values()) {
      if (!type.sendToClient()) {
        continue;
      }
      long[] heights = stored.get(type);
      if (heights == null || heights.length != expectedLength) {
        SimpleBitStorage rebuilt = new SimpleBitStorage(bits, 256);
        int top = sections.length - 1;
        while (top >= 0 && sections[top].hasOnlyAir()) {
          top--;
        }
        for (int z = 0; top >= 0 && z < 16; z++) {
          for (int x = 0; x < 16; x++) {
            for (int s = top; s >= 0; s--) {
              if (sections[s].hasOnlyAir()) {
                continue;
              }
              int y = 15;
              while (y >= 0 && !type.isOpaque().test(sections[s].getBlockState(x, y, z))) {
                y--;
              }
              if (y >= 0) {
                rebuilt.set((z << 4) | x, (s << 4) + y + 1);
                break;
              }
            }
          }
        }
        heights = rebuilt.getRaw();
      }
      maps.put(type, heights);
    }
    output.writeVarInt(maps.size());
    maps.forEach((type, heights) -> {
      Heightmap.Types.STREAM_CODEC.encode(output, type);
      ByteBufCodecs.LONG_ARRAY.encode(output, heights);
    });
  }

  private static List<EntityRecord> diskBlockEntities(ServerLevel level, SerializableChunkData data,
    LevelChunkSection[] sections, ChunkShell.Result shellResult, boolean stripContainers, boolean[] stripped) {
    List<EntityRecord> entities = new ArrayList<>();
    for (CompoundTag tag : data.blockEntities()) {
      BlockPos pos = BlockEntity.getPosFromTag(data.chunkPos(), tag);
      int sectionIndex = (pos.getY() >> 4) - level.getMinSectionY();
      if (sectionIndex < 0 || sectionIndex >= sections.length
        || (pos.getX() >> 4) != PacketAccess.x(data.chunkPos()) || (pos.getZ() >> 4) != PacketAccess.z(data.chunkPos())) {
        continue;
      }
      if (!shellResult.keepBlock(pos.getX(), pos.getY(), pos.getZ())) {
        stripped[0] = true;
        continue;
      }
      if (stripContainers && ChunkShell.isNonRenderedContainerId(tag.getStringOr("id", ""))) {
        stripped[0] = true;
        continue;
      }
      var state = sections[sectionIndex].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
      if (!state.hasBlockEntity()) {
        continue;
      }
      BlockEntity entity = BlockEntityAccess.load(pos, state, tag, level.registryAccess());
      if (entity != null && entity.isValidBlockState(state)) {
        if (stripContainers && ChunkShell.isNonRenderedContainer(entity.getType())) {
          stripped[0] = true;
          continue;
        }
        CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
        entities.add(new EntityRecord(pos.immutable(), entity.getType(), update.isEmpty() ? null : update));
      }
    }
    return entities;
  }

  private static void writeBlockEntities(RegistryFriendlyByteBuf output, List<EntityRecord> entities) {
    output.writeVarInt(entities.size());
    for (EntityRecord entity : entities) {
      BlockPos pos = entity.pos();
      output.writeByte(((pos.getX() & 15) << 4) | (pos.getZ() & 15));
      output.writeShort(pos.getY());
      ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE).encode(output, entity.type());
      ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(output, Optional.ofNullable(entity.updateTag()));
    }
  }

  private static void writeLight(RegistryFriendlyByteBuf output, DataLayer[] sky, DataLayer[] block) {
    BitSet skyMask = new BitSet();
    BitSet blockMask = new BitSet();
    BitSet emptySky = new BitSet();
    BitSet emptyBlock = new BitSet();
    List<byte[]> skyUpdates = lightUpdates(sky, skyMask, emptySky);
    List<byte[]> blockUpdates = lightUpdates(block, blockMask, emptyBlock);
    LightPacketAccess.write(output, skyMask, blockMask, emptySky, emptyBlock, skyUpdates, blockUpdates);
  }

  private static List<byte[]> lightUpdates(DataLayer[] layers, BitSet mask, BitSet empty) {
    List<byte[]> updates = new ArrayList<>();
    for (int i = 0; i < layers.length; i++) {
      DataLayer layer = layers[i];
      if (layer != null) {
        if (layer.isEmpty()) {
          empty.set(i);
        } else {
          mask.set(i);
          updates.add(layer.getData());
        }
      }
    }
    return updates;
  }
}
