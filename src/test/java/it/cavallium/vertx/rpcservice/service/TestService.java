package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Single;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VerticleBase;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.RemoteServiceException;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import it.cavallium.vertx.rpcservice.ServiceServer;
import it.cavallium.vertx.rpcservice.WireCodecs;
import it.cavallium.vertx.rpcservice.service.MathService.BooleanOperation;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

public class TestService {

	/**
	 * Whether to encode every message as a cluster hop would, instead of handing objects over by reference; see
	 * {@link TestServiceOverTheWire}.
	 */
	boolean wire() {
		return false;
	}

	@Test
	public void callsUnaryMethods() {
		withClient(wire(), client -> {
			Assertions.assertFalse(client.calculateAnd(true, false).blockingGet());
			Assertions.assertTrue(client.calculateAnd(true, true).blockingGet());
			Assertions.assertTrue(client.calculateOr(true, false).blockingGet());
			Assertions.assertFalse(client.calculateOr(false, false).blockingGet());
			Assertions.assertTrue(client.calculateNot(false).blockingGet());
			Assertions.assertDoesNotThrow(() -> client.calculateCompletable().blockingAwait());
			Assertions.assertNull(client.calculateMaybe(false).blockingGet());
			Assertions.assertTrue(client.calculateMaybe(true).blockingGet(false));
		});
	}

	@Test
	public void convertsArraysListsAndRecords() {
		withClient(wire(), client -> {
			Assertions.assertArrayEquals(new Boolean[] {false, true}, client.calculateMergeToArray(false, true).blockingGet());
			Assertions.assertEquals(List.of(false, true), new ArrayList<>(client.calculateMergeToList(false, true).blockingGet()));
			Assertions.assertTrue(client.calculateListOr(List.of(false, true)).blockingGet());
			Assertions.assertTrue(client.calculateArrayOr(new Boolean[] {false, true}).blockingGet());
			var computed = client.calculateCustomRecordOr(new BooleanOperation(false, true)).blockingGet();
			Assertions.assertEquals(new BooleanOperation(false, true), computed.input());
			Assertions.assertTrue(computed.result());
		});
	}

	@Test
	public void propagatesTheRemoteStackTrace() {
		withClient(wire(), client -> {
			var error = Assertions.assertThrows(RemoteServiceException.class,
				() -> client.failWithNestedThrowable().blockingGet());
			var message = error.getMessage();
			Assertions.assertEquals(500, error.getFailureCode());
			Assertions.assertNull(error.getFailureType());
			Assertions.assertEquals("Remote service error (code 500): java.lang.IllegalArgumentException: top-level marker",
				message.lines().findFirst().orElseThrow());
			Assertions.assertEquals(1, occurrences(message, "top-level marker"), message);
			Assertions.assertTrue(message.contains("Suppressed: java.lang.UnsupportedOperationException: suppressed marker"));
			Assertions.assertTrue(message.contains("Caused by: java.lang.IllegalStateException: root cause marker"));
		});
	}

	@Test
	public void forwardedFailuresCarryTheRemoteTraceOnce() {
		var vertx = Vertx.vertx();
		try {
			new ServiceServer<>(vertx, () -> Single.error(new IllegalStateException("forward marker")), Inner.class);
			var inner = new ServiceClient<>(vertx, Inner.class).getInstance();
			// Forwards to the failing service, like a bridge between two clusters
			new ServiceServer<>(vertx, inner::value, Outer.class);
			var outer = new ServiceClient<>(vertx, Outer.class).getInstance();

			var error = Assertions.assertThrows(RemoteServiceException.class, () -> outer.value().blockingGet());
			Assertions.assertEquals(1, occurrences(error.getMessage(), "forward marker"), error.getMessage());
			var trace = new StringWriter();
			error.printStackTrace(new PrintWriter(trace));
			Assertions.assertEquals(1, occurrences(trace.toString(), "forward marker"), trace.toString());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void reportsMissingServices() {
		var vertx = Vertx.vertx();
		try {
			var client = new ServiceClient<>(vertx, Unserved.class).getInstance();
			var error = Assertions.assertThrows(RemoteServiceException.class, () -> client.value().blockingGet());
			Assertions.assertEquals(ReplyFailure.NO_HANDLERS, error.getFailureType());
			Assertions.assertInstanceOf(ReplyException.class, error.getCause());
			Assertions.assertEquals(1, occurrences(error.getMessage(), "t_service_Unserved#value"), error.getMessage());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void reportsTimeouts() {
		var vertx = Vertx.vertx();
		try {
			// Never replies; a ServiceServer would fail the call itself once the timeout is exceeded
			vertx.eventBus().consumer("t_service_Unserved#value", ignored -> {
			}).completion().blockingAwait();
			var client = new ServiceClient<>(vertx, Unserved.class).getInstance();
			var error = Assertions.assertThrows(RemoteServiceException.class, () -> client.value().blockingGet());
			Assertions.assertEquals(ReplyFailure.TIMEOUT, error.getFailureType());
			Assertions.assertEquals(-1, error.getFailureCode());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void runsNonRemoteDefaultMethodsAndObjectMethodsLocally() {
		withClient(wire(), client -> {
			Assertions.assertEquals("true", client.test());
			Assertions.assertDoesNotThrow(client::hashCode);
			Assertions.assertDoesNotThrow(client::toString);
		});
	}

	@Test
	@Timeout(15)
	@SuppressWarnings("deprecation")
	public void refusesToCloseBlockingOnItsOwnWorkerOrVirtualThreadContext() throws Exception {
		for (var threadingModel : List.of(ThreadingModel.WORKER, ThreadingModel.VIRTUAL_THREAD)) {
			var rxVertx = Vertx.vertx();
			try {
				var server = new CompletableFuture<ServiceServer<MathServiceImpl>>();
				var failure = new CompletableFuture<Throwable>();
				rxVertx.deployVerticle(new VerticleBase() {
					@Override
					public Future<?> start() {
						var ownServer = new ServiceServer<>(rxVertx, new MathServiceImpl(), MathService.class);
						server.complete(ownServer);
						try {
							ownServer.close();
							failure.complete(null);
						} catch (Throwable e) {
							failure.complete(e);
						}
						return Future.succeededFuture();
					}
				}, new DeploymentOptions().setThreadingModel(threadingModel)).subscribe();
				Assertions.assertInstanceOf(IllegalStateException.class, failure.get(5, TimeUnit.SECONDS));
				Assertions.assertDoesNotThrow(() -> server.join().close());
			} finally {
				rxVertx.close().blockingAwait();
			}
		}
	}

	@Test
	@SuppressWarnings("deprecation")
	public void refusesToCloseBlockingOnAnEventLoop() throws Exception {
		var vertx = Vertx.vertx();
		try {
			var server = new ServiceServer<>(vertx, new MathServiceImpl(), MathService.class);
			var failure = new CompletableFuture<Throwable>();
			vertx.runOnContext(ignored -> {
				try {
					server.close();
					failure.complete(null);
				} catch (Throwable e) {
					failure.complete(e);
				}
			});
			Assertions.assertInstanceOf(IllegalStateException.class, failure.get(5, TimeUnit.SECONDS));
			Assertions.assertDoesNotThrow(() -> server.close());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void exposesTheAuthoritativeServiceAddresses() {
		var addresses = ServiceServer.eventBusAddresses(MathService.class);

		Assertions.assertFalse(addresses.isEmpty());
		Assertions.assertTrue(addresses.stream().allMatch(address -> address.startsWith("t_service_MathService#")));
		Assertions.assertTrue(addresses.contains("t_service_MathService#calculateAnd"));
	}

	static int occurrences(String text, String part) {
		return text.split(Pattern.quote(part), -1).length - 1;
	}

	@ServiceClass
	public interface Inner {

		@ServiceMethod
		Single<Integer> value();
	}

	@ServiceClass
	public interface Outer {

		@ServiceMethod
		Single<Integer> value();
	}

	@ServiceClass
	public interface Unserved {

		@ServiceMethod(timeout = 1)
		Single<Integer> value();
	}

	static void withClient(boolean wire, Consumer<MathService> test) {
		var vertx = Vertx.vertx();
		try {
			if (wire) {
				WireCodecs.install(vertx);
			}
			var server = new ServiceServer<>(vertx, new MathServiceImpl(), MathService.class);
			try {
				test.accept(new ServiceClient<>(vertx, MathService.class).getInstance());
			} finally {
				server.rxClose().blockingAwait();
			}
		} finally {
			vertx.close().blockingAwait();
		}
	}
}
