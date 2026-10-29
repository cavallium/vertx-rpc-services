package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.FlowableSubscriber;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VerticleBase;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import it.cavallium.vertx.rpcservice.ServiceServer;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException.Kind;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;

/**
 * A subscriber on a virtual thread context whose onNext suspends with await(), letting the context run other tasks.
 */
@Timeout(10)
public class VirtualThreadSubscriberTest {

	@Test
	public void errorsFromOtherThreadsWaitForASuspendedOnNext() throws Exception {
		var subscriber = new SuspendingSubscriber(1L);
		withSubscriber(subscriber, () -> {
			Assertions.assertTrue(subscriber.delivering.await(5, TimeUnit.SECONDS));
			subscriber.subscription.get().request(-1L);
		});
		Assertions.assertInstanceOf(IllegalArgumentException.class, subscriber.error.get());
		Assertions.assertFalse(subscriber.overlapped.get(), "onError was called while onNext was suspended");
	}

	@Test
	public void onNextIsNotReenteredWhileSuspended() throws Exception {
		var subscriber = new SuspendingSubscriber(3L);
		withSubscriber(subscriber, () -> {
		});
		Assertions.assertNull(subscriber.error.get());
		Assertions.assertFalse(subscriber.overlapped.get(), "onNext was re-entered while suspended");
	}

	@Test
	@Timeout(30)
	public void aSlowOnNextGetsTheWholeStreamAfterTheServiceClosedIt() throws Exception {
		// The service completes and closes the stream's control consumer long before the subscriber has consumed
		// the items already sent, so a later refill demand fails: that failure must not overtake them, and the
		// response consumer must stay registered until it has passed, or Vert.x discards it with a warning
		var items = 200;
		var received = new AtomicInteger();
		var completed = new AtomicBoolean();
		var error = new AtomicReference<Throwable>();
		var terminated = new CountDownLatch(1);
		var failureAddress = new AtomicReference<String>();
		var discarded = new ConcurrentLinkedQueue<String>();
		var consumerLog = Logger.getLogger("io.vertx.core.eventbus.impl.MessageConsumerImpl");
		var discardWarnings = new Handler() {
			@Override
			public void publish(LogRecord record) {
				if (String.valueOf(record.getMessage()).contains("Discarding")) {
					discarded.add(record.getMessage());
				}
			}

			@Override
			public void flush() {
			}

			@Override
			public void close() {
			}
		};
		consumerLog.addHandler(discardWarnings);
		var rxVertx = Vertx.vertx();
		try {
			rxVertx.eventBus().getDelegate().addOutboundInterceptor(delivery -> {
				if (delivery.message().headers().contains("rpc-demand-failure")) {
					failureAddress.set(delivery.message().address());
				}
				delivery.next();
			});
			new ServiceServer<>(rxVertx, new MathServiceImpl(), MathService.class);
			var client = new ServiceClient<>(rxVertx, MathService.class).getInstance();
			rxVertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					client.timedRange(items, 0, 0).subscribe(new FlowableSubscriber<>() {
						@Override
						public void onSubscribe(Subscription s) {
							s.request(Long.MAX_VALUE);
						}

						@Override
						public void onNext(Integer item) {
							received.incrementAndGet();
							vertx.timer(20L).await();
						}

						@Override
						public void onError(Throwable err) {
							error.set(err);
							terminated.countDown();
						}

						@Override
						public void onComplete() {
							completed.set(true);
							terminated.countDown();
						}
					});
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)).blockingGet();
			Assertions.assertTrue(terminated.await(20, TimeUnit.SECONDS));
			Assertions.assertNotNull(failureAddress.get(), "no refill demand failed after the service closed the stream");
			awaitUnregistered(rxVertx, failureAddress.get());
		} finally {
			rxVertx.close().blockingAwait();
			consumerLog.removeHandler(discardWarnings);
		}
		Assertions.assertNull(error.get(), () -> "stream failed after " + received.get() + " items: " + error.get());
		Assertions.assertTrue(completed.get());
		Assertions.assertEquals(items, received.get());
		Assertions.assertEquals(List.of(), List.copyOf(discarded));
	}

	/**
	 * A terminated stream's consumer drops what it receives without replying, so a probe times out until the consumer
	 * is gone.
	 */
	private static void awaitUnregistered(Vertx vertx, String address) throws InterruptedException {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
		while (true) {
			RuntimeException failure = null;
			try {
				vertx.eventBus().request(address, "probe", new DeliveryOptions().setSendTimeout(200L)).blockingGet();
			} catch (RuntimeException err) {
				failure = err;
			}
			if (failure instanceof ReplyException reply && reply.failureType() == ReplyFailure.NO_HANDLERS) {
				return;
			}
			Assertions.assertTrue(System.nanoTime() < deadline, "the response consumer is still registered at " + address);
			Thread.sleep(50L);
		}
	}

	@Test
	public void aStreamLimitPassedDuringASuspendedOnNextFiresWhenItReturns() throws Exception {
		// Only the client has the limit, and with unbounded demand a message is always being delivered
		var subscriber = new TimedSubscriber(Long.MAX_VALUE, 100L);
		var elapsedMillis = runTimed(subscriber, new ServerCopy.TimedService() {
			@Override
			public Flowable<Integer> endless() {
				return Flowable.range(0, Integer.MAX_VALUE)
					.concatMap(i -> Flowable.just(i).delay(5L, TimeUnit.MILLISECONDS));
			}

			@Override
			public Flowable<Integer> oneItem() {
				return Flowable.never();
			}

			@Override
			public Flowable<Integer> batched() {
				return Flowable.never();
			}
		}, ClientCopy.TimedService::endless);
		Assertions.assertTrue(elapsedMillis >= 300L && elapsedMillis < 2_000L, () -> "fired after " + elapsedMillis);
	}

	@Test
	public void aStreamLimitIsNotPutOffByATimerThatFoundOnNextSuspended() throws Exception {
		// The idle check at 800 ms finds onNext suspended, and nothing else wakes the client once it returns: its demand
		// is used up, so the idle limit is paused, and no more items arrive
		var subscriber = new TimedSubscriber(1L, 850L);
		var elapsedMillis = runTimed(subscriber, new ServerCopy.TimedService() {
			@Override
			public Flowable<Integer> endless() {
				return Flowable.never();
			}

			@Override
			public Flowable<Integer> oneItem() {
				return Flowable.just(0).concatWith(Flowable.never());
			}

			@Override
			public Flowable<Integer> batched() {
				return Flowable.never();
			}
		}, ClientCopy.TimedService::oneItem);
		Assertions.assertTrue(elapsedMillis >= 1_000L && elapsedMillis < 1_500L, () -> "fired after " + elapsedMillis);
	}

	@Test
	public void aStreamLimitPassedInsideABatchStopsItsDelivery() throws Exception {
		// A synchronous source emits its items as one batch, so a single delivery spans many onNext calls
		var subscriber = new TimedSubscriber(Long.MAX_VALUE, 50L);
		var elapsedMillis = runTimed(subscriber, new ServerCopy.TimedService() {
			@Override
			public Flowable<Integer> endless() {
				return Flowable.never();
			}

			@Override
			public Flowable<Integer> oneItem() {
				return Flowable.never();
			}

			@Override
			public Flowable<Integer> batched() {
				return Flowable.range(0, 1_000);
			}
		}, ClientCopy.TimedService::batched);
		Assertions.assertTrue(elapsedMillis >= 300L && elapsedMillis < 1_500L, () -> "fired after " + elapsedMillis);
		Assertions.assertTrue(subscriber.received.get() < 30, () -> subscriber.received.get() + " items delivered");
	}

	/**
	 * Runs the stream on a virtual thread context and returns the milliseconds until it failed with the client's own
	 * stream timeout.
	 */
	private static long runTimed(TimedSubscriber subscriber,
		ServerCopy.TimedService service,
		Function<ClientCopy.TimedService, Flowable<Integer>> call) throws Exception {
		var rxVertx = Vertx.vertx();
		try {
			new ServiceServer<>(rxVertx, service, ServerCopy.TimedService.class);
			var client = new ServiceClient<>(rxVertx, ClientCopy.TimedService.class).getInstance();
			var startNanos = System.nanoTime();
			rxVertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					subscriber.vertx = vertx;
					call.apply(client).subscribe(subscriber);
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)).blockingGet();
			Assertions.assertTrue(subscriber.terminated.await(5, TimeUnit.SECONDS), "the stream did not time out");
			var elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
			var timeout = Assertions.assertInstanceOf(ServiceTimeoutException.class, subscriber.error.get());
			Assertions.assertEquals(Kind.STREAM, timeout.getKind());
			return elapsedMillis;
		} finally {
			rxVertx.close().blockingAwait();
		}
	}

	public static final class ServerCopy {

		@ServiceClass
		public interface TimedService {

			@ServiceMethod
			Flowable<Integer> endless();

			@ServiceMethod
			Flowable<Integer> oneItem();

			@ServiceMethod
			Flowable<Integer> batched();
		}
	}

	public static final class ClientCopy {

		@ServiceClass
		public interface TimedService {

			@ServiceMethod(streamTimeoutMillis = 300)
			Flowable<Integer> endless();

			@ServiceMethod(idleTimeoutMillis = 800, streamTimeoutMillis = 1_000)
			Flowable<Integer> oneItem();

			@ServiceMethod(streamTimeoutMillis = 300)
			Flowable<Integer> batched();
		}
	}

	private static final class TimedSubscriber implements FlowableSubscriber<Integer> {

		private final long demand;
		private final long onNextMillis;
		private final AtomicInteger received = new AtomicInteger();
		private final AtomicReference<Throwable> error = new AtomicReference<>();
		private final CountDownLatch terminated = new CountDownLatch(1);
		private volatile io.vertx.core.Vertx vertx;

		private TimedSubscriber(long demand, long onNextMillis) {
			this.demand = demand;
			this.onNextMillis = onNextMillis;
		}

		@Override
		public void onSubscribe(Subscription s) {
			s.request(demand);
		}

		@Override
		public void onNext(Integer item) {
			received.incrementAndGet();
			vertx.timer(onNextMillis).await();
		}

		@Override
		public void onError(Throwable err) {
			error.set(err);
			terminated.countDown();
		}

		@Override
		public void onComplete() {
			terminated.countDown();
		}
	}

	private static void withSubscriber(SuspendingSubscriber subscriber, ThrowingRunnable whileRunning)
		throws Exception {
		var rxVertx = Vertx.vertx();
		try {
			new ServiceServer<>(rxVertx, new MathServiceImpl(), MathService.class);
			var client = new ServiceClient<>(rxVertx, MathService.class).getInstance();
			rxVertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					subscriber.vertx = vertx;
					client.calculateRange(0, 3).subscribe(subscriber);
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)).blockingGet();
			whileRunning.run();
			Assertions.assertTrue(subscriber.terminated.await(5, TimeUnit.SECONDS));
		} finally {
			rxVertx.close().blockingAwait();
		}
	}

	private interface ThrowingRunnable {

		void run() throws Exception;
	}

	/**
	 * Records whether any signal arrived while onNext was suspended.
	 */
	private static final class SuspendingSubscriber implements FlowableSubscriber<Integer> {

		private final long initialRequest;
		private final AtomicBoolean inOnNext = new AtomicBoolean();
		private final AtomicBoolean overlapped = new AtomicBoolean();
		private final AtomicReference<Throwable> error = new AtomicReference<>();
		private final AtomicReference<Subscription> subscription = new AtomicReference<>();
		private final CountDownLatch delivering = new CountDownLatch(1);
		private final CountDownLatch terminated = new CountDownLatch(1);
		private volatile io.vertx.core.Vertx vertx;

		private SuspendingSubscriber(long initialRequest) {
			this.initialRequest = initialRequest;
		}

		@Override
		public void onSubscribe(Subscription s) {
			subscription.set(s);
			s.request(initialRequest);
		}

		@Override
		public void onNext(Integer item) {
			if (inOnNext.getAndSet(true)) {
				overlapped.set(true);
			}
			delivering.countDown();
			vertx.timer(800L).await();
			inOnNext.set(false);
		}

		@Override
		public void onError(Throwable err) {
			if (inOnNext.get()) {
				overlapped.set(true);
			}
			error.set(err);
			terminated.countDown();
		}

		@Override
		public void onComplete() {
			terminated.countDown();
		}
	}
}
