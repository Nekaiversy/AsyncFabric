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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/** Buffers contiguous eligible tickers, keeping every other ticker as an ordered barrier. */
public final class OrderedTickBatch<T> implements Consumer<T> {
	private final Predicate<T> eligible;
	private final Function<List<T>, TickOutcome> parallelTick;
	private final Consumer<T> sequentialTick;
	private final List<T> pending = new ArrayList<>();
	private boolean stopped;

	public OrderedTickBatch(Predicate<T> eligible, Function<List<T>, TickOutcome> parallelTick,
			Consumer<T> sequentialTick) {
		this.eligible = eligible;
		this.parallelTick = parallelTick;
		this.sequentialTick = sequentialTick;
	}

	@Override
	public void accept(T ticker) {
		if (stopped) return;

		if (eligible.test(ticker)) {
			pending.add(ticker);
		} else if (flush()) {
			sequentialTick.accept(ticker);
		}
	}

	/**
	 * Joins the pending run before the next sequential ticker or the end of vanilla's loop.
	 *
	 * @return whether later tickers may still run; unknown progress stops the rest of this tick
	 */
	public boolean flush() {
		if (stopped) return false;
		if (pending.isEmpty()) return true;

		List<T> run = List.copyOf(pending);
		pending.clear();

		if (run.size() == 1) {
			sequentialTick.accept(run.getFirst());
		} else {
			TickOutcome outcome = parallelTick.apply(run);

			if (outcome.shouldRunSequentialFallback()) {
				run.forEach(sequentialTick);
			} else if (outcome == TickOutcome.PARTIAL) {
				stopped = true;
			}
		}

		return !stopped;
	}
}
