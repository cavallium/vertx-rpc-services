package it.cavallium.vertx.rpcservice;

import static it.cavallium.vertx.rpcservice.ServiceUtils.getMethodEventBusAddress;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.exceptions.MissingBackpressureException;
import io.reactivex.rxjava3.functions.Action;
import io.reactivex.rxjava3.functions.Consumer;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.Handler;
import io.vertx.core.eventbus.MessageConsumerOptions;
import io.vertx.rxjava3.core.Context;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.eventbus.Message;
import io.vertx.rxjava3.core.eventbus.MessageConsumer;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException.Kind;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

public class ServiceServer<T> implements RxCloseable {

	private static final int FLOWABLE_ITEM_BATCH_SIZE = 128;

	private final Vertx vertx;
	private final boolean localOnly;
	private final boolean encodeEagerly;
	private final Context context;
	private final List<MessageConsumer<ServiceMethodRequest>> consumers;
	private final Set<ServerStreamState> activeStreams;
	private volatile boolean closing;
	private static final ServiceMethodReturnValue<?> EMPTY_RESULT = new ServiceMethodReturnValue<>(null);
	private static final Object[] NO_ARGUMENTS = new Object[0];
	private static final RuntimeException CALL_TIMEOUT_EXCEEDED = new CallTimeoutExceeded();

	public ServiceServer(Vertx vertx, T service, Class<? super T> serviceClass) {
		this(vertx, service, serviceClass, false);
	}

	public ServiceServer(Vertx vertx, T service, Class<? super T> serviceClass, boolean localOnly) {
		this.vertx = vertx;
		this.localOnly = localOnly;
		this.encodeEagerly = ServiceUtils.encodesEagerly(vertx, localOnly);
		this.activeStreams = ConcurrentHashMap.newKeySet();
		this.context = vertx.getOrCreateContext();
		ServiceUtils.registerCodecs(vertx);

		var methods = ServiceUtils.serviceMethods(serviceClass);
		// Validate every method before registering anything
		var handlers = methods.stream().map(method -> createRequestHandler(service, method)).toList();
		var consumers = new ArrayList<MessageConsumer<ServiceMethodRequest>>(methods.size());
		for (int i = 0; i < methods.size(); i++) {
			var consumerOptions = new MessageConsumerOptions()
				.setAddress(getMethodEventBusAddress(serviceClass, methods.get(i)))
				.setLocalOnly(localOnly);
			consumers.add(vertx.eventBus().consumer(consumerOptions, handlers.get(i)));
		}
		this.consumers = List.copyOf(consumers);
	}

	/**
	 * The event bus addresses of the methods of a service interface: {@code t_service_{SimpleName}#{methodName}}.
	 */
	public static List<String> eventBusAddresses(Class<?> serviceClass) {
		return ServiceUtils.serviceMethods(serviceClass)
			.stream()
			.map(method -> getMethodEventBusAddress(serviceClass, method))
			.toList();
	}

	private Handler<Message<ServiceMethodRequest>> createRequestHandler(T service, Method method) {
		MethodHandle mh;
		try {
			mh = MethodHandles.publicLookup().unreflect(method).bindTo(service);
		} catch (IllegalAccessException e) {
			throw new IllegalArgumentException("Service method \"" + method + "\" is not accessible", e);
		}
		var parameterTypes = method.getGenericParameterTypes();
		var arity = ReturnArity.of(method);
		var streamTimeouts = StreamTimeouts.of(method, method.getAnnotation(ServiceMethod.class), arity);
		var timeoutMs = ServiceUtils.getMethodTimeoutSeconds(method) * 1000L;
		return msg -> {
			Object[] arguments;
			try {
				var received = Objects.requireNonNullElse(msg.body().arguments(), NO_ARGUMENTS);
				if (received.length != parameterTypes.length) {
					msg.fail(400, "Service method \"" + method + "\" takes " + parameterTypes.length
						+ " arguments, the client sent " + received.length);
					return;
				}
				arguments = new Object[received.length];
				for (int i = 0; i < received.length; i++) {
					arguments[i] = ServiceUtils.fromWire(received[i], parameterTypes[i]);
				}
			} catch (Throwable e) {
				msg.fail(400, formatError(e));
				return;
			}
			if (arity == ReturnArity.FLOWABLE && closing) {
				// Before invoking: the stream would be rejected anyway, see openFlowableStream()
				msg.fail(ServiceUnavailableException.FAILURE_CODE, "Service is closed");
				return;
			}
			try {
				var result = mh.invokeWithArguments(arguments);
				if (result == null) {
					msg.fail(500, "Service method \"" + method + "\" returned null");
					return;
				}
				// Unary work is bounded like the client's wait for it, and disposed when it is exceeded
				switch (arity) {
					case COMPLETABLE -> ((Completable) result)
						.timeout(timeoutMs, MILLISECONDS, Completable.error(CALL_TIMEOUT_EXCEEDED))
						.subscribe(getEmptyReplyHandler(msg), getErrorHandler(msg));
					case FLOWABLE -> openFlowableStream(msg, (Flowable<?>) result, timeoutMs, streamTimeouts);
					case MAYBE -> ((Maybe<?>) result)
						.timeout(timeoutMs, MILLISECONDS, Maybe.error(CALL_TIMEOUT_EXCEEDED))
						.subscribe(getReplyHandler(msg), getErrorHandler(msg), getEmptyReplyHandler(msg));
					case SINGLE -> ((Single<?>) result)
						.timeout(timeoutMs, MILLISECONDS, Single.error(CALL_TIMEOUT_EXCEEDED))
						.subscribe(getReplyHandler(msg), getErrorHandler(msg));
				}
			} catch (Throwable e) {
				msg.fail(500, formatError(e));
			}
		};
	}

	private void openFlowableStream(Message<ServiceMethodRequest> msg,
		Flowable<?> source,
		long registrationTimeoutMs,
		@Nullable StreamTimeouts streamTimeouts) {
		var controlAddress = ServiceUtils.newStreamAddress("c.");
		var state = new ServerStreamState(controlAddress, registrationTimeoutMs, streamTimeouts);
		activeStreams.add(state);
		// Added before reading closing, which rxClose() sets before its snapshot: either it sees the stream or the
		// stream sees closing
		if (closing) {
			activeStreams.remove(state);
			msg.fail(ServiceUnavailableException.FAILURE_CODE, "Service is closed");
			return;
		}
		state.open(source, msg);
	}

	private @NotNull Consumer<Object> getReplyHandler(Message<ServiceMethodRequest> msg) {
		return ok -> {
			Object value;
			try {
				value = encodeEagerly ? ServiceUtils.toWire(ok) : ok;
			} catch (RuntimeException encodeFailure) {
				msg.fail(500, formatError(encodeFailure));
				return;
			}
			msg.reply(new ServiceMethodReturnValue<>(value));
		};
	}

	private static @NotNull Consumer<Throwable> getErrorHandler(Message<ServiceMethodRequest> msg) {
		return err -> {
			if (err == CALL_TIMEOUT_EXCEEDED) {
				msg.fail(ServiceTimeoutException.FAILURE_CODE, err.getMessage());
			} else {
				msg.fail(500, formatError(err));
			}
		};
	}

	/**
	 * Tells the limit of a unary call from a {@code TimeoutException} of the service method, which is a failure of the
	 * method like any other.
	 */
	private static final class CallTimeoutExceeded extends RuntimeException {

		private CallTimeoutExceeded() {
			super("Service method exceeded its timeout", null, false, false);
		}
	}

	private static @NotNull Action getEmptyReplyHandler(Message<ServiceMethodRequest> msg) {
		return () -> msg.reply(EMPTY_RESULT);
	}

	static String formatError(Throwable e) {
		var sw = new StringWriter();
		e.printStackTrace(new PrintWriter(sw));
		return sw.toString();
	}

	/**
	 * How long a shutdown waits for the registration of a stream whose client has its control address but has not
	 * registered yet, to answer it with the shutdown error instead of leaving it to fail with {@code NO_HANDLERS}.
	 */
	private static final long SHUTDOWN_REGISTRATION_GRACE_MS = 2_000L;

	/**
	 * Unregisters the service, then terminates its open streams with an error. A stream whose client has not
	 * registered yet gets the error with its registration, which the close waits for, up to two seconds.
	 */
	@Override
	public Completable rxClose() {
		return Completable.defer(() -> {
			closing = true;
			// Unregister first: a stream opened while the consumers are still registered is in the snapshot below.
			// Behind the requests queued on the consumers' context, which unregistering would discard
			return Completable.create(queuedRequests -> context.runOnContext(ignored -> queuedRequests.onComplete()))
				.andThen(Flowable.fromIterable(consumers).flatMapCompletable(MessageConsumer::unregister))
				.andThen(Completable.defer(() -> Flowable.fromIterable(List.copyOf(activeStreams))
					.flatMapCompletable(stream -> stream.closeAsync(true))));
		});
	}

	private final class ServerStreamState implements Subscriber<Object> {

		private final String controlAddress;
		private final DeliveryOptions streamDeliveryOptions;
		private final long registrationTimeoutMs;
		private final StreamTimeouts.@Nullable Clock clock;
		private final AtomicReference<Subscription> upstream;
		private final AtomicLong requested;
		private final AtomicLong pendingRequested;
		private final AtomicBoolean closed;
		private final Object terminalLock;
		private volatile MessageConsumer<ServiceStreamControl> controlConsumer;
		private String responseAddress;
		private ServiceStreamMessage<?> pendingTerminal;
		private ArrayList<Object> pendingItems;
		private Thread batchingRequestThread;
		private boolean terminal;
		private boolean batchingRequestFirstItemSent;
		private int batchingRequestDepth;
		private volatile long registrationTimerId;
		private volatile long terminalCloseTimerId;
		// Completed once a stream that awaited its registration at shutdown can be closed
		private final CompletableSubject shutdownTerminalSettled = CompletableSubject.create();

		private ServerStreamState(String controlAddress,
			long registrationTimeoutMs,
			@Nullable StreamTimeouts streamTimeouts) {
			this.controlAddress = controlAddress;
			this.streamDeliveryOptions = new DeliveryOptions().setLocalOnly(localOnly);
			this.registrationTimeoutMs = registrationTimeoutMs;
			this.upstream = new AtomicReference<>();
			this.requested = new AtomicLong();
			this.pendingRequested = new AtomicLong();
			this.closed = new AtomicBoolean();
			this.terminalLock = new Object();
			this.registrationTimerId = -1L;
			this.terminalCloseTimerId = -1L;
			this.clock = streamTimeouts == null
				? null
				: new StreamTimeouts.Clock(vertx, streamTimeouts, () -> requested.get(), this::onStreamTimeout);
		}

		private void open(Flowable<?> source, Message<ServiceMethodRequest> initialMessage) {
			var consumerOptions = new MessageConsumerOptions()
				.setAddress(controlAddress)
				.setLocalOnly(localOnly);
			controlConsumer = vertx.eventBus().consumer(consumerOptions, this::handleControl);
			controlConsumer.completion().subscribe(() -> {
				// Terminal already only when a shutdown stored its error while the consumer was registering
				if (closed.get() || isTerminal()) {
					close();
					controlConsumer.unregister().subscribe(() -> {
					}, ignored -> {
					});
					initialMessage.fail(ServiceUnavailableException.FAILURE_CODE, "Flowable stream is closed");
					return;
				}
				try {
					startRegistrationTimeout();
					source.subscribe(this);
					if (clock != null) {
						clock.start();
					}
					initialMessage.reply(new ServiceMethodReturnValue<>(controlAddress));
				} catch (Throwable err) {
					close();
					initialMessage.fail(500, formatError(err));
				}
			}, err -> {
				close();
				initialMessage.fail(500, formatError(err));
			});
		}

		private void handleControl(Message<ServiceStreamControl> msg) {
			var control = msg.body();
			if (closed.get()) {
				// A registration that a shutdown stopped waiting for, or one already queued when the stream closed
				msg.fail(closing ? ServiceUnavailableException.FAILURE_CODE : 410, "Flowable stream is closed");
				return;
			}
			if (control.cancel()) {
				// The client retains its response consumer until this acknowledgement. Close
				// first so every NEXT/terminal message already in flight is ordered before the
				// acknowledgement, then let the client unregister without a discard race.
				closeAsync(false).subscribe(
					() -> msg.reply(Boolean.TRUE),
					err -> msg.fail(500, formatError(err))
				);
				return;
			}
			if (control.request() < 0L) {
				msg.fail(400, "Flowable stream request amount must not be negative");
				failStream(new IllegalArgumentException("Flowable stream request amount must not be negative"));
				return;
			}
			ServiceStreamMessage<?> terminalToSend;
			String terminalAddress;
			try {
				if (control.responseAddress() != null) {
					terminalToSend = registerResponseAddress(control.responseAddress());
				} else if (!hasResponseAddress()) {
					msg.fail(400, "Flowable stream response address is missing");
					close();
					return;
				} else {
					terminalToSend = null;
				}
				terminalAddress = getResponseAddress();
			} catch (Throwable err) {
				msg.fail(400, formatError(err));
				failStream(err);
				return;
			}
			// Acknowledge before requesting: a synchronous source runs inside requestUpstream(), and its emissions
			// must not delay the acknowledgement past the client's send timeout
			var demand = terminalToSend == null && !isTerminal() ? control.request() : 0L;
			msg.reply(Boolean.TRUE);
			if (demand > 0L) {
				try {
					requestUpstream(demand);
				} catch (Throwable err) {
					failStream(err);
				}
			}
			if (terminalToSend != null) {
				sendTerminalAndClose(terminalAddress, terminalToSend);
				shutdownTerminalSettled.onComplete();
			}
		}

		private ServiceStreamMessage<?> registerResponseAddress(String newResponseAddress) {
			if (newResponseAddress.isBlank()) {
				throw new IllegalArgumentException("Flowable stream response address is blank");
			}
			ServiceStreamMessage<?> terminalToSend;
			synchronized (terminalLock) {
				if (responseAddress == null) {
					responseAddress = newResponseAddress;
				} else if (!responseAddress.equals(newResponseAddress)) {
					throw new IllegalStateException("Flowable stream response address changed");
				}
				terminalToSend = pendingTerminal;
				pendingTerminal = null;
			}
			clearRegistrationTimeout();
			return terminalToSend;
		}

		private boolean hasResponseAddress() {
			synchronized (terminalLock) {
				return responseAddress != null;
			}
		}

		private void requestUpstream(long n) {
			StreamTimeouts.Clock.addDemand(requested, n, clock);
			var subscription = upstream.get();
			if (subscription != null) {
				requestFromSubscription(subscription, n);
				return;
			}
			StreamTimeouts.Clock.addDemand(pendingRequested, n, null);
			subscription = upstream.get();
			if (subscription != null) {
				var pending = pendingRequested.getAndSet(0L);
				if (pending > 0L) {
					requestFromSubscription(subscription, pending);
				}
			}
		}

		@Override
		public void onSubscribe(Subscription subscription) {
			if (!upstream.compareAndSet(null, subscription)) {
				subscription.cancel();
				return;
			}
			// Terminal already when a shutdown stored its error before the source was subscribed
			if (closed.get() || isTerminal()) {
				subscription.cancel();
				return;
			}
			var pending = pendingRequested.getAndSet(0L);
			if (pending > 0L) {
				requestFromSubscription(subscription, pending);
			}
		}

		@Override
		public void onNext(Object item) {
			if (clock != null) {
				clock.signal();
			}
			if (encodeEagerly) {
				try {
					item = ServiceUtils.toWire(item);
				} catch (RuntimeException encodeFailure) {
					failStream(encodeFailure);
					return;
				}
			}
			Throwable failure = null;
			synchronized (terminalLock) {
				if (closed.get() || terminal) {
					return;
				}
				if (responseAddress == null) {
					failure = new MissingBackpressureException("Remote Flowable emitted before the client registered a response address");
				} else if (!ServiceUtils.tryTakeOne(requested)) {
					failure = new MissingBackpressureException("Remote Flowable emitted more items than requested");
				} else if (!isBatchingRequestThread()) {
					flushPendingItemsLocked();
					sendStreamMessageLocked(responseAddress, ServiceStreamMessage.next(item));
				} else if (!batchingRequestFirstItemSent) {
					batchingRequestFirstItemSent = true;
					sendStreamMessageLocked(responseAddress, ServiceStreamMessage.next(item));
				} else {
					if (pendingItems == null) {
						pendingItems = new ArrayList<>(Math.min(FLOWABLE_ITEM_BATCH_SIZE, 16));
					}
					pendingItems.add(item);
					if (pendingItems.size() >= FLOWABLE_ITEM_BATCH_SIZE) {
						flushPendingItemsLocked();
					}
				}
			}
			if (failure != null) {
				failStream(failure);
			}
		}

		@Override
		public void onError(Throwable err) {
			sendOrStoreTerminal(ServiceStreamMessage.error(500, formatError(err)));
		}

		@Override
		public void onComplete() {
			sendOrStoreTerminal(ServiceStreamMessage.complete());
		}

		private String getResponseAddress() {
			synchronized (terminalLock) {
				return responseAddress;
			}
		}

		private boolean isTerminal() {
			synchronized (terminalLock) {
				return terminal;
			}
		}

		private void sendOrStoreTerminal(ServiceStreamMessage<?> terminalMessage) {
			boolean scheduleClose;
			synchronized (terminalLock) {
				if (terminal || closed.get()) {
					return;
				}
				terminal = true;
				if (responseAddress == null) {
					pendingTerminal = terminalMessage;
					scheduleClose = false;
				} else {
					flushPendingItemsLocked();
					sendStreamMessageLocked(responseAddress, terminalMessage);
					scheduleClose = true;
				}
			}
			stopClock();
			if (scheduleClose) {
				scheduleTerminalClose();
			}
		}

		private void sendTerminalAndClose(String targetAddress, ServiceStreamMessage<?> terminalMessage) {
			vertx.eventBus().send(targetAddress, terminalMessage, streamDeliveryOptions);
			scheduleTerminalClose();
		}

		private void flushPendingItemsLocked() {
			if (pendingItems == null) {
				return;
			}
			var items = pendingItems;
			pendingItems = null;
			var message = items.size() == 1
				? ServiceStreamMessage.next(items.getFirst())
				: ServiceStreamMessage.nextBatch(items);
			sendStreamMessageLocked(responseAddress, message);
		}

		private void sendStreamMessageLocked(String targetAddress, ServiceStreamMessage<?> message) {
			vertx.eventBus().send(targetAddress, message, streamDeliveryOptions);
		}

		private void requestFromSubscription(Subscription subscription, long n) {
			var batching = beginBatchingRequest();
			try {
				subscription.request(n);
			} finally {
				endBatchingRequest(batching);
			}
		}

		private boolean beginBatchingRequest() {
			synchronized (terminalLock) {
				var currentThread = Thread.currentThread();
				if (batchingRequestDepth == 0) {
					batchingRequestThread = currentThread;
					batchingRequestFirstItemSent = false;
					batchingRequestDepth = 1;
					return true;
				}
				if (batchingRequestThread == currentThread) {
					batchingRequestDepth++;
					return true;
				}
				return false;
			}
		}

		private void endBatchingRequest(boolean batching) {
			if (!batching) {
				return;
			}
			synchronized (terminalLock) {
				batchingRequestDepth--;
				if (batchingRequestDepth == 0) {
					flushPendingItemsLocked();
					batchingRequestThread = null;
					batchingRequestFirstItemSent = false;
				}
			}
		}

		private boolean isBatchingRequestThread() {
			return batchingRequestDepth > 0 && batchingRequestThread == Thread.currentThread();
		}

		private void onStreamTimeout(Kind kind) {
			failStream(ServiceStreamMessage.error(ServiceTimeoutException.FAILURE_CODE, kind.name()));
		}

		private void failStream(Throwable err) {
			failStream(ServiceStreamMessage.error(500, formatError(err)));
		}

		private void failStream(ServiceStreamMessage<?> errorMessage) {
			var subscription = upstream.get();
			if (subscription != null) {
				subscription.cancel();
			}
			sendOrStoreTerminal(errorMessage);
		}

		private void stopClock() {
			if (clock != null) {
				clock.stop();
			}
		}

		private void startRegistrationTimeout() {
			var timerId = vertx.setTimer(registrationTimeoutMs, ignored -> {
				synchronized (terminalLock) {
					if (responseAddress != null || closed.get()) {
						return;
					}
				}
				close();
			});
			registrationTimerId = timerId;
			// Pairs with closeState(), which sets closed before reading the timer id
			if (closed.get()) {
				vertx.cancelTimer(timerId);
			}
		}

		private void clearRegistrationTimeout() {
			var timerId = registrationTimerId;
			if (timerId != -1L) {
				registrationTimerId = -1L;
				vertx.cancelTimer(timerId);
			}
		}

		private void scheduleTerminalClose() {
			if (terminalCloseTimerId != -1L || closed.get()) {
				return;
			}
			var timerId = vertx.setTimer(1000L, ignored -> close());
			terminalCloseTimerId = timerId;
			// Pairs with closeState(), which sets closed before reading the timer id
			if (closed.get()) {
				vertx.cancelTimer(timerId);
			}
		}

		private void clearTerminalCloseTimeout() {
			var timerId = terminalCloseTimerId;
			if (timerId != -1L) {
				terminalCloseTimerId = -1L;
				vertx.cancelTimer(timerId);
			}
		}

		private void close() {
			closeAsync(false).subscribe(() -> {
			}, ignored -> {
			});
		}

		private Completable closeAsync(boolean notifyClient) {
			if (notifyClient && storeShutdownTerminalUntilRegistered()) {
				// Closing now would make the registration fail with NO_HANDLERS
				var registrationGrace = Math.min(registrationTimeoutMs, SHUTDOWN_REGISTRATION_GRACE_MS);
				return shutdownTerminalSettled
					.timeout(registrationGrace, MILLISECONDS)
					.onErrorComplete()
					.andThen(Completable.defer(() -> closeAsync(false)));
			}
			if (notifyClient) {
				sendShutdownTerminal();
			}
			var consumer = closeState();
			if (consumer != null && consumer.isRegistered()) {
				return consumer.unregister().onErrorComplete();
			}
			return Completable.complete();
		}

		/**
		 * Stores the shutdown error for a stream whose client has not registered yet, unless it already has its own
		 * terminal waiting. Returns whether the stream awaits its registration.
		 */
		private boolean storeShutdownTerminalUntilRegistered() {
			boolean stored;
			synchronized (terminalLock) {
				if (closed.get() || responseAddress != null) {
					return false;
				}
				stored = !terminal;
				if (stored) {
					terminal = true;
					pendingTerminal = ServiceStreamMessage.error(ServiceUnavailableException.FAILURE_CODE,
						"Flowable stream closed by service shutdown");
				}
			}
			if (stored) {
				stopClock();
				var subscription = upstream.get();
				if (subscription != null) {
					subscription.cancel();
				}
			}
			return true;
		}

		private void sendShutdownTerminal() {
			synchronized (terminalLock) {
				if (closed.get() || terminal || responseAddress == null) {
					return;
				}
				terminal = true;
				flushPendingItemsLocked();
				sendStreamMessageLocked(responseAddress,
					ServiceStreamMessage.error(ServiceUnavailableException.FAILURE_CODE,
						"Flowable stream closed by service shutdown"));
			}
		}

		private MessageConsumer<ServiceStreamControl> closeState() {
			if (!closed.compareAndSet(false, true)) {
				return null;
			}
			stopClock();
			clearRegistrationTimeout();
			clearTerminalCloseTimeout();
			synchronized (terminalLock) {
				pendingItems = null;
			}
			var subscription = upstream.getAndSet(null);
			if (subscription != null) {
				subscription.cancel();
			}
			activeStreams.remove(this);
			shutdownTerminalSettled.onComplete();
			return controlConsumer;
		}
	}
}
