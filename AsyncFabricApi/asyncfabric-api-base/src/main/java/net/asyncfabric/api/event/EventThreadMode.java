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

package net.asyncfabric.api.event;

/**
 * Where the listeners of an event run.
 *
 * <p>Events run on the emitting thread by default, preserving Fabric's thread-affinity contract.
 * An event may opt into {@link #AUTO} only after its listeners' thread-safety and ordering
 * requirements have been audited.
 *
 * <p>Some events can only be handled on a specific thread — anything that touches the render
 * pipeline, the OpenGL context or per-frame client state must run on the client thread, and
 * world mutation must run on the server thread. Declare those with
 * {@link EventDispatch @EventDispatch(EventThreadMode.MAIN_THREAD)} on the listener interface.
 *
 * @see EventDispatch
 */
public enum EventThreadMode {
	/**
	 * Listeners run on the dispatch pool (concurrently when a phase has multiple listeners), and
	 * the emitting thread waits for the phase to finish before continuing.
	 *
	 * <p>This mode is opt-in. Use it only when every listener is safe to run concurrently and does
	 * not depend on the emitting thread. A listener must not wait for work queued back onto that
	 * thread: this synchronous event's barrier does not service its task queue. Use a future-based
	 * async event when a listener needs to await a game-thread hand-off.
	 */
	AUTO,

	/**
	 * Listeners run on the emitting thread, one after another, exactly like vanilla Fabric.
	 *
	 * <p>Required for events whose listeners cannot leave the game thread: rendering, window and
	 * input handling, anything reading OpenGL state, and anything mutating the world or registry
	 * without an explicit hand-off.
	 */
	MAIN_THREAD
}
