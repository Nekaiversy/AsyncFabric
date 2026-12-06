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

package net.asyncfabric.test.async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

import net.asyncfabric.api.client.async.v1.AsyncClientLifecycleEvents;
import net.asyncfabric.impl.async.AsyncDispatch;
import net.asyncfabric.impl.async.AsyncSchedulerImpl;

/** Exercises the real client event declarations without creating a client or opening a window. */
@DisabledIfSystemProperty(named = "fabric.side", matches = "server")
class AsyncClientTickEventsTests {
	@AfterEach
	void stopWorkers() {
		AsyncSchedulerImpl.shutdown();
	}

	@Test
	void slowClientListenersDoNotAccumulateTicksAndStartEndGatesStayIndependent() throws Exception {
		AsyncDispatch.reset();
		CompletableFuture<Void> releaseStart = new CompletableFuture<>();
		CompletableFuture<Void> releaseEnd = new CompletableFuture<>();
		AtomicInteger startCalls = new AtomicInteger();
		AtomicInteger endCalls = new AtomicInteger();
		CountDownLatch started = new CountDownLatch(2);
		AsyncClientLifecycleEvents.START_CLIENT_TICK.register(client -> {
			startCalls.incrementAndGet();
			started.countDown();
			return releaseStart;
		});
		AsyncClientLifecycleEvents.END_CLIENT_TICK.register(client -> {
			endCalls.incrementAndGet();
			started.countDown();
			return releaseEnd;
		});

		CompletableFuture<Void> firstStart = AsyncClientLifecycleEvents.START_CLIENT_TICK.invoker().onStartTick(null);
		CompletableFuture<Void> firstEnd = AsyncClientLifecycleEvents.END_CLIENT_TICK.invoker().onEndTick(null);

		try {
			assertTrue(started.await(5, TimeUnit.SECONDS), "start and end ticks must use independent gates");
			int skippedTicks = 256;

			for (int i = 0; i < skippedTicks; i++) {
				assertTrue(AsyncClientLifecycleEvents.START_CLIENT_TICK.invoker().onStartTick(null).isDone(),
						"a skipped start tick must return without queuing another callback");
				assertTrue(AsyncClientLifecycleEvents.END_CLIENT_TICK.invoker().onEndTick(null).isDone(),
						"a skipped end tick must return without queuing another callback");
			}

			assertEquals(1, startCalls.get());
			assertEquals(1, endCalls.get());
			assertEquals(skippedTicks, AsyncClientLifecycleEvents.droppedTicks("start_client_tick"));
			assertEquals(skippedTicks, AsyncClientLifecycleEvents.droppedTicks("end_client_tick"));
			assertFalse(firstStart.isDone());
			assertFalse(firstEnd.isDone());

			releaseStart.complete(null);
			firstStart.get(5, TimeUnit.SECONDS);
			AsyncClientLifecycleEvents.START_CLIENT_TICK.invoker().onStartTick(null).get(5, TimeUnit.SECONDS);
			assertEquals(2, startCalls.get(), "finishing one batch must admit exactly the next tick");
			assertFalse(firstEnd.isDone(), "reopening the start gate must not complete the end batch");
		} finally {
			releaseStart.complete(null);
			releaseEnd.complete(null);
			firstStart.get(5, TimeUnit.SECONDS);
			firstEnd.get(5, TimeUnit.SECONDS);
		}

		assertEquals(2, startCalls.get(), "skipped start ticks must not leave a backlog");
		assertEquals(1, endCalls.get(), "skipped end ticks must not leave a backlog");
	}
}
