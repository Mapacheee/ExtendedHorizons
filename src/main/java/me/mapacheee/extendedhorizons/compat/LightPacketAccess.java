package me.mapacheee.extendedhorizons.compat;

import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.BitSet;
import java.util.List;

public final class LightPacketAccess {

  private static final LightWriter WRITER = resolveWriter();
  private static final RawLightWriter RAW_WRITER = resolveRawWriter();
  private static final LightPacketFactory FALLBACK_FACTORY = (x, z, data) -> {
    var buffer = new FriendlyByteBuf(PooledByteBufAllocator.DEFAULT.directBuffer(4096, 8 * 1024 * 1024));
    try {
      buffer.writeVarInt(x);
      buffer.writeVarInt(z);
      WRITER.write(buffer, data);
      return ClientboundLightUpdatePacket.STREAM_CODEC.decode(buffer);
    } finally {
      buffer.release();
    }
  };
  private static final LightPacketFactory PACKET_FACTORY = resolvePacketFactory();
  private static final boolean COPIES_DATA = PACKET_FACTORY == FALLBACK_FACTORY;

  private LightPacketAccess() {}

  public static boolean copiesData() {
    return COPIES_DATA;
  }

  public static ClientboundLightUpdatePacket packet(int x, int z, ClientboundLightUpdatePacketData data) {
    return PACKET_FACTORY.create(x, z, data);
  }

  public static void write(FriendlyByteBuf output, ClientboundLightUpdatePacketData light) {
    WRITER.write(output, light);
  }

  public static void write(FriendlyByteBuf output, BitSet sky, BitSet block, BitSet emptySky, BitSet emptyBlock,
    List<byte[]> skyUpdates, List<byte[]> blockUpdates) {
    RAW_WRITER.write(output, sky, block, emptySky, emptyBlock, skyUpdates, blockUpdates);
  }

  private static void writeLayers(FriendlyByteBuf output, List<byte[]> layers) {
    output.writeVarInt(layers.size());
    for (byte[] layer : layers) {
      output.writeVarInt(layer.length);
      output.writeBytes(layer);
    }
  }

  private static LightPacketFactory resolvePacketFactory() {
    var lookup = MethodHandles.lookup();
    try {
      MethodType ctorType = MethodType.methodType(void.class, int.class, int.class, ClientboundLightUpdatePacketData.class);
      MethodHandle target = lookup.findConstructor(ClientboundLightUpdatePacket.class, ctorType);
      MethodType invoked = ctorType.changeReturnType(ClientboundLightUpdatePacket.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(LightPacketFactory.class),
        invoked,
        target,
        invoked
      );
      return (LightPacketFactory) site.getTarget().invokeExact();
    } catch (Throwable ignored) {
      return FALLBACK_FACTORY;
    }
  }

  private static LightWriter resolveWriter() {
    var lookup = MethodHandles.lookup();
    try {
      MethodHandle target = lookup.findVirtual(ClientboundLightUpdatePacketData.class, "write",
        MethodType.methodType(void.class, FriendlyByteBuf.class));
      MethodType invoked = MethodType.methodType(void.class, ClientboundLightUpdatePacketData.class, FriendlyByteBuf.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "write",
        MethodType.methodType(LegacyLightWriter.class),
        invoked,
        target,
        invoked
      );
      LegacyLightWriter legacy = (LegacyLightWriter) site.getTarget().invokeExact();
      return (output, light) -> legacy.write(light, output);
    } catch (Throwable ignored) {
      return ClientboundLightUpdatePacketData.STREAM_CODEC::encode;
    }
  }

  private static RawLightWriter resolveRawWriter() {
    try {
      MethodHandles.publicLookup().findVirtual(ClientboundLightUpdatePacketData.class, "write",
        MethodType.methodType(void.class, FriendlyByteBuf.class));
      return (output, sky, block, emptySky, emptyBlock, skyUpdates, blockUpdates) -> {
        output.writeBitSet(sky);
        output.writeBitSet(block);
        output.writeBitSet(emptySky);
        output.writeBitSet(emptyBlock);
        writeLayers(output, skyUpdates);
        writeLayers(output, blockUpdates);
      };
    } catch (NoSuchMethodException | IllegalAccessException ignored) {
      return (output, sky, block, emptySky, emptyBlock, skyUpdates, blockUpdates) ->
        ClientboundLightUpdatePacketData.STREAM_CODEC.encode(output,
          new ClientboundLightUpdatePacketData(sky, block, emptySky, emptyBlock, skyUpdates, blockUpdates));
    }
  }

  @FunctionalInterface
  private interface LightPacketFactory {
    ClientboundLightUpdatePacket create(int x, int z, ClientboundLightUpdatePacketData data);
  }

  @FunctionalInterface
  private interface LightWriter {
    void write(FriendlyByteBuf output, ClientboundLightUpdatePacketData light);
  }

  @FunctionalInterface
  private interface LegacyLightWriter {
    void write(ClientboundLightUpdatePacketData light, FriendlyByteBuf output);
  }

  @FunctionalInterface
  private interface RawLightWriter {
    void write(FriendlyByteBuf output, BitSet sky, BitSet block, BitSet emptySky, BitSet emptyBlock,
      List<byte[]> skyUpdates, List<byte[]> blockUpdates);
  }
}
