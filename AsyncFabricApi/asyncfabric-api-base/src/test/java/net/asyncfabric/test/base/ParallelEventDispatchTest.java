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

package net.asyncfabric.test.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.asyncfabric.api.event.Event;
import net.asyncfabric.api.event.EventDispatch;
import net.asyncfabric.api.event.EventFactory;
import net.asyncfabric.api.event.EventThreadMode;
import net.asyncfabric.impl.base.event.EventWorkerPool;

/**
 * Covers explicitly opted-in parallel dispatch of {@code EventFactory} events.
 *
 * <p>Fabric callbacks retain emitting-thread behavior by default. Tests that exercise worker
 * dispatch mark only their listener interfaces with {@link EventDispatch}.
 */
class ParallelEventDispatchTest {
	@BeforeEach
	void reset() {
		EventWorkerPool.resetForTests();
	}

	@AfterAll
	static void shutdownPool() {
		EventWorkerPool.shutdown();
	}

	@Test
	void listenersRunOnWorkerThreads() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		Thread caller = Thread.currentThread();
		Set<String> threads = ConcurrentHashMap.newKeySet();
		AtomicInteger onCaller = new AtomicInteger();

		for (int i = 0; i < 6; i++) {
			event.register(() -> {
				threads.add(Thread.currentThread().getName());

				if (Thread.currentThread() == caller) onCaller.incrementAndGet();
			});
		}

		event.invoker().onEvent();

		assertEquals(0, onCaller.get(), "listeners must not run on the emitting thread");
		assertFalse(threads.isEmpty(), "listeners must run somewhere");
	}

	@Test
	void unannotatedVoidListenerStaysOnEmittingThread() {
		Event<DefaultListener> event = EventFactory.createArrayBacked(DefaultListener.class, listeners -> () -> {
			for (DefaultListener listener : listeners) {
				listener.onEvent();
			}
		});

		Thread caller = Thread.currentThread();
		List<Thread> seen = new CopyOnWriteArrayList<>();
		event.register(() -> seen.add(Thread.currentThread()));
		event.invoker().onEvent();

		assertEquals(List.of(caller), seen, "unannotated events must preserve Fabric's caller-thread contract");
	}

	@Test
	void annotationWithoutAnExplicitModeStaysOnEmittingThread() {
		Event<AnnotationDefaultListener> event = EventFactory.createArrayBacked(AnnotationDefaultListener.class, listeners -> () -> {
			for (AnnotationDefaultListener listener : listeners) {
				listener.onEvent();
			}
		});
		Thread caller = Thread.currentThread();
		List<Thread> seen = new CopyOnWriteArrayList<>();
		event.register(() -> seen.add(Thread.currentThread()));
		event.invoker().onEvent();

		assertEquals(List.of(caller), seen, "the annotation's default mode must preserve caller-thread dispatch");
	}

	@Test
	void everyListenerRunsExactlyOnce() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		int count = 24;
		AtomicInteger invocations = new AtomicInteger();

		for (int i = 0; i < count; i++) {
			event.register(invocations::incrementAndGet);
		}

		event.invoker().onEvent();

		assertEquals(count, invocations.get());
	}

	@Test
	void emissionWaitsForEveryListener() throws Exception {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		int count = 8;
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger finished = new AtomicInteger();

		for (int i = 0; i < count; i++) {
			event.register(() -> {
				try {
					release.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}

				finished.incrementAndGet();
			});
		}

		Thread emitter = new Thread(() -> event.invoker().onEvent());
		emitter.start();

		// give the pool time to start every listener, then confirm nothing returned yet
		Thread.sleep(300);
		assertEquals(0, finished.get(), "invoker returned before its listeners finished");

		release.countDown();
		emitter.join(20000);

		assertEquals(count, finished.get(), "the invoker must have waited for all listeners");
	}

	@Test
	void concurrentEmissionsHaveIndependentPhaseBarriers() throws Exception {
		String previousThreadCount = System.getProperty(EventWorkerPool.THREADS_PROPERTY);
		System.setProperty(EventWorkerPool.THREADS_PROPERTY, "2");
		EventWorkerPool.resetForTests();

		CountDownLatch firstSubmitted = new CountDownLatch(1);
		CountDownLatch resumeFirst = new CountDownLatch(1);
		CountDownLatch releaseListeners = new CountDownLatch(1);
		AtomicInteger secondFinished = new AtomicInteger();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Event<ConcurrentListener> event = EventFactory.createArrayBacked(ConcurrentListener.class, handlers -> id -> {
			for (int i = 0; i < handlers.length; i++) {
				handlers[i].onEvent(id);

				if (id == 1 && i == 0) {
					// Leave one future in the first emission before it reaches its phase barrier.
					firstSubmitted.countDown();

					try {
						if (!resumeFirst.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("first emission stalled");
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
				}
			}
		});

		for (int i = 0; i < 2; i++) {
			event.register(id -> {
				if (id == 2) {
					secondFinished.incrementAndGet();
					return;
				}

				try {
					releaseListeners.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
		}

		Thread first = new Thread(() -> emit(event, 1, failure), "event-emission-one");
		Thread second = new Thread(() -> emit(event, 2, failure), "event-emission-two");
		first.start();

		try {
			assertTrue(firstSubmitted.await(5, TimeUnit.SECONDS));
			second.start();
			second.join(5_000);
			assertFalse(second.isAlive(), "the second emission must not join the first emission's pending future");
			assertEquals(2, secondFinished.get(), "the second emission must finish its own listener phase");
			assertTrue(first.isAlive(), "the first emission must still be waiting independently");
		} finally {
			releaseListeners.countDown();
			resumeFirst.countDown();
			first.join(5_000);
			second.join(5_000);
			EventWorkerPool.resetForTests();

			if (previousThreadCount == null) {
				System.clearProperty(EventWorkerPool.THREADS_PROPERTY);
			} else {
				System.setProperty(EventWorkerPool.THREADS_PROPERTY, previousThreadCount);
			}
		}

		assertFalse(first.isAlive(), "first emission did not finish");
		assertFalse(second.isAlive(), "second emission did not finish");
		assertEquals(null, failure.get(), "neither emission should fail");
	}

	private static void emit(Event<ConcurrentListener> event, int id, AtomicReference<Throwable> failure) {
		try {
			event.invoker().onEvent(id);
		} catch (Throwable t) {
			failure.compareAndSet(null, t);
		}
	}

	@Test
	void synchronousInvokerFailureStillJoinsDispatchedListeners() throws Exception {
		CountDownLatch listenerStarted = new CountDownLatch(1);
		CountDownLatch releaseListener = new CountDownLatch(1);
		AtomicBoolean listenerFinished = new AtomicBoolean();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Event<ConcurrentListener> event = EventFactory.createArrayBacked(ConcurrentListener.class, handlers -> id -> {
			handlers[0].onEvent(id);
			throw new IllegalStateException("factory failure");
		});

		event.register(id -> {
			listenerStarted.countDown();

			try {
				releaseListener.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}

			listenerFinished.set(true);
			throw new IllegalArgumentException("listener failure");
		});
		event.register(id -> { });

		Thread emitter = new Thread(() -> {
			try {
				event.invoker().onEvent(1);
			} catch (Throwable t) {
				failure.set(t);
			}
		}, "event-custom-factory-failure");
		emitter.start();

		try {
			assertTrue(listenerStarted.await(5, TimeUnit.SECONDS));
			assertTrue(emitter.isAlive(), "the emission must wait for work already dispatched");
		} finally {
			releaseListener.countDown();
		}

		emitter.join(5_000);
		assertFalse(emitter.isAlive());
		assertTrue(listenerFinished.get());
		assertNotNull(failure.get(), "the factory failure must propagate");
		assertEquals("factory failure", failure.get().getMessage());
		assertEquals(1, failure.get().getSuppressed().length);
		assertEquals("listener failure", failure.get().getSuppressed()[0].getMessage());
	}

	@Test
	void listenersOverlapInTime() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		// a barrier of N parties only opens if at least N listeners run at the same time
		int parties = Math.min(4, EventWorkerPool.resolveThreadCount());
		java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(parties);
		AtomicInteger overlapped = new AtomicInteger();

		for (int i = 0; i < parties; i++) {
			event.register(() -> {
				try {
					barrier.await(5, TimeUnit.SECONDS);
					overlapped.incrementAndGet();
				} catch (Exception e) {
					// timeout means the listeners did not actually overlap
				}
			});
		}

		event.invoker().onEvent();

		assertEquals(parties, overlapped.get(), "listeners did not run concurrently");
	}

	@Test
	void failingListenerDoesNotStopTheOthersAndIsRethrown() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		AtomicInteger ran = new AtomicInteger();

		for (int i = 0; i < 5; i++) {
			final int id = i;

			event.register(() -> {
				ran.incrementAndGet();

				if (id == 2) throw new IllegalStateException("listener 2 is broken");
			});
		}

		RuntimeException thrown = assertThrows(RuntimeException.class, () -> event.invoker().onEvent());

		assertEquals(5, ran.get(), "a failing listener must not abandon the rest");
		assertEquals("listener 2 is broken", thrown.getMessage());
	}

	@Test
	void valueReturningListenersStaySequential() {
		// a value-returning listener feeds its result back into the loop; it cannot be deferred
		Event<FlagListener> event = EventFactory.createArrayBacked(FlagListener.class, listeners -> () -> {
			boolean allowed = true;

			for (FlagListener listener : listeners) {
				allowed &= listener.allow();
			}

			return allowed;
		});

		Thread caller = Thread.currentThread();
		List<Thread> seen = new CopyOnWriteArrayList<>();

		event.register(() -> {
			seen.add(Thread.currentThread());
			return true;
		});

		event.register(() -> {
			seen.add(Thread.currentThread());
			return false;
		});

		assertFalse(event.invoker().allow(), "the transformed result must be preserved");
		assertEquals(2, seen.size());

		for (Thread thread : seen) {
			assertEquals(caller, thread, "value-returning listeners must stay on the emitting thread");
		}
	}

	@Test
	void mainThreadEventsKeepVanillaOrdering() {
		Event<MainThreadListener> event = EventFactory.createArrayBacked(MainThreadListener.class, listeners -> () -> {
			for (MainThreadListener listener : listeners) {
				listener.onEvent();
			}
		});

		Thread caller = Thread.currentThread();
		List<Thread> seen = new CopyOnWriteArrayList<>();

		for (int i = 0; i < 4; i++) {
			event.register(() -> seen.add(Thread.currentThread()));
		}

		event.invoker().onEvent();

		assertEquals(4, seen.size());

		for (Thread thread : seen) {
			assertEquals(caller, thread, "@EventDispatch(MAIN_THREAD) must not leave the emitting thread");
		}
	}

	@Test
	void nestedEmissionDoesNotDeadlock() throws Exception {
		// the inner listener emits the outer event again; inline nesting must keep this finite
		Event<VoidListener> inner = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		AtomicInteger depth = new AtomicInteger();
		AtomicInteger maxDepth = new AtomicInteger();

		inner.register(() -> {
			int current = depth.incrementAndGet();
			maxDepth.accumulateAndGet(current, Math::max);

			try {
				if (current < 3) inner.invoker().onEvent();
			} finally {
				depth.decrementAndGet();
			}
		});

		Thread emitter = new Thread(() -> inner.invoker().onEvent());
		emitter.start();
		emitter.join(20000);

		assertFalse(emitter.isAlive(), "nested emission deadlocked");
		assertTrue(maxDepth.get() >= 2, "the nested emission did not run");
	}

	@Test
	void singleListenerRunsOnWorkerThread() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		Thread caller = Thread.currentThread();
		List<Thread> seen = new CopyOnWriteArrayList<>();

		event.register(() -> seen.add(Thread.currentThread()));
		event.invoker().onEvent();

		assertFalse(caller == seen.get(0), "AUTO listeners must leave the emitting thread even when there is only one");
	}

	@Test
	void noListenersIsANoOp() {
		Event<VoidListener> event = EventFactory.createArrayBacked(VoidListener.class, listeners -> () -> {
			for (VoidListener listener : listeners) {
				listener.onEvent();
			}
		});

		assertNotNull(event.invoker());
		event.invoker().onEvent();
	}

	@EventDispatch(EventThreadMode.AUTO)
	@FunctionalInterface
	interface VoidListener {
		void onEvent();
	}

	@FunctionalInterface
	interface DefaultListener {
		void onEvent();
	}

	@EventDispatch
	@FunctionalInterface
	interface AnnotationDefaultListener {
		void onEvent();
	}

	@EventDispatch(EventThreadMode.AUTO)
	@FunctionalInterface
	interface FlagListener {
		boolean allow();
	}

	@EventDispatch(EventThreadMode.MAIN_THREAD)
	@FunctionalInterface
	interface MainThreadListener {
		void onEvent();
	}

	@EventDispatch(EventThreadMode.AUTO)
	@FunctionalInterface
	interface ConcurrentListener {
		void onEvent(int emissionId);
	}
}
