package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.observers.TestObserver;
import io.vertx.rxjava3.core.Context;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.eventbus.MessageConsumer;
import it.cavallium.vertx.rpcservice.service.MathService;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A closing service's failures reach the client as {@link ServiceUnavailableException}. A closing service rejects new
 * {@code Flowable} calls only in the short window between the close and the unregistration of its consumers, so that
 * rejection is stubbed here. The tests of queued requests hold them on a blocked context instead.
 */
@Timeout(10)
public class ServiceUnavailableTest {

	@Test
	public void rejectedStreamsFailWithServiceUnavailable() throws Exception {
		withFailingService("calculateRange", ServiceUnavailableException.FAILURE_CODE, "Flowable stream is closed",
			client -> client.calculateRange(0, 3)
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(err -> err instanceof ServiceUnavailableException
					&& err.getMessage().contains("Flowable stream is closed")));
	}

	@Test
	public void otherServiceFailuresStayPlainRemoteServiceExceptions() throws Exception {
		withFailingService("calculateNot", 500, "boom", client -> {
			var err = Assertions.assertThrows(RemoteServiceException.class,
				() -> client.calculateNot(true).blockingGet());
			Assertions.assertFalse(err instanceof ServiceUnavailableException);
			Assertions.assertEquals(500, err.getFailureCode());
		});
	}

	@Test
	public void requestsQueuedWhenTheServiceClosesAreServed() throws Exception {
		var vertx = Vertx.vertx();
		try {
			var context = vertx.getOrCreateContext();
			var server = new CompletableFuture<ServiceServer<QueuedService>>();
			context.runOnContext(ignored ->
				server.complete(new ServiceServer<>(vertx, () -> Single.just(1), QueuedService.class)));
			var client = new ServiceClient<>(vertx, QueuedService.class).getInstance();
			var queued = withBlockedContext(context, () -> {
				var calls = IntStream.range(0, 5).mapToObj(i -> client.call().test()).toList();
				return new Queued(calls, server.join().rxClose().test());
			});
			queued.close.awaitDone(5, TimeUnit.SECONDS).assertComplete();
			queued.calls.forEach(call -> call.awaitDone(5, TimeUnit.SECONDS).assertValue(1));
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void aRequestDiscardedByAnUnregisteringConsumerFailsWithServiceUnavailable() throws Exception {
		var vertx = Vertx.vertx();
		try {
			var context = vertx.getOrCreateContext();
			var client = new ServiceClient<>(vertx, QueuedService.class).getInstance();
			var consumer = new CompletableFuture<MessageConsumer<Object>>();
			context.runOnContext(ignored -> consumer.complete(vertx.eventBus().consumer(
				ServiceUtils.getMethodEventBusAddress(QueuedService.class, QueuedService.class.getMethods()[0]),
				msg -> msg.fail(500, "served"))));
			consumer.join().completion().blockingAwait();
			var call = withBlockedContext(context, () -> {
				var queued = client.call().test();
				consumer.join().unregister().test();
				return queued;
			});
			call.awaitDone(5, TimeUnit.SECONDS)
				.assertError(err -> err instanceof ServiceUnavailableException
					&& err.getMessage().contains("Discarded the request"));
		} finally {
			vertx.close().blockingAwait();
		}
	}

	/**
	 * Runs {@code whileBlocked} with the context busy, so that the requests it sends stay queued there.
	 */
	private static <R> R withBlockedContext(Context context, Supplier<R> whileBlocked) throws InterruptedException {
		var blocked = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		context.runOnContext(ignored -> {
			blocked.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		Assertions.assertTrue(blocked.await(5, TimeUnit.SECONDS));
		try {
			return whileBlocked.get();
		} finally {
			release.countDown();
		}
	}

	private record Queued(List<TestObserver<Integer>> calls, TestObserver<Void> close) {
	}

	@ServiceClass
	public interface QueuedService {

		@ServiceMethod
		Single<Integer> call();
	}

	private static void withFailingService(String methodName, int code, String message, ClientTest test)
		throws Exception {
		var vertx = Vertx.vertx();
		try {
			var method = Arrays.stream(MathService.class.getMethods())
				.filter(m -> m.getName().equals(methodName))
				.findFirst()
				.orElseThrow();
			vertx.eventBus()
				.consumer(ServiceUtils.getMethodEventBusAddress(MathService.class, method), msg -> msg.fail(code, message))
				.completion()
				.blockingAwait();
			test.run(new ServiceClient<>(vertx, MathService.class).getInstance());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	private interface ClientTest {

		void run(MathService client) throws Exception;
	}
}
