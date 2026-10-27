package it.cavallium.vertx.rpcservice;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;
import io.vertx.core.json.Json;
import io.vertx.core.json.jackson.DatabindCodec;
import io.vertx.rxjava3.core.Vertx;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

class ServiceUtils {

	private static final String STREAM_ADDRESS_INSTANCE_ID = Long.toUnsignedString(ThreadLocalRandom.current().nextLong(),
		Character.MAX_RADIX);
	private static final AtomicLong STREAM_ADDRESS_SEQUENCE = new AtomicLong();

	/**
	 * The remote methods of a service interface, as clients and servers both see them: its public methods annotated
	 * with {@link ServiceMethod}, inherited and default ones included, sorted by name.
	 */
	static List<Method> serviceMethods(Class<?> serviceClass) {
		if (!serviceClass.isInterface() || !serviceClass.isAnnotationPresent(ServiceClass.class)) {
			throw new IllegalArgumentException(
				"Service \"" + serviceClass.getName() + "\" must be an interface annotated with @ServiceClass");
		}
		var methods = new ArrayList<Method>();
		var names = new HashSet<String>();
		for (var method : serviceClass.getMethods()) {
			if (!method.isAnnotationPresent(ServiceMethod.class) || method.isSynthetic()) {
				continue;
			}
			if (Modifier.isStatic(method.getModifiers())) {
				throw new IllegalArgumentException("Static method \"" + method + "\" cannot be a @ServiceMethod");
			}
			// The address is derived from the name only
			if (!names.add(method.getName())) {
				throw new IllegalArgumentException("Service \"" + serviceClass.getName()
					+ "\" has more than one @ServiceMethod named \"" + method.getName() + "\": overloads are not supported");
			}
			methods.add(method);
		}
		methods.sort(Comparator.comparing(Method::getName));
		return methods;
	}

	static String getMethodEventBusAddress(Class<?> serviceClass, Method method) {
		return "t_service_" + serviceClass.getSimpleName() + "#" + method.getName();
	}

	static int getMethodTimeoutSeconds(Method method) {
		var timeout = method.getAnnotation(ServiceMethod.class).timeout();
		if (timeout < 1) {
			throw new IllegalArgumentException("Timeout of method \"" + method + "\" must be at least 1 second");
		}
		return timeout;
	}

	static String newStreamAddress(String prefix) {
		return prefix
			+ STREAM_ADDRESS_INSTANCE_ID
			+ "."
			+ Long.toUnsignedString(STREAM_ADDRESS_SEQUENCE.incrementAndGet(), Character.MAX_RADIX);
	}

	static void registerCodecs(Vertx vertx) {
		registerCodec(vertx, ServiceMethodRequest.class, ServiceMethodRequest.ServiceMethodRequestMessageCodec.INSTANCE);
		registerCodec(vertx, ServiceMethodReturnValue.class,
			ServiceMethodReturnValue.ServiceMethodReturnValueMessageCodec.INSTANCE);
		registerCodec(vertx, ServiceStreamControl.class, ServiceStreamControl.ServiceStreamControlMessageCodec.INSTANCE);
		registerCodec(vertx, ServiceStreamMessage.class, ServiceStreamMessage.ServiceStreamMessageMessageCodec.INSTANCE);
	}

	private static <T> void registerCodec(Vertx vertx, Class<T> type, MessageCodec<T, ?> codec) {
		try {
			vertx.eventBus().getDelegate().registerDefaultCodec(type, codec);
		} catch (IllegalStateException e) {
			// Fine when the class already has a codec (another client or server registered it, and the first one is
			// used), but not when another class took the name, say a second copy of this library: our class would
			// be left without a codec. Vert.x reports both with this exception only, and checks the class first.
			if (!String.valueOf(e.getMessage()).startsWith("Already a default codec registered for class")) {
				throw e;
			}
		}
	}

	/**
	 * Takes one item from a demand counter unless it is zero; {@code Long.MAX_VALUE} is unbounded.
	 */
	static boolean tryTakeOne(AtomicLong demand) {
		while (true) {
			var current = demand.get();
			if (current == Long.MAX_VALUE) {
				return true;
			}
			if (current <= 0L) {
				return false;
			}
			if (demand.compareAndSet(current, current - 1L)) {
				return true;
			}
		}
	}

	/**
	 * A value as it arrived from another node: raw JSON, decoded only once its declared type is known.
	 */
	record WireJson(byte[] json) {}

	/**
	 * A value encoded before sending: another node receives the JSON, a consumer on this node the value itself.
	 */
	record Encoded(Object value, Buffer json) {}

	/**
	 * On a clustered event bus Vert.x encodes a message to a freshly resolved address in a later callback, where an
	 * encoding failure is lost and the caller only sees a timeout. Encoding first turns it into an exception here.
	 */
	static boolean encodesEagerly(Vertx vertx, boolean localOnly) {
		return vertx.isClustered() && !localOnly;
	}

	static Encoded toWire(Object value) {
		return new Encoded(value, toJson(value));
	}

	/**
	 * Appends one length-prefixed JSON value.
	 */
	static void writeJson(Buffer buffer, Object value) {
		(value instanceof Encoded encoded ? encoded.json() : toJson(value)).writeToBuffer(buffer);
	}

	/**
	 * A root {@code byte[]} is encoded as a string in the standard base64 alphabet, which is what older readers decode
	 * (Vert.x would use the URL-safe one).
	 */
	static Buffer toJson(Object value) {
		return Json.encodeToBuffer(value instanceof byte[] bytes ? Base64.getEncoder().encodeToString(bytes) : value);
	}

	static WireJson readJson(Buffer buffer, int pos) {
		var start = pos + Integer.BYTES;
		return new WireJson(buffer.getBytes(start, start + buffer.getInt(pos)));
	}

	static int afterJson(Buffer buffer, int pos) {
		return pos + Integer.BYTES + buffer.getInt(pos);
	}

	/**
	 * Decodes a value received from another node with its declared generic type. Deliveries on this node hand the
	 * sender's object over by reference, also when it was encoded eagerly.
	 */
	static Object fromWire(Object value, Type type) {
		if (value instanceof Encoded encoded) {
			return encoded.value();
		}
		if (!(value instanceof WireJson(var bytes))) {
			return value;
		}
		var mapper = DatabindCodec.mapper();
		try {
			if (type == byte[].class) {
				var text = mapper.readValue(bytes, String.class);
				return text == null ? null : decodeBase64(text);
			}
			if (type == Instant.class) {
				var node = mapper.readTree(bytes);
				if (node.isNumber()) {
					// Sent by nodes whose mapper has jackson-datatype-jsr310: epoch seconds, possibly with a fraction
					var seconds = mapper.readValue(bytes, BigDecimal.class);
					return Instant.ofEpochSecond(seconds.longValue(),
						seconds.remainder(BigDecimal.ONE).movePointRight(9).longValue());
				}
				return node.isNull() ? null : Instant.parse(node.asText());
			}
			if (type == Object.class) {
				// As in 1.0.29: objects and arrays become JsonObject and JsonArray, not Jackson's Map and List
				return Json.decodeValue(Buffer.buffer(bytes));
			}
			return mapper.readValue(bytes, mapper.constructType(type));
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot decode " + type.getTypeName(), e);
		}
	}

	/**
	 * Accepts both base64 alphabets: this library sends root {@code byte[]} in the standard one, but older clients
	 * sent arguments in Vert.x's URL-safe one.
	 */
	private static byte[] decodeBase64(String text) {
		var urlSafe = text.indexOf('-') >= 0 || text.indexOf('_') >= 0;
		return (urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder()).decode(text);
	}
}
