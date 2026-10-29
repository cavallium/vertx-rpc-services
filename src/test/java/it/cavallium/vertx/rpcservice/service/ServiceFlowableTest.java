package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.FlowableSubscriber;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VerticleBase;
import io.vertx.core.VertxOptions;
import io.vertx.core.eventbus.DeliveryContext;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.metrics.MetricsOptions;
import io.vertx.core.spi.metrics.EventBusMetrics;
import io.vertx.core.spi.metrics.VertxMetrics;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.RemoteServiceException;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import it.cavallium.vertx.rpcservice.ServiceServer;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException.Kind;
import it.cavallium.vertx.rpcservice.ServiceUnavailableException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;

public class ServiceFlowableTest {

	@Test
	public void streamsSmallAndLargeRanges() {
		try (var fixture = new RpcFixture()) {
			Assertions.assertEquals(List.of(4, 5, 6), fixture.client.calculateRange(4, 3).toList().blockingGet());

			var large = fixture.client.calculateRange(0, 10_000)
				.reduce(0L, Long::sum)
				.blockingGet();
			Assertions.assertEquals(49_995_000L, large);
		}
	}

	@Test
	public void respectsIncrementalBackpressure() {
		try (var fixture = new RpcFixture()) {
			var backpressure = fixture.client.calculateBackpressuredRange(10).test(0L);
			waitUntil(fixture.service::backpressureSubscribed);
			Assertions.assertEquals(0L, fixture.service.backpressureRequests());

			backpressure.request(1L);
			backpressure.awaitCount(1).assertValues(0).assertNotComplete();
			waitUntil(() -> fixture.service.backpressureRequests() == 1L);

			backpressure.request(2L);
			backpressure.awaitCount(3).assertValues(0, 1, 2).assertNotComplete();
			waitUntil(() -> fixture.service.backpressureRequests() == 3L);

			backpressure.request(7L);
			backpressure.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)
				.assertNoErrors()
				.assertComplete();
			waitUntil(() -> fixture.service.backpressureRequests() == 10L);
		}
	}

	@Test
	public void unboundedDownstreamDemandKeepsBoundedUpstreamWindow() {
		try (var fixture = new RpcFixture()) {
			var sum = fixture.client.calculateTrackedWindowRange(10_000)
				.reduce(0L, Long::sum)
				.blockingGet();
			Assertions.assertEquals(49_995_000L, sum);
			Assertions.assertTrue(fixture.service.trackedWindowMaxOutstanding() <= 128L,
				"Upstream requested window must stay bounded, max was " + fixture.service.trackedWindowMaxOutstanding());
		}
	}

	@Test
	public void completesEmptyFlowableWithoutItemDemand() {
		try (var fixture = new RpcFixture()) {
			fixture.client.calculateEmptyFlowable()
				.test(0L)
				.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	public void propagatesErrorsBeforeAndAfterItems() {
		try (var fixture = new RpcFixture()) {
			fixture.client.failWithNestedThrowableFlowable()
				.test(0L)
				.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(err -> err instanceof RemoteServiceException
					&& err.getMessage().startsWith(
						"Remote service error (code 500): java.lang.IllegalArgumentException: top-level marker\n")
					&& TestService.occurrences(err.getMessage(), "top-level marker") == 1
					&& err.getMessage().contains("Suppressed: java.lang.UnsupportedOperationException: suppressed marker")
					&& err.getMessage().contains("Caused by: java.lang.IllegalStateException: root cause marker"));

			var afterItems = fixture.client.failFlowableAfterItems(2).test(0L);
			afterItems.request(2L);
			afterItems.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1)
				.assertError(err -> err instanceof RemoteServiceException
					&& err.getMessage().contains("java.lang.IllegalArgumentException: stream failure marker"));
		}
	}

	@Test
	public void cancelsRemoteSubscriptionOnClientCancel() {
		try (var fixture = new RpcFixture()) {
			var never = fixture.client.calculateNeverFlowable().test(0L);
			waitUntil(fixture.service::neverFlowableSubscribed);
			never.cancel();
			waitUntil(fixture.service::neverFlowableCancelled);
		}
	}

	@Test
	public void firstElementCancellationKeepsResponseConsumerUntilRemoteTerminalSettles() {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			Assertions.assertEquals(42,
				fixture.client.calculateRange(42, 1).firstElement().blockingGet());

			waitUntil(() -> metrics.streamResponseSettlements() >= 2);
			Assertions.assertEquals(0, metrics.streamResponseDiscards(),
				"A terminal already in flight must not reach an unregistered response consumer");
			Assertions.assertEquals(2, metrics.streamResponseDeliveries(),
				"The first item and the late terminal must both settle before consumer teardown");
		}
	}

	@Test
	@Timeout(10)
	public void aCancelFromAnotherThreadLeavesTheQueuedMessagesToTheResponseConsumer() throws InterruptedException {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			var subscription = new AtomicReference<Subscription>();
			var delivering = new CountDownLatch(1);
			var release = new CountDownLatch(1);
			// A worker context: blocking onNext holds back the stream messages, not the event loop acking the cancel
			fixture.vertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					fixture.client.calculateRange(0, 1_000).subscribe(new FlowableSubscriber<>() {
						@Override
						public void onSubscribe(Subscription s) {
							subscription.set(s);
							s.request(Long.MAX_VALUE);
						}

						@Override
						public void onNext(Integer item) {
							delivering.countDown();
							try {
								release.await();
							} catch (InterruptedException e) {
								Thread.currentThread().interrupt();
							}
						}

						@Override
						public void onError(Throwable err) {
						}

						@Override
						public void onComplete() {
						}
					});
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER)).blockingGet();
			Assertions.assertTrue(delivering.await(5, TimeUnit.SECONDS));
			Thread.sleep(200L);
			subscription.get().cancel();
			// Long enough for the acknowledgement, which must not unregister the consumer ahead of its messages
			Thread.sleep(300L);
			release.countDown();
			waitUntil(() -> metrics.streamResponseSettlements() >= 2 && metrics.open("r.") == 0);
			Assertions.assertEquals(0, metrics.streamResponseDiscards());
		}
	}

	@Test
	@Timeout(10)
	public void aCancelDuringASuspendedOnNextLeavesTheQueuedMessagesToTheResponseConsumer() throws InterruptedException {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			var subscription = new AtomicReference<Subscription>();
			var delivering = new CountDownLatch(1);
			var delivered = new CountDownLatch(1);
			fixture.vertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					fixture.client.timedRange(100, 0, 1).subscribe(new FlowableSubscriber<>() {
						@Override
						public void onSubscribe(Subscription s) {
							subscription.set(s);
							s.request(Long.MAX_VALUE);
						}

						@Override
						public void onNext(Integer item) {
							delivering.countDown();
							vertx.timer(800L).await();
							delivered.countDown();
						}

						@Override
						public void onError(Throwable err) {
						}

						@Override
						public void onComplete() {
						}
					});
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)).blockingGet();
			Assertions.assertTrue(delivering.await(5, TimeUnit.SECONDS));
			// The acknowledgement arrives while onNext is suspended, with the other items queued behind it
			Thread.sleep(200L);
			subscription.get().cancel();
			Assertions.assertTrue(delivered.await(5, TimeUnit.SECONDS));
			waitUntil(() -> metrics.open("r.") == 0);
			Thread.sleep(100L);
			Assertions.assertEquals(0, metrics.streamResponseDiscards());
			Assertions.assertTrue(metrics.streamResponseDeliveries() > 1, "no items were queued behind the delivery");
		}
	}

	@Test
	public void invalidRequestFailsAndCancelsRemoteSubscription() {
		try (var fixture = new RpcFixture()) {
			var never = fixture.client.calculateNeverFlowable().test(0L);
			waitUntil(fixture.service::neverFlowableSubscribed);
			never.request(-1L);
			never.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(IllegalArgumentException.class);
			waitUntil(fixture.service::neverFlowableCancelled);
		}
	}

	@Test
	@Timeout(10)
	public void subscribingFromAnotherVertxSignalsOnTheClientsContext() throws InterruptedException {
		var otherVertx = Vertx.vertx();
		try (var fixture = new RpcFixture()) {
			var nextThread = new AtomicReference<Thread>();
			var nextOwner = new AtomicReference<io.vertx.core.Vertx>();
			var errorThread = new AtomicReference<Thread>();
			var error = new AtomicReference<Throwable>();
			var subscription = new AtomicReference<Subscription>();
			var delivering = new CountDownLatch(1);
			var terminated = new CountDownLatch(1);
			otherVertx.getOrCreateContext().runOnContext(ignored ->
				fixture.client.calculateRange(0, 3).subscribe(new FlowableSubscriber<>() {
					@Override
					public void onSubscribe(Subscription s) {
						subscription.set(s);
						s.request(1L);
					}

					@Override
					public void onNext(Integer item) {
						nextThread.set(Thread.currentThread());
						nextOwner.set(io.vertx.core.Vertx.currentContext().owner());
						delivering.countDown();
					}

					@Override
					public void onError(Throwable err) {
						errorThread.set(Thread.currentThread());
						error.set(err);
						terminated.countDown();
					}

					@Override
					public void onComplete() {
						terminated.countDown();
					}
				}));
			Assertions.assertTrue(delivering.await(5, TimeUnit.SECONDS));
			Assertions.assertSame(fixture.vertx.getDelegate(), nextOwner.get());
			// An error from outside the stream must be signalled on the thread that delivers the items
			subscription.get().request(-1L);
			Assertions.assertTrue(terminated.await(5, TimeUnit.SECONDS));
			Assertions.assertInstanceOf(IllegalArgumentException.class, error.get());
			Assertions.assertSame(nextThread.get(), errorThread.get());
		} finally {
			otherVertx.close().blockingAwait();
		}
	}

	@Test
	@Timeout(10)
	public void errorsFromOtherThreadsAreNotSignalledDuringOnNext() throws InterruptedException {
		try (var fixture = new RpcFixture()) {
			var inOnNext = new AtomicBoolean();
			var errorDuringOnNext = new AtomicBoolean();
			var error = new AtomicReference<Throwable>();
			var subscription = new AtomicReference<Subscription>();
			var delivering = new CountDownLatch(1);
			var terminated = new CountDownLatch(1);
			// A FlowableSubscriber is not wrapped in a StrictSubscriber, which would serialize the signals itself
			fixture.client.calculateRange(0, 3).subscribe(new FlowableSubscriber<>() {
				@Override
				public void onSubscribe(Subscription s) {
					subscription.set(s);
					s.request(1L);
				}

				@Override
				public void onNext(Integer item) {
					inOnNext.set(true);
					delivering.countDown();
					MathServiceImpl.sleep(300L);
					inOnNext.set(false);
				}

				@Override
				public void onError(Throwable err) {
					errorDuringOnNext.set(inOnNext.get());
					error.set(err);
					terminated.countDown();
				}

				@Override
				public void onComplete() {
					terminated.countDown();
				}
			});
			Assertions.assertTrue(delivering.await(5, TimeUnit.SECONDS));
			subscription.get().request(-1L);
			Assertions.assertTrue(terminated.await(5, TimeUnit.SECONDS));
			Assertions.assertInstanceOf(IllegalArgumentException.class, error.get());
			Assertions.assertFalse(errorDuringOnNext.get(), "onError was called while onNext was running");
		}
	}

	@Test
	@Timeout(60)
	public void demandRequestedFromAnotherThreadDuringDeliveriesIsNeverOverRequested() throws InterruptedException {
		var requester = Executors.newSingleThreadExecutor();
		try (var fixture = new RpcFixture()) {
			// Each request(1) races the next delivery; the subscriber's demand keeps dropping to zero, which is
			// when an item asked for by an over-counted remote demand would arrive and fail the stream
			var items = 1_000_000;
			var initialDemand = 8;
			var received = new AtomicInteger();
			var error = new AtomicReference<Throwable>();
			var terminated = new CountDownLatch(1);
			fixture.client.calculateRange(0, items).subscribe(new FlowableSubscriber<>() {
				private Subscription subscription;

				@Override
				public void onSubscribe(Subscription s) {
					subscription = s;
					s.request(initialDemand);
				}

				@Override
				public void onNext(Integer item) {
					if (received.incrementAndGet() <= items - initialDemand) {
						requester.execute(() -> subscription.request(1L));
					}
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
			});
			Assertions.assertTrue(terminated.await(50, TimeUnit.SECONDS));
			Assertions.assertNull(error.get(), () -> "stream failed after " + received.get() + " items: " + error.get());
			Assertions.assertEquals(items, received.get());
		} finally {
			requester.shutdownNow();
		}
	}

	@Test
	public void serverCloseTerminatesActiveFlowableClients() {
		var fixture = new RpcFixture();
		try {
			var never = fixture.client.calculateNeverFlowable().test(0L);
			waitUntil(fixture.service::neverFlowableSubscribed);
			never.request(1L);
			waitUntil(() -> fixture.service.neverFlowableRequests() == 1L);

			fixture.closeServer();

			never.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(err -> err instanceof ServiceUnavailableException unavailable
					&& unavailable.getFailureCode() == 503
					&& err.getMessage().contains("Flowable stream closed by service shutdown"));
			waitUntil(fixture.service::neverFlowableCancelled);
		} finally {
			fixture.close();
		}
	}

	@Test
	@Timeout(10)
	public void serverCloseAnswersARegistrationStillInFlightWithServiceUnavailable() {
		try (var fixture = new RpcFixture()) {
			var registration = holdFirstRegistration(fixture.vertx);
			var never = fixture.client.calculateNeverFlowable().test();
			var held = registration.orTimeout(5, TimeUnit.SECONDS).join();

			var close = fixture.server.rxClose().test();
			waitUntil(fixture.service::neverFlowableCancelled);
			close.assertNotComplete();
			held.release();

			never.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(err -> err instanceof ServiceUnavailableException
					&& err.getMessage().contains("Flowable stream closed by service shutdown"));
			close.awaitDone(5, TimeUnit.SECONDS).assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void serverCloseWaitsOnlyBrieflyForARegistrationThatNeverArrives() {
		try (var fixture = new RpcFixture()) {
			var registration = holdFirstRegistration(fixture.vertx);
			fixture.client.calculateNeverFlowable().test();
			registration.orTimeout(5, TimeUnit.SECONDS).join();

			var started = System.nanoTime();
			fixture.closeServer();
			var elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
			Assertions.assertTrue(elapsedMillis < 5_000L, "close took " + elapsedMillis + " ms");
			Assertions.assertTrue(fixture.service.neverFlowableCancelled());
		}
	}

	/** Holds the first stream registration on the sending side, before the event bus looks up its handler. */
	private static CompletableFuture<HeldDelivery> holdFirstRegistration(Vertx vertx) {
		var held = new CompletableFuture<HeldDelivery>();
		vertx.getDelegate().eventBus().addOutboundInterceptor(delivery -> {
			var body = delivery.message().body();
			if (body != null && STREAM_CONTROL_CLASS.equals(body.getClass().getName()) && !held.isDone()) {
				held.complete(new HeldDelivery(delivery, io.vertx.core.Vertx.currentContext()));
			} else {
				delivery.next();
			}
		});
		return held;
	}

	private static final String STREAM_CONTROL_CLASS = "it.cavallium.vertx.rpcservice.ServiceStreamControl";

	private record HeldDelivery(DeliveryContext<Object> delivery, io.vertx.core.Context context) {

		private void release() {
			context.runOnContext(ignored -> delivery.next());
		}
	}

	@Test
	public void serverCloseTerminatesStreamsOpenedAfterItWasAssembled() {
		var fixture = new RpcFixture();
		try {
			var close = fixture.server.rxClose();
			var never = fixture.client.calculateNeverFlowable().test(0L);
			waitUntil(fixture.service::neverFlowableSubscribed);

			close.blockingAwait();

			never.awaitDone(5, TimeUnit.SECONDS)
				.assertError(err -> err instanceof ServiceUnavailableException
					&& err.getMessage().contains("Flowable stream closed by service shutdown"));
			waitUntil(fixture.service::neverFlowableCancelled);
			Assertions.assertDoesNotThrow(() -> fixture.server.rxClose().blockingAwait());
		} finally {
			fixture.vertx.close().blockingAwait();
		}
	}

	@Test
	public void flowableCallsAreColdAndIndependent() {
		try (var fixture = new RpcFixture()) {
			var before = fixture.service.rangeSubscriptions();
			var flowable = fixture.client.calculateRange(10, 4);

			Assertions.assertEquals(List.of(10, 11, 12, 13), flowable.toList().blockingGet());
			Assertions.assertEquals(List.of(10, 11, 12, 13), flowable.toList().blockingGet());
			waitUntil(() -> fixture.service.rangeSubscriptions() == before + 2L);
		}
	}

	@Test
	public void supportsConcurrentFlowableSubscriptions() {
		try (var fixture = new RpcFixture()) {
			var calls = IntStream.range(0, 16)
				.mapToObj(i -> fixture.client.calculateRange(i * 10, 10).toList())
				.toList();
			var result = Single.zip(calls, values -> Arrays.stream(values)
				.map(value -> new ArrayList<>((List<?>) value))
				.toList()).blockingGet();

			for (int i = 0; i < result.size(); i++) {
				Assertions.assertEquals(IntStream.range(i * 10, i * 10 + 10).boxed().toList(), result.get(i));
			}
		}
	}

	@Test
	public void convertsRootByteArrayItems() {
		try (var fixture = new RpcFixture()) {
			var input = new byte[] {1, 2, 3, 4, 5};
			var output = fixture.client.calculateBytesFlowable(input).toList().blockingGet().getFirst();
			Assertions.assertArrayEquals(input, output);
		}
	}

	@Test
	public void batchesReadyItemsIntoFewerTransportMessages() {
		try (var fixture = new RpcFixture()) {
			var stats = new StreamMessageStats();
			fixture.vertx.getDelegate().eventBus().addOutboundInterceptor(stats);
			try {
				var sum = fixture.client.calculateRange(0, 1024)
					.reduce(0L, Long::sum)
					.blockingGet();

				Assertions.assertEquals(523_776L, sum);
				Assertions.assertTrue(stats.batchMessages() > 0,
					"Expected at least one batched Flowable transport message");
				Assertions.assertTrue(stats.streamMessages() < 128,
					"Expected batching to keep stream transport messages low, got " + stats.streamMessages());
			} finally {
				fixture.vertx.getDelegate().eventBus().removeOutboundInterceptor(stats);
			}
		}
	}

	@Test
	public void doesNotBatchSingleReadyItem() {
		try (var fixture = new RpcFixture()) {
			var stats = new StreamMessageStats();
			fixture.vertx.getDelegate().eventBus().addOutboundInterceptor(stats);
			try {
				Assertions.assertEquals(List.of(42), fixture.client.calculateRange(42, 1).toList().blockingGet());
				Assertions.assertEquals(0, stats.batchMessages());
			} finally {
				fixture.vertx.getDelegate().eventBus().removeOutboundInterceptor(stats);
			}
		}
	}

	@Test
	@Timeout(10)
	public void firstSignalTimeoutAllowsASlowFirstItem() {
		try (var fixture = new RpcFixture()) {
			fixture.client.timedRange(2, 400, 50)
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1)
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void firstSignalTimeoutFailsAndCleansUpTheStream() {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			var start = System.nanoTime();
			var stream = fixture.client.timedRange(1, 10_000, 0).test();
			assertStreamTimeout(stream, Kind.FIRST_SIGNAL);
			assertElapsedAtLeast(start, 800L);
			assertStreamCleanedUp(fixture.service::timedCancelled, metrics);
		}
	}

	@Test
	@Timeout(10)
	public void idleTimeoutAllowsRegularItems() {
		try (var fixture = new RpcFixture()) {
			fixture.client.timedRange(5, 0, 100)
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1, 2, 3, 4)
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void idleTimeoutFailsAStalledStream() {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			var stream = fixture.client.timedStall(2).test();
			assertStreamTimeout(stream, Kind.IDLE);
			stream.assertValues(0, 1);
			assertStreamCleanedUp(fixture.service::timedCancelled, metrics);
		}
	}

	@Test
	@Timeout(10)
	public void timeWithoutDemandIsNotCounted() throws InterruptedException {
		try (var fixture = new RpcFixture()) {
			var stream = fixture.client.timedRange(3, 0, 0).test(0L);
			Thread.sleep(900L);
			stream.request(1L);
			stream.awaitCount(1).assertValues(0);
			Thread.sleep(700L);
			stream.request(2L);
			stream.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1, 2)
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void timeSpentInOnNextIsNotCounted() {
		try (var fixture = new RpcFixture()) {
			fixture.client.timedRange(3, 0, 0)
				.doOnNext(ignored -> Thread.sleep(400L))
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1, 2)
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void streamTimeoutFailsWithAndWithoutDemand() {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics)) {
			var start = System.nanoTime();
			var unbounded = fixture.client.timedForever(50).test();
			assertStreamTimeout(unbounded, Kind.STREAM);
			assertElapsedAtLeast(start, 300L);
			assertStreamCleanedUp(fixture.service::timedCancelled, metrics);

			start = System.nanoTime();
			var withoutDemand = fixture.client.timedForever(50).test(0L);
			assertStreamTimeout(withoutDemand, Kind.STREAM);
			assertElapsedAtLeast(start, 300L);
			withoutDemand.assertNoValues();
			assertStreamCleanedUp(fixture.service::timedCancelled, metrics);
		}
	}

	@Test
	@Timeout(10)
	public void serviceDetectedIdleTimeoutReachesTheClient() {
		var metrics = new CountingEventBusMetrics();
		var vertx = newVertx(metrics);
		try {
			var service = new SkewServiceImpl();
			new ServiceServer<>(vertx, service, SkewServer.SkewService.class);
			var client = new ServiceClient<>(vertx, SkewClient.SkewService.class).getInstance();

			var stream = client.stall(2).test();
			assertStreamTimeout(stream, Kind.IDLE);
			stream.assertValues(0, 1)
				.assertError(err -> ((ServiceTimeoutException) err).getFailureCode() == 504
					&& err.getMessage().contains("detected by the service"));
			waitUntil(service.cancelled::get);
			waitUntil(() -> metrics.open("c.") == 0 && metrics.open("r.") == 0);
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	@Timeout(10)
	public void serviceDetectedStreamTimeoutReachesTheClient() {
		var vertx = newVertx(null);
		try {
			var service = new SkewServiceImpl();
			new ServiceServer<>(vertx, service, SkewServer.SkewService.class);
			var client = new ServiceClient<>(vertx, SkewClient.SkewService.class).getInstance();

			var stream = client.forever().test(0L);
			assertStreamTimeout(stream, Kind.STREAM);
			stream.assertError(err -> err.getMessage().contains("detected by the service"));
			waitUntil(service.cancelled::get);
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	@Timeout(10)
	public void clientDetectedTimeoutsCancelTheServiceStream() {
		var metrics = new CountingEventBusMetrics();
		var vertx = newVertx(metrics);
		try {
			var service = new SkewServiceImpl();
			new ServiceServer<>(vertx, service, SkewServer.SkewService.class);
			var client = new ServiceClient<>(vertx, SkewClient.SkewService.class).getInstance();

			assertClientDetectedTimeout(client.clientSilent().test(), Kind.FIRST_SIGNAL, service, metrics);
			assertClientDetectedTimeout(client.clientStall(2).test(), Kind.IDLE, service, metrics);
			assertClientDetectedTimeout(client.clientForever().test(0L), Kind.STREAM, service, metrics);
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	@Timeout(10)
	public void timeSuspendedInsideOnNextOnAVirtualThreadIsNotCounted() {
		var rxVertx = newVertx(null);
		try {
			new ServiceServer<>(rxVertx, new SkewServiceImpl(), SkewServer.SkewService.class);
			var client = new ServiceClient<>(rxVertx, SkewClient.SkewService.class).getInstance();
			var stream = new TestSubscriber<Integer>();
			rxVertx.deployVerticle(new VerticleBase() {
				@Override
				public Future<?> start() {
					// await() suspends onNext and lets the context run other tasks, including the clock timer
					client.clientPaced(2, 50).doOnNext(ignored -> vertx.timer(800L).await()).subscribe(stream);
					return Future.succeededFuture();
				}
			}, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)).blockingGet();
			stream.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(0, 1)
				.assertNoErrors()
				.assertComplete();
		} finally {
			rxVertx.close().blockingAwait();
		}
	}

	@Test
	@Timeout(10)
	public void timeoutWhileOpeningCancelsTheLateStream() {
		var metrics = new CountingEventBusMetrics();
		try (var fixture = new RpcFixture(metrics, true)) {
			var start = System.nanoTime();
			var stream = fixture.client.timedSlowOpen(700).test();
			assertStreamTimeout(stream, Kind.FIRST_SIGNAL);
			var elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			Assertions.assertTrue(elapsedMillis < 700L, "Expected the client to time out before the stream opened, took "
				+ elapsedMillis + " ms");
			waitUntil(fixture.service::timedCancelled);
			waitUntil(() -> metrics.open("r.") == 0 && metrics.open("c.") == 0);
		}
	}

	@Test
	@Timeout(10)
	public void slowSynchronousSourceDoesNotDelayTheDemandAcknowledgement() {
		try (var fixture = new RpcFixture(null, true)) {
			fixture.client.slowSynchronousItem(1500)
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertValues(42)
				.assertNoErrors()
				.assertComplete();
		}
	}

	@Test
	@Timeout(10)
	public void unaryTimeoutsFailTheCallAndDisposeTheServiceWork() {
		try (var fixture = new RpcFixture()) {
			var single = fixture.client.neverSingle().test();
			var completable = fixture.client.neverCompletable().test();
			single.awaitDone(5, TimeUnit.SECONDS).assertError(ServiceFlowableTest::isCallTimeout);
			completable.awaitDone(5, TimeUnit.SECONDS).assertError(ServiceFlowableTest::isCallTimeout);
			// The service stops waiting too
			waitUntil(() -> fixture.service.neverUnaryDisposals() == 2L);
		}
	}

	private static boolean isCallTimeout(Throwable err) {
		return err.getClass() == RemoteServiceException.class
			&& ((RemoteServiceException) err).getFailureType() == ReplyFailure.TIMEOUT;
	}

	@Test
	@Timeout(10)
	public void flowableWithoutStreamTimeoutsNeverTimesOut() throws InterruptedException {
		try (var fixture = new RpcFixture()) {
			var never = fixture.client.calculateNeverFlowable().test(0L);
			waitUntil(fixture.service::neverFlowableSubscribed);
			never.request(1L);
			waitUntil(() -> fixture.service.neverFlowableRequests() == 1L);
			Thread.sleep(400L);
			never.assertNoErrors().assertNotComplete();
		}
	}

	private static void assertStreamTimeout(TestSubscriber<?> subscriber, Kind kind) {
		subscriber.awaitDone(5, TimeUnit.SECONDS)
			.assertError(err -> err instanceof ServiceTimeoutException timeout && timeout.getKind() == kind
				&& err.getMessage().startsWith("Remote service error (code 504): "));
	}

	private static void assertClientDetectedTimeout(TestSubscriber<?> subscriber,
		Kind kind,
		SkewServiceImpl service,
		CountingEventBusMetrics metrics) {
		assertStreamTimeout(subscriber, kind);
		subscriber.assertError(err -> !err.getMessage().contains("detected by the service"));
		assertStreamCleanedUp(service.cancelled::get, metrics);
	}

	private static void assertElapsedAtLeast(long startNanos, long millis) {
		var elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
		Assertions.assertTrue(elapsedMillis >= millis, "Timed out after " + elapsedMillis + " ms, expected " + millis);
	}

	private static void assertStreamCleanedUp(BooleanSupplier upstreamCancelled, CountingEventBusMetrics metrics) {
		waitUntil(upstreamCancelled);
		waitUntil(() -> metrics.open("r.") == 0 && metrics.open("c.") == 0);
		Assertions.assertEquals(0, metrics.streamResponseDiscards(),
			"No stream message may reach an unregistered response consumer");
	}

	private static void waitUntil(BooleanSupplier condition) {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			try {
				Thread.sleep(10L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				Assertions.fail(e);
			}
		}
		Assertions.fail("Timed out waiting for condition");
	}

	private static final class StreamMessageStats implements Handler<DeliveryContext<Object>> {

		private static final String STREAM_MESSAGE_CLASS = "it.cavallium.vertx.rpcservice.ServiceStreamMessage";

		private final AtomicInteger streamMessages = new AtomicInteger();
		private final AtomicInteger batchMessages = new AtomicInteger();

		@Override
		public void handle(DeliveryContext<Object> context) {
			var body = context.body();
			if (body != null && STREAM_MESSAGE_CLASS.equals(body.getClass().getName())) {
				streamMessages.incrementAndGet();
				if (body.toString().contains("kind=NEXT_BATCH")) {
					batchMessages.incrementAndGet();
				}
			}
			context.next();
		}

		private int streamMessages() {
			return streamMessages.get();
		}

		private int batchMessages() {
			return batchMessages.get();
		}
	}

	private static final class CountingEventBusMetrics implements EventBusMetrics<String> {

		private final AtomicInteger streamResponseDeliveries = new AtomicInteger();
		private final AtomicInteger streamResponseDiscards = new AtomicInteger();
		private final Set<String> registeredAddresses = ConcurrentHashMap.newKeySet();

		@Override
		public String handlerRegistered(String address) {
			registeredAddresses.add(address);
			return address;
		}

		@Override
		public void handlerUnregistered(String address) {
			registeredAddresses.remove(address);
		}

		@Override
		public void messageDelivered(String address, boolean local) {
			if (isStreamResponse(address)) streamResponseDeliveries.incrementAndGet();
		}

		@Override
		public void discardMessage(String address, boolean local, Message<?> message) {
			if (isStreamResponse(address)) streamResponseDiscards.incrementAndGet();
		}

		private int streamResponseDeliveries() {
			return streamResponseDeliveries.get();
		}

		private int streamResponseDiscards() {
			return streamResponseDiscards.get();
		}

		private int streamResponseSettlements() {
			return streamResponseDeliveries() + streamResponseDiscards();
		}

		private long open(String prefix) {
			return registeredAddresses.stream().filter(address -> address.startsWith(prefix)).count();
		}

		private static boolean isStreamResponse(String address) {
			return address != null && address.startsWith("r.");
		}
	}

	private static Vertx newVertx(CountingEventBusMetrics eventBusMetrics) {
		return eventBusMetrics == null
			? Vertx.vertx()
			: Vertx.newInstance(io.vertx.core.Vertx.builder()
				.with(new VertxOptions().setMetricsOptions(
					new MetricsOptions().setEnabled(true)))
				.withMetrics(options -> new VertxMetrics() {
					@Override
					public EventBusMetrics<?> createEventBusMetrics() {
						return eventBusMetrics;
					}

					@Override
					public boolean isMetricsEnabled() {
						return true;
					}
				})
				.build());
	}

	/**
	 * Holds the service's copy of {@code SkewService}, which has the same address as {@link SkewClient.SkewService}:
	 * stream timeouts declared by one copy are missing from the other, so only one side enforces them.
	 */
	public static final class SkewServer {

		@ServiceClass
		public interface SkewService {

			@ServiceMethod(idleTimeoutMillis = 300)
			Flowable<Integer> stall(int count);

			@ServiceMethod(streamTimeoutMillis = 300)
			Flowable<Integer> forever();

			@ServiceMethod
			Flowable<Integer> clientSilent();

			@ServiceMethod
			Flowable<Integer> clientStall(int count);

			@ServiceMethod
			Flowable<Integer> clientForever();

			@ServiceMethod
			Flowable<Integer> clientPaced(int count, int gapMillis);
		}
	}

	public static final class SkewClient {

		@ServiceClass
		public interface SkewService {

			@ServiceMethod
			Flowable<Integer> stall(int count);

			@ServiceMethod
			Flowable<Integer> forever();

			@ServiceMethod(firstSignalTimeoutMillis = 300)
			Flowable<Integer> clientSilent();

			@ServiceMethod(idleTimeoutMillis = 300)
			Flowable<Integer> clientStall(int count);

			@ServiceMethod(streamTimeoutMillis = 300)
			Flowable<Integer> clientForever();

			@ServiceMethod(idleTimeoutMillis = 300)
			Flowable<Integer> clientPaced(int count, int gapMillis);
		}
	}

	private static final class SkewServiceImpl implements SkewServer.SkewService {

		private final AtomicBoolean cancelled = new AtomicBoolean();

		@Override
		public Flowable<Integer> stall(int count) {
			return tracked(Flowable.range(0, count).concatWith(Flowable.never()));
		}

		@Override
		public Flowable<Integer> forever() {
			return tracked(Flowable.never());
		}

		@Override
		public Flowable<Integer> clientSilent() {
			return forever();
		}

		@Override
		public Flowable<Integer> clientStall(int count) {
			return stall(count);
		}

		@Override
		public Flowable<Integer> clientForever() {
			return forever();
		}

		@Override
		public Flowable<Integer> clientPaced(int count, int gapMillis) {
			return Flowable.range(0, count)
				.concatMap(i -> Flowable.just(i).delay(gapMillis, TimeUnit.MILLISECONDS));
		}

		private Flowable<Integer> tracked(Flowable<Integer> source) {
			cancelled.set(false);
			return source.doOnCancel(() -> cancelled.set(true));
		}
	}

	private static final class RpcFixture implements AutoCloseable {

		private final Vertx vertx;
		private final MathServiceImpl service;
		private final ServiceServer<MathService> server;
		private final MathService client;
		private boolean serverClosed;

		private RpcFixture() {
			this(null);
		}

		private RpcFixture(CountingEventBusMetrics eventBusMetrics) {
			this(eventBusMetrics, false);
		}

		private RpcFixture(CountingEventBusMetrics eventBusMetrics, boolean workerServer) {
			var rxVertx = newVertx(eventBusMetrics);
			var service = new MathServiceImpl();
			this.vertx = rxVertx;
			this.service = service;
			if (workerServer) {
				var server = new AtomicReference<ServiceServer<MathService>>();
				rxVertx.deployVerticle(new VerticleBase() {
					@Override
					public Future<?> start() {
						server.set(new ServiceServer<>(rxVertx, service, MathService.class));
						return Future.succeededFuture();
					}
				}, new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER)).blockingGet();
				this.server = server.get();
			} else {
				this.server = new ServiceServer<>(vertx, service, MathService.class);
			}
			this.client = new ServiceClient<>(vertx, MathService.class).getInstance();
		}

		private void closeServer() {
			if (!serverClosed) {
				serverClosed = true;
				server.rxClose().blockingAwait();
			}
		}

		@Override
		public void close() {
			try {
				closeServer();
			} finally {
				vertx.close().blockingAwait();
			}
		}
	}
}
