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
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Runs one tick's region jobs and makes sure every worker has left before returning. */
final class ParallelTaskBatch {
	private ParallelTaskBatch() {
	}

	static Result run(Executor executor, List<? extends Consumer<AtomicBoolean>> actions, String taskName,
			long timeout, TimeUnit unit) {
		AtomicBoolean cancelled = new AtomicBoolean();
		List<Worker> workers = new ArrayList<>(actions.size());
		List<CompletableFuture<Void>> futures = new ArrayList<>(actions.size());
		Throwable schedulingFailure = null;

		for (Consumer<AtomicBoolean> action : actions) {
			Worker worker = new Worker();
			workers.add(worker);

			try {
				futures.add(CompletableFuture.runAsync(() -> worker.run(action, cancelled), executor));
			} catch (RuntimeException | Error throwable) {
				schedulingFailure = throwable;
				break;
			}
		}

		if (schedulingFailure != null) {
			if (futures.isEmpty()) {
				return new Result(TickOutcome.SKIPPED, schedulingFailure, 0);
			}

			stopAndJoin(futures, workers, cancelled, false);

			return new Result(TickOutcome.PARTIAL, schedulingFailure, futures.size());
		}

		CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));

		try {
			all.get(unit.toNanos(timeout), TimeUnit.NANOSECONDS);

			return new Result(TickOutcome.COMPLETED, null, futures.size());
		} catch (TimeoutException e) {
			stopAndJoin(futures, workers, cancelled, false);

			return new Result(TickOutcome.PARTIAL, new IllegalStateException(
					taskName + " task batch exceeded " + timeout + " " + unit.name().toLowerCase(Locale.ROOT)
						+ "; cancellation was requested and all workers have exited", e), futures.size());
		} catch (InterruptedException e) {
			stopAndJoin(futures, workers, cancelled, true);

			return new Result(TickOutcome.PARTIAL, e, futures.size());
		} catch (ExecutionException e) {
			Throwable cause = e.getCause() != null ? e.getCause() : e;

			return new Result(TickOutcome.PARTIAL, cause, futures.size());
		}
	}

	/**
	 * Requests cancellation, then waits for the actual task bodies to exit. Cancelling their futures
	 * would make them appear complete before a running ticker had stopped mutating the world.
	 */
	private static void stopAndJoin(List<CompletableFuture<Void>> futures, List<Worker> workers,
			AtomicBoolean cancelled, boolean alreadyInterrupted) {
		cancelled.set(true);

		for (Worker worker : workers) {
			worker.interrupt();
		}

		CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
		boolean interrupted = alreadyInterrupted || Thread.interrupted();

		while (!all.isDone()) {
			try {
				all.get();
			} catch (InterruptedException e) {
				interrupted = true;
			} catch (ExecutionException e) {
				// allOf completes only after every task has completed, including exceptionally.
				break;
			}
		}

		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	static final class Result {
		private final TickOutcome outcome;
		private final Throwable failure;
		private final int submittedCount;

		Result(TickOutcome outcome, Throwable failure, int submittedCount) {
			this.outcome = outcome;
			this.failure = failure;
			this.submittedCount = submittedCount;
		}

		TickOutcome outcome() {
			return outcome;
		}

		Throwable failure() {
			return failure;
		}

		int submittedCount() {
			return submittedCount;
		}
	}

	private static final class Worker {
		private Thread thread;

		void run(Consumer<AtomicBoolean> action, AtomicBoolean cancelled) {
			synchronized (this) {
				thread = Thread.currentThread();
			}

			try {
				action.accept(cancelled);
			} finally {
				synchronized (this) {
					thread = null;
					// A timeout interrupt belongs to this batch, not the next task on the pool thread.
					Thread.interrupted();
				}
			}
		}

		synchronized void interrupt() {
			if (thread != null) {
				// Completion must not return this thread to the pool before delivery finishes.
				// Otherwise a copied Thread reference could interrupt its next task instead.
				thread.interrupt();
			}
		}
	}
}
