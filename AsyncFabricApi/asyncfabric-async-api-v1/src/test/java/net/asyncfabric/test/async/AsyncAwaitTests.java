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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.minecraft.util.thread.BlockableEventLoop;

import net.asyncfabric.api.async.v1.AsyncScheduler;
import net.asyncfabric.impl.async.AsyncAwait;
import net.asyncfabric.impl.async.AsyncDispatch;
import net.asyncfabric.impl.async.AsyncSchedulerImpl;

class AsyncAwaitTests {
	private static final String TIMEOUT_PROPERTY = "asyncfabric.async.timeoutMs";

	@AfterEach
	void shutdownWorkers() {
		AsyncSchedulerImpl.shutdown();
	}

	@Test
	void waitingOnGameLoopPumpsTasksReturnedByAsyncListeners() {
		TestEventLoop loop = new TestEventLoop();
		CompletableFuture<Void> listenerFuture = new CompletableFuture<>();
		AtomicBoolean taskRanOnLoop = new AtomicBoolean();

		CompletableFuture.runAsync(() -> loop.execute(() -> {
			taskRanOnLoop.set(Thread.currentThread() == loop.owner);
			listenerFuture.complete(null);
		}));

		AsyncAwait.blockOn(listenerFuture, "test lifecycle", loop);

		assertTrue(listenerFuture.isDone(), "the queued game-thread task must unblock the lifecycle wait");
		assertTrue(taskRanOnLoop.get(), "the queued task must run on the owning game thread");
	}

	@Test
	void waitingOnGameLoopStopsAtTheConfiguredTimeout() {
		String previous = System.getProperty(TIMEOUT_PROPERTY);
		System.setProperty(TIMEOUT_PROPERTY, "25");
		long started = System.nanoTime();

		try {
			AsyncAwait.blockOn(new CompletableFuture<>(), "test timeout", new TestEventLoop());
		} finally {
			restoreTimeout(previous);
		}

		assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000,
				"the managed game-loop wait must honor the configured deadline");
	}

	@Test
	void waitingOnGameLoopHandlesCancellationDuringWait() {
		TestEventLoop loop = new TestEventLoop();
		CompletableFuture<Void> future = new CompletableFuture<>();
		CompletableFuture.runAsync(() -> loop.execute(() -> future.cancel(false))).join();

		assertDoesNotThrow(() -> AsyncAwait.blockOn(future, "test cancellation", loop));
		assertTrue(future.isCancelled(), "the cancellation must occur while pumping the loop");
	}

	@Test
	void waitingOnGameLoopHandlesListenerFailureDuringWait() {
		TestEventLoop loop = new TestEventLoop();
		CompletableFuture<Void> future = new CompletableFuture<>();
		CompletableFuture.runAsync(() -> loop.execute(() -> future.completeExceptionally(
				new IllegalStateException("listener failed")))).join();

		assertDoesNotThrow(() -> AsyncAwait.blockOn(future, "test failure", loop));
		assertTrue(future.isCompletedExceptionally());
	}

	@Test
	void waitingOnGameLoopStopsWhenInterruptedAndPreservesTheFlag() {
		TestEventLoop loop = new TestEventLoop();
		CompletableFuture<Void> future = new CompletableFuture<>();
		CompletableFuture.runAsync(() -> loop.execute(() -> Thread.currentThread().interrupt())).join();
		long started = System.nanoTime();

		try {
			AsyncAwait.blockOn(future, "test game-loop interruption", loop);
			assertTrue(Thread.currentThread().isInterrupted(), "the caller's interrupt flag must survive");
			assertFalse(future.isDone(), "interrupting a waiter must not complete the listener's future");
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000,
					"an interrupted managed wait must not run until the lifecycle timeout");
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void nonOwnerWaitHandlesCancellationDuringWait() throws Exception {
		ObservedFuture future = new ObservedFuture();
		AtomicBoolean completed = new AtomicBoolean();
		TestEventLoop loop = new TestEventLoop();
		Thread waiter = new Thread(() -> {
			AsyncAwait.blockOn(future, "test foreign-loop cancellation", loop);
			completed.set(true);
		}, "async-await-cancel-test");
		waiter.start();

		try {
			assertTrue(future.waiting.await(5, TimeUnit.SECONDS), "the foreign-loop path must use a bounded get");
			future.cancel(false);
			waiter.join(5_000);
			assertFalse(waiter.isAlive());
			assertTrue(completed.get(), "cancellation during get must be handled like an already-cancelled future");
		} finally {
			future.cancel(false);
			waiter.interrupt();
			waiter.join(5_000);
		}
	}

	@Test
	void nonOwnerWaitPreservesInterruption() throws Exception {
		ObservedFuture future = new ObservedFuture();
		AtomicBoolean interrupted = new AtomicBoolean();
		TestEventLoop loop = new TestEventLoop();
		Thread waiter = new Thread(() -> {
			AsyncAwait.blockOn(future, "test foreign-loop interruption", loop);
			interrupted.set(Thread.currentThread().isInterrupted());
		}, "async-await-interrupt-test");
		waiter.start();

		try {
			assertTrue(future.waiting.await(5, TimeUnit.SECONDS));
			waiter.interrupt();
			waiter.join(5_000);
			assertFalse(waiter.isAlive());
			assertTrue(interrupted.get(), "a bounded get must restore the caller's interrupt flag");
			assertFalse(future.isDone());
		} finally {
			future.cancel(false);
			waiter.interrupt();
			waiter.join(5_000);
		}
	}

	@Test
	void nonOwnerWaitHonorsTheConfiguredTimeout() {
		String previous = System.getProperty(TIMEOUT_PROPERTY);
		System.setProperty(TIMEOUT_PROPERTY, "25");
		ObservedFuture future = new ObservedFuture();

		try {
			AsyncAwait.blockOn(future, "test bounded get timeout", null);
		} finally {
			restoreTimeout(previous);
		}

		assertEquals(25, future.requestedTimeout);
		assertEquals(TimeUnit.MILLISECONDS, future.requestedUnit);
		assertFalse(future.isDone(), "timing out must not complete or cancel the listener's future");
		assertTrue(TimeUnit.NANOSECONDS.toMillis(future.waitNanos) < 2_000,
				"measure the bounded get, excluding first-use class loading and diagnostic logging");
	}

	@Test
	void lifecycleTimeoutSkipsLaterListenersWithoutCancellingRunningWork() throws Exception {
		String previous = System.getProperty(TIMEOUT_PROPERTY);
		System.setProperty(TIMEOUT_PROPERTY, "25");
		CompletableFuture<Void> running = new CompletableFuture<>();
		CountDownLatch entered = new CountDownLatch(1);
		AtomicBoolean laterRan = new AtomicBoolean();
		CompletableFuture<Void> batch = orderedBatch(running, entered, laterRan);

		try {
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			AsyncAwait.blockOn(batch, "test ordered lifecycle timeout", new TestEventLoop());
			assertFalse(running.isDone(), "the wait cannot cancel an already running callback");
			assertFalse(batch.isDone(), "the dispatch must still track its running callback");
			running.complete(null);
			batch.handle((ignored, failure) -> null).get(5, TimeUnit.SECONDS);
			assertTrue(batch.isCompletedExceptionally(), "skipped lifecycle work must not report success");
			assertFalse(laterRan.get(), "a timed-out lifecycle stage must not start its remaining listeners later");
		} finally {
			running.complete(null);
			restoreTimeout(previous);
		}
	}

	@Test
	void interruptedLifecycleSkipsLaterListenersWithoutCancellingRunningWork() throws Exception {
		CompletableFuture<Void> running = new CompletableFuture<>();
		CountDownLatch entered = new CountDownLatch(1);
		AtomicBoolean laterRan = new AtomicBoolean();
		CompletableFuture<Void> batch = orderedBatch(running, entered, laterRan);

		try {
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			Thread.currentThread().interrupt();
			AsyncAwait.blockOn(batch, "test ordered lifecycle interruption", new TestEventLoop());
			assertTrue(Thread.currentThread().isInterrupted());
			assertFalse(running.isDone());
		} finally {
			Thread.interrupted();
			running.complete(null);
		}

		batch.handle((ignored, failure) -> null).get(5, TimeUnit.SECONDS);
		assertTrue(batch.isCompletedExceptionally());
		assertFalse(laterRan.get(), "an interrupted lifecycle stage must not resume later listeners");
	}

	@Test
	void lifecycleTimeoutSkipsAListenerStillQueuedForAWorker() throws Exception {
		String previousTimeout = System.getProperty(TIMEOUT_PROPERTY);
		String previousThreads = System.getProperty(AsyncScheduler.THREADS_PROPERTY);
		System.setProperty(TIMEOUT_PROPERTY, "25");
		System.setProperty(AsyncScheduler.THREADS_PROPERTY, "1");
		CountDownLatch occupied = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicBoolean listenerRan = new AtomicBoolean();
		CompletableFuture<Void> blocker = AsyncScheduler.runAsync(() -> {
			occupied.countDown();

			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		try {
			assertTrue(occupied.await(5, TimeUnit.SECONDS));
			Handler[] handlers = { () -> {
				listenerRan.set(true);
				return CompletableFuture.completedFuture(null);
			} };
			CompletableFuture<Void> batch = AsyncDispatch.chainAll(handlers, Handler::handle);
			AsyncAwait.blockOn(batch, "test queued lifecycle timeout", new TestEventLoop());
			release.countDown();
			blocker.get(5, TimeUnit.SECONDS);
			batch.handle((ignored, failure) -> null).get(5, TimeUnit.SECONDS);
			assertTrue(batch.isCompletedExceptionally());
			assertFalse(listenerRan.get(), "a queued callback must check the deadline outcome when it reaches a worker");
		} finally {
			release.countDown();
			restoreTimeout(previousTimeout);

			if (previousThreads == null) {
				System.clearProperty(AsyncScheduler.THREADS_PROPERTY);
			} else {
				System.setProperty(AsyncScheduler.THREADS_PROPERTY, previousThreads);
			}
		}
	}

	@Test
	void lifecycleBarrierDrainsOrderedCleanupAndGameThreadHandoffs() {
		TestEventLoop loop = new TestEventLoop();
		AtomicBoolean firstCleaned = new AtomicBoolean();
		AtomicBoolean finalCleaned = new AtomicBoolean();
		Handler[] handlers = {
				() -> {
					firstCleaned.set(true);
					return CompletableFuture.completedFuture(null);
				},
				() -> {
					CompletableFuture<Void> handoff = new CompletableFuture<>();
					loop.execute(() -> {
						finalCleaned.set(firstCleaned.get() && Thread.currentThread() == loop.owner);
						handoff.complete(null);
					});
					return handoff;
				}
		};
		CompletableFuture<Void> batch = AsyncDispatch.chainAll(handlers, Handler::handle);
		AsyncAwait.blockOn(batch, "test shutdown cleanup", loop);
		assertTrue(batch.isDone());
		assertFalse(batch.isCompletedExceptionally());
		assertTrue(finalCleaned.get(), "the lifecycle barrier must finish ordered cleanup and its handoff before returning");
	}

	private static CompletableFuture<Void> orderedBatch(CompletableFuture<Void> running, CountDownLatch entered, AtomicBoolean laterRan) {
		Handler[] handlers = {
				() -> {
					entered.countDown();
					return running;
				},
				() -> {
					laterRan.set(true);
					return CompletableFuture.completedFuture(null);
				}
		};
		return AsyncDispatch.chainAll(handlers, Handler::handle);
	}

	private static void restoreTimeout(String previous) {
		if (previous == null) {
			System.clearProperty(TIMEOUT_PROPERTY);
		} else {
			System.setProperty(TIMEOUT_PROPERTY, previous);
		}
	}

	@FunctionalInterface
	private interface Handler {
		CompletableFuture<Void> handle();
	}

	private static final class ObservedFuture extends CompletableFuture<Void> {
		private final CountDownLatch waiting = new CountDownLatch(1);
		private long requestedTimeout;
		private TimeUnit requestedUnit;
		private long waitNanos;

		@Override
		public Void get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
			requestedTimeout = timeout;
			requestedUnit = unit;
			waiting.countDown();
			long started = System.nanoTime();

			try {
				return super.get(timeout, unit);
			} finally {
				waitNanos = System.nanoTime() - started;
			}
		}
	}

	private static final class TestEventLoop extends BlockableEventLoop<Runnable> {
		private final Thread owner = Thread.currentThread();

		TestEventLoop() {
			super("AsyncAwaitTests", false);
		}

		@Override
		public Runnable wrapRunnable(Runnable task) {
			return task;
		}

		@Override
		protected boolean shouldRun(Runnable task) {
			return true;
		}

		@Override
		protected Thread getRunningThread() {
			return owner;
		}
	}
}
