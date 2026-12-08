package me.mapacheee.extendedhorizons.compat;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class BlockEntityAccess {

  private static final MethodHandle LOAD = resolve("loadStatic",
    MethodType.methodType(BlockEntity.class, BlockPos.class, BlockState.class, CompoundTag.class, RegistryAccess.class), true);
  private static final MethodHandle UPDATE = resolve("getUpdateTag",
    MethodType.methodType(CompoundTag.class, RegistryAccess.class), false);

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
}
