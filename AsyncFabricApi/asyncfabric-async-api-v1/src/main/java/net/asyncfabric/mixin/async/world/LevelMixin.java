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

package net.asyncfabric.mixin.async.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import net.asyncfabric.impl.async.AsyncSchedulerImpl;
import net.asyncfabric.impl.async.world.BlockEntitySafety;
import net.asyncfabric.impl.async.world.OrderedTickBatch;
import net.asyncfabric.impl.async.world.ParallelWorldTick;
import net.asyncfabric.impl.async.world.RegionContext;

/**
 * Routes block writes made from a worker thread through the tick's write queue.
 *
 * <p>Intercepted block writes outside a worker's region are queued at the barrier. A direct write
 * inside the region may still trigger effects outside it; this is one of the reasons parallel world
 * ticking is experimental and disabled by default.
 *
 * <p>The return value is {@code true} because callers branch on it — grow the plant, play the sound,
 * place the item — and refusing would make them skip work that will in fact happen. That is the
 * experimental trade: a deferred write cannot reproduce the exact synchronous return contract or
 * all of vanilla's intermediate side effects.
 */
@Mixin(Level.class)
public abstract class LevelMixin implements net.asyncfabric.impl.async.world.BlockEntityTickerList {
	@Unique
	private final ThreadLocal<OrderedTickBatch<TickingBlockEntity>> asyncfabricBlockEntityBatch = new ThreadLocal<>();

	/** Vanilla's active ticker list. */
	@Shadow
	protected java.util.List<TickingBlockEntity> blockEntityTickers;

	/** Tickers waiting to join the active list next tick. */
	@Shadow
	protected java.util.List<TickingBlockEntity> pendingBlockEntityTickers;

	@Override
	public java.util.List<TickingBlockEntity> asyncfabricBlockEntityTickers() {
		return blockEntityTickers;
	}

	@Override
	public void asyncfabricMergePending() {
		if (!pendingBlockEntityTickers.isEmpty()) {
			blockEntityTickers.addAll(pendingBlockEntityTickers);
			pendingBlockEntityTickers.clear();
		}
	}

	@Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
			at = @At("HEAD"), cancellable = true)
	private void asyncfabricDeferCrossRegionWrite(BlockPos pos, BlockState state, int flags, int recursionLeft,
			CallbackInfoReturnable<Boolean> info) {
		RegionContext context = RegionContext.current();

		// the game thread owns everything and must never be routed through a queue
		if (context == null) return;

		Level level = (Level) (Object) this;

		if (context.owns(pos.getX() >> 4, pos.getZ() >> 4)) {
			// inside our own region: write directly, exactly like vanilla
			return;
		}

		long packed = pos.asLong();

		// the deferred write re-enters this method on the game thread, where no RegionContext is
		// installed, so it takes the direct path and is never queued twice
		info.setReturnValue(ParallelWorldTick.submitBlockWrite(level, packed,
				() -> level.setBlock(pos, state, flags, recursionLeft)));
	}

	/**
	 * Gives a worker its own random source while it ticks a region.
	 *
	 * <p>{@code Level.random} is a single {@code LegacyRandomSource}, which is not thread-safe: two
	 * workers drawing from it at once corrupt its seed and can produce the same value twice. Random
	 * ticks draw from it constantly, so without this the parallel path would be broken by
	 * construction.
	 */
	@Inject(method = "getRandom()Lnet/minecraft/util/RandomSource;", at = @At("HEAD"), cancellable = true)
	private void asyncfabricThreadLocalRandom(CallbackInfoReturnable<RandomSource> info) {
		RegionContext context = RegionContext.current();

		// the game thread owns the shared source and must not be redirected
		if (context == null) return;

		info.setReturnValue(ParallelWorldTick.workerRandom((Level) (Object) this));
	}

	/** Keeps vanilla's coordinate masks without mutating the level's shared randValue LCG. */
	@Inject(method = "getBlockRandomPos(IIII)Lnet/minecraft/core/BlockPos;", at = @At("HEAD"), cancellable = true)
	private void asyncfabricWorkerBlockRandomPos(int x, int y, int z, int yMask,
			CallbackInfoReturnable<BlockPos> info) {
		if (RegionContext.current() == null) return;

		int bits = ParallelWorldTick.workerRandom((Level) (Object) this).nextInt() >> 2;
		info.setReturnValue(new BlockPos(x + (bits & 15), y + ((bits >> 16) & yMask),
				z + ((bits >> 8) & 15)));
	}

	/**
	 * Opens a batch around vanilla's loop without replacing its freeze, removal or eligibility checks.
	 *
	 * <p>The scope is always removed on failure. Nested calls flush the outer run first and use the
	 * ordinary loop; workers never open a second parallel batch on the same pool.
	 */
	@WrapMethod(method = "tickBlockEntities")
	private void asyncfabricBlockEntityScope(Operation<Void> original) {
		OrderedTickBatch<TickingBlockEntity> previous = asyncfabricBlockEntityBatch.get();

		if (previous != null && !previous.flush()) return;

		asyncfabricBlockEntityBatch.remove();

		try {
			Object self = this;

			if (previous == null && self instanceof ServerLevel level && ParallelWorldTick.isEnabled()
					&& !AsyncSchedulerImpl.isWorkerThread()) {
				asyncfabricBlockEntityBatch.set(new OrderedTickBatch<>(
						ticker -> BlockEntitySafety.isSafe(ticker.getType()),
						tickers -> ParallelWorldTick.tickBlockEntities(level, tickers, TickingBlockEntity::tick),
						ticker -> {
							if (!ticker.isRemoved()) ticker.tick();
						}));
			}

			original.call();
		} finally {
			if (previous == null) {
				asyncfabricBlockEntityBatch.remove();
			} else {
				asyncfabricBlockEntityBatch.set(previous);
			}
		}
	}

	@Redirect(method = "tickBlockEntities", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/block/entity/TickingBlockEntity;tick()V"))
	private void asyncfabricDispatchBlockEntity(TickingBlockEntity ticker) {
		OrderedTickBatch<TickingBlockEntity> batch = asyncfabricBlockEntityBatch.get();

		if (batch == null) {
			ticker.tick();
		} else {
			batch.accept(ticker);
		}
	}

	// Flush while tickingBlockEntities is still true so newly registered tickers remain pending.
	@Inject(method = "tickBlockEntities", at = @At(value = "FIELD",
			target = "Lnet/minecraft/world/level/Level;tickingBlockEntities:Z", opcode = Opcodes.PUTFIELD, ordinal = 1))
	private void asyncfabricFinishBlockEntityBatch(CallbackInfo info) {
		OrderedTickBatch<TickingBlockEntity> batch = asyncfabricBlockEntityBatch.get();

		if (batch != null) batch.flush();
	}
}
