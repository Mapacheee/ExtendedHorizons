package me.mapacheee.extendedhorizons.chunk;

import ca.spottedleaf.concurrentutil.executor.Cancellable;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.MapMaker;
import me.mapacheee.extendedhorizons.config.Config;
import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;

public final class ChunkSource implements AutoCloseable {

  private final Plugin plugin;
  private final ThreadPoolExecutor workers;
  private final Semaphore permits;
  private static final int MAX_LIGHT_LOADS = 2;
  private static final int STRIPE_COUNT = 64;
  private static final int STRIPE_MASK = STRIPE_COUNT - 1;
  private final Object[] stripes = new Object[STRIPE_COUNT];
  private final Object lightLock = new Object();
  private final ArrayDeque<LightRead> waitingForLight = new ArrayDeque<>();
  private int lightLoads;
  private final EnumMap<ChunkCodec.DiskIssue, LongAdder> diskIssues = new EnumMap<>(ChunkCodec.DiskIssue.class);
  private final LongAdder missingOnDisk = new LongAdder();
  private final LongAdder recoveredLight = new LongAdder();
  private final long maxCacheBytes;
  private final long ttlNanos;
  private final Cache<Key, Entry> cache;
  private final ConcurrentHashMap<Key, Job> pending = new ConcurrentHashMap<>();
  private final Map<Key, ChunkData.Revision> revisions;
  private final Cache<ChunkData.Signature, ChunkData> updateBaselines;
  private final Set<Block> hiddenBlocks;
  private final boolean surfaceShell;
  private final boolean stripNonRenderedContainers;
  private final Map<ServerLevel, ChunkMask> masks = new ConcurrentHashMap<>();
  private final LongAdder hits = new LongAdder();
  private final LongAdder shared = new LongAdder();
  private final LongAdder reads = new LongAdder();
  private final LongAdder captures = new LongAdder();
  private final LongAdder unavailable = new LongAdder();
  private final LongAdder failures = new LongAdder();
  private final LongAdder throttled = new LongAdder();
  private final LongAdder cacheBytes = new LongAdder();
  private final AtomicLong nextWarning = new AtomicLong();
  private final AtomicInteger active = new AtomicInteger();
  private volatile boolean closed;

  public ChunkSource(Plugin plugin, Config settings) {
    this.plugin = plugin;
    for (int i = 0; i < STRIPE_COUNT; i++) {
      this.stripes[i] = new Object();
    }
    int configuredWorkers = settings.workers();
    int processors = Runtime.getRuntime().availableProcessors();
    int workerCount = Math.min(configuredWorkers, Math.max(1, processors - 1));
    if (workerCount < configuredWorkers) {
      plugin.getLogger().info("Clamped chunk workers from " + configuredWorkers + " to " + workerCount
        + " (" + processors + " available processors)");
    }
    int maxInFlight = settings.globalInFlight();
    boolean updates = settings.chunkUpdates().enabled();
    Config.AntiXray antiXray = settings.antiXray();
    this.maxCacheBytes = settings.cacheBytes();
    this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(settings.cacheTtlMillis());
    this.cache = CacheBuilder.newBuilder()
      .maximumWeight(this.maxCacheBytes)
      .weigher((Key k, Entry e) -> e.weight())
      .removalListener(notification -> {
        Entry removed = (Entry) notification.getValue();
        if (removed != null) {
          this.cacheBytes.add(-removed.weight());
        }
      })
      .build();
    this.hiddenBlocks = antiXray.enabled() ? antiXray.blocks() : Set.of();
    this.surfaceShell = settings.culling().surfaceShell().enabled();
    this.stripNonRenderedContainers = this.surfaceShell && settings.culling().surfaceShell().stripNonRenderedContainers();
    this.permits = new Semaphore(maxInFlight);
    for (var issue : ChunkCodec.DiskIssue.values()) {
      this.diskIssues.put(issue, new LongAdder());
    }
    this.revisions = updates ? new MapMaker().weakValues().makeMap() : null;
    this.updateBaselines = updates ? CacheBuilder.newBuilder().concurrencyLevel(1).maximumWeight(this.maxCacheBytes)
      .weigher((ChunkData.Signature signature, ChunkData data) -> data.bytes() + 1024).build() : null;
    AtomicInteger sequence = new AtomicInteger();
    this.workers = new ThreadPoolExecutor(workerCount, workerCount, 0, TimeUnit.MILLISECONDS,
      new ArrayBlockingQueue<>(maxInFlight), task -> {
        Thread thread = new Thread(task, "EH-chunk-" + sequence.incrementAndGet());
        thread.setDaemon(true);
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        thread.setContextClassLoader(ChunkSource.class.getClassLoader());
        return thread;
      });
  }

  public boolean masking(World world) {
    return this.mask(((CraftWorld) world).getHandle()) != null;
  }

  private ChunkMask mask(ServerLevel level) {
    if (this.hiddenBlocks.isEmpty() && !level.paperConfig().anticheat.antiXray.enabled) {
      return null;
    }
    ChunkMask mask = this.masks.computeIfAbsent(level, key -> new ChunkMask(key, this.hiddenBlocks));
    return mask.empty() ? null : mask;
  }

  public boolean useShell(World world) {
    return this.surfaceShell && ChunkShell.supported(((CraftWorld) world).getHandle());
  }

  private Object stripe(int x, int z) {
    return this.stripes[((x * 0x9e3779b9) ^ (z * 0x85ebca6b)) & STRIPE_MASK];
  }

  private void withAllStripes(int index, Runnable action) {
    if (index == STRIPE_COUNT) {
      action.run();
      return;
    }
    synchronized (this.stripes[index]) {
      this.withAllStripes(index + 1, action);
    }
  }

  public CompletableFuture<ChunkData> tryRead(World world, int x, int z, boolean shelled) {
    if (this.closed) {
      return CompletableFuture.completedFuture(null);
    }
    Key key = new Key(world.getUID(), x, z, shelled);
    // Lock-free fast path for cache hits.
    Entry cached = this.cache.getIfPresent(key);
    if (cached != null) {
      if (System.nanoTime() < cached.expires()) {
        this.hits.increment();
        return CompletableFuture.completedFuture(cached.data());
      }
      this.cache.asMap().remove(key, cached);
    }
    Job job = null;
    boolean start = false;
    synchronized (this.stripe(x, z)) {
      if (this.closed) {
        return CompletableFuture.completedFuture(null);
      }
      cached = this.cache.getIfPresent(key);
      if (cached != null && System.nanoTime() >= cached.expires()) {
        this.cache.asMap().remove(key, cached);
        cached = null;
      }
      if (cached == null) {
        job = this.pending.get(key);
        if (job == null && this.permits.tryAcquire()) {
          job = new Job(key, this.revision(key), null);
          job.holdingPermit = true;
          this.pending.put(key, job);
          this.active.incrementAndGet();
          start = true;
        }
      }
    }
    if (cached != null) {
      this.hits.increment();
      return CompletableFuture.completedFuture(cached.data());
    }
    if (job == null) {
      this.throttled.increment();
      return null;
    }
    if (start) {
      this.startRead(world, job);
    } else {
      this.shared.increment();
    }
    return job.result.copy();
  }

  private static ChunkAccess getLoadedLightChunk(ServerLevel level, int x, int z) {
    LevelChunk full = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
    if (full != null) {
      return full;
    }
    var holder = level.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(x, z);
    return holder == null ? null : holder.getChunkIfPresent(ChunkStatus.LIGHT);
  }

  private void startRead(World world, Job job) {
    int x = job.key.x();
    int z = job.key.z();
    try {
      ServerLevel level = ((CraftWorld) world).getHandle();
      if (getLoadedLightChunk(level, x, z) == null) {
        this.readDisk(level, job);
      } else if (Bukkit.isOwnedByCurrentRegion(world, x, z)) {
        this.capture(world, level, job);
      } else {
        Bukkit.getRegionScheduler().execute(this.plugin, world, x, z, () -> this.capture(world, level, job));
      }
    } catch (RuntimeException | LinkageError exception) {
      this.finish(job, null, exception);
    }
  }

  public CompletableFuture<ChunkData> refresh(World world, int x, int z, boolean shelled) {
    if (this.revisions == null || this.closed) {
      return null;
    }
    Key key = new Key(world.getUID(), x, z, shelled);
    Job job;
    synchronized (this.stripe(x, z)) {
      if (this.closed) {
        return null;
      }
      Job previous = this.pending.get(key);
      if (waitingForEdit(previous)) {
        return null;
      }
      this.discardEdited(key, previous);
      job = new Job(key, this.revision(key), world);
      this.pending.put(key, job);
    }
    this.scheduleRefresh(job, 2L);
    return job.result.copy();
  }

  public void rememberUpdateBaseline(ChunkData data) {
    if (!this.closed && this.updateBaselines != null && data.signature() != null) {
      this.updateBaselines.put(data.signature().withoutLight(), data);
    }
  }

  public CompletableFuture<ChunkDelta> compareUpdate(World world, ChunkData.Signature signature, ChunkData next) {
    ChunkData previous = this.updateBaselines.getIfPresent(signature.withoutLight());
    if (previous == null || next.signature() == null) {
      return CompletableFuture.completedFuture(null);
    }
    ServerLevel level = ((CraftWorld) world).getHandle();
    try {
      return CompletableFuture.supplyAsync(() -> ChunkDelta.between(level, previous, signature, next), this.workers)
        .exceptionally(error -> null);
    } catch (RejectedExecutionException ignored) {
      return CompletableFuture.completedFuture(null);
    }
  }

  public void invalidateEdited(World world, int x, int z) {
    if (this.revisions == null) {
      return;
    }
    UUID worldId = world.getUID();
    synchronized (this.stripe(x, z)) {
      if (!this.closed) {
        this.invalidateKeyLocked(new Key(worldId, x, z, false));
        if (this.surfaceShell) {
          this.invalidateKeyLocked(new Key(worldId, x, z, true));
        }
      }
    }
  }

  private void invalidateKeyLocked(Key key) {
    Job previous = this.pending.get(key);
    if (!waitingForEdit(previous)) {
      this.discardEdited(key, previous);
      this.pending.remove(key);
    }
  }

  private static boolean waitingForEdit(Job job) {
    return job != null && job.refreshWorld != null && job.attempts == 0;
  }

  private void discardEdited(Key key, Job previous) {
    var revision = this.revisions.remove(key);
    if (revision != null) {
      revision.current = false;
    }
    this.cache.invalidate(key);
    if (previous != null) {
      previous.invalidated = true;
    }
  }

  private ChunkData.Revision revision(Key key) {
    return this.revisions == null ? null : this.revisions.computeIfAbsent(key, ignored -> new ChunkData.Revision());
  }

  private void scheduleRefresh(Job job, long delay) {
    try {
      Bukkit.getRegionScheduler().runDelayed(this.plugin, job.refreshWorld, job.key.x(), job.key.z(),
        task -> this.refresh(job), delay);
    } catch (RuntimeException | LinkageError exception) {
      job.invalidated = true;
      this.finish(job, null, exception);
    }
  }

  private void refresh(Job job) {
    boolean acquired;
    synchronized (this.stripe(job.key.x(), job.key.z())) {
      acquired = !this.closed && !job.invalidated && this.permits.tryAcquire();
      if (acquired) {
        job.holdingPermit = true;
        job.attempts++;
        this.active.incrementAndGet();
      }
    }
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
    } else if (acquired) {
      this.capture(job.refreshWorld, ((CraftWorld) job.refreshWorld).getHandle(), job);
    } else {
      this.scheduleRefresh(job, 2L);
    }
  }

  private void capture(World world, ServerLevel level, Job job) {
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
      return;
    }
    try {
      ChunkAccess chunk = getLoadedLightChunk(level, job.key.x(), job.key.z());
      if (chunk == null && job.recoveringLight) {
        this.finish(job, null, null);
      } else if (chunk == null) {
        this.readDisk(level, job);
      } else {
        this.captures.increment();
        ChunkData emptyData = ChunkCodec.tryEmptyLoaded(level, chunk, this.revisions != null);
        if (emptyData != null) {
          if (job.recoveringLight) {
            this.recoveredLight.increment();
          }
          this.finish(job, emptyData, null);
          return;
        }
        boolean useShell = job.key.shelled();
        boolean stripContainers = useShell && this.stripNonRenderedContainers;
        ChunkMask mask = this.mask(level);
        if (chunk instanceof LevelChunk levelChunk && !ChunkCodec.needsAsyncEncode(level, mask, useShell)) {
          ChunkData data = ChunkCodec.loadedDirect(level, levelChunk, this.revisions != null);
          if (job.recoveringLight && data != null) {
            this.recoveredLight.increment();
          }
          this.finish(job, data, null);
          return;
        }
        ChunkCodec.LoadedSnapshot snapshot = ChunkCodec.captureLoaded(level, chunk, mask, stripContainers);
        if (snapshot == null) {
          this.finish(job, null, null);
          return;
        }
        try {
          this.workers.execute(() -> {
            try {
              if (this.closed || job.invalidated) {
                this.finish(job, null, null);
                return;
              }
              ChunkData data = ChunkCodec.encodeLoaded(level, snapshot, mask, useShell, this.revisions != null);
              if (job.recoveringLight && data != null) {
                this.recoveredLight.increment();
              }
              this.finish(job, data, null);
            } catch (RuntimeException | LinkageError exception) {
              this.finish(job, null, exception);
            }
          });
        } catch (RejectedExecutionException exception) {
          this.finish(job, null, this.closed ? null : exception);
        }
      }
    } catch (RuntimeException | LinkageError exception) {
      this.finish(job, null, exception);
    }
  }

  private void readDisk(ServerLevel level, Job job) {
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
      return;
    }
    this.reads.increment();
    job.io = MoonriseRegionFileIO.loadDataAsync(level, job.key.x(), job.key.z(),
      MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (tag, failure) -> {
        if (failure != null || tag == null || this.closed || job.invalidated) {
          if (failure == null && tag == null && !this.closed && !job.invalidated) {
            this.missingOnDisk.increment();
            job.diskUnavailable = true;
          }
          this.finish(job, null, failure);
          return;
        }
        try {
          this.workers.execute(() -> {
            try {
              if (this.closed || job.invalidated) {
                this.finish(job, null, null);
                return;
              }
              boolean useShell = job.key.shelled();
              var result = ChunkCodec.disk(level, job.key.x(), job.key.z(), tag, this.mask(level),
                useShell, useShell && this.stripNonRenderedContainers, this.revisions != null);
              if (result.issue() != null) {
                this.diskIssues.get(result.issue()).increment();
              }
              boolean migrated = result.issue() == ChunkCodec.DiskIssue.RETROGEN_LIGHT;
              if (migrated || result.issue() == ChunkCodec.DiskIssue.LIGHT) {
                this.recoverLight(new LightRead(level, job, migrated));
              } else {
                job.diskUnavailable = result.issue() != null;
                this.finish(job, result.data(), null);
              }
            } catch (RuntimeException | LinkageError exception) {
              this.finish(job, null, exception);
            }
          });
        } catch (RejectedExecutionException exception) {
          this.finish(job, null, this.closed ? null : exception);
        }
      }, false, Priority.LOW);
    if (this.closed && job.io != null) {
      job.io.cancel();
    }
  }

  private record LightRead(ServerLevel level, Job job, boolean migrated) {
  }

  private void recoverLight(LightRead read) {
    if (this.closed || read.job.finished) {
      return;
    }
    LightRead next;
    synchronized (this.lightLock) {
      if (this.closed || read.job.finished) {
        return;
      }
      // Waiting reads still own their global permits. Queue the job without
      // retaining its NBT or rereading the region on every retry.
      this.waitingForLight.addLast(read);
      next = this.nextLightLocked();
    }
    if (next != null) {
      this.startLightRead(next);
    }
  }

  private LightRead nextLightLocked() {
    while (this.lightLoads < MAX_LIGHT_LOADS && !this.waitingForLight.isEmpty()) {
      LightRead next = this.waitingForLight.removeFirst();
      if (!next.job.finished) {
        this.lightLoads++;
        next.job.recoveringLight = true;
        return next;
      }
    }
    return null;
  }

  private void startLightRead(LightRead read) {
    try {
      if (this.closed || read.job.invalidated) {
        this.finish(read.job, null, null);
      } else {
        this.loadLight(read.level, read.job, read.migrated);
      }
    } catch (RuntimeException | LinkageError error) {
      this.finish(read.job, null, error);
    }
  }

  private void loadLight(ServerLevel level, Job job, boolean migrated) {
    World world = level.getWorld();
    int x = job.key.x();
    int z = job.key.z();
    // Bukkit's non-generating FULL load rejects a migrated chunk persisted at
    // NOISE_BIOMES. Recheck its original status on the region thread before
    // asking Paper to finish the pending biome pass and lighting, without ticking it.
    CompletableFuture<?> load = migrated
      ? loadToStatus(level, x, z, ChunkStatus.EMPTY).thenCompose(existing -> {
          if (existing == null || this.closed || job.invalidated || existing.getHighestGeneratedStatus() != ChunkStatus.FULL) {
            return CompletableFuture.completedFuture(null);
          }
          return loadToStatus(level, x, z, ChunkStatus.LIGHT);
        })
      : world.getChunkAtAsync(x, z, false, false);
    load.whenComplete((chunk, error) -> {
      if (chunk == null || error != null || this.closed || job.invalidated) {
        this.finish(job, null, error);
        return;
      }
      try {
        if (Bukkit.isOwnedByCurrentRegion(world, x, z)) {
          this.capture(world, level, job);
        } else {
          Bukkit.getRegionScheduler().execute(this.plugin, world, x, z, () -> this.capture(world, level, job));
        }
      } catch (RuntimeException | LinkageError exception) {
        this.finish(job, null, exception);
      }
    });
  }

  private static CompletableFuture<ChunkAccess> loadToStatus(ServerLevel level, int x, int z, ChunkStatus status) {
    var result = new CompletableFuture<ChunkAccess>();
    level.moonrise$getChunkTaskScheduler().scheduleChunkLoad(x, z, status, true, Priority.LOW, result::complete);
    return result;
  }

  private void finish(Job job, ChunkData data, Throwable failure) {
    boolean retry;
    boolean wasRecovering;
    LightRead nextLight = null;
    synchronized (this.stripe(job.key.x(), job.key.z())) {
      if (job.finished) {
        return;
      }
      wasRecovering = job.recoveringLight;
      if (wasRecovering) {
        job.recoveringLight = false;
      }
      if (job.holdingPermit) {
        job.holdingPermit = false;
        this.permits.release();
        this.active.decrementAndGet();
      }
      retry = data == null && !this.closed && !job.invalidated && job.refreshWorld != null && job.attempts < 4;
      if (!retry) {
        job.finished = true;
        this.pending.remove(job.key, job);
        if (!this.closed && !job.invalidated) {
          if (data != null && job.revision != null) {
            data = new ChunkData(data.packet(), data.bytes(), job.revision, data.signature(), data.lightPacket(),
              data.modified(), data.surfaceMaxY());
          }
          this.cache(job, data);
        }
      }
    }
    if (wasRecovering) {
      synchronized (this.lightLock) {
        this.lightLoads--;
        nextLight = this.nextLightLocked();
      }
    }
    if (nextLight != null) {
      this.startLightRead(nextLight);
    }
    if (retry) {
      this.scheduleRefresh(job, 1L << job.attempts);
    } else if (job.revision != null && !job.revision.current) {
      job.result.complete(new ChunkData(null, 0, job.revision));
    } else if (failure != null) {
      this.failures.increment();
      long now = System.nanoTime();
      long previous = this.nextWarning.get();
      if (!this.closed && now >= previous && this.nextWarning.compareAndSet(previous, now + TimeUnit.SECONDS.toNanos(30))) {
        this.plugin.getLogger().log(Level.WARNING, "Cannot prepare extended chunk " + job.key, failure);
      }
      job.result.completeExceptionally(failure);
    } else {
      if (data == null) {
        this.unavailable.increment();
      }
      job.result.complete(this.closed || job.invalidated ? null : data);
    }
  }

  private void cache(Job job, ChunkData data) {
    // Load/unload events invalidate these entries immediately. A bounded expiry
    // also picks up regions written externally without a Bukkit event.
    long duration = data != null ? this.ttlNanos : TimeUnit.SECONDS.toNanos(job.diskUnavailable ? 15 : 1);
    Entry entry = new Entry(data, System.nanoTime() + duration);
    if (entry.weight() <= this.maxCacheBytes) {
      this.cacheBytes.add(entry.weight());
      this.cache.put(job.key, entry);
    } else {
      this.cache.invalidate(job.key);
    }
  }

  public void invalidate(World world, int x, int z) {
    UUID worldId = world.getUID();
    Key rawKey = new Key(worldId, x, z, false);
    Key shelledKey = this.surfaceShell ? new Key(worldId, x, z, true) : null;
    synchronized (this.stripe(x, z)) {
      this.cache.invalidate(rawKey);
      invalidatePending(this.pending.get(rawKey));
      if (shelledKey != null) {
        this.cache.invalidate(shelledKey);
        invalidatePending(this.pending.get(shelledKey));
      }
    }
  }

  private static void invalidatePending(Job job) {
    if (job != null && job.refreshWorld == null && !job.recoveringLight) {
      job.invalidated = true;
    }
  }

  public void invalidate(World world) {
    this.masks.remove(((CraftWorld) world).getHandle());
    UUID id = world.getUID();
    var cancelled = new ArrayList<Job>();
    this.withAllStripes(0, () -> {
      // A world may be reloaded with the same UUID. Do not let a completion
      // repopulate its cache between eviction and invalidating the old reads.
      this.cache.asMap().keySet().removeIf(key -> key.world().equals(id));
      if (this.revisions != null) {
        this.revisions.forEach((key, revision) -> {
          if (key.world().equals(id)) {
            revision.current = false;
            this.revisions.remove(key, revision);
          }
        });
      }
      this.pending.forEach((key, job) -> {
        if (key.world().equals(id)) {
          job.invalidated = true;
          cancelled.add(job);
        }
      });
      cancelled.forEach(job -> this.pending.remove(job.key, job));
    });
    synchronized (this.lightLock) {
      this.waitingForLight.removeIf(read -> read.job.key.world().equals(id));
    }
    for (Job job : cancelled) {
      Cancellable io = job.io;
      if (io != null) {
        io.cancel();
      }
      this.finish(job, null, null);
    }
  }

  public Map<String, Long> stats() {
    this.cache.cleanUp();
    var stats = new HashMap<>(Map.ofEntries(
      Map.entry("cacheBytes", Math.max(0L, this.cacheBytes.sum())),
      Map.entry("cacheEntries", this.cache.size()),
      Map.entry("cacheHits", this.hits.sum()),
      Map.entry("sharedReads", this.shared.sum()),
      Map.entry("diskReads", this.reads.sum()),
      Map.entry("loadedCaptures", this.captures.sum()),
      Map.entry("unavailable", this.unavailable.sum()),
      Map.entry("failures", this.failures.sum()),
      Map.entry("throttled", this.throttled.sum()),
      Map.entry("inFlight", (long) this.active.get()),
      Map.entry("missingOnDisk", this.missingOnDisk.sum()),
      Map.entry("recoveredLight", this.recoveredLight.sum())
    ));
    this.diskIssues.forEach((reason, count) -> stats.put("diskRejected." + reason.name(), count.sum()));
    return stats;
  }

  @Override
  public void close() {
    Job[][] holder = new Job[1][];
    this.withAllStripes(0, () -> {
      this.closed = true;
      this.cache.invalidateAll();
      this.cacheBytes.reset();
      holder[0] = this.pending.values().toArray(Job[]::new);
    });
    synchronized (this.lightLock) {
      this.waitingForLight.clear();
    }
    for (Job job : holder[0]) {
      job.invalidated = true;
      Cancellable io = job.io;
      if (io != null) {
        io.cancel();
      }
      this.finish(job, null, null);
    }
    this.workers.shutdownNow();
    if (this.updateBaselines != null) {
      this.updateBaselines.invalidateAll();
    }
  }

  private record Key(UUID world, int x, int z, boolean shelled) {
  }

  private record Entry(ChunkData data, long expires) {
    private int weight() {
      return this.data == null ? 128 : this.data.bytes() + 1024
        + (this.data.signature() != null && LightPacketAccess.copiesData() ? this.data.signature().lightBytes() : 0);
    }
  }

  private static final class Job {
    private final Key key;
    private final ChunkData.Revision revision;
    private final World refreshWorld;
    private final CompletableFuture<ChunkData> result = new CompletableFuture<>();
    private volatile boolean finished;
    private boolean holdingPermit;
    private volatile boolean recoveringLight;
    private boolean diskUnavailable;
    private int attempts;
    private volatile boolean invalidated;
    private volatile Cancellable io;

    private Job(Key key, ChunkData.Revision revision, World refreshWorld) {
      this.key = key;
      this.revision = revision;
      this.refreshWorld = refreshWorld;
    }
  }
}
