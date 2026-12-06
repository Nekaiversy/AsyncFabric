/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.asyncfabric.impl.async.world;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import net.asyncfabric.impl.async.AsyncSchedulerImpl;

/**
 * Entry point the level mixin calls to decide whether it may tick entities in parallel.
 *
 * <p>Keeps the decision out of the mixin: the mixin only asks "should I hand this tick over?",
 * and everything else — safety checks, the guard, the fallback — lives here, where it can be
 * read and tested.
 */
public final class ParallelWorldTick {
	private static final Logger LOGGER = LoggerFactory.getLogger("AsyncFabric/World");
	/** System property to opt into experimental parallel world ticking. */
	public static final String PARALLEL_PROPERTY = "asyncfabric.world.parallel";

	private static final RaceGuard GUARD = new RaceGuard();
	private static final ParallelLevelTick TICKER = new ParallelLevelTick(GUARD);
	private static final ParallelChunkTick CHUNK_TICKER = new ParallelChunkTick(GUARD);
	private static final boolean PARALLEL_ENABLED_BY_PROPERTY;

	static {
		PARALLEL_ENABLED_BY_PROPERTY = Boolean.parseBoolean(System.getProperty(PARALLEL_PROPERTY, "false"));

		if (PARALLEL_ENABLED_BY_PROPERTY) {
			LOGGER.warn("Experimental parallel world ticking is enabled with -D{}=true; "
					+ "world callbacks may still access state outside their region", PARALLEL_PROPERTY);
		}
	}

	private ParallelWorldTick() {
	}

	/** @return {@code true} if world ticking may be parallelised this run */
	public static boolean isEnabled() {
		return PARALLEL_ENABLED_BY_PROPERTY && GUARD.isParallelEnabled() && !AsyncSchedulerImpl.isWorkerThread();
	}

	/**
	 * Fire-and-forget wrapper used by the mixin for the cheap safety checks.
	 *
	 * @param entities the entities this level will tick
	 * @return {@code true} if the caller should use the parallel path
	 */
	public static boolean shouldParallelise(List<Entity> entities) {
		if (!isEnabled()) return false;

		// a single entity cannot overlap with anything; the bookkeeping would cost more than it saves
		return entities.size() > 1;
	}

	/** Set with {@code -Dasyncfabric.world.debug=true} to log every parallel tick. */
	private static final boolean DEBUG = Boolean.getBoolean("asyncfabric.world.debug");

	/**
	 * Write queue of the chunk/block-entity tick currently running, if any.
	 *
	 * <p>Held here rather than passed around because the mixin on {@code Level.setBlock} has no
	 * other way to reach it: block writes happen deep inside {@code randomTick} and block entity
	 * tickers, far from the orchestrator that would otherwise own the queue.
	 */
	private static volatile BlockWriteQueue activeWrites;
	/** Guards the one-time warning about a missing accessor mixin. */
	private static final AtomicBoolean ACCESSOR_WARNING = new AtomicBoolean();

	/**
	 * Makes {@code queue} the target for block writes issued by workers during this tick.
	 *
	 * @param queue the queue, or {@code null} to stop accepting
	 */
	public static void setActiveWriteQueue(BlockWriteQueue queue) {
		activeWrites = queue;
	}

	/** @return the queue workers should submit cross-region writes to, or {@code null} */
	public static BlockWriteQueue activeWriteQueue() {
		return activeWrites;
	}

	/**
	 * Base random source captured on the game thread, per level, for the duration of one tick.
	 *
	 * <p>Workers must never call {@code level.getRandom()} to obtain a fork: on a worker that call
	 * is redirected back into this class, which would recurse forever. The base is therefore
	 * captured once, on the game thread, before any worker starts.
	 */
	private static final java.util.Map<Object, net.minecraft.util.RandomSource> RANDOM_BASE =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Per-thread random sources for workers, keyed by level.
	 *
	 * <p>{@code Level.random} is a single {@code LegacyRandomSource} and is not thread-safe; two
	 * workers drawing from it at once corrupt its seed. Each worker therefore forks its own copy.
	 */
	private static final java.util.Map<Object, ThreadLocal<net.minecraft.util.RandomSource>> WORKER_RANDOM =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Captures the level's random source so workers can fork from it. Called on the game thread
	 * before a parallel tick starts.
	 *
	 * @param level the level about to be ticked
	 */
	public static void beginRandomScope(net.minecraft.world.level.Level level) {
		RANDOM_BASE.put(level, level.getRandom());
	}

	/**
	 * Releases the captured source and every worker's fork for this level. Called on the game
	 * thread after the parallel tick finished, so nothing leaks between ticks.
	 *
	 * @param level the level that was ticked
	 */
	public static void endRandomScope(net.minecraft.world.level.Level level) {
		RANDOM_BASE.remove(level);
		java.util.Map<Object, ThreadLocal<net.minecraft.util.RandomSource>> ignored = WORKER_RANDOM;
		ThreadLocal<net.minecraft.util.RandomSource> perThread = ignored.remove(level);

		if (perThread != null) perThread.remove();
	}

	/**
	 * @param level the level the calling worker is ticking
	 * @return a random source private to the calling thread, forked from the tick's base
	 */
	public static net.minecraft.util.RandomSource workerRandom(net.minecraft.world.level.Level level) {
		ThreadLocal<net.minecraft.util.RandomSource> perThread =
				WORKER_RANDOM.computeIfAbsent(level, ignored -> new ThreadLocal<>());

		net.minecraft.util.RandomSource source = perThread.get();

		if (source == null) {
			net.minecraft.util.RandomSource base = RANDOM_BASE.get(level);

			if (base == null) {
				// scope was not opened: this is a worker outside a parallel tick, which should not
				// happen. Fall back to the shared source rather than failing the tick.
				base = net.minecraft.util.RandomSource.create();
			}

			// fork() advances the source's seed; workers must not fork the shared source together.
			synchronized (base) {
				source = base.fork();
			}

			perThread.set(source);
		}

		return source;
	}

	/**
	 * Queues a block write that a worker must not perform itself.
	 *
	 * @param level the level being written
	 * @param packedPos the packed block position
	 * @param write performs the write on the game thread
	 * @return the value the caller should see, i.e. {@code true}
	 */
	public static boolean submitBlockWrite(Object level, long packedPos, Runnable write) {
		BlockWriteQueue queue = activeWrites;

		if (queue == null) {
			throw new IllegalStateException("Block write from a worker outside an active parallel tick");
		}

		return queue.submit(packedPos, write);
	}

	/**
	 * Ticks the entities of {@code level} in parallel over disjoint regions.
	 *
	 * @param level the level being ticked
	 * @param entities the entities vanilla would tick
	 * @param failures receives per-entity failures
	 * @return how far the tick got; only {@link TickOutcome#SKIPPED} may be replayed
	 */
	public static TickOutcome tickEntities(ServerLevel level, List<Entity> entities, java.util.function.Consumer<Entity> vanillaTick,
			java.util.function.Consumer<Throwable> failures) {
		try {
			TickOutcome outcome = TICKER.tickEntities(level, entities, vanillaTick, failures);

			if (DEBUG) {
				LOGGER.info("Parallel world tick {} for {}: {} entities -> {}",
						level.getGameTime(), level.dimension(), entities.size(), outcome);
			}

			return outcome;
		} catch (Throwable t) {
			// An exception can escape after a worker advanced an entity. Never replay the complete
			// entity snapshot unless the batch explicitly proved that no work was submitted.
			LOGGER.error("Parallel entity tick for {} failed with unknown progress; skipping sequential replay", level, t);
			GUARD.recordPartial(level.getGameTime(), t);

			return TickOutcome.PARTIAL;
		}
	}

	/** @return the guard, for diagnostics and tests */
	public static RaceGuard guard() {
		return GUARD;
	}

	/**
	 * Ticks the block-ticking chunks of a level in parallel when that is safe, or runs vanilla's own
	 * loop otherwise.
	 *
	 * <p>Called from the redirect on {@code ServerChunkCache.tickChunks}. Collecting the chunks
	 * first is required: partitioning by region needs the whole set, and
	 * {@code forEachBlockTickingChunk} only exposes one chunk at a time.
	 *
	 * @param level the level being ticked
	 * @param map the chunk map providing the block-ticking chunks
	 * @param ticker vanilla's per-chunk consumer
	 */
	public static void tickChunks(ServerLevel level, net.minecraft.server.level.ChunkMap map,
			java.util.function.Consumer<net.minecraft.world.level.chunk.LevelChunk> ticker) {
		if (!isEnabled()) {
			map.forEachBlockTickingChunk(ticker);

			return;
		}

		List<net.minecraft.world.level.chunk.LevelChunk> chunks = new ArrayList<>();
		map.forEachBlockTickingChunk(chunks::add);

		if (chunks.size() < 2) {
			// nothing to overlap; vanilla's loop is cheaper than the bookkeeping
			for (net.minecraft.world.level.chunk.LevelChunk chunk : chunks) {
				ticker.accept(chunk);
			}

			return;
		}

		int[] chunkXs = new int[chunks.size()];
		int[] chunkZs = new int[chunks.size()];

		for (int i = 0; i < chunks.size(); i++) {
			long packed = chunks.get(i).getPos().pack();
			chunkXs[i] = net.minecraft.world.level.ChunkPos.getX(packed);
			chunkZs[i] = net.minecraft.world.level.ChunkPos.getZ(packed);
		}

		int size = RegionGrid.defaultRegionSize();
		TickPlan plan = TickPlan.build(chunkXs, chunkZs, List.of(), size);
		RegionGrid grid = gridFor(chunkXs, chunkZs, size);

		BlockWriteQueue writes = new BlockWriteQueue();
		beginRandomScope(level);
		setActiveWriteQueue(writes);

		try {
			TickOutcome outcome = CHUNK_TICKER.tickChunks(plan, grid, chunkXs, chunkZs,
					index -> ticker.accept(chunks.get(index)), writes,
					throwable -> LOGGER.error("Chunk tick failed in {}", level, throwable));

			if (outcome.shouldRunSequentialFallback()) {
				// nothing ran, or the run was abandoned before the barrier: replay vanilla's loop so
				// every chunk is ticked exactly once
				for (net.minecraft.world.level.chunk.LevelChunk chunk : chunks) {
					ticker.accept(chunk);
				}
			}

			if (DEBUG) {
				LOGGER.info("Parallel chunk tick {} for {}: {} chunks, {} deferred writes -> {}",
						level.getGameTime(), level.dimension(), chunks.size(), writes.size(), outcome);
			}
		} catch (Throwable t) {
			LOGGER.error("Parallel chunk tick for {} failed with unknown progress; skipping sequential replay", level, t);
			GUARD.recordPartial(level.getGameTime(), t);
		} finally {
			setActiveWriteQueue(null);
			endRandomScope(level);
		}
	}

	/**
	 * Collects a level's ticking block entities, doing vanilla's pending-to-active merge first.
	 *
	 * <p>Vanilla moves entries from {@code pendingBlockEntityTickers} into {@code
	 * blockEntityTickers} at the start of every tick; the replacement has to do the same or a block
	 * entity added this tick would wait a tick.
	 *
	 * @param level the level being ticked
	 * @return a snapshot of the tickers, or {@code null} if the list is not reachable
	 */
	public static List<net.minecraft.world.level.block.entity.TickingBlockEntity> collectBlockEntityTickers(
			ServerLevel level) {
		if (!(level instanceof BlockEntityTickerList)) {
			// the accessor mixin was not applied, which means the module is broken. Say so once
			// instead of silently losing the speedup with no trace in the log.
			if (ACCESSOR_WARNING.compareAndSet(false, true)) {
				LOGGER.error("Block entity accessor mixin is not applied ({} is not a {}); "
						+ "block entities will tick sequentially. This is a bug in the mixin config.",
						level.getClass().getName(), BlockEntityTickerList.class.getSimpleName());
			}

			return null;
		}

		BlockEntityTickerList tickers = (BlockEntityTickerList) level;

		// vanilla merges the pending list into the active one at the start of the tick; the
		// replacement does the same so a block entity placed this tick is not skipped
		tickers.asyncfabricMergePending();

		return new ArrayList<>(tickers.asyncfabricBlockEntityTickers());
	}

	/**
	 * Ticks one contiguous, eligible block-entity run collected by vanilla's own tick loop.
	 *
	 * <p>The caller keeps vanilla's removal, freeze and chunk-eligibility checks and uses
	 * {@link OrderedTickBatch} to place a barrier before every unsafe ticker.
	 *
	 * @param level the level being ticked
	 * @param tickers a contiguous run of eligible tickers, in vanilla order
	 * @param tick runs one of them
	 * @return progress; only {@link TickOutcome#SKIPPED} permits sequential replay of this run
	 */
	public static TickOutcome tickBlockEntities(ServerLevel level,
			List<net.minecraft.world.level.block.entity.TickingBlockEntity> tickers,
			java.util.function.Consumer<net.minecraft.world.level.block.entity.TickingBlockEntity> tick) {
		if (!isEnabled() || tickers.size() < 2) return TickOutcome.SKIPPED;

		for (net.minecraft.world.level.block.entity.TickingBlockEntity ticker : tickers) {
			if (!BlockEntitySafety.isSafe(ticker.getType())) return TickOutcome.SKIPPED;
		}

		java.util.function.Consumer<Throwable> failures =
				throwable -> LOGGER.error("Block entity tick failed in {}", level, throwable);
		BlockWriteQueue previous = activeWriteQueue();
		BlockWriteQueue writes = new BlockWriteQueue();
		beginRandomScope(level);
		setActiveWriteQueue(writes);

		try {
			int length = tickers.size();
			int[] chunkXs = new int[length];
			int[] chunkZs = new int[length];

			for (int i = 0; i < length; i++) {
				net.minecraft.core.BlockPos pos = tickers.get(i).getPos();
				chunkXs[i] = pos.getX() >> 4;
				chunkZs[i] = pos.getZ() >> 4;
			}

			int size = RegionGrid.defaultRegionSize();
			TickPlan plan = TickPlan.build(chunkXs, chunkZs, List.of(), size);
			RegionGrid grid = gridFor(chunkXs, chunkZs, size);

			return CHUNK_TICKER.tickBlockEntities(plan, grid, chunkXs, chunkZs,
					identity(length), i -> {
						net.minecraft.world.level.block.entity.TickingBlockEntity ticker = tickers.get(i);

						if (!ticker.isRemoved()) tick.accept(ticker);
					}, writes, failures);
		} catch (Throwable t) {
			LOGGER.error("Parallel block entity tick for {} failed with unknown progress; skipping sequential replay", level, t);
			GUARD.recordPartial(level.getGameTime(), t);

			return TickOutcome.PARTIAL;
		} finally {
			setActiveWriteQueue(previous);
			endRandomScope(level);
		}
	}

	private static int[] identity(int length) {
		int[] indices = new int[length];

		for (int i = 0; i < length; i++) {
			indices[i] = i;
		}

		return indices;
	}

	private static RegionGrid gridFor(int[] chunkXs, int[] chunkZs, int size) {
		int minX = Integer.MAX_VALUE;
		int minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE;
		int maxZ = Integer.MIN_VALUE;

		for (int i = 0; i < chunkXs.length; i++) {
			minX = Math.min(minX, chunkXs[i]);
			maxX = Math.max(maxX, chunkXs[i]);
			minZ = Math.min(minZ, chunkZs[i]);
			maxZ = Math.max(maxZ, chunkZs[i]);
		}

		return new RegionGrid(minX, minZ, maxX, maxZ, size);
	}
}
