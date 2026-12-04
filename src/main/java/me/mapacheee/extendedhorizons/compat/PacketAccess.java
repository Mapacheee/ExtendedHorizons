package me.mapacheee.extendedhorizons.compat;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.BlockHitResult;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToIntFunction;

public final class PacketAccess {

  private static final ToIntFunction<ClientboundLevelChunkWithLightPacket> CHUNK_X =
    intAccessor(ClientboundLevelChunkWithLightPacket.class, "x", "getX");
  private static final ToIntFunction<ClientboundLevelChunkWithLightPacket> CHUNK_Z =
    intAccessor(ClientboundLevelChunkWithLightPacket.class, "z", "getZ");
  private static final ToIntFunction<ClientboundLightUpdatePacket> LIGHT_X =
    intAccessor(ClientboundLightUpdatePacket.class, "x", "getX");
  private static final ToIntFunction<ClientboundLightUpdatePacket> LIGHT_Z =
    intAccessor(ClientboundLightUpdatePacket.class, "z", "getZ");
  private static final Function<ClientboundLevelChunkWithLightPacket, ClientboundLightUpdatePacketData> CHUNK_LIGHT =
    objectAccessor(ClientboundLevelChunkWithLightPacket.class, ClientboundLightUpdatePacketData.class, "lightData", "getLightData");
  private static final Function<ClientboundLevelChunkWithLightPacket, ClientboundLevelChunkPacketData> CHUNK_DATA =
    objectAccessor(ClientboundLevelChunkWithLightPacket.class, ClientboundLevelChunkPacketData.class, "chunkData", "getChunkData");
  private static final ToIntFunction<ChunkPos> POS_X = intAccessor(ChunkPos.class, "x");
  private static final ToIntFunction<ChunkPos> POS_Z = intAccessor(ChunkPos.class, "z");
  private static final Function<ClientboundRemoveEntitiesPacket, IntList> REMOVED =
    objectAccessor(ClientboundRemoveEntitiesPacket.class, IntList.class, "entityIds", "getEntityIds");
  private static final ToIntFunction<ServerboundInteractPacket> INTERACT =
    intAccessor(ServerboundInteractPacket.class, "entityId", "getEntityId");
  private static final Function<ServerboundUseItemOnPacket, BlockHitResult> HIT_RESULT =
    objectAccessor(ServerboundUseItemOnPacket.class, BlockHitResult.class, "hitResult", "getHitResult");
  private static final ToIntFunction<ServerboundAcceptTeleportationPacket> TELEPORT_ID =
    intAccessor(ServerboundAcceptTeleportationPacket.class, "id", "getId");

  private PacketAccess() {}

  public static long chunkKey(int x, int z) {
    return (x & 0xffffffffL) | ((long) z << 32);
  }

  public static int x(ChunkPos pos) {
    return POS_X.applyAsInt(pos);
  }

  public static int z(ChunkPos pos) {
    return POS_Z.applyAsInt(pos);
  }

  public static long chunkKey(ClientboundLevelChunkWithLightPacket packet) {
    return chunkKey(CHUNK_X.applyAsInt(packet), CHUNK_Z.applyAsInt(packet));
  }

  public static long chunkKey(ClientboundLightUpdatePacket packet) {
    return chunkKey(LIGHT_X.applyAsInt(packet), LIGHT_Z.applyAsInt(packet));
  }

  public static ClientboundLightUpdatePacketData lightData(ClientboundLevelChunkWithLightPacket packet) {
    return CHUNK_LIGHT.apply(packet);
  }

  public static ClientboundLevelChunkPacketData chunkData(ClientboundLevelChunkWithLightPacket packet) {
    return CHUNK_DATA.apply(packet);
  }

  public static void forEachBlockEntity(ClientboundLevelChunkPacketData data, int x, int z,
    ClientboundLevelChunkPacketData.BlockEntityTagOutput output) {
    BlockEntities.WALKER.walk(data, x, z, output);
  }

  public static int interactionId(ServerboundInteractPacket packet) {
    return INTERACT.applyAsInt(packet);
  }

  public static BlockHitResult hitResult(ServerboundUseItemOnPacket packet) {
    return HIT_RESULT.apply(packet);
  }

  public static int teleportId(ServerboundAcceptTeleportationPacket packet) {
    return TELEPORT_ID.applyAsInt(packet);
  }

  public static int lightSectionCount(ClientboundLightUpdatePacketData light) {
    return LightUpdates.SKY.apply(light).size() + LightUpdates.BLOCK.apply(light).size();
  }

  public static IntList removedIds(ClientboundRemoveEntitiesPacket packet) {
    return REMOVED.apply(packet);
  }

  public static ClientboundLoginPacket withChunkRadius(ClientboundLoginPacket login, int chunkRadius) {
    return LoginPackets.REWRITER.withChunkRadius(login, chunkRadius);
  }

  // Lazy static holders isolate optional/version-sensitive accessors from core PacketAccess class initialization.
  private static final class LightUpdates {
    private static final Function<ClientboundLightUpdatePacketData, List<?>> SKY =
      objectAccessor(ClientboundLightUpdatePacketData.class, List.class, "skyUpdates", "getSkyUpdates");
    private static final Function<ClientboundLightUpdatePacketData, List<?>> BLOCK =
      objectAccessor(ClientboundLightUpdatePacketData.class, List.class, "blockUpdates", "getBlockUpdates");
  }

  private static final class BlockEntities {
    private static final BlockEntityWalker WALKER = blockEntityWalker();
  }

  private static final class LoginPackets {
    private static final LoginRewriter REWRITER = loginRewriter();
  }

  @SuppressWarnings("unchecked")
  private static <T> ToIntFunction<T> intAccessor(Class<T> owner, String... names) {
    var lookup = MethodHandles.lookup();
    for (String name : names) {
      try {
        MethodHandle target = lookup.findVirtual(owner, name, MethodType.methodType(int.class));
        CallSite site = LambdaMetafactory.metafactory(
          lookup,
          "applyAsInt",
          MethodType.methodType(ToIntFunction.class),
          MethodType.methodType(int.class, Object.class),
          target,
          MethodType.methodType(int.class, owner)
        );
        return (ToIntFunction<T>) site.getTarget().invokeExact();
      } catch (Throwable ignored) {
      }
    }
    for (String name : names) {
      try {
        VarHandle field = lookup.findVarHandle(owner, name, int.class);
        return instance -> (int) field.get(instance);
      } catch (NoSuchFieldException | IllegalAccessException ignored) {
      }
    }
    throw new IllegalStateException("Missing " + owner.getName() + "." + names[0]);
  }

  @SuppressWarnings("unchecked")
  private static <T, R> Function<T, R> objectAccessor(Class<T> owner, Class<?> type, String... names) {
    var lookup = MethodHandles.lookup();
    for (String name : names) {
      try {
        MethodHandle target = lookup.findVirtual(owner, name, MethodType.methodType(type));
        CallSite site = LambdaMetafactory.metafactory(
          lookup,
          "apply",
          MethodType.methodType(Function.class),
          MethodType.methodType(Object.class, Object.class),
          target,
          MethodType.methodType(type, owner)
        );
        return (Function<T, R>) site.getTarget().invokeExact();
      } catch (Throwable ignored) {
      }
    }
    for (String name : names) {
      try {
        VarHandle field = lookup.findVarHandle(owner, name, type);
        return instance -> (R) field.get(instance);
      } catch (NoSuchFieldException | IllegalAccessException ignored) {
      }
    }
    throw new IllegalStateException("Missing " + owner.getName() + "." + names[0]);
  }

  private static BlockEntityWalker blockEntityWalker() {
    var lookup = MethodHandles.lookup();
    try {
      MethodType targetType = MethodType.methodType(void.class, int.class, int.class,
        ClientboundLevelChunkPacketData.BlockEntityTagOutput.class);
      MethodHandle target = lookup.findVirtual(ClientboundLevelChunkPacketData.class, "forEachBlockEntityTag", targetType);
      MethodType invoked = MethodType.methodType(void.class, ClientboundLevelChunkPacketData.class,
        int.class, int.class, ClientboundLevelChunkPacketData.BlockEntityTagOutput.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "walk",
        MethodType.methodType(BlockEntityWalker.class),
        invoked,
        target,
        invoked
      );
      return (BlockEntityWalker) site.getTarget().invokeExact();
    } catch (Throwable ignored) {
    }
    try {
      MethodHandle target = lookup.findVirtual(ClientboundLevelChunkPacketData.class, "getBlockEntitiesTagsConsumer",
        MethodType.methodType(Consumer.class, int.class, int.class));
      MethodType invoked = MethodType.methodType(Consumer.class, ClientboundLevelChunkPacketData.class, int.class, int.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(BlockEntityConsumerFactory.class),
        invoked,
        target,
        invoked
      );
      BlockEntityConsumerFactory factory = (BlockEntityConsumerFactory) site.getTarget().invokeExact();
      return (data, x, z, output) -> factory.create(data, x, z).accept(output);
    } catch (Throwable failure) {
      throw new IllegalStateException("Missing block entity accessor on ClientboundLevelChunkPacketData", failure);
    }
  }

  private static LoginRewriter loginRewriter() {
    var lookup = MethodHandles.lookup();
    try {
      lookup.findVirtual(ClientboundLoginPacket.class, "onlineMode", MethodType.methodType(boolean.class));
      return (login, target) -> new ClientboundLoginPacket(
        login.playerId(),
        login.hardcore(),
        login.levels(),
        login.maxPlayers(),
        target,
        login.simulationDistance(),
        login.reducedDebugInfo(),
        login.showDeathScreen(),
        login.doLimitedCrafting(),
        login.commonPlayerSpawnInfo(),
        login.onlineMode(),
        login.enforcesSecureChat()
      );
    } catch (NoSuchMethodException | IllegalAccessException ignored) {
    }
    try {
      MethodType ctorType = MethodType.methodType(
        void.class, int.class, boolean.class, Set.class, int.class, int.class, int.class,
        boolean.class, boolean.class, boolean.class, CommonPlayerSpawnInfo.class, boolean.class);
      MethodHandle target = lookup.findConstructor(ClientboundLoginPacket.class, ctorType);
      MethodType invoked = ctorType.changeReturnType(ClientboundLoginPacket.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(LegacyLoginFactory.class),
        invoked,
        target,
        invoked
      );
      LegacyLoginFactory factory = (LegacyLoginFactory) site.getTarget().invokeExact();
      return (login, targetRadius) -> factory.create(
        login.playerId(),
        login.hardcore(),
        login.levels(),
        login.maxPlayers(),
        targetRadius,
        login.simulationDistance(),
        login.reducedDebugInfo(),
        login.showDeathScreen(),
        login.doLimitedCrafting(),
        login.commonPlayerSpawnInfo(),
        login.enforcesSecureChat()
      );
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot resolve ClientboundLoginPacket constructor", failure);
    }
  }

  @FunctionalInterface
  private interface BlockEntityWalker {
    void walk(ClientboundLevelChunkPacketData data, int x, int z, ClientboundLevelChunkPacketData.BlockEntityTagOutput output);
  }

  @FunctionalInterface
  private interface BlockEntityConsumerFactory {
    Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> create(ClientboundLevelChunkPacketData data, int x, int z);
  }

  @FunctionalInterface
  private interface LoginRewriter {
    ClientboundLoginPacket withChunkRadius(ClientboundLoginPacket login, int chunkRadius);
  }

  @FunctionalInterface
  private interface LegacyLoginFactory {
    ClientboundLoginPacket create(int playerId, boolean hardcore, Set<?> levels, int maxPlayers, int chunkRadius,
      int simulationDistance, boolean reducedDebugInfo, boolean showDeathScreen, boolean doLimitedCrafting,
      CommonPlayerSpawnInfo spawnInfo, boolean enforcesSecureChat);
  }
}
