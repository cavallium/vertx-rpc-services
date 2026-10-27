package it.cavallium.vertx.rpcservice;

import com.hazelcast.config.Config;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.vertx.core.Promise;
import io.vertx.core.VertxOptions;
import io.vertx.core.eventbus.EventBusOptions;
import io.vertx.core.json.EncodeException;
import io.vertx.core.spi.cluster.RegistrationInfo;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.spi.cluster.hazelcast.HazelcastClusterManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A client node and a service node of a real Hazelcast cluster in this JVM, joined over the loopback interface on
 * free ports.
 * Every test uses its own service interface, so that each call is the first send to its address.
 */
@Timeout(60)
public class ClusterTest {

	private static final String CLUSTER_NAME = "vertx-rpc-services-test-" + Long.toHexString(System.nanoTime());

	private static Vertx serviceNode;
	private static Vertx clientNode;
	private static HazelcastClusterManager serviceClusterManager;
	private static HazelcastClusterManager clientClusterManager;

	@BeforeAll
	public static void startCluster() throws IOException {
		var servicePort = reservePort();
		var clientPort = reservePort();
		var members = List.of("127.0.0.1:" + servicePort, "127.0.0.1:" + clientPort);
		serviceClusterManager = new HazelcastClusterManager(clusterConfig(servicePort, members));
		serviceNode = startNode(serviceClusterManager);
		clientClusterManager = new HazelcastClusterManager(clusterConfig(clientPort, members));
		clientNode = startNode(clientClusterManager);
	}

	@AfterAll
	public static void stopCluster() {
		try {
			if (clientNode != null) {
				clientNode.close().blockingAwait();
			}
		} finally {
			if (serviceNode != null) {
				serviceNode.close().blockingAwait();
			}
		}
	}

	@Test
	public void decodesValuesWithTheirDeclaredTypes() throws Exception {
		new ServiceServer<>(serviceNode, new WireTypesTest.TypesServiceImpl(), WireTypesTest.TypesService.class);
		awaitVisible(clientClusterManager, WireTypesTest.TypesService.class);
		var client = new ServiceClient<>(clientNode, WireTypesTest.TypesService.class).getInstance();
		WireTypesTest.assertArgumentsAreDecoded(client);
		WireTypesTest.assertResultsAreDecoded(client);
	}

	@Test
	public void unencodableResultFailsTheCall() throws Exception {
		new ServiceServer<>(serviceNode, () -> Single.just(new Object()), UnencodableResult.class);
		awaitVisible(clientClusterManager, UnencodableResult.class);
		var client = new ServiceClient<>(clientNode, UnencodableResult.class).getInstance();
		var error = Assertions.assertThrows(RemoteServiceException.class, () -> client.value().blockingGet());
		Assertions.assertEquals(500, error.getFailureCode(), error.getMessage());
		Assertions.assertTrue(error.getMessage().contains(EncodeException.class.getName()), error.getMessage());
	}

	@Test
	public void unencodableArgumentFailsTheCall() throws Exception {
		new ServiceServer<>(serviceNode, value -> Single.just(String.valueOf(value)), UnencodableArgument.class);
		awaitVisible(clientClusterManager, UnencodableArgument.class);
		var client = new ServiceClient<>(clientNode, UnencodableArgument.class).getInstance();
		Assertions.assertThrows(EncodeException.class, () -> client.describe(new Object()).blockingGet());
		Assertions.assertEquals("ok", client.describe("ok").blockingGet());
	}

	@Test
	public void unencodableStreamItemFailsTheStream() throws Exception {
		var cancelled = new AtomicBoolean();
		new ServiceServer<>(serviceNode,
			() -> Flowable.just(new Object()).concatWith(Flowable.never()).doOnCancel(() -> cancelled.set(true)),
			UnencodableItem.class);
		awaitVisible(clientClusterManager, UnencodableItem.class);
		var client = new ServiceClient<>(clientNode, UnencodableItem.class).getInstance();
		client.values()
			.test()
			.awaitDone(10, TimeUnit.SECONDS)
			.assertNoValues()
			.assertError(err -> err instanceof RemoteServiceException remote
				&& remote.getFailureCode() == 500
				&& err.getMessage().contains(EncodeException.class.getName()));
		Assertions.assertTrue(cancelled.get());
	}

	@Test
	public void handsValuesOverByReferenceOnTheSameNode() throws Exception {
		new ServiceServer<>(serviceNode, new SameNodeImpl(), SameNode.class);
		awaitVisible(serviceClusterManager, SameNode.class);
		var client = new ServiceClient<>(serviceNode, SameNode.class).getInstance();
		// Encodable, so the eager encoding succeeds, but Jackson could not decode it
		var value = new Opaque(7);
		Assertions.assertSame(value, client.echo(value).blockingGet());
		Assertions.assertSame(value, client.echoAll(value).blockingFirst());
	}

	/**
	 * Service consumers are registered asynchronously; wait until a node would route to them.
	 */
	private static void awaitVisible(HazelcastClusterManager clusterManager, Class<?> serviceClass) throws Exception {
		for (var address : ServiceServer.eventBusAddresses(serviceClass)) {
			var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			while (true) {
				var registrations = Promise.<List<RegistrationInfo>>promise();
				clusterManager.getRegistrations(address, registrations);
				if (!registrations.future().toCompletionStage().toCompletableFuture().get().isEmpty()) {
					break;
				}
				Assertions.assertTrue(System.nanoTime() < deadline, "No registration visible for " + address);
				Thread.sleep(10);
			}
		}
	}

	private static int reservePort() throws IOException {
		try (var socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

	private static Config clusterConfig(int port, List<String> members) {
		System.setProperty("hazelcast.logging.type", "none");
		System.setProperty("hazelcast.phone.home.enabled", "false");
		var config = new Config().setClusterName(CLUSTER_NAME)
			// Join without waiting for more members, and close without waiting for migrations
			.setProperty("hazelcast.wait.seconds.before.join", "0")
			.setProperty("hazelcast.graceful.shutdown.max.wait", "1");
		var network = config.getNetworkConfig();
		network.setPort(port).setPortAutoIncrement(false);
		network.getInterfaces().setEnabled(true).addInterface("127.0.0.1");
		var join = network.getJoin();
		join.getMulticastConfig().setEnabled(false);
		join.getAutoDetectionConfig().setEnabled(false);
		join.getTcpIpConfig().setEnabled(true).setMembers(members);
		return config;
	}

	private static Vertx startNode(HazelcastClusterManager clusterManager) {
		var options = new VertxOptions().setEventBusOptions(new EventBusOptions().setHost("127.0.0.1").setPort(0));
		return Vertx.builder()
			.with(options)
			.withClusterManager(clusterManager)
			.rxBuildClustered()
			.blockingGet();
	}

	public static final class Opaque {

		public final int value;

		public Opaque(int value) {
			this.value = value;
		}
	}

	@ServiceClass
	public interface SameNode {

		@ServiceMethod(timeout = 5)
		Single<Opaque> echo(Opaque value);

		@ServiceMethod(timeout = 5)
		Flowable<Opaque> echoAll(Opaque value);
	}

	public static final class SameNodeImpl implements SameNode {

		@Override
		public Single<Opaque> echo(Opaque value) {
			return Single.just(value);
		}

		@Override
		public Flowable<Opaque> echoAll(Opaque value) {
			return Flowable.just(value);
		}
	}

	@ServiceClass
	public interface UnencodableResult {

		@ServiceMethod(timeout = 5)
		Single<Object> value();
	}

	@ServiceClass
	public interface UnencodableArgument {

		@ServiceMethod(timeout = 5)
		Single<String> describe(Object value);
	}

	@ServiceClass
	public interface UnencodableItem {

		@ServiceMethod(timeout = 5)
		Flowable<Object> values();
	}
}
