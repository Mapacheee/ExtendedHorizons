package me.mapacheee.extendedhorizons.view;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.MessageToByteEncoder;
import me.mapacheee.extendedhorizons.chunk.ChunkData;
import me.mapacheee.extendedhorizons.compat.ChunkHash;
import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkCompressionTest {

  @Test
  void handoffIgnoresOnlyHeightmapOrderingAndPreservesTheOriginalPacket() {
    var cache = new CompressionCache(4096);
    ByteBuf snapshot = Unpooled.buffer();
    ByteBuf nativePacket = Unpooled.buffer();
    try {
      snapshot.writeByte(40).writeLong(123).writeByte(2);
      snapshot.writeByte(1).writeByte(1).writeLong(11);
      snapshot.writeByte(4).writeByte(1).writeLong(44);
      snapshot.writeInt(456);
      var expected = cache.lookup(snapshot, 256).key();
      nativePacket.writeZero(5).skipBytes(5);
      nativePacket.writeByte(40).writeLong(123).writeByte(2);
      nativePacket.writeByte(4).writeByte(1).writeLong(44);
      nativePacket.writeByte(1).writeByte(1).writeLong(11);
      nativePacket.writeInt(456);
      var original = cache.lookup(nativePacket, 256).key();
      assertTrue(CompressionCache.matchesOrderedHeightmaps(nativePacket, expected));
      assertEquals(5, nativePacket.readerIndex());
      assertEquals(original, cache.lookup(nativePacket, 256).key());
      nativePacket.setInt(nativePacket.writerIndex() - 4, 457);
      assertFalse(CompressionCache.matchesOrderedHeightmaps(nativePacket, expected));
      nativePacket.setInt(nativePacket.writerIndex() - 4, 456);
      nativePacket.setLong(17, 45);
      assertFalse(CompressionCache.matchesOrderedHeightmaps(nativePacket, expected));
      nativePacket.setByte(16, 127);
      assertFalse(CompressionCache.matchesOrderedHeightmaps(nativePacket, expected));
    } finally {
      snapshot.release();
      nativePacket.release();
    }
  }

  @Test
  void countsEncodedFramesForFreshCachedAndLightOnlyWrites() {
    var channel = new EmbeddedChannel();
    try {
      var pipeline = channel.pipeline();
      pipeline.addLast("prepender", new Varint21LengthFieldPrepender());
      pipeline.addLast("compress", new CompressionEncoder(64));
      pipeline.addLast("encoder", new MessageToByteEncoder<Packet<?>>() {
        @Override
        protected void encode(ChannelHandlerContext ctx, Packet<?> message, ByteBuf out) {
          out.writeByte(1);
          out.writeZero(4096);
        }
      });
      pipeline.addLast("stream", new ChannelOutboundHandlerAdapter());
      var ctx = pipeline.context("stream");
      var metrics = new ViewMetrics();
      var cache = new CompressionCache(4096);
      var compression = new ChunkCompression(cache, metrics, true);
      var packet = emptyChunk();
      var light = LightPacketAccess.packet(0, 0, PacketAccess.lightData(packet));
      var data = new ChunkData(packet, 4096, null, null, light, false, Integer.MAX_VALUE);

      int first = writeAndCheckSize(channel, ctx, compression, data, false);
      assertTrue(first < data.bytes());
      assertEquals(first, writeAndCheckSize(channel, ctx, compression, data, false));
      assertEquals(1L, cache.stats().get("compressionHits"));

      assertEquals(0, compression.writeTerrain(ctx, data, ctx.newPromise(), false, true, data.bytes()));
      channel.flushOutbound();
      assertNull(channel.readOutbound());

      int lightBytes = writeAndCheckSize(channel, ctx, compression, data, true);
      assertEquals(2L * first + lightBytes, metrics.measuredTerrainBytes.sum());
      assertEquals(0, metrics.estimatedTerrainBytes.sum());

      compression.remove(ctx);
      pipeline.remove("compress");
      int estimate = compression.writeTerrain(ctx, data, ctx.newPromise(), false, false, data.bytes());
      channel.flushOutbound();
      ByteBuf frame = channel.readOutbound();
      try {
        assertTrue(estimate >= frame.readableBytes());
      } finally {
        frame.release();
      }
      assertEquals(estimate, metrics.estimatedTerrainBytes.sum());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void chunkHashMatchesAcrossHeapDirectSlicedAndCompositeBuffers() {
    Random rng = new Random(12345L);
    long[] expected = new long[2];
    long[] actual = new long[2];
    int[] lengths = new int[514];
    for (int i = 0; i <= 512; i++) {
      lengths[i] = i;
    }
    lengths[513] = 32768;

    for (int length : lengths) {
      byte[] raw = new byte[length];
      rng.nextBytes(raw);
      ByteBuf heap = Unpooled.wrappedBuffer(raw);
      ByteBuf direct = Unpooled.directBuffer(length).writeBytes(raw);
      ByteBuf padded = Unpooled.directBuffer(length + 7);
      padded.writeZero(3).writeBytes(raw).writeZero(4);
      ByteBuf sliced = padded.slice(3, length);
      int split = length / 2;
      ByteBuf composite = Unpooled.wrappedBuffer(
        Unpooled.wrappedBuffer(raw, 0, split),
        Unpooled.directBuffer(length - split).writeBytes(raw, split, length - split)
      );
      try {
        ChunkHash.hash128(heap, 0, length, expected);
        ChunkHash.hash128(direct, 0, length, actual);
        assertArrayEquals(expected, actual, "direct mismatch for len=" + length);
        ChunkHash.hash128(sliced, 0, length, actual);
        assertArrayEquals(expected, actual, "sliced mismatch for len=" + length);
        ChunkHash.hash128(composite, 0, length, actual);
        assertArrayEquals(expected, actual, "composite mismatch for len=" + length);
      } finally {
        heap.release();
        direct.release();
        padded.release();
        composite.release();
      }
    }
  }

  @Test
  void orderedHeightmapsMatchAcrossSliceAlignments() {
    var cache = new CompressionCache(4096);
    for (int pad = 0; pad < 16; pad++) {
      ByteBuf snapshot = Unpooled.buffer();
      ByteBuf nativeBuf = Unpooled.directBuffer();
      try {
        snapshot.writeByte(40).writeLong(123).writeByte(2);
        snapshot.writeByte(1).writeByte(1).writeLong(11);
        snapshot.writeByte(4).writeByte(1).writeLong(44);
        snapshot.writeZero(pad);
        snapshot.writeInt(789);
        var expected = cache.lookup(snapshot, 256).key();

        nativeBuf.writeZero(pad).skipBytes(pad);
        nativeBuf.writeByte(40).writeLong(123).writeByte(2);
        nativeBuf.writeByte(4).writeByte(1).writeLong(44);
        nativeBuf.writeByte(1).writeByte(1).writeLong(11);
        nativeBuf.writeZero(pad);
        nativeBuf.writeInt(789);
        assertTrue(CompressionCache.matchesOrderedHeightmaps(nativeBuf, expected), "Mismatch for pad=" + pad);
        assertEquals(pad, nativeBuf.readerIndex());
      } finally {
        snapshot.release();
        nativeBuf.release();
      }
    }
  }

  @Test
  void secondChanceEvictionRetainsHotEntryOverColdEntries() {
    // Each entry with 10-byte payload weighs 202 bytes; capacity fits exactly 2 entries.
    var cache = new CompressionCache(420);
    ByteBuf b1 = Unpooled.wrappedBuffer(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
    ByteBuf b2 = Unpooled.wrappedBuffer(new byte[]{11, 12, 13, 14, 15, 16, 17, 18, 19, 20});
    ByteBuf b3 = Unpooled.wrappedBuffer(new byte[]{21, 22, 23, 24, 25, 26, 27, 28, 29, 30});
    try {
      var l1 = cache.lookup(b1, 256);
      cache.store(l1, b1);
      var l2 = cache.lookup(b2, 256);
      cache.store(l2, b2);
      // Mark entry 1 as recently used (entry 2 stays cold).
      assertNotNull(cache.lookup(b1, 256).data());
      // Storing entry 3 must evict cold entry 2 and retain hot entry 1.
      var l3 = cache.lookup(b3, 256);
      cache.store(l3, b3);
      assertNotNull(cache.lookup(b1, 256).data());
      assertNull(cache.lookup(b2, 256).data());
      assertNotNull(cache.lookup(b3, 256).data());
    } finally {
      b1.release();
      b2.release();
      b3.release();
    }
  }

  private static int writeAndCheckSize(EmbeddedChannel channel, ChannelHandlerContext ctx, ChunkCompression compression,
    ChunkData data, boolean lightOnly) {
    int bytes = compression.writeTerrain(ctx, data, ctx.newPromise(), lightOnly, false, data.bytes());
    channel.flushOutbound();
    ByteBuf frame = channel.readOutbound();
    try {
      assertEquals(frame.readableBytes(), bytes);
    } finally {
      frame.release();
    }
    return bytes;
  }

  private static ClientboundLevelChunkWithLightPacket emptyChunk() {
    var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
    try {
      buf.writeInt(0);
      buf.writeInt(0);
      // Empty heightmaps, section data, block entities, light masks and light arrays.
      buf.writeZero(9);
      return ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
    } finally {
      buf.release();
    }
  }
}
