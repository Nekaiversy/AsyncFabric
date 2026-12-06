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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.asyncfabric.impl.async.world.RegionContext;
import net.asyncfabric.impl.async.world.RegionGrid;
import net.asyncfabric.impl.async.world.TickPlan;

class RegionContextTest {
	@Test
	void outsideChunksDoNotAliasTheOwnedBoundaryRegion() {
		TickPlan plan = TickPlan.build(new int[] { 0 }, new int[] { 0 }, List.of(), 2);
		RegionGrid grid = new RegionGrid(0, 0, 0, 0, 2);
		RegionContext previous = RegionContext.push(plan, 0, grid);

		try {
			RegionContext context = RegionContext.current();
			assertTrue(context.owns(0, 0));
			assertTrue(context.owns(1, 1), "the grid includes each boundary region's whole square");
			assertFalse(context.owns(-1, 0));
			assertFalse(context.owns(2, 0));
			assertFalse(context.owns(0, -1));
			assertFalse(context.owns(0, 2));
		} finally {
			RegionContext.restore(previous);
		}
	}

	@Test
	void anotherRepresentedRegionIsNotOwned() {
		TickPlan plan = TickPlan.build(new int[] { -4, 0 }, new int[] { -4, 0 }, List.of(), 2);
		RegionGrid grid = new RegionGrid(-4, -4, 0, 0, 2);
		RegionContext previous = RegionContext.push(plan, 0, grid);

		try {
			assertTrue(RegionContext.current().owns(-4, -4));
			assertFalse(RegionContext.current().owns(0, 0));
			assertFalse(RegionContext.current().owns(-5, -4));
			assertFalse(RegionContext.current().owns(-4, -5));
		} finally {
			RegionContext.restore(previous);
		}
	}

	@Test
	void extremeCoordinatesCannotOverflowIntoTheGrid() {
		RegionGrid grid = new RegionGrid(Integer.MIN_VALUE, Integer.MIN_VALUE,
				Integer.MIN_VALUE + 1, Integer.MIN_VALUE + 1, 2);

		assertTrue(grid.contains(Integer.MIN_VALUE, Integer.MIN_VALUE));
		assertFalse(grid.contains(Integer.MAX_VALUE, Integer.MIN_VALUE));
		assertFalse(grid.contains(Integer.MIN_VALUE, Integer.MAX_VALUE));
	}
}
