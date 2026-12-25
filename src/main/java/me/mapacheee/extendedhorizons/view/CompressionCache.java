package me.mapacheee.extendedhorizons.view;

import com.google.common.collect.MapMaker;
import io.netty.buffer.ByteBuf;
import me.mapacheee.extendedhorizons.compat.ChunkHash;
import net.minecraft.network.VarInt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

final class CompressionCache {

  private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
  private final Map<Object, Alias> packets = new MapMaker().weakKeys().makeMap();
  private final Map<Key, Entry> order = new LinkedHashMap<>();
  private final Object eviction = new Object();
  private final long maxBytes;
  private final LongAdder hits = new LongAdder();
  private final LongAdder misses = new LongAdder();
  private final LongAdder encodedHits = new LongAdder();
  private long bytes;

  CompressionCache(long maxBytes) {
    this.maxBytes = maxBytes;
  }

  Lookup lookup(ByteBuf source, int threshold) {
    Key key = hashKey(source, threshold);
    Entry entry = this.entries.get(key);
    if (entry != null) {
      if (!entry.recent) {
        entry.recent = true;
      }
      this.hits.increment();
      return new Lookup(key, entry.data());
    }
    this.misses.increment();
    return new Lookup(key, null);
  }

  Lookup lookup(Object packet, int threshold, int packetId) {
    Alias alias = this.packets.get(packet);
    if (alias == null || alias.packetId() != packetId || alias.key().threshold() != threshold) {
      return null;
    }
    Entry entry = this.entries.get(alias.key());
    if (entry == null) {
      return null;
    }
    if (!entry.recent) {
      entry.recent = true;
    }
    this.hits.increment();
    this.encodedHits.increment();
    return new Lookup(alias.key(), entry.data());
  }

  void remember(Object packet, int packetId, Key key) {
    this.packets.put(packet, new Alias(packetId, key));
  }

  void forgetPacket(Object packet) {
    Alias alias = this.packets.get(packet);
    if (alias != null) {
      this.packets.remove(packet, alias);
    }
  }

  void store(Lookup lookup, ByteBuf compressed) {
    int weight = compressed.readableBytes() + 192;
    Key key = lookup.key();
    if (weight > this.maxBytes || this.entries.containsKey(key)) {
      return;
    }
    byte[] data = new byte[compressed.readableBytes()];
    compressed.getBytes(compressed.readerIndex(), data);
    Entry entry = new Entry(data);
    synchronized (this.eviction) {
      if (this.order.containsKey(key)) {
        return;
      }
      this.order.put(key, entry);
      this.entries.put(key, entry);
      this.bytes += weight;
      if (this.bytes > this.maxBytes) {
        this.evictLocked();
      }
    }
  }

  private void evictLocked() {
    // Second-chance (Clock) eviction: give recently hit entries one reprieve before evicting.
    int maxRequeued = this.order.size();
    int requeued = 0;
    while (this.bytes > this.maxBytes && !this.order.isEmpty()) {
      var iterator = this.order.entrySet().iterator();
      var candidate = iterator.next();
      Key key = candidate.getKey();
      Entry entry = candidate.getValue();
      iterator.remove();
      if (entry.recent && requeued < maxRequeued) {
        entry.recent = false;
        this.order.put(key, entry);
        requeued++;
        continue;
      }
      this.entries.remove(key, entry);
      this.bytes -= entry.weight();
    }
  }

  Map<String, Long> stats() {
    long size;
    long count;
    synchronized (this.eviction) {
      size = this.bytes;
      count = this.order.size();
    }
    return Map.of("compressionHits", this.hits.sum(), "compressionMisses", this.misses.sum(),
      "compressionBytes", size, "compressionEntries", count, "encodedHits", this.encodedHits.sum());
  }

  // Paper collects native heightmaps into a HashMap. Decoded snapshots use
  // enum order. On a same-size mismatch, hash the slices directly in snapshot
  // order without allocating or copying the packet buffer.
  static boolean matchesOrderedHeightmaps(ByteBuf source, Key expected) {
    if (source.readableBytes() != expected.size()) {
      return false;
    }
    ByteBuf input = source.duplicate();
    int start = input.readerIndex();
    int entries;
    int[] offsets;
    try {
      VarInt.read(input); // packet id
      input.skipBytes(8); // chunk X and Z
      int count = VarInt.read(input);
      if (count < 2 || count > 16) {
        return false;
      }
      entries = input.readerIndex();
      offsets = new int[32];
      int last = -1;
      boolean ordered = true;
      for (int i = 0; i < count; i++) {
        int pos = input.readerIndex();
        int type = VarInt.read(input);
        int longs = VarInt.read(input);
        if (type < 0 || type >= 16 || offsets[2 * type] != 0 || longs < 0 || longs > input.readableBytes() / 8) {
          return false;
        }
        input.skipBytes(longs * 8);
        offsets[2 * type] = pos;
        offsets[2 * type + 1] = input.readerIndex() - pos;
        ordered &= type > last;
        last = type;
      }
      if (ordered) {
        return false;
      }
    } catch (RuntimeException ignored) {
      // A protocol translator can replace the packet format. Fail open.
      return false;
    }
    ChunkHash.StreamHasher hasher = new ChunkHash.StreamHasher();
    hasher.update(source, start, entries - start);
    for (int i = 0; i < offsets.length; i += 2) {
      if (offsets[i] != 0) {
        hasher.update(source, offsets[i], offsets[i + 1]);
      }
    }
    hasher.update(source, input.readerIndex(), input.readableBytes());
    long[] out = new long[2];
    hasher.finish(out);
    return out[0] == expected.a() && out[1] == expected.b();
  }

  private static Key hashKey(ByteBuf source, int threshold) {
    int length = source.readableBytes();
    long[] out = new long[2];
    ChunkHash.hash128(source, source.readerIndex(), length, out);
    return new Key(threshold, length, out[0], out[1]);
  }

  record Key(int threshold, int size, long a, long b) {}

  record Lookup(Key key, byte[] data) {}

  private record Alias(int packetId, Key key) {}

  private static final class Entry {
    private final byte[] data;
    private boolean recent;

    private Entry(byte[] data) {
      this.data = data;
    }

    byte[] data() {
      return this.data;
    }

    int weight() {
      return this.data.length + 192;
    }
  }
}
