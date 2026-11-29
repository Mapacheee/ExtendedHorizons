package me.mapacheee.extendedhorizons.chunk;

import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class ChunkCodec {

  private static final int MAX_PACKET_BYTES = 8 * 1024 * 1024;
  private static final String STARLIGHT_VERSION_TAG = "starlight.light_version";
  private static final ThreadLocal<MessageDigest> DIGEST = ThreadLocal.withInitial(() -> {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException(exception);
    }
  });

  private ChunkCodec() {
  }

  static ChunkData loaded(ServerLevel level, LevelChunk chunk, ChunkMask mask, boolean surfaceShell, boolean updates) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    var lightEngine = level.getChunkSource().getLightEngine();
    boolean applyShell = surfaceShell && ChunkShell.supported(level);
    if (mask != null || applyShell) {
      var sections = chunk.getSections().clone();
      var pos = chunk.getPos();
      int chunkX = PacketAccess.x(pos);
      int chunkZ = PacketAccess.z(pos);
      ChunkShell.Result shellResult = ChunkShell.Result.NONE;
      DataLayer[] skyLight = null;
      DataLayer[] blockLight = null;
      if (applyShell) {
        int count = sections.length;
        int minSection = level.getMinSectionY();
        skyLight = new DataLayer[count + 2];
        blockLight = new DataLayer[count + 2];
        var skyListener = level.dimensionType().hasSkyLight() ? lightEngine.getLayerListener(LightLayer.SKY) : null;
        var blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        for (int i = -1; i <= count; i++) {
          SectionPos sectionPos = SectionPos.of(chunkX, minSection + i, chunkZ);
          if (skyListener != null) {
            skyLight[i + 1] = skyListener.getDataLayerData(sectionPos);
          }
          blockLight[i + 1] = blockListener.getDataLayerData(sectionPos);
        }
        shellResult = ChunkShell.apply(level, sections, skyLight, blockLight);
      }
      if (mask != null) {
        mask.apply(level, sections);
      }
      ChunkShell.Result finalShell = shellResult;
      var entities = chunk.getBlockEntities().values().stream().filter(entity -> {
        var blockPos = entity.getBlockPos();
        if (!finalShell.keepBlock(blockPos.getX(), blockPos.getY(), blockPos.getZ())) {
          return false;
        }
        var state = chunk.getBlockState(blockPos);
        return (mask == null || !mask.test(state, blockPos.getY())) && entity.isValidBlockState(state);
      }).toList();
      Map<Heightmap.Types, long[]> heights = new EnumMap<>(Heightmap.Types.class);
      for (var entry : chunk.getHeightmaps()) {
        heights.put(entry.getKey(), entry.getValue().getRawData());
      }
      if (applyShell) {
        DataLayer[] finalSky = skyLight;
        DataLayer[] finalBlock = blockLight;
        return encode(level, chunkX, chunkZ, sections, heights, entities,
          output -> writeLight(output, finalSky, finalBlock), updates);
      }
      var light = new ClientboundLightUpdatePacketData(pos, lightEngine, null, null);
      return encode(level, chunkX, chunkZ, sections, heights, entities,
        output -> LightPacketAccess.write(output, light), updates);
    }
    var packet = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null, false);
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(4096, updates ? MAX_PACKET_BYTES * 2 : MAX_PACKET_BYTES);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
      int bytes = output.writerIndex();
      if (bytes > MAX_PACKET_BYTES) {
        throw new IllegalStateException("Chunk packet exceeds " + MAX_PACKET_BYTES + " bytes");
      }
      if (!updates || !packet.getExtraPackets().isEmpty()) {
        return new ChunkData(packet, bytes);
      }
      LightPacketAccess.write(output, PacketAccess.lightData(packet));
      int lightBytes = output.writerIndex() - bytes;
      return snapshot(packet, buffer, bytes - lightBytes, bytes);
    } finally {
      buffer.release();
    }
  }

  enum DiskIssue { VERSION, POSITION, INCOMPLETE, LIGHT, SIZE }

  record DiskResult(ChunkData data, DiskIssue issue) {
    DiskResult(DiskIssue issue) {
      this(null, issue);
    }
  }

  static DiskResult disk(ServerLevel level, int x, int z, CompoundTag tag, ChunkMask mask, boolean surfaceShell, boolean updates) {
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
    SerializableChunkData data = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
    if (data == null || data.chunkStatus() != ChunkStatus.FULL) {
      return new DiskResult(DiskIssue.INCOMPLETE);
    }
    boolean vanillaLight = !tag.contains(STARLIGHT_VERSION_TAG) && tag.getBooleanOr("isLightOn", false);
    if (!data.lightCorrect() && !vanillaLight && !hasCompatibleStarlight(tag)) {
      return new DiskResult(DiskIssue.LIGHT);
    }
    int count = level.getSectionsCount();
    int minSection = level.getMinSectionY();
    LevelChunkSection[] sections = new LevelChunkSection[count];
    DataLayer[] blockLight = new DataLayer[count + 2];
    DataLayer[] skyLight = new DataLayer[count + 2];
    for (var section : data.sectionData()) {
      int index = section.y() - minSection;
      if (index >= 0 && index < count) {
        sections[index] = section.chunkSection();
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
    LevelChunkSection empty = new LevelChunkSection(level.palettedContainerFactory());
    for (int i = 0; i < count; i++) {
      if (sections[i] == null) {
        sections[i] = empty;
      }
    }
    ChunkShell.Result shellResult = surfaceShell ? ChunkShell.apply(level, sections, skyLight, blockLight) : ChunkShell.Result.NONE;
    if (mask != null) {
      mask.apply(level, sections);
    }
    ChunkData chunk = encode(level, x, z, sections, data.heightmaps(), diskBlockEntities(level, data, sections, shellResult),
      output -> writeLight(output, skyLight, blockLight), updates);
    return new DiskResult(chunk, chunk == null ? DiskIssue.SIZE : null);
  }

  static boolean hasCompatibleStarlight(CompoundTag tag) {
    // Versions 10 and 11 share the section light arrays and states used by the client snapshot.
    // isLightOn=false when its own version tag marks the saved light as valid.
    int version = tag.getIntOr(STARLIGHT_VERSION_TAG, -1);
    return (version == 10 || version == 11) && tag.get("isLightOn") instanceof ByteTag;
  }

  private static ChunkData encode(ServerLevel level, int x, int z, LevelChunkSection[] sections,
    Map<Heightmap.Types, long[]> heights, List<BlockEntity> entities, Consumer<RegistryFriendlyByteBuf> writeLight, boolean updates) {
    int sectionBytes = 0;
    for (LevelChunkSection section : sections) {
      sectionBytes += section.getSerializedSize();
    }
    if (sectionBytes > 2 * 1024 * 1024) {
      return null;
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(sectionBytes + 1024, MAX_PACKET_BYTES);
    try {
      RegistryFriendlyByteBuf output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      output.writeInt(x);
      output.writeInt(z);
      writeHeightmaps(output, level, sections, heights);
      output.writeVarInt(sectionBytes);
      for (int i = 0; i < sections.length; i++) {
        sections[i].write(output, null, i);
      }
      writeBlockEntities(output, level, entities);
      int lightStart = output.writerIndex();
      writeLight.accept(output);
      int bytes = buffer.readableBytes();
      var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(output);
      if (output.isReadable()) {
        throw new IllegalStateException("Chunk packet has " + output.readableBytes() + " trailing bytes of " + bytes);
      }
      packet.setReady(true);
      return updates ? snapshot(packet, buffer, lightStart, bytes) : new ChunkData(packet, bytes);
    } finally {
      buffer.release();
    }
  }

  private static ChunkData snapshot(ClientboundLevelChunkWithLightPacket packet, ByteBuf buffer, int lightStart, int bytes) {
    ByteBuffer terrain = fingerprint(buffer, 0, lightStart);
    ByteBuffer light = fingerprint(buffer, lightStart, bytes - lightStart);
    var signature = new ChunkData.Signature(terrain.getLong(), terrain.getLong(), terrain.getLong(), terrain.getLong(),
      light.getLong(), light.getLong(), light.getLong(), light.getLong(), bytes - lightStart);
    long key = PacketAccess.chunkKey(packet);
    return new ChunkData(packet, bytes, null, signature,
      LightPacketAccess.packet(ChunkPos.getX(key), ChunkPos.getZ(key), PacketAccess.lightData(packet)));
  }

  private static ByteBuffer fingerprint(ByteBuf buffer, int offset, int size) {
    MessageDigest digest = DIGEST.get();
    digest.reset();
    for (ByteBuffer part : buffer.nioBuffers(offset, size)) {
      digest.update(part);
    }
    return ByteBuffer.wrap(digest.digest());
  }

  private static DataLayer light(DataLayer data, int state) {
    if (state < 0) {
      return null;
    }
    return new SWMRNibbleArray(data == null ? null : data.getData(), state).toVanillaNibble();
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
        for (int z = 0; z < 16; z++) {
          for (int x = 0; x < 16; x++) {
            for (int y = level.getHeight() - 1; y >= 0; y--) {
              if (type.isOpaque().test(sections[y >> 4].getBlockState(x, y & 15, z))) {
                rebuilt.set((z << 4) | x, y + 1);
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

  private static List<BlockEntity> diskBlockEntities(ServerLevel level, SerializableChunkData data,
    LevelChunkSection[] sections, ChunkShell.Result shellResult) {
    List<BlockEntity> entities = new ArrayList<>();
    for (CompoundTag tag : data.blockEntities()) {
      BlockPos pos = BlockEntity.getPosFromTag(data.chunkPos(), tag);
      int sectionIndex = (pos.getY() >> 4) - level.getMinSectionY();
      if (sectionIndex < 0 || sectionIndex >= sections.length
        || (pos.getX() >> 4) != PacketAccess.x(data.chunkPos()) || (pos.getZ() >> 4) != PacketAccess.z(data.chunkPos())) {
        continue;
      }
      if (!shellResult.keepBlock(pos.getX(), pos.getY(), pos.getZ())) {
        continue;
      }
      var state = sections[sectionIndex].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
      if (!state.hasBlockEntity()) {
        continue;
      }
      BlockEntity entity = BlockEntity.loadStatic(pos, state, tag, level.registryAccess());
      if (entity != null && entity.isValidBlockState(state)) {
        entities.add(entity);
      }
    }
    return entities;
  }

  private static void writeBlockEntities(RegistryFriendlyByteBuf output, ServerLevel level, List<BlockEntity> entities) {
    output.writeVarInt(entities.size());
    for (BlockEntity entity : entities) {
      BlockPos pos = entity.getBlockPos();
      output.writeByte(((pos.getX() & 15) << 4) | (pos.getZ() & 15));
      output.writeShort(pos.getY());
      ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE).encode(output, entity.getType());
      CompoundTag update = entity.sanitizeSentNbt(entity.getUpdateTag(level.registryAccess()));
      ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(output, update.isEmpty() ? Optional.empty() : Optional.of(update));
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
