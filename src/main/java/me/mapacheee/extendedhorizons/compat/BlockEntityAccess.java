package me.mapacheee.extendedhorizons.compat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class BlockEntityAccess {

  private static final MethodHandle LOAD = resolve("loadStatic",
    MethodType.methodType(BlockEntity.class, BlockPos.class, BlockState.class, CompoundTag.class, RegistryAccess.class), true);
  private static final MethodHandle UPDATE = resolve("getUpdateTag",
    MethodType.methodType(CompoundTag.class, RegistryAccess.class), false);
  private static final DataPacketFactory DATA_PACKET_FACTORY = resolveDataPacketFactory();

  private BlockEntityAccess() {}

  public static BlockEntity load(BlockPos pos, BlockState state, CompoundTag tag, RegistryAccess registries) {
    try {
      return (BlockEntity) LOAD.invokeExact(pos, state, tag, registries);
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot load block entity", failure);
    }
  }

  public static CompoundTag updateTag(BlockEntity entity, RegistryAccess registries) {
    try {
      return (CompoundTag) UPDATE.invokeExact(entity, registries);
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot read block entity update tag", failure);
    }
  }

  public static ClientboundBlockEntityDataPacket dataPacket(BlockPos pos, BlockEntityType<?> type, CompoundTag tag,
    RegistryAccess registries) {
    if (DATA_PACKET_FACTORY != null) {
      return DATA_PACKET_FACTORY.create(pos, type, tag);
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(256);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, registries);
      BlockPos.STREAM_CODEC.encode(output, pos);
      ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE).encode(output, type);
      ByteBufCodecs.TRUSTED_COMPOUND_TAG.encode(output, tag);
      return ClientboundBlockEntityDataPacket.STREAM_CODEC.decode(output);
    } finally {
      buffer.release();
    }
  }

  private static MethodHandle resolve(String name, MethodType type, boolean isStatic) {
    var lookup = MethodHandles.publicLookup();
    for (Class<?> provider : new Class<?>[]{HolderGetter.Provider.class, HolderLookup.Provider.class}) {
      MethodType signature = type.changeParameterType(type.parameterCount() - 1, provider);
      try {
        return isStatic ? lookup.findStatic(BlockEntity.class, name, signature).asType(type)
          : lookup.findVirtual(BlockEntity.class, name, signature).asType(type.insertParameterTypes(0, BlockEntity.class));
      } catch (NoSuchMethodException | IllegalAccessException ignored) {
      }
    }
    throw new IllegalStateException("Cannot resolve BlockEntity." + name);
  }

  private static DataPacketFactory resolveDataPacketFactory() {
    var lookup = MethodHandles.lookup();
    try {
      MethodType ctorType = MethodType.methodType(void.class, BlockPos.class, BlockEntityType.class, CompoundTag.class);
      MethodHandle target = lookup.findConstructor(ClientboundBlockEntityDataPacket.class, ctorType);
      MethodType invoked = ctorType.changeReturnType(ClientboundBlockEntityDataPacket.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(DataPacketFactory.class),
        invoked,
        target,
        invoked
      );
      return (DataPacketFactory) site.getTarget().invokeExact();
    } catch (Throwable ignored) {
      return null;
    }
  }

  @FunctionalInterface
  private interface DataPacketFactory {
    ClientboundBlockEntityDataPacket create(BlockPos pos, BlockEntityType<?> type, CompoundTag tag);
  }
}
