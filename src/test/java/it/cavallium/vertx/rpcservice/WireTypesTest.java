package it.cavallium.vertx.rpcservice;

import com.fasterxml.jackson.databind.DeserializationFeature;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.json.jackson.DatabindCodec;
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceUtils.WireJson;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Values crossing the wire are decoded with the declared generic types of the receiving side.
 */
public class WireTypesTest {

	private static final Instant INSTANT = Instant.parse("2026-10-27T10:15:30.123456789Z");
	private static final BigDecimal AMOUNT = new BigDecimal("12345678901234.123456");

	@Test
	public void decodesArgumentsWithTheirDeclaredTypes() {
		withTypesService(WireTypesTest::assertArgumentsAreDecoded);
	}

	@Test
	public void decodesResultsWithTheirDeclaredTypes() {
		withTypesService(WireTypesTest::assertResultsAreDecoded);
	}

	static void assertArgumentsAreDecoded(TypesService client) {
		Assertions.assertEquals(INSTANT.toString(), client.instantArgument(INSTANT).blockingGet());
		Assertions.assertEquals("7 1.5", client.smallNumbers((short) 7, 1.5f).blockingGet());
		Assertions.assertEquals("java.lang.Long", client.longValues(Map.of("a", 1L)).blockingGet());
		Assertions.assertEquals(3, client.setSize(Set.of("a", "b", "c")).blockingGet());
		Assertions.assertEquals(List.of(1, 2), client.byteArrayLengths(List.of(new byte[1], new byte[2])).blockingGet());
		Assertions.assertEquals(AMOUNT, client.amount(new Price(AMOUNT, Currency.EUR)).blockingGet());
		Assertions.assertEquals("EUR", client.currencyName(Currency.EUR).blockingGet());
		var uuid = UUID.randomUUID();
		Assertions.assertEquals(uuid.toString(), client.uuidText(uuid).blockingGet());
		Assertions.assertEquals("JsonObject", client.objectType(new JsonObject().put("a", 1)).blockingGet());
		Assertions.assertEquals("JsonArray", client.objectType(new JsonArray().add(1)).blockingGet());
		Assertions.assertEquals("String", client.objectType("text").blockingGet());
	}

	static void assertResultsAreDecoded(TypesService client) {
		Instant instant = client.instant().blockingGet();
		Assertions.assertEquals(INSTANT, instant);
		Boolean[] booleans = client.booleans().blockingGet();
		Assertions.assertArrayEquals(new Boolean[] {true, false}, booleans);
		Long value = client.longMap().blockingGet().get("a");
		Assertions.assertEquals(1L, value);
		Assertions.assertEquals(Set.of("a", "b"), client.stringSet().blockingGet());
		byte[] bytes = client.byteArrays().blockingGet().getFirst();
		Assertions.assertArrayEquals(new byte[] {(byte) 0xFB, (byte) 0xFF}, bytes);
		Assertions.assertEquals(new Price(AMOUNT, Currency.USD), client.price().blockingGet());
		Price first = client.page().blockingGet().items().getFirst();
		Assertions.assertEquals(new Price(AMOUNT, Currency.USD), first);
		Assertions.assertEquals(new JsonObject().put("a", 1), client.json().blockingGet());
		Assertions.assertEquals(new JsonObject().put("a", 1), client.object().blockingGet());
		Assertions.assertEquals(INSTANT, client.maybeInstant().blockingGet());
		Assertions.assertEquals(List.of(new Price(AMOUNT, Currency.EUR), new Price(BigDecimal.ONE, Currency.USD)),
			client.prices().toList().blockingGet());
	}

	@Test
	public void decodesInstantsFromEpochSecondsOrIsoStrings() {
		// Nodes whose mapper registered jackson-datatype-jsr310 send Instants as epoch seconds
		Assertions.assertEquals(INSTANT, ServiceUtils.fromWire(wire(INSTANT.getEpochSecond() + ".123456789"), Instant.class));
		Assertions.assertEquals(Instant.ofEpochSecond(-2, 500_000_000), ServiceUtils.fromWire(wire("-1.5"), Instant.class));
		Assertions.assertEquals(INSTANT, ServiceUtils.fromWire(wire("\"2026-10-27T10:15:30.123456789Z\""), Instant.class));
	}

	@Test
	public void decodesFloatingPointValuesWhenTheMapperPrefersBigDecimal() {
		var mapper = DatabindCodec.mapper();
		mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
		try {
			Assertions.assertEquals(1.5d, ServiceUtils.fromWire(wire("1.5"), Double.class));
			Assertions.assertEquals(2.25d, ServiceUtils.fromWire(wire("2.25"), double.class));
			Assertions.assertEquals(INSTANT, ServiceUtils.fromWire(wire(INSTANT.getEpochSecond() + ".123456789"), Instant.class));
		} finally {
			mapper.disable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
		}
	}

	@Test
	public void passesLocalValuesThrough() {
		var value = new Object();
		Assertions.assertSame(value, ServiceUtils.fromWire(value, String.class));
	}

	private static WireJson wire(String json) {
		return new WireJson(json.getBytes(StandardCharsets.UTF_8));
	}

	private static void withTypesService(Consumer<TypesService> test) {
		var vertx = Vertx.vertx();
		try {
			WireCodecs.install(vertx);
			var server = new ServiceServer<>(vertx, new TypesServiceImpl(), TypesService.class);
			try {
				test.accept(new ServiceClient<>(vertx, TypesService.class).getInstance());
			} finally {
				server.rxClose().blockingAwait();
			}
		} finally {
			vertx.close().blockingAwait();
		}
	}

	public enum Currency {
		EUR,
		USD
	}

	public record Price(BigDecimal amount, Currency currency) {}

	public record Page<T>(List<T> items) {}

	@ServiceClass
	public interface TypesService {

		@ServiceMethod
		Single<String> instantArgument(Instant instant);

		@ServiceMethod
		Single<String> smallNumbers(short a, float b);

		@ServiceMethod
		Single<String> longValues(Map<String, Long> values);

		@ServiceMethod
		Single<Integer> setSize(Set<String> values);

		@ServiceMethod
		Single<List<Integer>> byteArrayLengths(List<byte[]> values);

		@ServiceMethod
		Single<BigDecimal> amount(Price price);

		@ServiceMethod
		Single<String> currencyName(Currency currency);

		@ServiceMethod
		Single<String> uuidText(UUID uuid);

		@ServiceMethod
		Single<String> objectType(Object value);

		@ServiceMethod
		Single<Object> object();

		@ServiceMethod
		Single<Instant> instant();

		@ServiceMethod
		Single<Boolean[]> booleans();

		@ServiceMethod
		Single<Map<String, Long>> longMap();

		@ServiceMethod
		Single<Set<String>> stringSet();

		@ServiceMethod
		Single<List<byte[]>> byteArrays();

		@ServiceMethod
		Single<Price> price();

		@ServiceMethod
		Single<Page<Price>> page();

		@ServiceMethod
		Single<JsonObject> json();

		@ServiceMethod
		Maybe<Instant> maybeInstant();

		@ServiceMethod
		Flowable<Price> prices();
	}

	public static final class TypesServiceImpl implements TypesService {

		@Override
		public Single<String> instantArgument(Instant instant) {
			return Single.just(instant.toString());
		}

		@Override
		public Single<String> smallNumbers(short a, float b) {
			return Single.just(a + " " + b);
		}

		@Override
		public Single<String> longValues(Map<String, Long> values) {
			return Single.just(values.values().iterator().next().getClass().getName());
		}

		@Override
		public Single<Integer> setSize(Set<String> values) {
			return Single.just(values.size());
		}

		@Override
		public Single<List<Integer>> byteArrayLengths(List<byte[]> values) {
			return Single.just(values.stream().map(value -> value.length).toList());
		}

		@Override
		public Single<BigDecimal> amount(Price price) {
			return Single.just(price.amount());
		}

		@Override
		public Single<String> currencyName(Currency currency) {
			return Single.just(currency.name());
		}

		@Override
		public Single<String> uuidText(UUID uuid) {
			return Single.just(uuid.toString());
		}

		@Override
		public Single<String> objectType(Object value) {
			return Single.just(value.getClass().getSimpleName());
		}

		@Override
		public Single<Object> object() {
			return Single.just(new JsonObject().put("a", 1));
		}

		@Override
		public Single<Instant> instant() {
			return Single.just(INSTANT);
		}

		@Override
		public Single<Boolean[]> booleans() {
			return Single.just(new Boolean[] {true, false});
		}

		@Override
		public Single<Map<String, Long>> longMap() {
			return Single.just(Map.of("a", 1L));
		}

		@Override
		public Single<Set<String>> stringSet() {
			return Single.just(Set.of("a", "b"));
		}

		@Override
		public Single<List<byte[]>> byteArrays() {
			return Single.just(List.of(new byte[] {(byte) 0xFB, (byte) 0xFF}));
		}

		@Override
		public Single<Price> price() {
			return Single.just(new Price(AMOUNT, Currency.USD));
		}

		@Override
		public Single<Page<Price>> page() {
			return Single.just(new Page<>(List.of(new Price(AMOUNT, Currency.USD))));
		}

		@Override
		public Single<JsonObject> json() {
			return Single.just(new JsonObject().put("a", 1));
		}

		@Override
		public Maybe<Instant> maybeInstant() {
			return Maybe.just(INSTANT);
		}

		@Override
		public Flowable<Price> prices() {
			return Flowable.just(new Price(AMOUNT, Currency.EUR), new Price(BigDecimal.ONE, Currency.USD));
		}
	}
}
