package it.cavallium.vertx.rpcservice;

import io.vertx.core.eventbus.MessageCodec;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceClient.ReturnArity;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.Nullable;

class ServiceUtils {

	private static final String STREAM_ADDRESS_INSTANCE_ID = Long.toUnsignedString(ThreadLocalRandom.current().nextLong(),
		Character.MAX_RADIX);
	private static final AtomicLong STREAM_ADDRESS_SEQUENCE = new AtomicLong();

	static String getMethodEventBusAddress(Class<?> serviceClass, Method method) {
		return getMethodEventBusAddress(getMethodEventBusAddressPrefix(serviceClass), method);
	}

	static String getMethodEventBusAddress(String prefix, Method method) {
		return prefix + method.getName();
	}

	static int getMethodTimeoutSeconds(Method method) {
		var timeout = method.getAnnotation(ServiceMethod.class).timeout();
		if (timeout < 1) {
			throw new IllegalArgumentException("Timeout of method \"" + method + "\" must be at least 1 second");
		}
		return timeout;
	}

	static String getMethodEventBusAddressPrefix(Class<?> serviceClass) {
		return "t_service_" + serviceClass.getSimpleName() + "#";
	}

	static String newStreamAddress(String prefix) {
		return prefix
			+ STREAM_ADDRESS_INSTANCE_ID
			+ "."
			+ Long.toUnsignedString(STREAM_ADDRESS_SEQUENCE.incrementAndGet(), Character.MAX_RADIX);
	}

	@SuppressWarnings("StatementWithEmptyBody")
	public static <T> void tryRegisterDefaultCodec(Vertx vertx,
		Class<T> serviceMethodRequestClass,
		MessageCodec<T, ?> codec) {
		try {
			vertx.eventBus().getDelegate().registerDefaultCodec(serviceMethodRequestClass, codec);
		} catch (IllegalStateException ex) {
			if (!Objects.requireNonNullElse(ex.getMessage(), "").startsWith("Already a default codec registered for class")) {
				throw ex;
			} else {
				// ignored
			}
		}
	}

	public static <T> T castToType(boolean root, Type returnType, @Nullable Object value) {
		if (returnType == null) return null;
		Class<?> returnTypeClass;
		ParameterizedType returnTypeParametrized;
		if (returnType instanceof ParameterizedType parameterizedType) {
			returnTypeClass = parameterizedType.getRawType() instanceof Class<?> clazz ? clazz : null;
			returnTypeParametrized = parameterizedType;
		} else if (returnType instanceof Class<?> c) {
			returnTypeClass = c;
			returnTypeParametrized = null;
		} else {
			returnTypeClass = null;
			returnTypeParametrized = null;
		}

		Object result;
		if (value != null) {
			if (root && value.getClass() == String.class && returnTypeClass == byte[].class) {
				return (T) Base64.getDecoder().decode((String) value);
			}	else if (value.getClass() == String.class && returnTypeClass != null && returnTypeClass.isEnum()) {
				//noinspection rawtypes,unchecked
				result = Enum.valueOf((Class) returnTypeClass, (String) value);
			} else if (value.getClass() == String.class && returnTypeClass == UUID.class) {
				result = UUID.fromString((String) value);
			} else if (value.getClass() == Integer.class && returnTypeClass == Long.class) {
				result = (long) (int) (Integer) value;
			} else if (value.getClass() == Double.class && returnTypeClass == Instant.class) {
				result = Instant.ofEpochSecond((long) (double) (Double) value, (long) (((Double) value) * 1000000000L % 1000000000L));
			} else if (value.getClass() == JsonObject.class && returnTypeClass != null && returnTypeClass != JsonObject.class) {
				result = ((JsonObject) value).mapTo(returnTypeClass);
			} else if (value.getClass() == JsonArray.class && returnTypeClass == List.class) {
				var valueJsonArray = ((JsonArray) value);
				var size = valueJsonArray.size();
				var resultList = new ArrayList<>(size);
				var elementType = returnTypeParametrized.getActualTypeArguments()[0];
				for (Object element : valueJsonArray) {
					resultList.add(castToType(false, elementType, element));
				}
				result = resultList;
			} else {
				result = value;
			}
		} else {
			result = null;
		}
		//noinspection unchecked
		return (T) result;
	}
}
