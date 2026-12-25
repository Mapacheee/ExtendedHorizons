package me.mapacheee.extendedhorizons.view;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FarPlayerPacketsCompatTest {

  private static final Set<String> MISSING_SWING_AND_ATTACK = Set.of(
    "net.minecraft.world.item.component.SwingAnimation",
    "net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket",
    "net.minecraft.network.protocol.game.ServerboundAttackPacket"
  );

  private static final Set<String> MISSING_ALL_POST_1_21_9 = Set.of(
    "net.minecraft.world.item.component.SwingAnimation",
    "net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket",
    "net.minecraft.network.protocol.game.ServerboundAttackPacket",
    "net.minecraft.world.entity.PositionPath"
  );

  @Test
  void initializesAndFallsBackCleanlyWhenPost1219SwingAndAttackClassesAreAbsent() throws Exception {
    Path mainClasses = Path.of(FarPlayerPackets.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (var loader = new FilteringClassLoader(new URL[]{mainClasses.toUri().toURL()},
      FarPlayerPacketsCompatTest.class.getClassLoader(), MISSING_SWING_AND_ATTACK)) {
      Class<?> packetsClass = Class.forName("me.mapacheee.extendedhorizons.view.FarPlayerPackets", true, loader);
      Class<?> swingClass = Class.forName("me.mapacheee.extendedhorizons.view.FarPlayerState$Swing", true, loader);

      Method attacksReplica = packetsClass.getDeclaredMethod("attacksReplica", Object.class, IntSet.class);
      attacksReplica.setAccessible(true);
      assertFalse((boolean) attacksReplica.invoke(null, new Object(), IntOpenHashSet.of(42)));

      Method animation = packetsClass.getDeclaredMethod("animation", ItemStack.class);
      animation.setAccessible(true);
      assertNull(animation.invoke(null, new Object[]{null}));

      Constructor<?> swingCtor = swingClass.getDeclaredConstructor(InteractionHand.class, Object.class, long.class);
      swingCtor.setAccessible(true);
      Object mainHandSwing = swingCtor.newInstance(InteractionHand.MAIN_HAND, null, 0L);

      Method swing = packetsClass.getDeclaredMethod("swing", int.class, swingClass);
      swing.setAccessible(true);
      Object packet = swing.invoke(null, 42, mainHandSwing);
      ClientboundAnimatePacket animate = assertInstanceOf(ClientboundAnimatePacket.class, packet);
      assertEquals(42, animate.getId());
      assertEquals(0, animate.getAction());

      Object offHandSwing = swingCtor.newInstance(InteractionHand.OFF_HAND, null, 0L);
      ClientboundAnimatePacket offHandAnimate = assertInstanceOf(ClientboundAnimatePacket.class, swing.invoke(null, 99, offHandSwing));
      assertEquals(99, offHandAnimate.getId());
      assertEquals(3, offHandAnimate.getAction());
    }
  }

  @Test
  void doesNotThrowNoClassDefFoundErrorWhenPositionPathIsAbsent() throws Exception {
    Path mainClasses = Path.of(FarPlayerPackets.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (var loader = new FilteringClassLoader(new URL[]{mainClasses.toUri().toURL()},
      FarPlayerPacketsCompatTest.class.getClassLoader(), MISSING_ALL_POST_1_21_9)) {
      // On Paper 26.3, PositionPath is hidden and the legacy 1.21.9 (int, PositionMoveRotation, boolean) ctor
      // does not exist, so initialization stops cleanly at resolvePositionFactory rather than throwing
      // NoClassDefFoundError for SwingAnimation/PositionPath.
      ExceptionInInitializerError error = assertThrows(ExceptionInInitializerError.class,
        () -> Class.forName("me.mapacheee.extendedhorizons.view.FarPlayerPackets", true, loader));
      IllegalStateException cause = assertInstanceOf(IllegalStateException.class, error.getCause());
      assertTrue(cause.getMessage().contains("Cannot resolve entity position packet"));
    }
  }

  private static final class FilteringClassLoader extends URLClassLoader {

    private final Set<String> blocked;

    private FilteringClassLoader(URL[] urls, ClassLoader parent, Set<String> blocked) {
      super(urls, parent);
      this.blocked = blocked;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (this.blocked.contains(name)) {
        throw new ClassNotFoundException(name);
      }
      synchronized (this.getClassLoadingLock(name)) {
        Class<?> loaded = this.findLoadedClass(name);
        if (loaded == null && name.startsWith("me.mapacheee.extendedhorizons.view.FarPlayer")) {
          loaded = this.findClass(name);
          if (resolve) {
            this.resolveClass(loaded);
          }
          return loaded;
        }
        return super.loadClass(name, resolve);
      }
    }
  }
}
