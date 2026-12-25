package me.mapacheee.extendedhorizons.compat;

import net.minecraft.core.Registry;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;

public final class RegistryLookup {

  private static final MethodHandle TRY_PARSE;
  private static final MethodHandle GET_OPTIONAL;

  static {
    try {
      Class<?> idClass = resolveIdClass();
      var lookup = MethodHandles.publicLookup();
      TRY_PARSE = lookup.findStatic(idClass, "tryParse", MethodType.methodType(idClass, String.class))
        .asType(MethodType.methodType(Object.class, String.class));
      GET_OPTIONAL = lookup.findVirtual(Registry.class, "getOptional", MethodType.methodType(Optional.class, idClass))
        .asType(MethodType.methodType(Optional.class, Registry.class, Object.class));
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("Cannot resolve Minecraft resource identifier lookup", failure);
    }
  }

  private RegistryLookup() {}

  @SuppressWarnings("unchecked")
  public static <T> Optional<T> getOptional(Registry<T> registry, String id) {
    try {
      Object key = TRY_PARSE.invokeExact(id);
      if (key == null) {
        return Optional.empty();
      }
      return (Optional<T>) GET_OPTIONAL.invokeExact(registry, key);
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot look up registry entry: " + id, failure);
    }
  }

  private static Class<?> resolveIdClass() throws ClassNotFoundException {
    ClassLoader loader = RegistryLookup.class.getClassLoader();
    try {
      return Class.forName("net.minecraft.resources.Identifier", false, loader);
    } catch (ClassNotFoundException ignored) {
      return Class.forName("net.minecraft.resources.ResourceLocation", false, loader);
    }
  }
}
