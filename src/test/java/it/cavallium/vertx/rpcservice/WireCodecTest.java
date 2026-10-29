package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;
import io.vertx.rxjava3.core.Vertx;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class WireCodecTest {

	private static final byte[] URL_SAFE_BYTES = {(byte) 0xFB, (byte) 0xFF};

	@Test
	public void decodesMultiArgumentRequestsConcurrently() throws Exception {
		var codec = ServiceMethodRequest.ServiceMethodRequestMessageCodec.INSTANCE;
		var failures = new AtomicLong();
		var pool = Executors.newFixedThreadPool(8);
		try {
			var start = new CountDownLatch(1);
			var futures = new ArrayList<Future<?>>();
			for (int t = 0; t < 8; t++) {
				var args = new Object[] {"t" + "x".repeat(t * 7), t, List.of(t, t + 1), "tail" + t};
				var wire = Buffer.buffer();
				codec.encodeToWire(wire, new ServiceMethodRequest(args));
				futures.add(pool.submit(() -> {
					start.await();
					for (int i = 0; i < 20_000; i++) {
						try {
							var decoded = codec.decodeFromWire(0, wire).arguments();
							if (decoded.length != 4 || !args[3].equals(ServiceUtils.fromWire(decoded[3], String.class))) {
								failures.incrementAndGet();
							}
						} catch (RuntimeException e) {
							failures.incrementAndGet();
						}
					}
					return null;
				}));
			}
			start.countDown();
			for (var future : futures) {
				future.get();
			}
		} finally {
			pool.shutdown();
		}
		Assertions.assertEquals(0, failures.get(), "Requests were decoded with another thread's positions");
	}

	@Test
	public void writesByteArrayValuesOnce() {
		var bytes = new byte[3000];
		var expectedJson = Json.encodeToBuffer(Base64.getEncoder().encodeToString(bytes));
		var wire = Buffer.buffer();
		ServiceMethodReturnValue.ServiceMethodReturnValueMessageCodec.INSTANCE.encodeToWire(wire,
			new ServiceMethodReturnValue<>(bytes));
		Assertions.assertEquals(Integer.BYTES + expectedJson.length(), wire.length());
	}

	@Test
	public void sendsByteArrayArgumentsAndResults() {
		withBytesService(client -> {
			Assertions.assertEquals("fbff", client.hex(URL_SAFE_BYTES).blockingGet());
			Assertions.assertArrayEquals(URL_SAFE_BYTES, client.bytes("fbff").blockingGet());
			Assertions.assertArrayEquals(URL_SAFE_BYTES, client.bytesFlowable("fbff").blockingFirst());
		});
	}

	@Test
	public void acceptsByteArrayArgumentsInEitherBase64Alphabet() {
		withBytesService(ignored -> {
			// What older clients sent: Vert.x's URL-safe alphabet without padding, and the standard alphabet
			Assertions.assertEquals("fbff", rawHexCall("-_8"));
			Assertions.assertEquals("fbff", rawHexCall("+/8="));
		});
	}

	@Test
	public void refusesACodecNameTakenByAnotherClass() {
		var vertx = Vertx.vertx();
		try {
			// What a second copy of this library on the same Vert.x would register
			var name = ServiceMethodRequest.ServiceMethodRequestMessageCodec.INSTANCE.name();
			vertx.eventBus().getDelegate().registerDefaultCodec(Object[].class, new MessageCodec<Object[], Object[]>() {
				@Override
				public void encodeToWire(Buffer buffer, Object[] value) {
				}

				@Override
				public Object[] decodeFromWire(int pos, Buffer buffer) {
					return null;
				}

				@Override
				public Object[] transform(Object[] value) {
					return value;
				}

				@Override
				public String name() {
					return name;
				}

				@Override
				public byte systemCodecID() {
					return -1;
				}
			});
			var error = Assertions.assertThrows(IllegalStateException.class,
				() -> new ServiceClient<>(vertx, BytesService.class));
			Assertions.assertTrue(error.getMessage().contains(name), error.getMessage());
			// Registering the same codecs twice stays fine
			var other = Vertx.vertx();
			try {
				new ServiceClient<>(other, BytesService.class);
				Assertions.assertDoesNotThrow(() -> new ServiceServer<>(other, new BytesServiceImpl(), BytesService.class));
			} finally {
				other.close().blockingAwait();
			}
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@Test
	public void failsAStreamWhoseControlAddressCannotBeDecoded() {
		var vertx = Vertx.vertx();
		try {
			WireCodecs.install(vertx);
			// A service that answers the stream request with something other than a string
			vertx.eventBus().<ServiceMethodRequest>consumer("t_service_BytesService#bytesFlowable",
				msg -> msg.reply(new ServiceMethodReturnValue<>(new JsonObject().put("not", "an address"))));
			new ServiceClient<>(vertx, BytesService.class).getInstance()
				.bytesFlowable("00")
				.test()
				.awaitDone(5, TimeUnit.SECONDS)
				.assertError(UncheckedIOException.class);
		} finally {
			vertx.close().blockingAwait();
		}
	}

	private Vertx vertx;

	private String rawHexCall(String encodedArgument) {
		var reply = vertx.eventBus()
			.<ServiceMethodReturnValue<?>>request("t_service_BytesService#hex",
				new ServiceMethodRequest(new Object[] {encodedArgument}))
			.blockingGet();
		return (String) ServiceUtils.fromWire(reply.body().value(), String.class);
	}

	private void withBytesService(Consumer<BytesService> test) {
		vertx = Vertx.vertx();
		try {
			WireCodecs.install(vertx);
			var server = new ServiceServer<>(vertx, new BytesServiceImpl(), BytesService.class);
			try {
				test.accept(new ServiceClient<>(vertx, BytesService.class).getInstance());
			} finally {
				server.rxClose().blockingAwait();
			}
		} finally {
			vertx.close().blockingAwait();
		}
	}

	@ServiceClass
	public interface BytesService {

		@ServiceMethod
		Single<String> hex(byte[] value);

		@ServiceMethod
		Single<byte[]> bytes(String hex);

		@ServiceMethod
		Flowable<byte[]> bytesFlowable(String hex);
	}

	public static final class BytesServiceImpl implements BytesService {

		@Override
		public Single<String> hex(byte[] value) {
			return Single.just(HexFormat.of().formatHex(value));
		}

		@Override
		public Single<byte[]> bytes(String hex) {
			return Single.just(HexFormat.of().parseHex(hex));
		}

		@Override
		public Flowable<byte[]> bytesFlowable(String hex) {
			return Flowable.just(HexFormat.of().parseHex(hex));
		}
	}
}
