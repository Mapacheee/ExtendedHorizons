package me.mapacheee.extendedhorizons.compat;

import io.netty.buffer.ByteBuf;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Vectorized 128-bit MurmurHash3 helper with heap {@link VarHandle} and single-NIO-buffer
 * fast paths plus a zero-allocation streaming hasher for slice-by-slice hashing.
 */
public final class ChunkHash {

  private static final long C1 = 0x87c37b91114253d5L;
  private static final long C2 = 0x4cf5ad432745937fL;
  private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  private ChunkHash() {}

  public static void hash128(ByteBuf buf, int offset, int length, long[] out) {
    if (buf.hasArray()) {
      hashArray(buf.array(), buf.arrayOffset() + offset, length, out);
    } else if (buf.nioBufferCount() == 1 && length > 0) {
      // Never mutate the cached ByteBuffer's byte order returned by internalNioBuffer.
      hashNio(buf.internalNioBuffer(offset, length), length, out);
    } else {
      hashGeneric(buf, offset, length, out);
    }
  }

  private static void hashArray(byte[] array, int base, int length, long[] out) {
    long h1 = 0L;
    long h2 = 0L;
    int nblocks = length >>> 4;
    for (int i = 0; i < nblocks; i++) {
      int idx = base + (i << 4);
      long k1 = (long) LONG_LE.get(array, idx);
      long k2 = (long) LONG_LE.get(array, idx + 8);
      k1 = Long.rotateLeft(k1 * C1, 31) * C2;
      h1 ^= k1;
      h1 = Long.rotateLeft(h1, 27) + h2;
      h1 = h1 * 5L + 0x52dce729L;

      k2 = Long.rotateLeft(k2 * C2, 33) * C1;
      h2 ^= k2;
      h2 = Long.rotateLeft(h2, 31) + h1;
      h2 = h2 * 5L + 0x38495ab5L;
    }
    int tail = base + (nblocks << 4);
    long k1 = 0L;
    long k2 = 0L;
    switch (length & 15) {
      case 15: k2 ^= ((long) array[tail + 14] & 0xffL) << 48;
      case 14: k2 ^= ((long) array[tail + 13] & 0xffL) << 40;
      case 13: k2 ^= ((long) array[tail + 12] & 0xffL) << 32;
      case 12: k2 ^= ((long) array[tail + 11] & 0xffL) << 24;
      case 11: k2 ^= ((long) array[tail + 10] & 0xffL) << 16;
      case 10: k2 ^= ((long) array[tail + 9] & 0xffL) << 8;
      case 9:  k2 ^= ((long) array[tail + 8] & 0xffL);
               h2 ^= Long.rotateLeft(k2 * C2, 33) * C1;
      case 8:  k1 ^= ((long) array[tail + 7] & 0xffL) << 56;
      case 7:  k1 ^= ((long) array[tail + 6] & 0xffL) << 48;
      case 6:  k1 ^= ((long) array[tail + 5] & 0xffL) << 40;
      case 5:  k1 ^= ((long) array[tail + 4] & 0xffL) << 32;
      case 4:  k1 ^= ((long) array[tail + 3] & 0xffL) << 24;
      case 3:  k1 ^= ((long) array[tail + 2] & 0xffL) << 16;
      case 2:  k1 ^= ((long) array[tail + 1] & 0xffL) << 8;
      case 1:  k1 ^= ((long) array[tail] & 0xffL);
               h1 ^= Long.rotateLeft(k1 * C1, 31) * C2;
      default: break;
    }
    avalanche(h1, h2, length, out);
  }

  private static void hashNio(ByteBuffer nio, int length, long[] out) {
    long h1 = 0L;
    long h2 = 0L;
    int nblocks = length >>> 4;
    boolean bigEndian = nio.order() == ByteOrder.BIG_ENDIAN;
    int base = nio.position();
    for (int i = 0; i < nblocks; i++) {
      int idx = base + (i << 4);
      long k1 = nio.getLong(idx);
      long k2 = nio.getLong(idx + 8);
      if (bigEndian) {
        k1 = Long.reverseBytes(k1);
        k2 = Long.reverseBytes(k2);
      }
      k1 = Long.rotateLeft(k1 * C1, 31) * C2;
      h1 ^= k1;
      h1 = Long.rotateLeft(h1, 27) + h2;
      h1 = h1 * 5L + 0x52dce729L;

      k2 = Long.rotateLeft(k2 * C2, 33) * C1;
      h2 ^= k2;
      h2 = Long.rotateLeft(h2, 31) + h1;
      h2 = h2 * 5L + 0x38495ab5L;
    }
    int tail = base + (nblocks << 4);
    long k1 = 0L;
    long k2 = 0L;
    switch (length & 15) {
      case 15: k2 ^= ((long) nio.get(tail + 14) & 0xffL) << 48;
      case 14: k2 ^= ((long) nio.get(tail + 13) & 0xffL) << 40;
      case 13: k2 ^= ((long) nio.get(tail + 12) & 0xffL) << 32;
      case 12: k2 ^= ((long) nio.get(tail + 11) & 0xffL) << 24;
      case 11: k2 ^= ((long) nio.get(tail + 10) & 0xffL) << 16;
      case 10: k2 ^= ((long) nio.get(tail + 9) & 0xffL) << 8;
      case 9:  k2 ^= ((long) nio.get(tail + 8) & 0xffL);
               h2 ^= Long.rotateLeft(k2 * C2, 33) * C1;
      case 8:  k1 ^= ((long) nio.get(tail + 7) & 0xffL) << 56;
      case 7:  k1 ^= ((long) nio.get(tail + 6) & 0xffL) << 48;
      case 6:  k1 ^= ((long) nio.get(tail + 5) & 0xffL) << 40;
      case 5:  k1 ^= ((long) nio.get(tail + 4) & 0xffL) << 32;
      case 4:  k1 ^= ((long) nio.get(tail + 3) & 0xffL) << 24;
      case 3:  k1 ^= ((long) nio.get(tail + 2) & 0xffL) << 16;
      case 2:  k1 ^= ((long) nio.get(tail + 1) & 0xffL) << 8;
      case 1:  k1 ^= ((long) nio.get(tail) & 0xffL);
               h1 ^= Long.rotateLeft(k1 * C1, 31) * C2;
      default: break;
    }
    avalanche(h1, h2, length, out);
  }

  private static void hashGeneric(ByteBuf buf, int offset, int length, long[] out) {
    long h1 = 0L;
    long h2 = 0L;
    int nblocks = length >>> 4;
    for (int i = 0; i < nblocks; i++) {
      int idx = offset + (i << 4);
      long k1 = buf.getLongLE(idx);
      long k2 = buf.getLongLE(idx + 8);
      k1 = Long.rotateLeft(k1 * C1, 31) * C2;
      h1 ^= k1;
      h1 = Long.rotateLeft(h1, 27) + h2;
      h1 = h1 * 5L + 0x52dce729L;

      k2 = Long.rotateLeft(k2 * C2, 33) * C1;
      h2 ^= k2;
      h2 = Long.rotateLeft(h2, 31) + h1;
      h2 = h2 * 5L + 0x38495ab5L;
    }
    int tail = offset + (nblocks << 4);
    long k1 = 0L;
    long k2 = 0L;
    switch (length & 15) {
      case 15: k2 ^= ((long) buf.getByte(tail + 14) & 0xffL) << 48;
      case 14: k2 ^= ((long) buf.getByte(tail + 13) & 0xffL) << 40;
      case 13: k2 ^= ((long) buf.getByte(tail + 12) & 0xffL) << 32;
      case 12: k2 ^= ((long) buf.getByte(tail + 11) & 0xffL) << 24;
      case 11: k2 ^= ((long) buf.getByte(tail + 10) & 0xffL) << 16;
      case 10: k2 ^= ((long) buf.getByte(tail + 9) & 0xffL) << 8;
      case 9:  k2 ^= ((long) buf.getByte(tail + 8) & 0xffL);
               h2 ^= Long.rotateLeft(k2 * C2, 33) * C1;
      case 8:  k1 ^= ((long) buf.getByte(tail + 7) & 0xffL) << 56;
      case 7:  k1 ^= ((long) buf.getByte(tail + 6) & 0xffL) << 48;
      case 6:  k1 ^= ((long) buf.getByte(tail + 5) & 0xffL) << 40;
      case 5:  k1 ^= ((long) buf.getByte(tail + 4) & 0xffL) << 32;
      case 4:  k1 ^= ((long) buf.getByte(tail + 3) & 0xffL) << 24;
      case 3:  k1 ^= ((long) buf.getByte(tail + 2) & 0xffL) << 16;
      case 2:  k1 ^= ((long) buf.getByte(tail + 1) & 0xffL) << 8;
      case 1:  k1 ^= ((long) buf.getByte(tail) & 0xffL);
               h1 ^= Long.rotateLeft(k1 * C1, 31) * C2;
      default: break;
    }
    avalanche(h1, h2, length, out);
  }

  public static boolean isAllByte(byte[] data, byte expected) {
    int length = data.length;
    long target = (expected & 0xFFL) * 0x0101_0101_0101_0101L;
    int i = 0;
    for (; i <= length - 8; i += 8) {
      if ((long) LONG_LE.get(data, i) != target) {
        return false;
      }
    }
    for (; i < length; i++) {
      if (data[i] != expected) {
        return false;
      }
    }
    return true;
  }

  private static void avalanche(long h1, long h2, int length, long[] out) {
    h1 ^= length;
    h2 ^= length;
    h1 += h2;
    h2 += h1;
    h1 = fmix64(h1);
    h2 = fmix64(h2);
    h1 += h2;
    h2 += h1;
    out[0] = h1;
    out[1] = h2;
  }

  private static long fmix64(long k) {
    k ^= k >>> 33;
    k *= 0xff51afd7ed558ccdL;
    k ^= k >>> 33;
    k *= 0xc4ceb9fe1a85ec53L;
    k ^= k >>> 33;
    return k;
  }

  /**
   * Streaming 128-bit MurmurHash3 hasher that produces the exact same output as
   * {@link #hash128(ByteBuf, int, int, long[])} without copying slices into a contiguous buffer.
   */
  public static final class StreamHasher {

    private final byte[] carry = new byte[16];
    private int carryLen;
    private long h1;
    private long h2;
    private int totalLen;

    public void update(ByteBuf buf, int offset, int length) {
      if (length <= 0) {
        return;
      }
      this.totalLen += length;
      int pos = offset;
      int rem = length;
      if (this.carryLen > 0) {
        int take = Math.min(16 - this.carryLen, rem);
        buf.getBytes(pos, this.carry, this.carryLen, take);
        this.carryLen += take;
        pos += take;
        rem -= take;
        if (this.carryLen == 16) {
          this.mixBlock((long) LONG_LE.get(this.carry, 0), (long) LONG_LE.get(this.carry, 8));
          this.carryLen = 0;
        }
      }
      int blocks = rem >>> 4;
      if (blocks > 0) {
        if (buf.hasArray()) {
          this.mixBlocksArray(buf.array(), buf.arrayOffset() + pos, blocks);
        } else if (buf.nioBufferCount() == 1) {
          this.mixBlocksNio(buf.internalNioBuffer(pos, blocks << 4), blocks);
        } else {
          this.mixBlocksGeneric(buf, pos, blocks);
        }
        int consumed = blocks << 4;
        pos += consumed;
        rem -= consumed;
      }
      if (rem > 0) {
        buf.getBytes(pos, this.carry, 0, rem);
        this.carryLen = rem;
      }
    }

    private void mixBlocksArray(byte[] array, int base, int blocks) {
      for (int i = 0; i < blocks; i++) {
        int idx = base + (i << 4);
        this.mixBlock((long) LONG_LE.get(array, idx), (long) LONG_LE.get(array, idx + 8));
      }
    }

    private void mixBlocksNio(ByteBuffer nio, int blocks) {
      boolean bigEndian = nio.order() == ByteOrder.BIG_ENDIAN;
      int base = nio.position();
      for (int i = 0; i < blocks; i++) {
        int idx = base + (i << 4);
        long k1 = nio.getLong(idx);
        long k2 = nio.getLong(idx + 8);
        if (bigEndian) {
          k1 = Long.reverseBytes(k1);
          k2 = Long.reverseBytes(k2);
        }
        this.mixBlock(k1, k2);
      }
    }

    private void mixBlocksGeneric(ByteBuf buf, int pos, int blocks) {
      for (int i = 0; i < blocks; i++) {
        int idx = pos + (i << 4);
        this.mixBlock(buf.getLongLE(idx), buf.getLongLE(idx + 8));
      }
    }

    public void finish(long[] out) {
      long k1 = 0L;
      long k2 = 0L;
      long t1 = this.h1;
      long t2 = this.h2;
      switch (this.carryLen) {
        case 15: k2 ^= ((long) this.carry[14] & 0xffL) << 48;
        case 14: k2 ^= ((long) this.carry[13] & 0xffL) << 40;
        case 13: k2 ^= ((long) this.carry[12] & 0xffL) << 32;
        case 12: k2 ^= ((long) this.carry[11] & 0xffL) << 24;
        case 11: k2 ^= ((long) this.carry[10] & 0xffL) << 16;
        case 10: k2 ^= ((long) this.carry[9] & 0xffL) << 8;
        case 9:  k2 ^= ((long) this.carry[8] & 0xffL);
                 t2 ^= Long.rotateLeft(k2 * C2, 33) * C1;
        case 8:  k1 ^= ((long) this.carry[7] & 0xffL) << 56;
        case 7:  k1 ^= ((long) this.carry[6] & 0xffL) << 48;
        case 6:  k1 ^= ((long) this.carry[5] & 0xffL) << 40;
        case 5:  k1 ^= ((long) this.carry[4] & 0xffL) << 32;
        case 4:  k1 ^= ((long) this.carry[3] & 0xffL) << 24;
        case 3:  k1 ^= ((long) this.carry[2] & 0xffL) << 16;
        case 2:  k1 ^= ((long) this.carry[1] & 0xffL) << 8;
        case 1:  k1 ^= ((long) this.carry[0] & 0xffL);
                 t1 ^= Long.rotateLeft(k1 * C1, 31) * C2;
        default: break;
      }
      avalanche(t1, t2, this.totalLen, out);
    }

    private void mixBlock(long k1, long k2) {
      k1 = Long.rotateLeft(k1 * C1, 31) * C2;
      this.h1 ^= k1;
      this.h1 = Long.rotateLeft(this.h1, 27) + this.h2;
      this.h1 = this.h1 * 5L + 0x52dce729L;

      k2 = Long.rotateLeft(k2 * C2, 33) * C1;
      this.h2 ^= k2;
      this.h2 = Long.rotateLeft(this.h2, 31) + this.h1;
      this.h2 = this.h2 * 5L + 0x38495ab5L;
    }
  }
}
