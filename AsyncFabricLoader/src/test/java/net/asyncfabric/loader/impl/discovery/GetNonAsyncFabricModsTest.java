/*
 * Copyright 2016 FabricMC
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

package net.asyncfabric.loader.impl.discovery;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import net.asyncfabric.api.EnvType;
import net.asyncfabric.loader.impl.AsyncFabricLoaderImpl;
import net.asyncfabric.loader.impl.FormattedException;
import net.asyncfabric.loader.impl.game.GameProvider;
import net.asyncfabric.loader.impl.launch.AsyncFabricLauncher;
import net.asyncfabric.loader.impl.launch.AsyncFabricLauncherBase;
import net.asyncfabric.loader.impl.util.AsyncExecutor;
import net.asyncfabric.loader.impl.util.LoaderUtil;

public class GetNonAsyncFabricModsTest {
	private AsyncFabricLoaderImpl loader;
	private ModDiscoverer discoverer;
	private MockedConstruction<AsyncFabricLoaderImpl> loaderConstruction;

	/*
	 * Set up the mock loader and discoverer
	 */
	@BeforeEach
	public void setUp() {
		GameProvider provider = mock();
		when(provider.getBuiltinMods()).thenReturn(Collections.emptyList());

		AsyncFabricLauncher launcher = mock();
		when(launcher.getEnvironmentType()).thenReturn(EnvType.CLIENT);
		when(launcher.isDevelopment()).thenReturn(false);
		AsyncFabricLauncherBase.setLauncher(launcher);
		loader = mock();
		when(loader.getGameProvider()).thenReturn(provider);
		when(loader.isDevelopmentEnvironment()).thenReturn(false);

		loaderConstruction = Mockito.mockConstructionWithAnswer(AsyncFabricLoaderImpl.class, invocation -> loader);

		discoverer = new ModDiscoverer(mock(), mock());
		// the fixtures act as mods the player installed
		discoverer.setUserModsDirectory(Paths.get("src/test/resources/testing/discovery"));
		discoverer.addCandidateFinder(new MockCandidateFinder());
	}

	@AfterEach
	public void tearDown() {
		loaderConstruction.close();
	}

	/*
	 * Test that the discoverer can find non-asyncfabric mods
	 */
	@Test
	public void testGetNonAsyncFabricMods() throws Exception {
		List<ModCandidateImpl> acceptedMods = discoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>());

		boolean foundDummyAsyncFabricMod = false;

		for (ModCandidateImpl acceptedMod : acceptedMods) {
			if (acceptedMod.getId().equals("dummy")) {
				foundDummyAsyncFabricMod = true;
				break;
			}
		}

		Assertions.assertTrue(foundDummyAsyncFabricMod);

		List<Path> nonAsyncFabricMods = discoverer.getNonAsyncFabricMods();

		// the plain library jar and the regular Fabric / NeoForge / Forge mods are all not AsyncFabric mods
		Assertions.assertEquals(4, nonAsyncFabricMods.size());
		Assertions.assertTrue(nonAsyncFabricMods.contains(fixture("dummyNonFabricMod.jar")));
		Assertions.assertTrue(nonAsyncFabricMods.contains(fixture("dummyRegularFabricMod.jar")));
		Assertions.assertTrue(nonAsyncFabricMods.contains(fixture("dummyNeoForgeMod.jar")));
		Assertions.assertTrue(nonAsyncFabricMods.contains(fixture("dummyForgeMod.jar")));

		// regular Fabric mods and foreign loader mods must be reported as wrong
		// mod loader, while a plain library jar must not
		List<WrongModLoaderInfo> wrong = discoverer.getWrongModLoaderMods();

		Assertions.assertEquals(3, wrong.size());
		Assertions.assertFalse(wrong.stream().anyMatch(info -> info.getModFileName().equals("dummyNonFabricMod.jar")));

		WrongModLoaderInfo fabric = find(wrong, "dummyRegularFabricMod.jar");
		Assertions.assertEquals(WrongModLoaderInfo.Kind.REGULAR_FABRIC, fabric.getKind());
		Assertions.assertEquals("Fabric", fabric.getLoaderName());

		WrongModLoaderInfo neo = find(wrong, "dummyNeoForgeMod.jar");
		Assertions.assertEquals(WrongModLoaderInfo.Kind.OTHER_LOADER, neo.getKind());
		Assertions.assertEquals("NeoForge", neo.getLoaderName());

		WrongModLoaderInfo forge = find(wrong, "dummyForgeMod.jar");
		Assertions.assertEquals(WrongModLoaderInfo.Kind.OTHER_LOADER, forge.getKind());
		Assertions.assertEquals("Forge", forge.getLoaderName());

		testCandidateFindersRunConcurrentlyAndKeepRegistrationOrderForDuplicates();
		testCandidateFinderFailuresAreAggregatedInRegistrationOrder();
		testHangingCandidateFinderRespectsTheDiscoveryTimeout();
		testInterruptedCandidateDiscoveryRestoresTheInterruptFlag();
		testGameProviderFailureClosesTheDiscoveryPool();
	}

	private void testGameProviderFailureClosesTheDiscoveryPool() throws Exception {
		ModDiscoverer failingDiscoverer = newDiscoverer();
		AtomicReference<ForkJoinPool> discoveryPool = new AtomicReference<>();
		failingDiscoverer.addCandidateFinder(out -> discoveryPool.set(ForkJoinTask.getPool()));
		GameProvider provider = loader.getGameProvider();
		IllegalStateException expected = new IllegalStateException("invalid builtin metadata");
		when(provider.getBuiltinMods()).thenThrow(expected);

		try {
			IllegalStateException failure = Assertions.assertThrows(IllegalStateException.class,
					() -> failingDiscoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>()));
			Assertions.assertSame(expected, failure, "cleanup must preserve the discovery failure");
			ForkJoinPool pool = discoveryPool.get();
			Assertions.assertNotNull(pool, "the candidate finder must have run on the discovery pool");
			Assertions.assertTrue(pool.isShutdown(), "main-thread failure must also shut down the discovery pool");
			Assertions.assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS), "failed discovery must release idle workers");
		} finally {
			Mockito.doReturn(Collections.emptyList()).when(provider).getBuiltinMods();
			ForkJoinPool pool = discoveryPool.get();

			if (pool != null) {
				pool.shutdownNow();
				pool.awaitTermination(2, TimeUnit.SECONDS);
			}
		}
	}

	private void testCandidateFindersRunConcurrentlyAndKeepRegistrationOrderForDuplicates() throws ModResolutionException {
		String previousThreadCount = System.getProperty(AsyncExecutor.THREADS_PROPERTY);
		System.setProperty(AsyncExecutor.THREADS_PROPERTY, "2");

		try {
			ModDiscoverer parallelDiscoverer = newDiscoverer();
			CyclicBarrier bothFindersStarted = new CyclicBarrier(2);
			Path duplicate = LoaderUtil.normalizePath(fixture("dummyFabricMod.jar"));

			parallelDiscoverer.addCandidateFinder(out -> {
				awaitBothFinders(bothFindersStarted);
				out.accept(duplicate, false);
			});
			parallelDiscoverer.addCandidateFinder(out -> {
				awaitBothFinders(bothFindersStarted);
				out.accept(duplicate, true);
			});

			List<ModCandidateImpl> candidates = parallelDiscoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>());
			List<ModCandidateImpl> matching = candidates.stream()
					.filter(candidate -> candidate.getId().equals("dummy"))
					.collect(java.util.stream.Collectors.toList());

			Assertions.assertEquals(1, matching.size(), "the same path must only be scanned once");
			Assertions.assertFalse(matching.get(0).getRequiresRemap(), "the first registered finder must win even if completion order varies");
		} finally {
			restoreThreadCount(previousThreadCount);
		}
	}

	private void testCandidateFinderFailuresAreAggregatedInRegistrationOrder() {
		String previousThreadCount = System.getProperty(AsyncExecutor.THREADS_PROPERTY);
		System.setProperty(AsyncExecutor.THREADS_PROPERTY, "2");

		try {
			ModDiscoverer parallelDiscoverer = newDiscoverer();
			CyclicBarrier bothFindersStarted = new CyclicBarrier(2);

			parallelDiscoverer.addCandidateFinder(out -> {
				awaitBothFinders(bothFindersStarted);

				try {
					Thread.sleep(50);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError(e);
				}

				throw new IllegalStateException("first finder");
			});
			parallelDiscoverer.addCandidateFinder(out -> {
				awaitBothFinders(bothFindersStarted);
				throw new IllegalArgumentException("second finder");
			});

			ModResolutionException exception = Assertions.assertThrows(ModResolutionException.class,
					() -> parallelDiscoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>()));

			Assertions.assertTrue(exception.getCause().toString().contains("first finder"));
			Assertions.assertEquals(1, exception.getSuppressed().length);
			Assertions.assertTrue(exception.getSuppressed()[0].toString().contains("second finder"));
		} finally {
			restoreThreadCount(previousThreadCount);
		}
	}

	private void testHangingCandidateFinderRespectsTheDiscoveryTimeout() throws Exception {
		String previousTimeout = System.getProperty("fabric.debug.discoveryTimeout");
		System.setProperty("fabric.debug.discoveryTimeout", "1");
		CountDownLatch finderStarted = new CountDownLatch(1);
		CountDownLatch releaseFinder = new CountDownLatch(1);
		ModDiscoverer parallelDiscoverer = newDiscoverer();
		parallelDiscoverer.addCandidateFinder(out -> {
			finderStarted.countDown();
			boolean released = false;

			while (!released) {
				try {
					releaseFinder.await();
					released = true;
				} catch (InterruptedException ignored) {
					// Deliberately emulate a finder that cannot stop immediately on cancellation.
				}
			}
		});
		ExecutorService caller = Executors.newSingleThreadExecutor();

		try {
			Future<List<ModCandidateImpl>> result = caller.submit(() ->
					parallelDiscoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>()));
			Assertions.assertTrue(finderStarted.await(2, TimeUnit.SECONDS), "the finder must start on a worker");
			ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
					() -> result.get(4, TimeUnit.SECONDS));
			Assertions.assertInstanceOf(FormattedException.class, failure.getCause());
			Assertions.assertEquals("Mod discovery took too long!", ((FormattedException) failure.getCause()).getMainText());
		} finally {
			releaseFinder.countDown();
			caller.shutdownNow();
			caller.awaitTermination(2, TimeUnit.SECONDS);

			if (previousTimeout == null) {
				System.clearProperty("fabric.debug.discoveryTimeout");
			} else {
				System.setProperty("fabric.debug.discoveryTimeout", previousTimeout);
			}
		}

		Assertions.assertEquals(0, finderStarted.getCount(), "the timed-out finder must have started");
	}

	private void testInterruptedCandidateDiscoveryRestoresTheInterruptFlag() throws Exception {
		CountDownLatch finderStarted = new CountDownLatch(1);
		CountDownLatch releaseFinder = new CountDownLatch(1);
		CountDownLatch finderInterrupted = new CountDownLatch(1);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicBoolean interruptRestored = new AtomicBoolean();
		ModDiscoverer parallelDiscoverer = newDiscoverer();
		parallelDiscoverer.addCandidateFinder(out -> {
			finderStarted.countDown();

			try {
				releaseFinder.await();
			} catch (InterruptedException e) {
				finderInterrupted.countDown();
				Thread.currentThread().interrupt();
			}
		});
		Thread caller = new Thread(() -> {
			try {
				parallelDiscoverer.discoverMods(loader, new HashMap<String, Set<ModCandidateImpl>>());
			} catch (Throwable t) {
				failure.set(t);
				interruptRestored.set(Thread.currentThread().isInterrupted());
			}
		}, "AsyncFabric-Discovery-Interrupt-Test");
		caller.setDaemon(true);

		try {
			caller.start();
			Assertions.assertTrue(finderStarted.await(2, TimeUnit.SECONDS), "the finder must start before interruption");
			caller.interrupt();
			caller.join(5000);
			Assertions.assertFalse(caller.isAlive(), "interruption must stop the discovery wait");
			Assertions.assertInstanceOf(FormattedException.class, failure.get());
			Assertions.assertInstanceOf(InterruptedException.class, failure.get().getCause());
			Assertions.assertTrue(interruptRestored.get(), "the caller interrupt flag must be restored");
			Assertions.assertTrue(finderInterrupted.await(2, TimeUnit.SECONDS), "discovery workers must be cancelled");
		} finally {
			releaseFinder.countDown();
			caller.interrupt();
			caller.join(5000);
		}
	}

	private ModDiscoverer newDiscoverer() {
		ModDiscoverer ret = new ModDiscoverer(mock(), mock());
		ret.setUserModsDirectory(Paths.get("src/test/resources/testing/discovery"));
		return ret;
	}

	private static void awaitBothFinders(CyclicBarrier barrier) {
		try {
			barrier.await(5, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new AssertionError("candidate finders did not overlap", e);
		}
	}

	private static void restoreThreadCount(String previousThreadCount) {
		if (previousThreadCount == null) {
			System.clearProperty(AsyncExecutor.THREADS_PROPERTY);
		} else {
			System.setProperty(AsyncExecutor.THREADS_PROPERTY, previousThreadCount);
		}
	}

	private static WrongModLoaderInfo find(List<WrongModLoaderInfo> infos, String fileName) {
		return infos.stream()
				.filter(info -> info.getModFileName().equals(fileName))
				.findFirst()
				.orElseThrow(() -> new AssertionError("no wrong-loader entry for " + fileName));
	}

	private static Path fixture(String name) {
		return Paths.get("src/test/resources/testing/discovery/" + name).toAbsolutePath();
	}

	/*
	 * Mock candidate finder that returns one AsyncFabric mod, one plain library
	 * jar and mods of other loaders
	 */
	public static class MockCandidateFinder implements ModCandidateFinder {
		@Override
		public void findCandidates(ModCandidateConsumer out) {
			for (String name : new String[] {
					"dummyFabricMod.jar",
					"dummyNonFabricMod.jar",
					"dummyRegularFabricMod.jar",
					"dummyNeoForgeMod.jar",
					"dummyForgeMod.jar" }) {
				out.accept(LoaderUtil.normalizePath(Paths.get("src/test/resources/testing/discovery/" + name)), false);
			}
		}
	}
}
