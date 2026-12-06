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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Exercises the batch barrier without Minecraft classes or the shared game worker pool. */
@Timeout(10)
class ParallelTaskBatchTest {
	@Test
	void rejectionBeforeAnySubmissionAllowsSequentialFallback() {
		RejectedExecutionException rejection = new RejectedExecutionException("stopped");
		ParallelTaskBatch.Result result = ParallelTaskBatch.run(command -> {
			throw rejection;
		}, List.of(cancelled -> { }), "rejected", 1, TimeUnit.SECONDS);

		assertEquals(TickOutcome.SKIPPED, result.outcome());
		assertEquals(0, result.submittedCount());
		assertSame(rejection, result.failure());
	}

	@Test
	void rejectionAfterSubmissionWaitsForActiveWorkerAndForbidsReplay() throws Exception {
		assertSchedulingFailureJoinsWorkers(new RejectedExecutionException("second task"));
	}

	@Test
	void executorErrorAfterSubmissionAlsoJoinsActiveWorkers() throws Exception {
		assertSchedulingFailureJoinsWorkers(new AssertionError("second task"));
	}

	private static void assertSchedulingFailureJoinsWorkers(Throwable failure) throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger submissions = new AtomicInteger();
		AtomicInteger active = new AtomicInteger();
		Executor rejectingExecutor = command -> {
			if (submissions.getAndIncrement() > 0) {
				if (failure instanceof Error error) throw error;

				throw (RuntimeException) failure;
			}

			executor.execute(command);
			awaitRelease(entered, new CountDownLatch(0));
		};
		Invocation invocation = new Invocation(rejectingExecutor, List.of(cancelled -> {
			active.incrementAndGet();
			entered.countDown();
			awaitRelease(release, interrupted);
			active.decrementAndGet();
		}, cancelled -> { }), 5, TimeUnit.SECONDS);

		try {
			assertTrue(interrupted.await(2, TimeUnit.SECONDS));
			assertEquals(1, active.get());
			assertFalse(invocation.finished.await(100, TimeUnit.MILLISECONDS));
		} finally {
			release.countDown();
			executor.shutdown();
		}

		ParallelTaskBatch.Result result = invocation.awaitResult();
		assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
		assertEquals(TickOutcome.PARTIAL, result.outcome());
		assertEquals(1, result.submittedCount());
		assertSame(failure, result.failure());
		assertEquals(0, active.get());
	}

	@Test
	void timeoutCancelsQueuedWorkAndJoinsTheActualRunningBody() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch scheduled = new CountDownLatch(2);
		AtomicReference<Runnable> queued = new AtomicReference<>();
		AtomicInteger submissions = new AtomicInteger();
		AtomicBoolean queuedSawCancellation = new AtomicBoolean();
		AtomicInteger active = new AtomicInteger();
		Executor controlledExecutor = command -> {
			if (submissions.getAndIncrement() == 0) {
				executor.execute(command);
				awaitRelease(entered, new CountDownLatch(0));
			} else {
				queued.set(command);
			}

			scheduled.countDown();
		};
		Invocation invocation = new Invocation(controlledExecutor, List.of(cancelled -> {
			active.incrementAndGet();
			entered.countDown();
			awaitRelease(release, interrupted);
			active.decrementAndGet();
		}, cancelled -> queuedSawCancellation.set(cancelled.get())), 100, TimeUnit.MILLISECONDS);

		try {
			assertTrue(entered.await(2, TimeUnit.SECONDS));
			assertTrue(scheduled.await(2, TimeUnit.SECONDS));
			assertTrue(interrupted.await(2, TimeUnit.SECONDS));
			queued.get().run();
			assertTrue(queuedSawCancellation.get(), "a job starting after timeout must see cancellation");
			assertEquals(1, active.get());
			assertFalse(invocation.finished.await(100, TimeUnit.MILLISECONDS));
		} finally {
			release.countDown();

			Runnable pending = queued.getAndSet(null);

			// If an assertion failed before the queued job ran, its future still needs completion.
			if (pending != null && !queuedSawCancellation.get()) pending.run();

			executor.shutdown();
		}

		ParallelTaskBatch.Result result = invocation.awaitResult();
		assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
		assertEquals(TickOutcome.PARTIAL, result.outcome());
		assertInstanceOf(IllegalStateException.class, result.failure());
		assertEquals(0, active.get());
	}

	@Test
	void callerInterruptionIsRestoredOnlyAfterWorkersLeave() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Invocation invocation = new Invocation(executor, List.of(cancelled -> {
			entered.countDown();
			awaitRelease(release, interrupted);
		}), 5, TimeUnit.SECONDS);

		try {
			assertTrue(entered.await(2, TimeUnit.SECONDS));
			invocation.caller.interrupt();
			assertTrue(interrupted.await(2, TimeUnit.SECONDS));
			assertFalse(invocation.finished.await(100, TimeUnit.MILLISECONDS));
		} finally {
			release.countDown();
			executor.shutdown();
		}

		ParallelTaskBatch.Result result = invocation.awaitResult();
		assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
		assertEquals(TickOutcome.PARTIAL, result.outcome());
		assertInstanceOf(InterruptedException.class, result.failure());
		assertTrue(invocation.interruptedOnReturn.get());
	}

	@Test
	void exceptionalTaskDoesNotLetTheCallerLeaveBeforeAnotherWorker() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(2);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		IllegalStateException failure = new IllegalStateException("failed task");
		Invocation invocation = new Invocation(executor, List.of(cancelled -> {
			throw failure;
		}, cancelled -> {
			entered.countDown();
			awaitRelease(release, new CountDownLatch(0));
		}), 5, TimeUnit.SECONDS);

		try {
			assertTrue(entered.await(2, TimeUnit.SECONDS));
			assertFalse(invocation.finished.await(100, TimeUnit.MILLISECONDS));
		} finally {
			release.countDown();
			executor.shutdown();
		}

		ParallelTaskBatch.Result result = invocation.awaitResult();
		assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
		assertEquals(TickOutcome.PARTIAL, result.outcome());
		assertSame(failure, result.failure());
	}

	@Test
	void delayedInterruptCannotReachTheNextJobOnTheSameThread() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch releaseAction = new CountDownLatch(1);
		CountDownLatch actionReturning = new CountDownLatch(1);
		CountDownLatch interruptRequested = new CountDownLatch(1);
		CountDownLatch deliverInterrupt = new CountDownLatch(1);
		CountDownLatch nextJobStarted = new CountDownLatch(1);
		AtomicBoolean nextJobInterrupted = new AtomicBoolean();
		AtomicReference<Thread> worker = new AtomicReference<>();
		Executor executor = command -> {
			Thread thread = new Thread(() -> {
				command.run();
				nextJobInterrupted.set(Thread.currentThread().isInterrupted());
				nextJobStarted.countDown();
			}, "batch-interrupt-delivery-test") {
				@Override
				public void interrupt() {
					interruptRequested.countDown();
					awaitRelease(deliverInterrupt, new CountDownLatch(0));
					super.interrupt();
				}
			};
			thread.setDaemon(true);
			worker.set(thread);
			thread.start();
			awaitRelease(entered, new CountDownLatch(0));
		};
		Invocation invocation = new Invocation(executor, List.of(cancelled -> {
			entered.countDown();
			awaitRelease(releaseAction, new CountDownLatch(0));
			actionReturning.countDown();
		}), 100, TimeUnit.MILLISECONDS);

		try {
			assertTrue(entered.await(2, TimeUnit.SECONDS));
			assertTrue(interruptRequested.await(2, TimeUnit.SECONDS));
			releaseAction.countDown();
			assertTrue(actionReturning.await(2, TimeUnit.SECONDS));
			assertFalse(nextJobStarted.await(200, TimeUnit.MILLISECONDS),
					"a pool thread cannot be reused while its old batch is delivering an interrupt");
		} finally {
			releaseAction.countDown();
			deliverInterrupt.countDown();
		}

		assertEquals(TickOutcome.PARTIAL, invocation.awaitResult().outcome());
		worker.get().join(2_000);
		assertFalse(worker.get().isAlive());
		assertEquals(0, nextJobStarted.getCount());
		assertFalse(nextJobInterrupted.get(), "the batch interrupt must be consumed before reuse");
	}

	private static void awaitRelease(CountDownLatch release, CountDownLatch interrupted) {
		boolean restoreInterrupt = false;

		while (release.getCount() > 0) {
			try {
				release.await();
			} catch (InterruptedException e) {
				restoreInterrupt = true;
				interrupted.countDown();
			}
		}

		if (restoreInterrupt) Thread.currentThread().interrupt();
	}

	private static final class Invocation {
		private final AtomicReference<ParallelTaskBatch.Result> result = new AtomicReference<>();
		private final AtomicReference<Throwable> failure = new AtomicReference<>();
		private final AtomicBoolean interruptedOnReturn = new AtomicBoolean();
		private final CountDownLatch finished = new CountDownLatch(1);
		private final Thread caller;

		Invocation(Executor executor, List<Consumer<AtomicBoolean>> actions, long timeout, TimeUnit unit) {
			caller = new Thread(() -> {
				try {
					result.set(ParallelTaskBatch.run(executor, actions, "test", timeout, unit));
				} catch (Throwable throwable) {
					failure.set(throwable);
				} finally {
					interruptedOnReturn.set(Thread.currentThread().isInterrupted());
					finished.countDown();
				}
			}, "batch-caller-test");
			caller.setDaemon(true);
			caller.start();
		}

		ParallelTaskBatch.Result awaitResult() throws InterruptedException {
			caller.join(5_000);
			assertFalse(caller.isAlive(), "the caller must leave after every submitted body has exited");
			assertNull(failure.get());

			return result.get();
		}
	}
}
