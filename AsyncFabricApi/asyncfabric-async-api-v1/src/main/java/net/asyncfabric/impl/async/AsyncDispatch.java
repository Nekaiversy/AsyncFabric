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

package net.asyncfabric.impl.async;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import net.asyncfabric.api.async.v1.AsyncScheduler;

/**
 * The two dispatch strategies, in one place.
 *
 * <p>Both strategies start every listener <em>on a worker thread</em>. That is the whole
 * point of the async bus: calling {@code call.apply(listener)} on the caller would run the
 * listener body on the game thread, so the work would never leave it. Every dispatch path
 * goes through this class for that reason — an earlier version inlined the fan-out and ran
 * listeners on the game thread.
 *
 * <p>Kept generic and free of Minecraft types so it can be unit tested directly.
 */
public final class AsyncDispatch {
	private static final Map<String, Gate> GATES = new ConcurrentHashMap<>();

	private AsyncDispatch() {
	}

	/**
	 * Runs all listeners concurrently, each on a worker, and joins them.
	 *
	 * <p>Listeners do not observe each other. A failing listener does not stop the others.
	 *
	 * @param name diagnostic name, used for failure counting and tick gating
	 * @param listeners the listeners to run, may be empty
	 * @param call starts one listener
	 * @param <T> listener type
	 * @return a future completing when every listener finished
	 */
	public static <T> CompletableFuture<Void> parallel(String name, T[] listeners, Function<T, CompletableFuture<Void>> call) {
		if (listeners.length == 0) {
			return CompletableFuture.completedFuture(null);
		}

		List<CompletableFuture<?>> futures = new ArrayList<>(listeners.length);

		for (T listener : listeners) {
			CompletableFuture<Void> future;

			try {
				future = AsyncScheduler.supplyAsync(() -> call.apply(listener)).thenCompose(Function.identity());
			} catch (RejectedExecutionException e) {
				// Keep the barrier over listeners already submitted, even if the executor stops
				// accepting work partway through the batch.
				future = CompletableFuture.failedFuture(e);
			}

			futures.add(future.whenComplete((ignored, throwable) -> {
				if (throwable == null) return;

				ListenerFailures.record(name, throwable);
			}));
		}

		return AsyncScheduler.joinAll(futures);
	}

	/**
	 * Runs listeners one after another, each on a worker, stopping at the first failure.
	 *
	 * <p>The caller usually blocks on the returned future (lifecycle moments must finish
	 * before the game moves on); see {@link AsyncAwait}.
	 * Cancelling the returned future skips listeners that have not been admitted by a worker;
	 * it does not cancel or interrupt a callback already running.
	 *
	 * @param listeners the listeners to run, in order
	 * @param call starts one listener
	 * @param <T> listener type
	 * @return a future completing when all listeners ran or one failed
	 */
	public static <T> CompletableFuture<Void> chainAll(T[] listeners, Function<T, CompletableFuture<Void>> call) {
		OrderedDispatch result = new OrderedDispatch();
		CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);

		for (T listener : listeners) {
			chain = chain.thenCompose(ignored -> AsyncScheduler.supplyAsync(() -> {
				// Check on the worker: submission may have queued this listener before its
				// lifecycle wait timed out.
				if (result.abandoned) {
					throw new CancellationException("The lifecycle wait ended before this listener started");
				}

				return call.apply(listener);
			})
					.thenCompose(Function.identity()));
		}

		chain.whenComplete((ignored, throwable) -> {
			if (throwable == null) {
				result.complete(null);
			} else {
				ListenerFailures.record("ordered_async_event", throwable);
				result.completeExceptionally(throwable);
			}
		});

		return result;
	}

	/** Stops admitting ordered listeners after a lifecycle wait ends; running work is not cancelled. */
	static void abandonPending(CompletableFuture<?> future) {
		if (future instanceof OrderedDispatch dispatch) {
			dispatch.abandoned = true;
		}
	}

	/**
	 * Concurrent dispatch that skips a call while the previous one is still running.
	 *
	 * <p>Used by tick events: ticks must not queue up behind a slow listener. Skipped calls
	 * are counted so the slowness is visible.
	 *
	 * @param name gate name, also used for failure counting
	 * @param listeners the listeners to run
	 * @param call starts one listener
	 * @param <T> listener type
	 * @return a future completing when this batch finished, or immediately if skipped
	 */
	public static <T> CompletableFuture<Void> gatedParallel(String name, T[] listeners, Function<T, CompletableFuture<Void>> call) {
		if (listeners.length == 0) {
			return CompletableFuture.completedFuture(null);
		}

		Gate gate = GATES.computeIfAbsent(name, ignored -> new Gate());

		if (!gate.inFlight.compareAndSet(false, true)) {
			gate.dropped.incrementAndGet();
			return CompletableFuture.completedFuture(null);
		}

		CompletableFuture<Void> completion = parallel(name, listeners, call)
				.whenComplete((ignored, throwable) -> gate.inFlight.set(false));
		// Cancelling the observer must neither release the gate while callbacks are alive nor
		// cancel the private completion stage that eventually releases it.
		return completion.copy();
	}

	/** @return how many calls were skipped because the previous batch had not finished */
	public static long dropped(String name) {
		Gate gate = GATES.get(name);

		return gate != null ? gate.dropped.get() : 0;
	}

	/** Test hook: forget all gate state. */
	public static void reset() {
		GATES.clear();
		ListenerFailures.reset();
	}

	private static final class Gate {
		private final AtomicBoolean inFlight = new AtomicBoolean();
		private final AtomicLong dropped = new AtomicLong();
	}

	private static final class OrderedDispatch extends CompletableFuture<Void> {
		private volatile boolean abandoned;

		@Override
		public boolean cancel(boolean mayInterruptIfRunning) {
			// Publish abandonment before exposing cancellation to the waiter. A worker that
			// already passed its admission check owns the current callback and may finish it.
			abandoned = true;
			return super.cancel(mayInterruptIfRunning);
		}
	}
}
