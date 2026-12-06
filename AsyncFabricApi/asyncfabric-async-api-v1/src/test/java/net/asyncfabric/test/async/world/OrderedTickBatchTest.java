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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.minecraft.world.level.Level;

import net.asyncfabric.impl.async.world.BlockEntityTickerList;
import net.asyncfabric.impl.async.world.OrderedTickBatch;
import net.asyncfabric.impl.async.world.ParallelWorldTick;
import net.asyncfabric.impl.async.world.TickOutcome;

class OrderedTickBatchTest {
	@Test
	void worldHooksAlsoApplyInTheClientDistributionForIntegratedServers() {
		assertTrue(BlockEntityTickerList.class.isAssignableFrom(Level.class),
				"world hooks must be common mixins, not restricted to dedicated servers");
	}

	@Test
	void unsafeTickersStayBetweenTheirOriginalContiguousSafeRuns() {
		List<String> order = new ArrayList<>();
		OrderedTickBatch<Integer> batch = new OrderedTickBatch<>(i -> i != 2 && i != 4, run -> {
			order.add("parallel " + run);
			return TickOutcome.COMPLETED;
		}, i -> order.add("sequential " + i));

		for (int i = 0; i < 7; i++) {
			batch.accept(i);
		}

		assertEquals(List.of("parallel [0, 1]", "sequential 2", "sequential 3", "sequential 4"), order,
				"only the final safe run may still be pending at the end of vanilla's loop");
		assertTrue(batch.flush());
		assertEquals(List.of("parallel [0, 1]", "sequential 2", "sequential 3", "sequential 4", "parallel [5, 6]"), order);
	}

	@Test
	void skippedRunFallsBackExactlyOnceBeforeTheUnsafeTicker() {
		List<Integer> ticked = new ArrayList<>();
		OrderedTickBatch<Integer> batch = new OrderedTickBatch<>(i -> i < 2,
				run -> TickOutcome.SKIPPED, ticked::add);
		batch.accept(0);
		batch.accept(1);
		batch.accept(2);

		assertTrue(batch.flush());
		assertTrue(batch.flush());
		assertEquals(List.of(0, 1, 2), ticked);
	}

	@Test
	void partialRunIsNeverReplayedAndStopsLaterTickers() {
		List<Integer> ticked = new ArrayList<>();
		OrderedTickBatch<Integer> batch = new OrderedTickBatch<>(i -> i != 2, run -> {
			ticked.add(run.getFirst());
			return TickOutcome.PARTIAL;
		}, ticked::add);

		for (int i = 0; i < 5; i++) {
			batch.accept(i);
		}

		assertFalse(batch.flush());
		assertFalse(batch.flush());
		assertEquals(List.of(0), ticked, "neither the unsafe barrier nor later safe runs may advance");
	}

	@Test
	void singletonRunsInlineWithoutSubmittingAParallelBatch() {
		Thread caller = Thread.currentThread();
		List<Thread> threads = new ArrayList<>();
		OrderedTickBatch<Integer> batch = new OrderedTickBatch<>(i -> true, run -> {
			throw new AssertionError("one ticker should run inline");
		}, i -> threads.add(Thread.currentThread()));
		batch.accept(1);

		assertTrue(batch.flush());
		assertEquals(List.of(caller), threads);
	}

	@Test
	void worldParallelismRequiresExplicitOptIn() {
		ParallelWorldTick.guard().reset();
		assertEquals(Boolean.parseBoolean(System.getProperty(ParallelWorldTick.PARALLEL_PROPERTY, "false")),
				ParallelWorldTick.isEnabled());
	}

	@Test
	void missingWriteScopeNeverAppliesAWorkerWriteDirectly() {
		AtomicInteger applied = new AtomicInteger();
		assertThrows(IllegalStateException.class,
				() -> ParallelWorldTick.submitBlockWrite(new Object(), 0, applied::incrementAndGet));
		assertEquals(0, applied.get());
	}
}
