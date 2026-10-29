package it.cavallium.vertx.rpcservice;

import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.service.MathService;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A demand the service never answers fails the stream with the event bus failure. The stub service opens the stream
 * with a control address that has no consumer, as a service that went away without sending a terminal would.
 */
@Timeout(10)
public class StreamDemandFailureTest {

	@Test
	public void aDemandWithoutAServiceFailsTheStreamWithNoHandlers() {
		var vertx = Vertx.vertx();
		try {
			var method = Arrays.stream(MathService.class.getMethods())
				.filter(m -> m.getName().equals("calculateRange"))
				.findFirst()
				.orElseThrow();
			var client = new ServiceClient<>(vertx, MathService.class).getInstance();
			vertx.eventBus()
				.consumer(ServiceUtils.getMethodEventBusAddress(MathService.class, method),
					msg -> msg.reply(new ServiceMethodReturnValue<>("c.missing")))
				.completion()
				.blockingAwait();
			client.calculateRange(0, 3)
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertNoValues()
				.assertError(err -> err instanceof RemoteServiceException remote
					&& remote.getFailureType() == ReplyFailure.NO_HANDLERS);
		} finally {
			vertx.close().blockingAwait();
		}
	}
}
