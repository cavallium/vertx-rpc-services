package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Single;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.rxjava3.core.Vertx;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Client and service time a unary call with the same limit, so either can fire first. The service's reply is forced
 * here: one test reads it with a longer wait than the client's, the other stubs it for a client still waiting.
 */
@Timeout(10)
public class UnaryTimeoutTest {

	@Test
	public void theServiceAnswersAnExceededLimitWithTheTimeoutCode() {
		var vertx = Vertx.vertx();
		try {
			new ServiceServer<>(vertx, Single::<Integer>never, SlowService.class);
			var reply = Assertions.assertThrows(ReplyException.class, () -> vertx.eventBus()
				.request(address(), new ServiceMethodRequest(new Object[0]), new DeliveryOptions().setSendTimeout(5_000L))
				.blockingGet());
			Assertions.assertEquals(ReplyFailure.RECIPIENT_FAILURE, reply.failureType());
			Assertions.assertEquals(ServiceTimeoutException.FAILURE_CODE, reply.failureCode());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void theServicesTimeoutReachesTheCallerAsTheClientsOwn() {
		var vertx = Vertx.vertx();
		try {
			var client = new ServiceClient<>(vertx, SlowService.class).getInstance();
			vertx.eventBus()
				.consumer(address(), msg -> msg.fail(ServiceTimeoutException.FAILURE_CODE, "timed out"))
				.completion()
				.blockingAwait();
			var err = Assertions.assertThrows(RemoteServiceException.class, () -> client.slow().blockingGet());
			Assertions.assertEquals(RemoteServiceException.class, err.getClass());
			Assertions.assertEquals(ReplyFailure.TIMEOUT, err.getFailureType());
			Assertions.assertEquals(-1, err.getFailureCode());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void aTimeoutExceptionOfTheServiceMethodStaysAServiceFailure() {
		var vertx = Vertx.vertx();
		try {
			new ServiceServer<>(vertx, () -> Single.error(new TimeoutException("inner")), SlowService.class);
			var client = new ServiceClient<>(vertx, SlowService.class).getInstance();
			var err = Assertions.assertThrows(RemoteServiceException.class, () -> client.slow().blockingGet());
			Assertions.assertEquals(500, err.getFailureCode());
			Assertions.assertNull(err.getFailureType());
			Assertions.assertTrue(err.getMessage().contains("TimeoutException: inner"), err.getMessage());
		} finally {
			vertx.close().blockingAwait();
		}
	}

	private static String address() {
		try {
			return ServiceUtils.getMethodEventBusAddress(SlowService.class, SlowService.class.getMethod("slow"));
		} catch (NoSuchMethodException e) {
			throw new AssertionError(e);
		}
	}

	@ServiceClass
	public interface SlowService {

		@ServiceMethod(timeout = 1)
		Single<Integer> slow();
	}
}
