package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Completable;
import io.vertx.core.Closeable;
import io.vertx.core.Context;
import io.vertx.core.Vertx;

public interface RxCloseable extends Closeable, AutoCloseable {

	@Override
	default void close(io.vertx.core.Completable<Void> completable) {
		rxClose().subscribe(completable::succeed, completable::fail);
	}

	/**
	 * Blocks until {@link #rxClose()} completes. Use {@link #close(io.vertx.core.Completable)} or {@link #rxClose()}
	 * instead: closing can need the thread of the calling context, so blocking can deadlock on any Vert.x context,
	 * worker and virtual-thread ones included.
	 *
	 * @throws IllegalStateException on a Vert.x context or an event loop thread
	 */
	@Deprecated
	@Override
	default void close() {
		if (Vertx.currentContext() != null || Context.isOnEventLoopThread()) {
			throw new IllegalStateException("close() blocks and must not be called on a Vert.x context, use rxClose()");
		}
		rxClose().blockingAwait();
	}

	Completable rxClose();
}
