package it.cavallium.vertx.rpcservice.service;

import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.RemoteServiceException;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceServer;
import it.cavallium.vertx.rpcservice.WireCodecs;
import it.cavallium.vertx.rpcservice.service.MathService.BooleanOperation;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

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
			Assertions.assertTrue(message.contains("java.lang.IllegalArgumentException: top-level marker"));
			Assertions.assertTrue(message.contains("Suppressed: java.lang.UnsupportedOperationException: suppressed marker"));
			Assertions.assertTrue(message.contains("Caused by: java.lang.IllegalStateException: root cause marker"));
		});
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
	public void exposesTheAuthoritativeServiceAddresses() {
		var addresses = ServiceServer.eventBusAddresses(MathService.class);

		Assertions.assertFalse(addresses.isEmpty());
		Assertions.assertTrue(addresses.stream().allMatch(address -> address.startsWith("t_service_MathService#")));
		Assertions.assertTrue(addresses.contains("t_service_MathService#calculateAnd"));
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
