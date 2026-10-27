package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import it.cavallium.vertx.rpcservice.ServiceServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class ServiceDefinitionValidationTest {

	@Test
	public void rejectsRawFlowableReturnTypes() {
		var vertx = Vertx.vertx();
		try {
			var error = Assertions.assertThrows(UnsupportedOperationException.class,
				() -> new ServiceClient<>(vertx, RawFlowableService.class));
			Assertions.assertTrue(error.getMessage().contains("Flowable<?>"));
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void rejectsUnsupportedReturnTypes() {
		var vertx = Vertx.vertx();
		try {
			var error = Assertions.assertThrows(UnsupportedOperationException.class,
				() -> new ServiceClient<>(vertx, UnsupportedReturnService.class));
			Assertions.assertTrue(error.getMessage().contains("Flowable<?>"));
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void acceptsParameterizedFlowableReturnTypes() {
		var vertx = Vertx.vertx();
		try {
			Assertions.assertDoesNotThrow(() -> new ServiceClient<>(vertx, ValidFlowableService.class));
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void rejectsStreamTimeoutsOnUnaryMethods() {
		var vertx = Vertx.vertx();
		try {
			var clientError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, UnaryStreamTimeoutService.class));
			Assertions.assertTrue(clientError.getMessage().contains("unary"), clientError.getMessage());
			Assertions.assertTrue(clientError.getMessage().contains("Flowable"), clientError.getMessage());

			var serverError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, () -> Single.never(), UnaryStreamTimeoutService.class));
			Assertions.assertTrue(serverError.getMessage().contains("unary"), serverError.getMessage());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void rejectsNegativeStreamTimeouts() {
		var vertx = Vertx.vertx();
		try {
			var clientError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, NegativeStreamTimeoutService.class));
			Assertions.assertTrue(clientError.getMessage().contains("values"), clientError.getMessage());
			Assertions.assertTrue(clientError.getMessage().contains("negative"), clientError.getMessage());

			var serverError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, () -> Flowable.never(), NegativeStreamTimeoutService.class));
			Assertions.assertTrue(serverError.getMessage().contains("values"), serverError.getMessage());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void rejectsTimeoutsBelowOneSecond() {
		var vertx = Vertx.vertx();
		try {
			var clientError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, ZeroTimeoutService.class));
			Assertions.assertTrue(clientError.getMessage().contains("unary"), clientError.getMessage());
			Assertions.assertTrue(clientError.getMessage().contains("at least 1 second"), clientError.getMessage());

			var serverError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, () -> Single.never(), ZeroTimeoutService.class));
			Assertions.assertEquals(clientError.getMessage(), serverError.getMessage());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@ServiceClass
	interface RawFlowableService {

		@SuppressWarnings("rawtypes")
		@ServiceMethod
		Flowable values();
	}

	@ServiceClass
	interface UnsupportedReturnService {

		@ServiceMethod
		String value();
	}

	@ServiceClass
	interface ValidFlowableService {

		@ServiceMethod
		Flowable<Integer> values();

		@ServiceMethod
		Single<Integer> unary();
	}

	@ServiceClass
	public interface UnaryStreamTimeoutService {

		@ServiceMethod(idleTimeoutMillis = 300)
		Single<Integer> unary();
	}

	@ServiceClass
	public interface NegativeStreamTimeoutService {

		@ServiceMethod(streamTimeoutMillis = -1)
		Flowable<Integer> values();
	}

	@ServiceClass
	public interface ZeroTimeoutService {

		@ServiceMethod(timeout = 0)
		Single<Integer> unary();
	}
}
