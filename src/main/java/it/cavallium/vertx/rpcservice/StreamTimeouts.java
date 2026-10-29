package it.cavallium.vertx.rpcservice;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException.Kind;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.LongStream;
import org.jetbrains.annotations.Nullable;

record StreamTimeouts(long firstSignalMillis, long idleMillis, long streamMillis) {

	static @Nullable StreamTimeouts of(Method method, ServiceMethod annotation, ReturnArity arity) {
		var first = annotation.firstSignalTimeoutMillis();
		var idle = annotation.idleTimeoutMillis();
		var stream = annotation.streamTimeoutMillis();
		if (first < 0L || idle < 0L || stream < 0L) {
			throw new IllegalArgumentException("Stream timeouts of method \"" + method + "\" must not be negative");
		}
		if (first == 0L && idle == 0L && stream == 0L) {
			return null;
		}
		if (arity != ReturnArity.FLOWABLE) {
			throw new IllegalArgumentException(
				"Stream timeouts are supported only by Flowable methods, method \"" + method + "\" is " + arity);
		}
		return new StreamTimeouts(first != 0L ? first : idle, idle, stream);
	}

	long millis(Kind kind) {
		return switch (kind) {
			case FIRST_SIGNAL -> firstSignalMillis;
			case IDLE -> idleMillis;
			case STREAM -> streamMillis;
		};
	}

	static final class Clock {

		private final Vertx vertx;
		private final long firstSignalNanos;
		private final long idleNanos;
		private final long streamNanos;
		private final long shortestNanos;
		private final LongSupplier demand;
		private final Consumer<Kind> onTimeout;
		private final long startNanos = System.nanoTime();
		private volatile long silenceStartNanos = startNanos;
		private volatile boolean signalled;
		private volatile boolean delivering;
		private volatile boolean stopped;
		private volatile long timerId = -1L;

		Clock(Vertx vertx, StreamTimeouts timeouts, LongSupplier demand, Consumer<Kind> onTimeout) {
			this.vertx = vertx;
			this.firstSignalNanos = MILLISECONDS.toNanos(timeouts.firstSignalMillis());
			this.idleNanos = MILLISECONDS.toNanos(timeouts.idleMillis());
			this.streamNanos = MILLISECONDS.toNanos(timeouts.streamMillis());
			this.shortestNanos = LongStream.of(firstSignalNanos, idleNanos, streamNanos)
				.filter(nanos -> nanos > 0L)
				.min()
				.orElseThrow();
			this.demand = demand;
			this.onTimeout = onTimeout;
		}

		/**
		 * Adds {@code n} to {@code requested}, restarting the silence clock when the demand was zero.
		 */
		static void addDemand(AtomicLong requested, long n, @Nullable Clock clock) {
			while (true) {
				var current = requested.get();
				if (current == 0L && clock != null) {
					// Written before the demand is published, see check()
					clock.silenceStartNanos = System.nanoTime();
				}
				var next = current + n < 0L ? Long.MAX_VALUE : current + n;
				if (requested.compareAndSet(current, next)) {
					return;
				}
			}
		}

		/**
		 * Arms the timer on the calling context, where every later check runs. On the client it must be the context
		 * that delivers the signals; on the service, the one that handles demand messages (its signals come from
		 * upstream threads).
		 */
		void start() {
			check();
		}

		/**
		 * Called before the subscriber's onNext calls for a message, which end with {@link #signal()} or a terminal.
		 */
		void delivering() {
			delivering = true;
		}

		void signal() {
			silenceStartNanos = System.nanoTime();
			signalled = true;
			// Cleared last: check() reads it first, so once it sees false it also sees the new silence start
			delivering = false;
		}

		/**
		 * Whether the stream limit has passed, which {@link #check()} leaves to the end of a delivery.
		 */
		boolean streamExpired() {
			return streamNanos > 0L && System.nanoTime() - startNanos >= streamNanos;
		}

		void stop() {
			stopped = true;
			var id = timerId;
			if (id != -1L) {
				vertx.cancelTimer(id);
			}
		}

		private void check() {
			if (stopped) {
				return;
			}
			if (delivering) {
				// A virtual thread can suspend onNext and run this timer meanwhile: never fire inside onNext. The stream
				// deadline is absolute, so wake up for it, and if it has passed the end of the delivery fires it
				var streamRemaining = streamNanos > 0L ? streamNanos - (System.nanoTime() - startNanos) : 0L;
				arm(streamRemaining > 0L ? Math.min(shortestNanos, streamRemaining) : shortestNanos);
				return;
			}
			var now = System.nanoTime();
			var hadSignal = signalled;
			var delay = Long.MAX_VALUE;
			if (streamNanos > 0L) {
				var remaining = streamNanos - (now - startNanos);
				if (remaining <= 0L) {
					onTimeout.accept(Kind.STREAM);
					return;
				}
				delay = remaining;
			}
			var limit = hadSignal ? idleNanos : firstSignalNanos;
			if (limit > 0L) {
				// Without demand the clock is paused, so nothing can expire before a full period
				var remaining = limit;
				// Read the demand before silenceStartNanos: it pairs with addDemand() writing the silence start
				// before publishing the demand, so a resumed demand is never seen with a stale silence start
				if (demand.getAsLong() > 0L) {
					remaining = limit - (now - silenceStartNanos);
					if (remaining <= 0L) {
						onTimeout.accept(hadSignal ? Kind.IDLE : Kind.FIRST_SIGNAL);
						return;
					}
				}
				if (!hadSignal && idleNanos > 0L) {
					// The idle limit applies as soon as the first signal arrives
					remaining = Math.min(remaining, idleNanos);
				}
				delay = Math.min(delay, remaining);
			}
			if (delay != Long.MAX_VALUE) {
				arm(delay);
			}
		}

		private void arm(long delayNanos) {
			var id = vertx.setTimer((delayNanos - 1L) / 1_000_000L + 1L, ignored -> check());
			timerId = id;
			// Pairs with stop(), which writes stopped before reading timerId
			if (stopped) {
				vertx.cancelTimer(id);
			}
		}
	}
}
