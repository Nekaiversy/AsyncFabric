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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counts listener failures so a misbehaving mod is visible in logs instead of silently
 * completing futures exceptionally.
 */
public final class ListenerFailures {
	private static final Logger LOGGER = LoggerFactory.getLogger("AsyncFabric/Async");
	private static final Map<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();

	private ListenerFailures() {
	}

	public static void record(String source, Throwable throwable) {
		COUNTS.computeIfAbsent(source, key -> new AtomicLong()).incrementAndGet();
		LOGGER.error("Async listener failed in {}", source, throwable);
	}

	/** @return how often the given source failed since startup */
	public static long count(String source) {
		AtomicLong count = COUNTS.get(source);

		return count != null ? count.get() : 0;
	}

	public static Map<String, AtomicLong> snapshot() {
		return Map.copyOf(COUNTS);
	}

	public static void reset() {
		COUNTS.clear();
	}
}
