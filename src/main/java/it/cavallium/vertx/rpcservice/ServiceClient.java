package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.MessageConsumerOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.rxjava3.core.Context;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.eventbus.Message;
import io.vertx.rxjava3.core.eventbus.MessageConsumer;
import it.cavallium.vertx.rpcservice.ServiceTimeoutException.Kind;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jetbrains.annotations.Nullable;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

public class ServiceClient<T> {

	// How Vert.x answers a request that reached a consumer it could not deliver to, see mapReplyException
	private static final String DISCARDED_REQUEST_PREFIX = "Discarded the request";
	private static final long FLOWABLE_REMOTE_WINDOW = 128L;
	// Marks the local message that queues a failed demand on the response consumer, behind what it already received
	private static final String DEMAND_FAILURE_HEADER = "rpc-demand-failure";

	private final Vertx vertx;
	private final boolean localOnly;
	private final boolean encodeEagerly;
	private final T instance;

	private record MethodData(String address, Type returnType, ReturnArity arity, DeliveryOptions deliveryOptions,
		@Nullable StreamTimeouts streamTimeouts) {}

	public ServiceClient(Vertx vertx, Class<T> serviceClass) {
		this(vertx, serviceClass, false);
	}

	@SuppressWarnings("unchecked")
	public ServiceClient(Vertx vertx, Class<T> serviceClass, boolean localOnly) {
		this.vertx = vertx;
		this.localOnly = localOnly;
		this.encodeEagerly = ServiceUtils.encodesEagerly(vertx, localOnly);
		ServiceUtils.registerCodecs(vertx);

		var methodData = new HashMap<Method, MethodData>();
		for (var method : ServiceUtils.serviceMethods(serviceClass)) {
			methodData.put(method, processMethod(serviceClass, method));
		}
		// The interface's own loader: the library's may not see it
		this.instance = (T) Proxy.newProxyInstance(serviceClass.getClassLoader(),
			new Class[]{serviceClass},
			new DynamicInvocationHandler(serviceClass, methodData)
		);
	}

	private MethodData processMethod(Class<T> serviceClass, Method method) {
		var address = ServiceUtils.getMethodEventBusAddress(serviceClass, method);
		var arity = ReturnArity.of(method);
		var deliveryOptions = new DeliveryOptions()
			.setLocalOnly(localOnly)
			.setSendTimeout(ServiceUtils.getMethodTimeoutSeconds(method) * 1000L);
		var streamTimeouts = StreamTimeouts.of(method, method.getAnnotation(ServiceMethod.class), arity);
		if (arity == ReturnArity.COMPLETABLE) {
			return new MethodData(address, null, arity, deliveryOptions, null);
		}
		if (!(method.getGenericReturnType() instanceof ParameterizedType parameterizedType)) {
			throw new UnsupportedOperationException("Method return type is not valid for method \"" + method
				+ "\", it should be Single<?>, Maybe<?>, or Flowable<?> with a valid type parameter");
		}
		return new MethodData(address, parameterizedType.getActualTypeArguments()[0], arity, deliveryOptions,
			streamTimeouts);
	}

	private static Throwable mapReplyException(Throwable err) {
		if (err instanceof ReplyException re) {
			if (re.failureType() == ReplyFailure.RECIPIENT_FAILURE
				&& re.failureCode() == ServiceUnavailableException.FAILURE_CODE) {
				return new ServiceUnavailableException(re.getMessage());
			}
			if (re.failureType() == ReplyFailure.RECIPIENT_FAILURE
				&& re.failureCode() == ServiceTimeoutException.FAILURE_CODE) {
				// The service's timer has the limit of the client's and can answer first: the caller sees one timeout
				return new RemoteServiceException(new ReplyException(ReplyFailure.TIMEOUT, re.getMessage()));
			}
			if (re.failureType() == ReplyFailure.TIMEOUT
				&& String.valueOf(re.getMessage()).startsWith(DISCARDED_REQUEST_PREFIX)) {
				// A consumer that was unregistering or full refused it at once: no time passed and the method never ran
				return new ServiceUnavailableException(re.getMessage());
			}
			return new RemoteServiceException(re);
		}
		return err;
	}

	private static <U> Single<U> mapReplyExceptionSingle(Throwable err) {
		return Single.error(mapReplyException(err));
	}

	private class DynamicInvocationHandler implements InvocationHandler {

		private final Class<T> serviceClass;
		private final Map<Method, MethodData> methodDataMap;

		public DynamicInvocationHandler(Class<T> serviceClass, Map<Method, MethodData> methodDataMap) {
			this.serviceClass = serviceClass;
			this.methodDataMap = methodDataMap;
		}

		@SuppressWarnings("ReactiveStreamsUnusedPublisher")
		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			if (method.getDeclaringClass() == Object.class) {
				return switch (method.getName()) {
					case "equals" -> proxy == args[0];
					case "hashCode" -> System.identityHashCode(proxy);
					case "toString" -> "ServiceClient proxy of " + serviceClass.getName();
					default -> throw new UnsupportedOperationException("Method \"" + method + "\" is not supported");
				};
			}
			var methodData = methodDataMap.get(method);
			if (methodData == null) {
				if (method.isDefault()) {
					return InvocationHandler.invokeDefault(proxy, method, args);
				}
				throw new UnsupportedOperationException("Method \"" + method + "\" is not annotated with @ServiceMethod!");
			}
			var deliveryOptions = methodData.deliveryOptions();
			var address = methodData.address();
			var returnType = methodData.returnType();
			// Encoded on subscription, like the request itself, so the sent arguments are the ones at subscription time
			var errorMappedSingle = Single.defer(() -> vertx.eventBus()
					.<ServiceMethodReturnValue<?>>rxRequest(address, newRequest(args), deliveryOptions))
				.onErrorResumeNext(ServiceClient::mapReplyExceptionSingle);

			return switch (methodData.arity) {
				case COMPLETABLE -> errorMappedSingle.ignoreElement();
				case FLOWABLE -> Flowable.defer(() ->
					new RemoteFlowable<>(address, newRequest(args), deliveryOptions, returnType, methodData.streamTimeouts()));
				case MAYBE -> errorMappedSingle.mapOptional(msg -> {
					var value = msg.body().value();
					return Optional.ofNullable(ServiceUtils.fromWire(value, returnType));
				});
				case SINGLE -> errorMappedSingle.map(msg -> {
					var value = msg.body().value();
					return Objects.requireNonNull(ServiceUtils.fromWire(value, returnType));
				});
			};
		}

		private ServiceMethodRequest newRequest(Object[] args) {
			return new ServiceMethodRequest(encodeEagerly && args != null
				? Arrays.stream(args).map(ServiceUtils::toWire).toArray()
				: args);
		}
	}

	private final class RemoteFlowable<R> extends Flowable<R> {

		private final String address;
		private final ServiceMethodRequest request;
		private final DeliveryOptions deliveryOptions;
		private final Type itemType;
		private final @Nullable StreamTimeouts streamTimeouts;

		private RemoteFlowable(String address,
			ServiceMethodRequest request,
			DeliveryOptions deliveryOptions,
			Type itemType,
			@Nullable StreamTimeouts streamTimeouts) {
			this.address = address;
			this.request = request;
			this.deliveryOptions = deliveryOptions;
			this.itemType = itemType;
			this.streamTimeouts = streamTimeouts;
		}

		@Override
		protected void subscribeActual(Subscriber<? super R> subscriber) {
			var subscription = new RemoteFlowableSubscription<>(subscriber,
				address,
				request,
				deliveryOptions,
				itemType,
				streamTimeouts
			);
			subscriber.onSubscribe(subscription);
			subscription.open();
		}
	}

	private final class RemoteFlowableSubscription<R> implements Subscription {

		private final Subscriber<? super R> downstream;
		private final String address;
		private final ServiceMethodRequest request;
		private final DeliveryOptions deliveryOptions;
		private final Type itemType;
		private final @Nullable StreamTimeouts streamTimeouts;
		private final StreamTimeouts.@Nullable Clock clock;
		private final String responseAddress;
		private final AtomicLong requested;
		private final AtomicLong remoteOutstanding;
		private final AtomicInteger drainWip;
		private final AtomicBoolean cancelled;
		private final AtomicBoolean terminated;
		private final AtomicBoolean cancelSent;
		private final AtomicBoolean responseAddressSent;
		private final AtomicReference<String> controlAddress;
		private final AtomicReference<Throwable> demandFailure;
		private final AtomicBoolean demandFailureQueued;
		private volatile MessageConsumer<ServiceStreamMessage> responseConsumer;
		private volatile Context context;
		// Confined to the context: an error from outside waits for the delivery in progress, which a virtual thread
		// can suspend while the context runs other tasks
		private boolean delivering;
		private Throwable deferredError;
		private boolean unregisterAfterDelivery;

		private RemoteFlowableSubscription(Subscriber<? super R> downstream,
			String address,
			ServiceMethodRequest request,
			DeliveryOptions deliveryOptions,
			Type itemType,
			@Nullable StreamTimeouts streamTimeouts) {
			this.downstream = downstream;
			this.address = address;
			this.request = request;
			this.deliveryOptions = deliveryOptions;
			this.itemType = itemType;
			this.streamTimeouts = streamTimeouts;
			this.responseAddress = ServiceUtils.newStreamAddress("r.");
			this.requested = new AtomicLong();
			this.remoteOutstanding = new AtomicLong();
			this.drainWip = new AtomicInteger();
			this.cancelled = new AtomicBoolean();
			this.terminated = new AtomicBoolean();
			this.cancelSent = new AtomicBoolean();
			this.responseAddressSent = new AtomicBoolean();
			this.controlAddress = new AtomicReference<>();
			this.demandFailure = new AtomicReference<>();
			this.demandFailureQueued = new AtomicBoolean();
			this.clock = streamTimeouts == null
				? null
				: new StreamTimeouts.Clock(vertx, streamTimeouts, () -> requested.get(), this::onTimeout);
		}

		@Override
		public void request(long n) {
			if (n <= 0L) {
				terminateFromOutside(new IllegalArgumentException("Flowable request amount must be positive"));
				return;
			}
			StreamTimeouts.Clock.addDemand(requested, n, clock);
			drainRemoteDemand();
		}

		@Override
		public void cancel() {
			if (cancelled.compareAndSet(false, true)) {
				terminated.set(true);
				stopClock();
				settleCancellation();
			}
		}

		private void open() {
			if (cancelled.get()) {
				return;
			}
			// The response consumer and the clock timer must share a context, so that a timeout is serialized with
			// the onNext calls and the time spent inside them is not counted. It must belong to the client's Vertx:
			// the event bus and the timers would otherwise run on a new context of it, not on the current one
			var ctx = vertx.getOrCreateContext();
			var current = Vertx.currentContext();
			if (current != null && current.getDelegate() == ctx.getDelegate()) {
				openOnContext();
			} else {
				ctx.runOnContext(ignored -> openOnContext());
			}
		}

		private void openOnContext() {
			if (cancelled.get()) {
				return;
			}
			context = Vertx.currentContext();
			var consumerOptions = new MessageConsumerOptions()
				.setAddress(responseAddress)
				.setLocalOnly(localOnly);
			responseConsumer = vertx.eventBus().consumer(consumerOptions, this::handleStreamMessage);
			responseConsumer.completion()
				.subscribe(this::openRemoteStream, err -> terminateWithError(err, false));
			if (clock != null) {
				clock.start();
			}
		}

		private void openRemoteStream() {
			if (cancelled.get()) {
				unregisterResponseConsumer();
				return;
			}
			vertx.eventBus()
				.<ServiceMethodReturnValue<?>>request(address, request, deliveryOptions)
				.onErrorResumeNext(ServiceClient::mapReplyExceptionSingle)
				.subscribe(msg -> {
					Object value;
					try {
						value = ServiceUtils.fromWire(msg.body().value(), String.class);
					} catch (RuntimeException decodeFailure) {
						terminateWithError(decodeFailure, false);
						return;
					}
					if (!(value instanceof String streamControlAddress) || streamControlAddress.isBlank()) {
						terminateWithError(new IllegalStateException("Remote Flowable stream did not return a control address"), false);
						return;
					}
					controlAddress.set(streamControlAddress);
					if (cancelled.get()) {
						settleCancellation();
						return;
					}
					drainRemoteDemand();
				}, err -> terminateWithError(err, false));
		}

		private void handleStreamMessage(Message<ServiceStreamMessage> message) {
			delivering = true;
			try {
				deliver(message);
			} finally {
				delivering = false;
				if (unregisterAfterDelivery) {
					unregisterAfterDelivery = false;
					// Behind the messages still queued, which a cancelled stream drops without suspending
					context.runOnContext(unused -> unregisterResponseConsumer());
				}
				var err = deferredError;
				deferredError = null;
				if (err == null && clock != null && clock.streamExpired()) {
					err = timeoutError(Kind.STREAM, false);
				}
				if (err != null) {
					terminateWithError(err, true);
				}
			}
		}

		@SuppressWarnings("unchecked")
		private void deliver(Message<ServiceStreamMessage> message) {
			if (message.headers().contains(DEMAND_FAILURE_HEADER)) {
				// The last message this consumer can receive: an unregistration put off for it can happen now
				demandFailureQueued.set(false);
				if (cancelled.get() || terminated.get()) {
					unregisterResponseConsumer();
				} else {
					terminateWithError(demandFailure.get(), true);
				}
				return;
			}
			if (cancelled.get() || terminated.get()) {
				return;
			}
			var body = message.body();
			switch (body.kind()) {
				case NEXT -> {
					if (clock != null) {
						clock.delivering();
					}
					if (!handleNextValue(body.value())) {
						return;
					}
					if (clock != null) {
						clock.signal();
					}
					drainRemoteDemand();
				}
				case NEXT_BATCH -> {
					if (!(body.value() instanceof List<?> values)) {
						terminateWithError(new IllegalStateException("Remote Flowable batch payload is invalid"), true);
						return;
					}
					if (clock != null) {
						clock.delivering();
					}
					for (var value : values) {
						// An expired stream limit fails the stream as soon as this delivery ends
						if (!handleNextValue(value) || (clock != null && clock.streamExpired())) {
							return;
						}
					}
					if (clock != null) {
						clock.signal();
					}
					drainRemoteDemand();
				}
				case COMPLETE -> {
					if (terminated.compareAndSet(false, true)) {
						stopClock();
						unregisterResponseConsumer();
						if (!cancelled.get()) {
							downstream.onComplete();
						}
					}
				}
				case ERROR -> terminateWithError(remoteError(body), false);
			}
		}

		private RemoteServiceException remoteError(ServiceStreamMessage<?> body) {
			if (body.failureCode() == ServiceTimeoutException.FAILURE_CODE) {
				for (var kind : Kind.values()) {
					if (kind.name().equals(body.errorMessage())) {
						return timeoutError(kind, true);
					}
				}
			}
			if (body.failureCode() == ServiceUnavailableException.FAILURE_CODE) {
				return new ServiceUnavailableException(body.errorMessage());
			}
			return new RemoteServiceException(body.failureCode(), body.errorMessage());
		}

		private ServiceTimeoutException timeoutError(Kind kind, boolean detectedByService) {
			var message = "Remote Flowable " + address + " exceeded its "
				+ kind.name().toLowerCase(Locale.ROOT).replace('_', '-') + " timeout";
			return new ServiceTimeoutException(kind, detectedByService
				? message + " (detected by the service)"
				: message + " of " + streamTimeouts.millis(kind) + " ms");
		}

		private void onTimeout(Kind kind) {
			terminateWithError(timeoutError(kind, false), true);
		}

		private void stopClock() {
			if (clock != null) {
				clock.stop();
			}
		}

		@SuppressWarnings("unchecked")
		private boolean handleNextValue(Object encodedValue) {
			// Taking from requested first means a concurrent drain never sees the item gone from remoteOutstanding
			// while it is still counted in requested, which would make it ask the service for one item too many
			if (!ServiceUtils.tryTakeOne(requested) || !ServiceUtils.tryTakeOne(remoteOutstanding)) {
				terminateWithError(new IllegalStateException("Remote Flowable emitted more items than requested"), true);
				return false;
			}
			R value;
			try {
				value = (R) ServiceUtils.fromWire(encodedValue, itemType);
			} catch (Throwable err) {
				terminateWithError(err, true);
				return false;
			}
			try {
				downstream.onNext(value);
			} catch (Throwable err) {
				terminateWithError(err, true);
				return false;
			}
			return !cancelled.get() && !terminated.get();
		}

		private void drainRemoteDemand() {
			if (drainWip.getAndIncrement() != 0) {
				return;
			}
			var missed = 1;
			do {
				if (cancelled.get() || terminated.get()) {
					return;
				}
				var streamControlAddress = controlAddress.get();
				if (streamControlAddress == null) {
					missed = drainWip.addAndGet(-missed);
					continue;
				}
				var outstanding = remoteOutstanding.get();
				if (outstanding > FLOWABLE_REMOTE_WINDOW / 2L) {
					missed = drainWip.addAndGet(-missed);
					continue;
				}
				var capacity = FLOWABLE_REMOTE_WINDOW - outstanding;
				var requestedNow = requested.get();
				var demand = requestedNow == Long.MAX_VALUE ? Long.MAX_VALUE : requestedNow - outstanding;
				if (demand <= 0L) {
					// Registering inside the serialized drain orders it before any later demand message, which
					// carries no response address and would be rejected by the service if it arrived first
					sendRegistrationIfNeeded(streamControlAddress);
					missed = drainWip.addAndGet(-missed);
					continue;
				}
				var batch = Math.min(demand, capacity);
				if (remoteOutstanding.compareAndSet(outstanding, outstanding + batch)) {
					sendControlRequest(streamControlAddress, batch);
				}
				missed = drainWip.addAndGet(-missed);
			} while (missed != 0);
		}

		private void sendControlRequest(String streamControlAddress, long requestCount) {
			var addressForInitialRegistration = responseAddressSent.compareAndSet(false, true) ? responseAddress : null;
			sendControlRequest(streamControlAddress, addressForInitialRegistration, requestCount);
		}

		private void sendRegistrationIfNeeded(String streamControlAddress) {
			if (responseAddressSent.compareAndSet(false, true)) {
				sendControlRequest(streamControlAddress, responseAddress, 0L);
			}
		}

		private void sendControlRequest(String streamControlAddress, String responseAddressForControl, long requestCount) {
			var control = new ServiceStreamControl(responseAddressForControl, requestCount, false);
			vertx.eventBus()
				.<Boolean>request(streamControlAddress, control, deliveryOptions)
				.subscribe(ignored -> {
				}, err -> failDemand(mapReplyException(err)));
		}

		/**
		 * Fails the stream behind the messages the response consumer has already received, by queueing the failure on
		 * it: the service closes the control consumer soon after sending its terminal, so a demand can fail while that
		 * terminal and the last items still wait for a slow subscriber, and they must win.
		 */
		private void failDemand(Throwable err) {
			if (demandFailure.compareAndSet(null, err)) {
				demandFailureQueued.set(true);
				var options = new DeliveryOptions().setLocalOnly(true).addHeader(DEMAND_FAILURE_HEADER, "true");
				vertx.eventBus().send(responseAddress, null, options);
			}
		}

		private void settleCancellation() {
			var streamControlAddress = controlAddress.get();
			if (streamControlAddress == null) {
				// The server does not know the response address until the initial stream request
				// completes, so no stream message can target this consumer yet. If the request
				// completes later, openRemoteStream() will send the cancellation then.
				unregisterResponseConsumer();
				return;
			}
			if (!cancelSent.compareAndSet(false, true)) {
				return;
			}
			var control = new ServiceStreamControl(null, 0L, true);
			// The answer comes on the canceller's context: go behind the messages still on their way to the consumer's
			vertx.eventBus().<Boolean>request(streamControlAddress, control, deliveryOptions)
				.subscribe(ignored -> context.runOnContext(unused -> unregisterBehindDelivery()),
					ignored -> context.runOnContext(unused -> unregisterBehindDelivery()));
		}

		private void unregisterBehindDelivery() {
			if (delivering) {
				// A suspended onNext lets this task overtake the messages queued behind that delivery
				unregisterAfterDelivery = true;
			} else {
				unregisterResponseConsumer();
			}
		}

		/**
		 * Terminates from a thread that may not be the response consumer's, where onNext may be running: the error is
		 * signalled on that context, serialized with onNext like the clock's timeouts.
		 */
		private void terminateFromOutside(Throwable err) {
			var currentContext = context;
			if (currentContext == null) {
				// Not open yet: nothing can be delivered concurrently
				terminateWithError(err, true);
			} else {
				currentContext.runOnContext(ignored -> {
					if (delivering) {
						// Keep the first error, as terminateWithError would
						if (deferredError == null) {
							deferredError = err;
						}
					} else {
						terminateWithError(err, true);
					}
				});
			}
		}

		private void terminateWithError(Throwable err, boolean cancelRemote) {
			if (terminated.compareAndSet(false, true)) {
				stopClock();
				var signalDownstream = !cancelled.get();
				if (cancelRemote) {
					cancelled.set(true);
					settleCancellation();
				} else {
					unregisterResponseConsumer();
				}
				if (signalDownstream) {
					downstream.onError(err);
				}
			}
		}

		private void unregisterResponseConsumer() {
			if (demandFailureQueued.get()) {
				// Unregistering would discard the queued failure with a warning, so its delivery unregisters instead
				return;
			}
			var consumer = responseConsumer;
			if (consumer != null && consumer.isRegistered()) {
				consumer.unregister().subscribe(() -> {
				}, ignored -> {
				});
			}
		}
	}

	public T getInstance() {
		return instance;
	}
}
