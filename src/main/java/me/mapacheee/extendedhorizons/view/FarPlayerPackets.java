package me.mapacheee.extendedhorizons.view;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.UnsafeValues;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftEntityType;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Function;
import java.util.function.ToIntFunction;

final class FarPlayerPackets {

  private static final String GAME = "net.minecraft.network.protocol.game.";
  private static final ThreadLocal<FriendlyByteBuf> SMALL_BUFFER = ThreadLocal.withInitial(
    () -> new FriendlyByteBuf(Unpooled.buffer(16)));
  private static final AttackDetector ATTACK_DETECTOR = resolveAttackDetector();
  private static final Function<ItemStack, Object> ANIMATION_RESOLVER = resolveAnimation();
  private static final SwingPacketFactory SWING_FACTORY = resolveSwingFactory();
  private static final PositionPacketFactory POSITION_FACTORY = resolvePositionFactory();
  private static final EntityIdAllocator ENTITY_ID_ALLOCATOR = resolveEntityIdAllocator();

  private FarPlayerPackets() {}

  static EntityType<?> playerType() {
    return PlayerType.VALUE;
  }

  static int nextEntityId(World world) {
    return ENTITY_ID_ALLOCATOR.next(Bukkit.getUnsafe(), world);
  }

  static boolean attacksReplica(Object message, IntSet replicas) {
    return ATTACK_DETECTOR.matches(message, replicas);
  }

  static Object animation(ItemStack item) {
    return ANIMATION_RESOLVER.apply(item);
  }

  static ClientboundRotateHeadPacket rotateHead(int id, byte packedHeadYaw) {
    FriendlyByteBuf buffer = SMALL_BUFFER.get();
    buffer.clear();
    buffer.writeVarInt(id);
    buffer.writeByte(packedHeadYaw);
    return ClientboundRotateHeadPacket.STREAM_CODEC.decode(buffer);
  }

  static Packet<? super ClientGamePacketListener> swing(int id, FarPlayerState.Swing swing) {
    return SWING_FACTORY.create(id, swing);
  }

  static ClientboundEntityPositionSyncPacket position(FarPlayerState.Snapshot target) {
    return POSITION_FACTORY.create(target);
  }

  private static boolean exists(String name) {
    try {
      Class.forName(name, false, FarPlayerPackets.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException ignored) {
      return false;
    }
  }

  private static AttackDetector resolveAttackDetector() {
    if (exists(GAME + "ServerboundAttackPacket")) {
      return ModernAttack.detector();
    }
    return (message, replicas) -> false;
  }

  private static Function<ItemStack, Object> resolveAnimation() {
    if (exists(GAME + "ClientboundSwingAnimationPacket")) {
      return ModernSwing.animationResolver();
    }
    return item -> null;
  }

  private static SwingPacketFactory resolveSwingFactory() {
    if (exists(GAME + "ClientboundSwingAnimationPacket")) {
      return ModernSwing.swingFactory();
    }
    return (id, swing) -> {
      FriendlyByteBuf buffer = SMALL_BUFFER.get();
      buffer.clear();
      buffer.writeVarInt(id);
      buffer.writeByte(swing.hand() == InteractionHand.MAIN_HAND ? 0 : 3);
      return ClientboundAnimatePacket.STREAM_CODEC.decode(buffer);
    };
  }

  private static PositionPacketFactory resolvePositionFactory() {
    if (exists("net.minecraft.world.entity.PositionPath")) {
      return ModernPosition.resolve();
    }
    var lookup = MethodHandles.lookup();
    try {
      MethodType ctorType = MethodType.methodType(void.class, int.class, PositionMoveRotation.class, boolean.class);
      MethodHandle target = lookup.findConstructor(ClientboundEntityPositionSyncPacket.class, ctorType);
      MethodType invoked = ctorType.changeReturnType(ClientboundEntityPositionSyncPacket.class);
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "create",
        MethodType.methodType(LegacyPositionFactory.class),
        invoked,
        target,
        invoked
      );
      LegacyPositionFactory legacy = (LegacyPositionFactory) site.getTarget().invokeExact();
      return targetSnapshot -> legacy.create(targetSnapshot.id(),
        new PositionMoveRotation(new Vec3(targetSnapshot.x(), targetSnapshot.y(), targetSnapshot.z()),
          Vec3.ZERO, targetSnapshot.yaw(), targetSnapshot.pitch()),
        targetSnapshot.onGround());
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot resolve entity position packet", failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static EntityIdAllocator resolveEntityIdAllocator() {
    var lookup = MethodHandles.lookup();
    try {
      MethodHandle target = lookup.findVirtual(UnsafeValues.class, "nextEntityId", MethodType.methodType(int.class));
      CallSite site = LambdaMetafactory.metafactory(
        lookup,
        "applyAsInt",
        MethodType.methodType(ToIntFunction.class),
        MethodType.methodType(int.class, Object.class),
        target,
        MethodType.methodType(int.class, UnsafeValues.class)
      );
      ToIntFunction<UnsafeValues> legacy = (ToIntFunction<UnsafeValues>) site.getTarget().invokeExact();
      return (unsafe, world) -> legacy.applyAsInt(unsafe);
    } catch (Throwable ignored) {
      return ModernEntityId.allocator();
    }
  }

  // Lazy holder classes isolate version-specific NMS types from FarPlayerPackets initialization.
  private static final class PlayerType {
    static final EntityType<?> VALUE = CraftEntityType.bukkitToMinecraft(org.bukkit.entity.EntityType.PLAYER);
  }

  private static final class ModernAttack {
    static AttackDetector detector() {
      return (message, replicas) -> message instanceof ServerboundAttackPacket attack && replicas.contains(attack.entityId());
    }
  }

  private static final class ModernSwing {
    static Function<ItemStack, Object> animationResolver() {
      return ItemStack::getAttackAnimation;
    }

    static SwingPacketFactory swingFactory() {
      return (id, swing) -> new ClientboundSwingAnimationPacket(id, swing.hand(), (SwingAnimation) swing.animation());
    }
  }

  private static final class ModernPosition {
    static PositionPacketFactory resolve() {
      var lookup = MethodHandles.lookup();
      try {
        MethodType ctor = MethodType.methodType(void.class, int.class, PositionPath.class,
          float.class, float.class, float.class, boolean.class);
        var factory = (HeadYawPositionFactory) LambdaMetafactory.metafactory(lookup, "create",
          MethodType.methodType(HeadYawPositionFactory.class),
          ctor.changeReturnType(ClientboundEntityPositionSyncPacket.class),
          lookup.findConstructor(ClientboundEntityPositionSyncPacket.class, ctor),
          ctor.changeReturnType(ClientboundEntityPositionSyncPacket.class)).getTarget().invokeExact();
        return snapshot -> factory.create(snapshot.id(),
          PositionPath.of(new Vec3(snapshot.x(), snapshot.y(), snapshot.z())),
          snapshot.yaw(), snapshot.pitch(), snapshot.headYaw(), snapshot.onGround());
      } catch (NoSuchMethodException ignored) {
        return snapshot -> new ClientboundEntityPositionSyncPacket(
          snapshot.id(),
          PositionPath.of(new Vec3(snapshot.x(), snapshot.y(), snapshot.z())),
          snapshot.yaw(),
          snapshot.pitch(),
          snapshot.onGround()
        );
      } catch (Throwable failure) {
        throw new IllegalStateException("Cannot resolve entity position packet", failure);
      }
    }

    @FunctionalInterface
    private interface HeadYawPositionFactory {
      ClientboundEntityPositionSyncPacket create(int id, PositionPath position, float yaw, float pitch,
        float headYaw, boolean onGround);
    }
  }

  private static final class ModernEntityId {
    static EntityIdAllocator allocator() {
      return UnsafeValues::nextEntityId;
    }
  }

  @FunctionalInterface
  private interface AttackDetector {
    boolean matches(Object message, IntSet replicas);
  }

  @FunctionalInterface
  private interface SwingPacketFactory {
    Packet<? super ClientGamePacketListener> create(int id, FarPlayerState.Swing swing);
  }

  @FunctionalInterface
  private interface PositionPacketFactory {
    ClientboundEntityPositionSyncPacket create(FarPlayerState.Snapshot target);
  }

  @FunctionalInterface
  private interface LegacyPositionFactory {
    ClientboundEntityPositionSyncPacket create(int id, PositionMoveRotation movement, boolean onGround);
  }

  @FunctionalInterface
  private interface EntityIdAllocator {
    int next(UnsafeValues unsafe, World world);
  }
}
