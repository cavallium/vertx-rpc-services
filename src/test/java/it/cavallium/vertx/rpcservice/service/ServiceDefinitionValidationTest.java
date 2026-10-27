package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.RemoteServiceException;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceClient;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import it.cavallium.vertx.rpcservice.ServiceServer;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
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

	@Test
	public void rejectsOverloadedMethods() {
		withVertx(vertx -> {
			var clientError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, OverloadedService.class));
			Assertions.assertTrue(clientError.getMessage().contains("overloads"), clientError.getMessage());
			Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, new OverloadedServiceImpl(), OverloadedService.class));
			Assertions.assertThrows(IllegalArgumentException.class,
				() -> ServiceServer.eventBusAddresses(OverloadedService.class));
		});
	}

	@Test
	public void rejectsClassesAndInterfacesWithoutServiceClass() {
		withVertx(vertx -> {
			var serverError = Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, new OverloadedServiceImpl(), OverloadedServiceImpl.class));
			Assertions.assertTrue(serverError.getMessage().contains("@ServiceClass"), serverError.getMessage());
			Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, OverloadedServiceImpl.class));
			Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceClient<>(vertx, NotAnnotatedService.class));
		});
	}

	@Test
	public void rejectsStaticServiceMethods() {
		withVertx(vertx -> {
			Assertions.assertThrows(IllegalArgumentException.class, () -> new ServiceClient<>(vertx, StaticService.class));
			Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ServiceServer<>(vertx, () -> Single.just(1), StaticService.class));
		});
	}

	@Test
	public void callsInheritedAndDefaultServiceMethodsRemotely() {
		withVertx(vertx -> {
			new ServiceServer<>(vertx, new ChildServiceImpl(), ChildService.class);
			var client = new ServiceClient<>(vertx, ChildService.class).getInstance();
			Assertions.assertEquals("base", client.base().blockingGet());
			Assertions.assertEquals("child", client.child().blockingGet());
			Assertions.assertEquals("implementation", client.withDefault().blockingGet());
			Assertions.assertEquals(List.of("t_service_ChildService#base", "t_service_ChildService#child",
				"t_service_ChildService#withDefault"), ServiceServer.eventBusAddresses(ChildService.class));
		});
	}

	@Test
	public void proxyHasIdentityEqualityAndADescriptiveName() {
		withVertx(vertx -> {
			var client = new ServiceClient<>(vertx, ChildService.class).getInstance();
			var other = new ServiceClient<>(vertx, ChildService.class).getInstance();
			Assertions.assertEquals(client, client);
			Assertions.assertNotEquals(client, other);
			Assertions.assertTrue(new HashSet<>(List.of(client)).contains(client));
			Assertions.assertEquals(System.identityHashCode(client), client.hashCode());
			Assertions.assertTrue(client.toString().contains(ChildService.class.getName()), client.toString());
		});
	}

	@Test
	public void propagatesExceptionsOfLocalDefaultMethodsUnwrapped() {
		withVertx(vertx -> {
			var client = new ServiceClient<>(vertx, ChildService.class).getInstance();
			var error = Assertions.assertThrows(IllegalStateException.class, client::localFailure);
			Assertions.assertEquals("local marker", error.getMessage());
		});
	}

	@Test
	public void supportsInterfacesFromAnotherClassLoader() throws Exception {
		var name = ChildLoaderService.class.getName();
		byte[] bytes;
		try (var in = ChildLoaderService.class.getResourceAsStream("ChildLoaderService.class")) {
			bytes = in.readAllBytes();
		}
		var loader = new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
				return className.equals(name) ? defineClass(name, bytes, 0, bytes.length) : super.loadClass(className, resolve);
			}
		};
		var type = loader.loadClass(name);
		Assertions.assertNotSame(ChildLoaderService.class, type);
		withVertx(vertx -> {
			var client = new ServiceClient<>(vertx, type).getInstance();
			Assertions.assertSame(loader, client.getClass().getClassLoader());
		});
	}

	@Test
	public void reportsNullResultsAndArgumentCountMismatches() {
		withVertx(vertx -> {
			new ServiceServer<>(vertx, () -> null, NullService.class);
			var nullError = Assertions.assertThrows(RemoteServiceException.class,
				() -> new ServiceClient<>(vertx, NullService.class).getInstance().value().blockingGet());
			Assertions.assertTrue(nullError.getMessage().contains("returned null"), nullError.getMessage());

			// A client whose copy of the interface has another parameter list
			new ServiceServer<>(vertx, value -> Single.just(value), SkewServer.Echo.class);
			var skewError = Assertions.assertThrows(RemoteServiceException.class,
				() -> new ServiceClient<>(vertx, SkewClient.Echo.class).getInstance().echo(1, 2).blockingGet());
			Assertions.assertEquals(400, skewError.getFailureCode());
			Assertions.assertTrue(skewError.getMessage().contains("takes 1 arguments, the client sent 2"),
				skewError.getMessage());
		});
	}

	private static void withVertx(Consumer<Vertx> test) {
		var vertx = Vertx.vertx();
		try {
			test.accept(vertx);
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

	@ServiceClass
	public interface OverloadedService {

		@ServiceMethod
		Single<String> value(int a);

		@ServiceMethod
		Single<String> value(int a, int b);
	}

	public static final class OverloadedServiceImpl implements OverloadedService {

		@Override
		public Single<String> value(int a) {
			return Single.just("one");
		}

		@Override
		public Single<String> value(int a, int b) {
			return Single.just("two");
		}
	}

	public interface NotAnnotatedService {

		@ServiceMethod
		Single<String> value();
	}

	@ServiceClass
	public interface StaticService {

		@ServiceMethod
		static Single<String> shared() {
			return Single.just("static");
		}

		@ServiceMethod
		Single<Integer> value();
	}

	public interface BaseService {

		@ServiceMethod
		Single<String> base();
	}

	@ServiceClass
	public interface ChildService extends BaseService {

		@ServiceMethod
		Single<String> child();

		@ServiceMethod
		default Single<String> withDefault() {
			return Single.just("client-side default body");
		}

		default String localFailure() {
			throw new IllegalStateException("local marker");
		}
	}

	public static final class ChildServiceImpl implements ChildService {

		@Override
		public Single<String> base() {
			return Single.just("base");
		}

		@Override
		public Single<String> child() {
			return Single.just("child");
		}

		@Override
		public Single<String> withDefault() {
			return Single.just("implementation");
		}
	}

	@ServiceClass
	public interface NullService {

		@ServiceMethod
		Single<String> value();
	}

	public static final class SkewServer {

		@ServiceClass
		public interface Echo {

			@ServiceMethod
			Single<Integer> echo(int value);
		}
	}

	public static final class SkewClient {

		@ServiceClass
		public interface Echo {

			@ServiceMethod
			Single<Integer> echo(int value, int extra);
		}
	}
}
