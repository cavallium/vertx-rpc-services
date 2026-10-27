package it.cavallium.vertx.rpcservice;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;
import io.vertx.rxjava3.core.Vertx;

/**
 * Makes a non-clustered event bus behave like a cluster hop: every message is encoded to the wire format and decoded
 * back, as it is between two nodes. Install it before creating clients and servers: the first registered codec wins,
 * and installing it afterwards throws.
 */
public final class WireCodecs {

	private WireCodecs() {
	}

	public static void install(Vertx vertx) {
		register(vertx, ServiceMethodRequest.class, ServiceMethodRequest.ServiceMethodRequestMessageCodec.INSTANCE);
		register(vertx, ServiceMethodReturnValue.class,
			ServiceMethodReturnValue.ServiceMethodReturnValueMessageCodec.INSTANCE);
		register(vertx, ServiceStreamControl.class, ServiceStreamControl.ServiceStreamControlMessageCodec.INSTANCE);
		register(vertx, ServiceStreamMessage.class, ServiceStreamMessage.ServiceStreamMessageMessageCodec.INSTANCE);
	}

	private static <T> void register(Vertx vertx, Class<T> type, MessageCodec<T, T> codec) {
		vertx.eventBus().getDelegate().registerDefaultCodec(type, new MessageCodec<T, T>() {
			@Override
			public void encodeToWire(Buffer buffer, T value) {
				codec.encodeToWire(buffer, value);
			}

			@Override
			public T decodeFromWire(int pos, Buffer buffer) {
				return codec.decodeFromWire(pos, buffer);
			}

			@Override
			public T transform(T value) {
				var buffer = Buffer.buffer();
				codec.encodeToWire(buffer, value);
				return codec.decodeFromWire(0, buffer);
			}

			@Override
			public String name() {
				return codec.name();
			}

			@Override
			public byte systemCodecID() {
				return -1;
			}
		});
	}
}
