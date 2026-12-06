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

package net.asyncfabric.test.async.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.spongepowered.asm.mixin.MixinEnvironment;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import net.asyncfabric.impl.async.AsyncSchedulerImpl;
import net.asyncfabric.impl.async.world.BlockEntitySafety;
import net.asyncfabric.impl.async.world.BlockEntityTickerList;
import net.asyncfabric.impl.async.world.ParallelWorldTick;
import net.asyncfabric.impl.async.world.RegionContext;
import net.asyncfabric.impl.async.world.RegionGrid;
import net.asyncfabric.impl.async.world.TickPlan;

/** Exercises the transformed Minecraft loop in the server-side JUnit JVM, without starting a server. */
@EnabledIfSystemProperty(named = "fabric.side", matches = "server")
class ServerWorldMixinTest {
	private static final String SAFE_TYPE = "asyncfabric_test:headless_safe_ticker";
	private static final String UNSAFE_TYPE = "asyncfabric_test:headless_unsafe_ticker";

	@BeforeAll
	static void bootstrapMinecraft() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@BeforeEach
	void prepareWorldTick() {
		ParallelWorldTick.guard().reset();
		BlockEntitySafety.resetRegistrations();
		BlockEntitySafety.registerSafe(SAFE_TYPE);
		assertTrue(ParallelWorldTick.isEnabled(), "serverTest must opt in before ParallelWorldTick is loaded");
	}

	@AfterEach
	void resetWorldTick() {
		ParallelWorldTick.guard().reset();
		BlockEntitySafety.resetRegistrations();
		AsyncSchedulerImpl.shutdown();
	}

	@Test
	void serverMixinsApplyToMinecraftClasses() {
		assertTrue(BlockEntityTickerList.class.isAssignableFrom(Level.class), "the Level mixin must be applied");
		MixinEnvironment.getCurrentEnvironment().audit();
	}

	@Test
	void workerBlockRandomPositionPreservesVanillaMasksWithoutAdvancingSharedLcg() throws Exception {
		Fixture fixture = new Fixture(true);
		Field randValue = field("randValue");
		int seed = 12345;
		randValue.setInt(fixture.level, seed);
		int advanced = seed * 3 + 1013904223;
		int vanillaBits = advanced >> 2;

		BlockPos ordinary = fixture.level.getBlockRandomPos(10, 20, 30, 7);

		assertEquals(new BlockPos(10 + (vanillaBits & 15), 20 + ((vanillaBits >> 16) & 7),
				30 + ((vanillaBits >> 8) & 15)), ordinary);
		assertEquals(advanced, randValue.getInt(fixture.level));
		RandomSource base = mock(RandomSource.class);
		RandomSource worker = mock(RandomSource.class);
		doReturn(worker).when(base).fork();
		int randomValue = 0x6B34CFE3;
		doReturn(randomValue).when(worker).nextInt();
		fixture.useRandom(base);
		int workerBits = randomValue >> 2;

		inRegion(fixture, () -> assertEquals(new BlockPos(10 + (workerBits & 15),
				20 + ((workerBits >> 16) & 7), 30 + ((workerBits >> 8) & 15)),
				fixture.level.getBlockRandomPos(10, 20, 30, 7)));

		assertEquals(advanced, randValue.getInt(fixture.level), "worker coordinates must not mutate randValue");
		verify(worker).nextInt();
		verify(base, never()).nextInt();
	}

	@Test
	void tickChunkReadsTheSharedRandomOnlyOutsideAWorkerRegion() throws Exception {
		Fixture fixture = new Fixture(true);
		LevelChunk chunk = emptyChunk();
		RandomSource base = mock(RandomSource.class);
		RandomSource worker = mock(RandomSource.class);
		doReturn(worker).when(base).fork();
		doReturn(1).when(base).nextInt(48);
		doReturn(1).when(worker).nextInt(48);
		fixture.useRandom(base);

		fixture.level.tickChunk(chunk, 1);

		verify(base).nextInt(48);
		verify(worker, never()).nextInt(anyInt());
		clearInvocations(base, worker);

		inRegion(fixture, () -> fixture.level.tickChunk(chunk, 1));

		verify(worker).nextInt(48);
		verify(base, never()).nextInt(anyInt());
	}

	@Test
	void tickThunderReadsTheSharedRandomOnlyOutsideAWorkerRegion() throws Exception {
		Fixture fixture = new Fixture(true);
		LevelChunk chunk = emptyChunk();
		RandomSource base = mock(RandomSource.class);
		RandomSource worker = mock(RandomSource.class);
		doReturn(worker).when(base).fork();
		doReturn(1).when(base).nextInt(100000);
		doReturn(1).when(worker).nextInt(100000);
		doReturn(true).when(fixture.level).isRaining();
		doReturn(true).when(fixture.level).isThundering();
		fixture.useRandom(base);

		fixture.level.tickThunder(chunk);

		verify(base).nextInt(100000);
		verify(worker, never()).nextInt(anyInt());
		clearInvocations(base, worker);

		inRegion(fixture, () -> fixture.level.tickThunder(chunk));

		verify(worker).nextInt(100000);
		verify(base, never()).nextInt(anyInt());
	}

	@Test
	void disabledFrozenLoopStillMergesPendingAndRemovesDiscardedTickers() throws Exception {
		disableParallelTicks();
		Fixture fixture = new Fixture(false);
		Ticker removed = new Ticker(0, SAFE_TYPE);
		removed.removed = true;
		Ticker active = new Ticker(64, SAFE_TYPE);
		Ticker pending = new Ticker(128, SAFE_TYPE);
		fixture.active.addAll(List.of(removed, active));
		fixture.pending.add(pending);

		fixture.level.tickBlockEntities();

		assertEquals(List.of(active, pending), fixture.active);
		assertTrue(fixture.pending.isEmpty());
		assertEquals(0, removed.ticks.get());
		assertEquals(0, active.ticks.get());
		assertEquals(0, pending.ticks.get());
		assertFalse(fixture.isTicking());
		assertNull(fixture.batchScope().get());
	}

	@Test
	void disabledLoopPreservesEligibilityAndPendingTickerRegistration() throws Exception {
		disableParallelTicks();
		Fixture fixture = new Fixture(true);
		Ticker denied = new Ticker(0, SAFE_TYPE);
		Ticker allowed = new Ticker(64, SAFE_TYPE);
		Ticker added = new Ticker(128, SAFE_TYPE);
		AtomicBoolean addedOnce = new AtomicBoolean();
		AtomicBoolean sawTicking = new AtomicBoolean();
		allowed.action = () -> {
			sawTicking.set(fixture.isTicking());

			if (addedOnce.compareAndSet(false, true)) fixture.level.addBlockEntityTicker(added);
		};
		fixture.active.addAll(List.of(denied, allowed));
		doReturn(false).when(fixture.level).shouldTickBlocksAt(denied.getPos());

		fixture.level.tickBlockEntities();

		assertEquals(0, denied.ticks.get());
		assertEquals(1, allowed.ticks.get());
		assertEquals(0, added.ticks.get(), "newly registered tickers wait until the next tick");
		assertEquals(List.of(denied, allowed), fixture.active);
		assertEquals(List.of(added), fixture.pending);
		assertTrue(sawTicking.get());
		assertFalse(fixture.isTicking());

		fixture.level.tickBlockEntities();

		assertEquals(2, allowed.ticks.get());
		assertEquals(1, added.ticks.get());
		assertTrue(fixture.pending.isEmpty());
		assertFalse(fixture.isTicking());
	}

	@Test
	void bufferedRunFinishesBeforeVanillaClearsItsTickingFlag() throws Exception {
		Fixture fixture = new Fixture(true);
		Ticker first = new Ticker(0, SAFE_TYPE);
		Ticker second = new Ticker(64, SAFE_TYPE);
		Ticker added = new Ticker(128, UNSAFE_TYPE);
		AtomicBoolean addedOnce = new AtomicBoolean();
		AtomicInteger workerTicks = new AtomicInteger();
		AtomicInteger sawTicking = new AtomicInteger();
		first.action = () -> {
			if (AsyncSchedulerImpl.isWorkerThread()) workerTicks.incrementAndGet();
			if (fixture.isTicking()) sawTicking.incrementAndGet();
			if (addedOnce.compareAndSet(false, true)) fixture.level.addBlockEntityTicker(added);
		};
		second.action = () -> {
			if (AsyncSchedulerImpl.isWorkerThread()) workerTicks.incrementAndGet();
			if (fixture.isTicking()) sawTicking.incrementAndGet();
		};
		fixture.active.addAll(List.of(first, second));

		fixture.level.tickBlockEntities();

		assertEquals(1, first.ticks.get());
		assertEquals(1, second.ticks.get());
		assertEquals(2, workerTicks.get(), "eligible tickers must actually use the worker path");
		assertEquals(2, sawTicking.get(), "the batch must flush before vanilla clears tickingBlockEntities");
		assertEquals(List.of(first, second), fixture.active);
		assertEquals(List.of(added), fixture.pending);
		assertEquals(0, added.ticks.get());
		assertFalse(fixture.isTicking());
		assertNull(fixture.batchScope().get());

		fixture.level.tickBlockEntities();

		assertEquals(2, first.ticks.get());
		assertEquals(2, second.ticks.get());
		assertEquals(1, added.ticks.get());
		assertTrue(fixture.pending.isEmpty());
		assertFalse(fixture.isTicking());
	}

	@Test
	void unsafeTickerRemainsABarrierBetweenContiguousSafeRuns() throws Exception {
		Fixture fixture = new Fixture(true);
		Thread caller = Thread.currentThread();
		ConcurrentLinkedQueue<String> order = new ConcurrentLinkedQueue<>();
		AtomicInteger workerTicks = new AtomicInteger();
		AtomicBoolean unsafeOnCaller = new AtomicBoolean();
		Ticker first = observedTicker(0, "first", order, workerTicks);
		Ticker second = observedTicker(64, "second", order, workerTicks);
		Ticker unsafe = new Ticker(128, UNSAFE_TYPE);
		unsafe.action = () -> {
			unsafeOnCaller.set(Thread.currentThread() == caller);
			order.add("unsafe");
		};
		Ticker fourth = observedTicker(192, "fourth", order, workerTicks);
		Ticker fifth = observedTicker(256, "fifth", order, workerTicks);
		fixture.active.addAll(List.of(first, second, unsafe, fourth, fifth));

		fixture.level.tickBlockEntities();

		List<String> observed = List.copyOf(order);
		assertEquals(5, observed.size());
		assertEquals(Set.of("first", "second"), Set.copyOf(observed.subList(0, 2)));
		assertEquals("unsafe", observed.get(2));
		assertEquals(Set.of("fourth", "fifth"), Set.copyOf(observed.subList(3, 5)));
		assertEquals(4, workerTicks.get());
		assertTrue(unsafeOnCaller.get());
		assertFalse(fixture.isTicking());
	}

	@Test
	void failingInlineTickerDoesNotLeakTheBatchScopeIntoTheNextCall() throws Exception {
		Fixture fixture = new Fixture(true);
		Ticker broken = new Ticker(0, UNSAFE_TYPE);
		broken.action = () -> {
			throw new IllegalStateException("inline ticker failed");
		};
		fixture.active.add(broken);

		IllegalStateException failure = assertThrows(IllegalStateException.class, fixture.level::tickBlockEntities);

		assertEquals("inline ticker failed", failure.getMessage());
		assertNull(fixture.batchScope().get(), "the wrapper must clear its scope even if vanilla throws");
		AtomicInteger workerTicks = new AtomicInteger();
		ConcurrentLinkedQueue<String> order = new ConcurrentLinkedQueue<>();
		fixture.active.clear();
		fixture.active.add(observedTicker(0, "first", order, workerTicks));
		fixture.active.add(observedTicker(64, "second", order, workerTicks));

		fixture.level.tickBlockEntities();

		assertEquals(2, workerTicks.get(), "the next call must open a fresh batch");
		assertFalse(fixture.isTicking());
	}

	private static Ticker observedTicker(int x, String name, ConcurrentLinkedQueue<String> order, AtomicInteger workers) {
		Ticker ticker = new Ticker(x, SAFE_TYPE);
		ticker.action = () -> {
			if (AsyncSchedulerImpl.isWorkerThread()) workers.incrementAndGet();
			order.add(name);
		};
		return ticker;
	}

	private static LevelChunk emptyChunk() {
		LevelChunk chunk = mock(LevelChunk.class);
		doReturn(new ChunkPos(0, 0)).when(chunk).getPos();
		doReturn(new LevelChunkSection[0]).when(chunk).getSections();
		return chunk;
	}

	private static void inRegion(Fixture fixture, Runnable action) {
		int[] chunks = { 0 };
		int size = RegionGrid.defaultRegionSize();
		TickPlan plan = TickPlan.build(chunks, chunks, List.of(), size);
		ParallelWorldTick.beginRandomScope(fixture.level);
		RegionContext previous = RegionContext.push(plan, 0, new RegionGrid(0, 0, 0, 0, size));

		try {
			action.run();
		} finally {
			RegionContext.restore(previous);
			ParallelWorldTick.endRandomScope(fixture.level);
		}
	}

	private static void disableParallelTicks() {
		for (int i = 0; i < 3; i++) {
			ParallelWorldTick.guard().recordFallback(i, null);
		}

		assertFalse(ParallelWorldTick.isEnabled());
	}

	/** A constructor-free mock still runs Minecraft's real transformed tick method. */
	private static final class Fixture {
		final ServerLevel level = mock(ServerLevel.class, CALLS_REAL_METHODS);
		final List<TickingBlockEntity> active = new ArrayList<>();
		final List<TickingBlockEntity> pending = new ArrayList<>();
		private final Field tickingField = field("tickingBlockEntities");
		private final Field batchField;

		Fixture(boolean runsNormally) throws IllegalAccessException {
			field("blockEntityTickers").set(level, active);
			field("pendingBlockEntityTickers").set(level, pending);
			batchField = Arrays.stream(Level.class.getDeclaredFields())
					.filter(field -> field.getType() == ThreadLocal.class && field.getName().contains("asyncfabricBlockEntityBatch"))
					.findFirst().orElseThrow(() -> new AssertionError("LevelMixin batch field was not applied"));
			batchField.setAccessible(true);
			batchField.set(level, new ThreadLocal<>());
			TickRateManager tickRate = mock(TickRateManager.class);
			doReturn(runsNormally).when(tickRate).runsNormally();
			doReturn(tickRate).when(level).tickRateManager();
			doReturn(true).when(level).shouldTickBlocksAt(any(BlockPos.class));
			doReturn(RandomSource.create(12345L)).when(level).getRandom();
			doReturn(0L).when(level).getGameTime();
		}

		boolean isTicking() {
			try {
				return tickingField.getBoolean(level);
			} catch (IllegalAccessException e) {
				throw new AssertionError(e);
			}
		}

		ThreadLocal<?> batchScope() throws IllegalAccessException {
			return (ThreadLocal<?>) batchField.get(level);
		}

		void useRandom(RandomSource random) throws IllegalAccessException {
			field("random").set(level, random);
			doReturn(random).when(level).getRandom();
		}
	}

	private static Field field(String name) {
		try {
			Field field = Level.class.getDeclaredField(name);
			field.setAccessible(true);
			return field;
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static final class Ticker implements TickingBlockEntity {
		private final BlockPos pos;
		private final String type;
		final AtomicInteger ticks = new AtomicInteger();
		boolean removed;
		Runnable action = () -> { };

		Ticker(int x, String type) {
			this.pos = new BlockPos(x, 64, 0);
			this.type = type;
		}

		@Override
		public void tick() {
			ticks.incrementAndGet();
			action.run();
		}

		@Override
		public boolean isRemoved() {
			return removed;
		}

		@Override
		public BlockPos getPos() {
			return pos;
		}

		@Override
		public String getType() {
			return type;
		}
	}
}
