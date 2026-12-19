package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import me.mapacheee.extendedhorizons.chunk.ChunkData;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.SocketChannel;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

final class ChunkCompression extends ChannelOutboundHandlerAdapter {

  private static final Logger ENCODER_LOGGER = LoggerFactory.getLogger(PacketEncoder.class);

  private final CompressionCache cache;
  private final ViewMetrics metrics;
  private final boolean reuseEncodedChunks;
  private final Long2ObjectOpenHashMap<Delivery> delivered = new Long2ObjectOpenHashMap<>();
  private final ChannelOutboundHandlerAdapter capture = new ChannelOutboundHandlerAdapter() {
    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
      CompressionCache.Lookup lookup = pending;
      pending = null;
      if (message instanceof ByteBuf compressed) {
        if (promise == measuredWrite) {
          measuredBytes = framedSize(compressed.readableBytes());
        }
        if (lookup != null) {
          cache.store(lookup, compressed);
        }
      }
      ctx.write(message, promise);
    }
  };
  private CompressionCache.Lookup pending;
  private ChannelPromise measuredWrite;
  private int measuredBytes;
  private boolean chunk;
  private boolean deduplicate;
  private long suppressedWrites;
  private long position;
  private Object sharedPacket;
  private ChannelHandlerContext encoder;
  private ChannelHandlerContext compressor;
  private int packetId = -1;

  ChunkCompression(CompressionCache cache, ViewMetrics metrics, boolean reuseEncodedChunks) {
    this.cache = cache;
    this.metrics = metrics;
    this.reuseEncodedChunks = reuseEncodedChunks;
  }

  // Both writes and duplicate checks run synchronously on the channel event loop.
  // Report suppressions so the native batch count matches what reached the client.
  boolean writeChunk(ChannelHandlerContext ctx, ClientboundLevelChunkWithLightPacket packet, long key, ChannelPromise promise,
    boolean deduplicate) {
    long before = this.suppressedWrites;
    this.writeChunk(ctx, packet, key, promise, deduplicate, false);
    return before == this.suppressedWrites;
  }

  int writeTerrain(ChannelHandlerContext ctx, ChunkData data, ChannelPromise promise, boolean lightOnly,
    boolean deduplicate, int uncompressedBytes) {
    return this.writeTerrain(ctx, PacketAccess.chunkKey(data.packet()), data, promise, lightOnly, deduplicate, uncompressedBytes);
  }

  int writeTerrain(ChannelHandlerContext ctx, long key, ChunkData data, ChannelPromise promise, boolean lightOnly,
    boolean deduplicate, int uncompressedBytes) {
    ChannelPromise previousWrite = this.measuredWrite;
    int previousBytes = this.measuredBytes;
    this.measuredWrite = promise;
    this.measuredBytes = -1;
    try {
      if (lightOnly) {
        this.forget(key);
        ctx.write(data.lightPacket(), promise);
      } else {
        this.writeChunk(ctx, data.packet(), key, promise, deduplicate, true);
      }
      if (promise.isDone() && !promise.isSuccess()) {
        return 0;
      }
      if (this.measuredBytes >= 0) {
        this.metrics.measuredTerrainBytes.add(this.measuredBytes);
        return this.measuredBytes;
      }
      // The packet ID and length prefix may not be included in the source size.
      int estimate = framedSize(uncompressedBytes + 5);
      this.metrics.estimatedTerrainBytes.add(estimate);
      return estimate;
    } finally {
      this.measuredWrite = previousWrite;
      this.measuredBytes = previousBytes;
    }
  }

  private void writeChunk(ChannelHandlerContext ctx, ClientboundLevelChunkWithLightPacket packet, long key, ChannelPromise promise,
    boolean deduplicate, boolean shared) {
    var pipeline = ctx.pipeline();
    ChannelHandlerContext compressor = pipeline.context("compress");
    ChannelHandlerContext encoder = pipeline.context("encoder");
    if (compressor == null || !(compressor.handler() instanceof CompressionEncoder)
      || encoder == null || !compressor.executor().inEventLoop() || !encoder.executor().inEventLoop()) {
      this.forget(key);
      ctx.write(packet, promise);
      return;
    }
    if (pipeline.context(this) == null) {
      pipeline.addBefore("compress", "extendedhorizons_compressed", this.capture);
      pipeline.addAfter("compress", "extendedhorizons_compression", this);
    }
    if (this.encoder != encoder || this.compressor != compressor) {
      this.encoder = encoder;
      this.compressor = compressor;
      this.packetId = -1;
    }
    boolean canonical = this.reuseEncodedChunks && shared && !ENCODER_LOGGER.isDebugEnabled()
      && this.canonical(ctx, compressor, encoder);
    if (this.reuseEncodedChunks && shared && !canonical) {
      this.cache.forgetPacket(packet);
    }
    if (canonical && this.packetId >= 0) {
      var lookup = this.cache.lookup(packet, ((CompressionEncoder) compressor.handler()).getThreshold(), this.packetId);
      if (lookup != null) {
        if (deduplicate && this.duplicate(key, lookup, null)) {
          this.suppress(promise);
        } else {
          JvmProfiler.INSTANCE.onPacketSent(ConnectionProtocol.PLAY, packet.type(), ctx.channel().remoteAddress(), lookup.key().size());
          this.writeCached(compressor, lookup.data(), this.track(key, lookup, promise));
        }
        return;
      }
    }
    boolean previous = this.chunk;
    boolean previousDeduplicate = this.deduplicate;
    long previousPosition = this.position;
    Object previousPacket = this.sharedPacket;
    this.chunk = true;
    this.deduplicate = deduplicate;
    this.position = key;
    this.sharedPacket = canonical ? packet : null;
    try {
      ctx.write(packet, promise);
    } finally {
      this.chunk = previous;
      this.deduplicate = previousDeduplicate;
      this.position = previousPosition;
      this.sharedPacket = previousPacket;
    }
  }

  private boolean canonical(ChannelHandlerContext ctx, ChannelHandlerContext compressor, ChannelHandlerContext encoder) {
    if (!(ctx.channel() instanceof SocketChannel) || compressor.handler().getClass() != CompressionEncoder.class
      || encoder.handler().getClass() != PacketEncoder.class) {
      return false;
    }
    return this.canonicalOrder(ctx, compressor, encoder);
  }

  boolean canonicalOrder(ChannelHandlerContext ctx, ChannelHandlerContext compressor, ChannelHandlerContext encoder) {
    VarHandle nextHandle = PipelineWalk.NEXT;
    if (nextHandle != null && PipelineWalk.CONTEXT_CLASS.isInstance(compressor)) {
      Object node = nextHandle.getVolatile(compressor);
      if (node == null || ((ChannelHandlerContext) node).handler() != this) {
        return false;
      }
      node = nextHandle.getVolatile(node);
      if (node != encoder) {
        return false;
      }
      for (node = nextHandle.getVolatile(node); node != null; node = nextHandle.getVolatile(node)) {
        if (node == ctx) {
          return true;
        }
        ChannelHandlerContext current = (ChannelHandlerContext) node;
        var handler = current.handler();
        if (handler == null || !isAllowedBetweenEncoderAndStream(current.name(), handler)) {
          return false;
        }
      }
      return false;
    }
    int stage = 0; // 0=seeking compress, 1=expect this, 2=expect encoder, 3=between encoder and ctx
    for (var entry : ctx.pipeline()) {
      var handler = entry.getValue();
      if (stage == 0) {
        if (handler == compressor.handler()) {
          stage = 1;
        }
      } else if (stage == 1) {
        if (handler != this) {
          return false;
        }
        stage = 2;
      } else if (stage == 2) {
        if (handler != encoder.handler()) {
          return false;
        }
        stage = 3;
      } else {
        if (handler == ctx.handler()) {
          return true;
        }
        if (handler == null || !isAllowedBetweenEncoderAndStream(entry.getKey(), handler)) {
          return false;
        }
      }
    }
    return false;
  }

  private static boolean isAllowedBetweenEncoderAndStream(String name, Object handler) {
    Class<?> type = handler.getClass();
    return type == PacketBundleUnpacker.class || type == FarPlayerChannel.class
      || ("hackfix".equals(name) && type.getEnclosingClass() == Connection.class
        && type.getSuperclass() == ChannelOutboundHandlerAdapter.class);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
    if (!this.chunk || !(message instanceof ByteBuf source)) {
      ctx.write(message, promise);
      return;
    }
    ChannelHandlerContext compressor = this.compressor;
    if (compressor == null || compressor.isRemoved()) {
      compressor = ctx.pipeline().context("compress");
    }
    if (compressor == null || !(compressor.handler() instanceof CompressionEncoder compressionEncoder)) {
      ctx.write(message, promise);
      return;
    }
    CompressionCache.Lookup lookup = this.cache.lookup(source, compressionEncoder.getThreshold());
    this.packetId = packetId(source);
    if (this.sharedPacket != null) {
      this.cache.remember(this.sharedPacket, this.packetId, lookup.key());
    }
    if (this.deduplicate && this.duplicate(this.position, lookup, source)) {
      source.release();
      this.suppress(promise);
      return;
    }
    promise = this.track(this.position, lookup, promise);
    if (lookup.data() != null) {
      source.release();
      this.writeCached(compressor, lookup.data(), promise);
      return;
    }
    CompressionCache.Lookup previous = this.pending;
    this.pending = lookup;
    try {
      ctx.write(message, promise);
    } finally {
      this.pending = previous;
    }
  }

  private boolean duplicate(long key, CompressionCache.Lookup lookup, ByteBuf source) {
    Delivery known = this.delivered.get(key);
    if (known == null || !known.confirmed) {
      return false;
    }
    return lookup.key().equals(known.key) || (source != null && known.key.threshold() == lookup.key().threshold()
      && CompressionCache.matchesOrderedHeightmaps(source, known.key));
  }

  private void suppress(ChannelPromise promise) {
    this.suppressedWrites++;
    if (promise == this.measuredWrite) {
      this.measuredBytes = 0;
    }
    this.metrics.suppressed.increment();
    promise.trySuccess();
  }

  private static int framedSize(int bytes) {
    return bytes + VarInt.getByteSize(bytes);
  }

  boolean confirmed(long key) {
    Delivery known = this.delivered.get(key);
    return known != null && known.confirmed;
  }

  private ChannelPromise track(long key, CompressionCache.Lookup lookup, ChannelPromise promise) {
    Delivery delivery = new Delivery(lookup.key());
    this.delivered.put(key, delivery);
    promise = promise.unvoid();
    promise.addListener(result -> {
      if (this.delivered.get(key) == delivery) {
        if (result.isSuccess()) {
          delivery.confirmed = true;
        } else {
          this.delivered.remove(key);
        }
      }
    });
    return promise;
  }

  private void writeCached(ChannelHandlerContext compressor, byte[] data, ChannelPromise promise) {
    ByteBuf copy = compressor.alloc().ioBuffer(data.length, data.length).writeBytes(data);
    CompressionCache.Lookup previous = this.pending;
    this.pending = null;
    try {
      compressor.write(copy, promise);
    } finally {
      this.pending = previous;
    }
  }

  private static int packetId(ByteBuf buffer) {
    int value = 0;
    for (int i = 0; i < 5; i++) {
      int next = buffer.getUnsignedByte(buffer.readerIndex() + i);
      value |= (next & 127) << (i * 7);
      if ((next & 128) == 0) {
        return value;
      }
    }
    throw new IllegalStateException("Invalid chunk packet ID");
  }

  void forget(long key) {
    this.delivered.remove(key);
  }

  void clear() {
    this.delivered.clear();
  }

  void remove(ChannelHandlerContext ctx) {
    var pipeline = ctx.pipeline();
    if (pipeline.context(this) != null) {
      pipeline.remove(this);
    }
    if (pipeline.context(this.capture) != null) {
      pipeline.remove(this.capture);
    }
    this.compressor = null;
    this.encoder = null;
  }

  private static final class Delivery {
    private final CompressionCache.Key key;
    private boolean confirmed;

    private Delivery(CompressionCache.Key key) {
      this.key = key;
    }
  }

  private static final class PipelineWalk {
    private static final Class<?> CONTEXT_CLASS;
    private static final VarHandle NEXT;

    static {
      Class<?> cls = null;
      VarHandle handle = null;
      try {
        cls = Class.forName("io.netty.channel.AbstractChannelHandlerContext");
        var lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());
        handle = lookup.findVarHandle(cls, "next", cls);
      } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      }
      CONTEXT_CLASS = cls;
      NEXT = handle;
    }
  }
}
