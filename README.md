# Vert.x RPC Services

A tiny, zero‑boilerplate RPC library on top of the Vert.x Event Bus. Define a Java interface, annotate its methods, and get a fully asynchronous, type‑aware RPC between verticles (local or clustered) using RxJava 3 types.

With this simple library, you can implement very complex and performant async RPC flows with very little complexity.

## Overview

- Stack: Java 21, Vert.x 5, RxJava 3, Maven
- Module type: Library (JAR, Java module `vertx.rpc.services`)
- Transport: Vert.x Event Bus (local or cluster; `localOnly` supported)
- Programming model: Annotated interfaces + RxJava return types (`Single<T>`, `Maybe<T>`, `Completable`, `Flowable<T>`)
- Addressing: `t_service_{InterfaceSimpleName}#methodName` (see [Addressing Scheme](#addressing-scheme))

What you write:
- A service interface annotated with `@ServiceClass` and methods annotated with `@ServiceMethod` returning Rx types
- A service implementation class

What this library generates for you at runtime:
- A server that registers consumers for your service methods and handles invocation, conversion and reply
- A client proxy that maps interface calls to Event Bus requests and decodes responses to your declared types

## Requirements

- JDK 21+
- Apache Maven 3.9+

## Installation

This project is built with Maven and publishes releases to the custom repositories defined in the POM.

Maven coordinates:

```
<dependency>
  <groupId>it.cavallium</groupId>
  <artifactId>vertx-rpc-services</artifactId>
  <version>1.0.45</version>
</dependency>
```

## Quick Start

1) Define your service interface

```java
import io.reactivex.rxjava3.core.*;
import it.cavallium.vertx.rpcservice.*;

@ServiceClass
public interface MathService {
  @ServiceMethod
  Single<Integer> sum(int a, int b);

  @ServiceMethod
  Maybe<String> findPrimeName(int n);

  @ServiceMethod
  Completable warmup();

  @ServiceMethod
  Flowable<Integer> streamRange(int start, int count);
}
```

2) Implement it

```java
public class MathServiceImpl implements MathService {
  public Single<Integer> sum(int a, int b) { return Single.just(a + b); }
  public Maybe<String> findPrimeName(int n) { return Maybe.empty(); }
  public Completable warmup() { return Completable.complete(); }
  public Flowable<Integer> streamRange(int start, int count) { return Flowable.range(start, count); }
}
```

3) Expose the service (server side)

```java
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceServer;

Vertx vertx = Vertx.vertx();
MathService impl = new MathServiceImpl();
boolean localOnly = false; // true to restrict to local event bus

// Registers one consumer per @ServiceMethod
ServiceServer<MathService> server = new ServiceServer<>(
    vertx,
    impl,
    MathService.class,
    localOnly
);
```

4) Consume the service (client side)

```java
import io.vertx.rxjava3.core.Vertx;
import it.cavallium.vertx.rpcservice.ServiceClient;

Vertx vertx = Vertx.vertx();
boolean localOnly = false;

ServiceClient<MathService> clientFactory = new ServiceClient<>(vertx, MathService.class, localOnly);
MathService client = clientFactory.getInstance();

client.sum(2, 3).subscribe(result -> {
  System.out.println("sum = " + result);
});
```

That’s it. The library registers its message codecs, encodes arguments and results as JSON on a clustered Vert.x and decodes them with the types your interface declares (see [Serialization](#serialization)), and wires the async flow end‑to‑end.

## Service Definitions

- The service type must be an interface annotated with `@ServiceClass`. `ServiceClient`, `ServiceServer` and
  `ServiceServer.eventBusAddresses` all reject anything else with an `IllegalArgumentException`, and they all see the
  same remote methods:
  - every public method of the interface annotated with `@ServiceMethod`, including inherited ones and default
    ones (an annotated default method is called remotely; its body is only used if the implementation keeps it);
  - method names must be unique: overloads are not supported, since the address is derived from the name alone;
  - static methods cannot be annotated.
- On the client proxy, default methods without `@ServiceMethod` run locally and their exceptions propagate as they
  are; other methods without it throw `UnsupportedOperationException`. `equals`/`hashCode` are identity-based.
- A service method must not return `null`; it fails the call with a message saying so.
- `@ServiceMethod` members:
  - `timeout` (seconds, at least 1, default 30; client and server reject smaller values): for `Single`, `Maybe` and
    `Completable` the maximum time to the result; for `Flowable` the maximum time of each stream protocol exchange
    (see [Timeouts](#timeouts))
  - `Flowable`-only `firstSignalTimeoutMillis`, `idleTimeoutMillis` and `streamTimeoutMillis` (see
    [Timeouts](#timeouts))
- Supported return types:
  - `Single<T>`: exactly one value
  - `Maybe<T>`: zero or one value
  - `Completable`: no value, success/failure only
  - `Flowable<T>`: zero or more values with client-driven backpressure, cancellation, completion and error propagation

## Timeouts

`timeout` bounds a unary call from subscription to result; the service applies the same limit to the `Single`,
`Maybe` or `Completable` its method returned and disposes it when exceeded. For a `Flowable` it only bounds each
exchange of the stream protocol (opening the stream, every demand or cancellation message), so by default a stream can
run and stay silent forever. Three `Flowable`-only members of `@ServiceMethod` bound the stream itself (milliseconds, `0` disables):

- `firstSignalTimeoutMillis`: maximum wait for the first `onNext`, `onComplete` or `onError` while items are
  requested; `0` uses `idleTimeoutMillis`
- `idleTimeoutMillis`: maximum time between two signals while items are requested
- `streamTimeoutMillis`: maximum time from subscription to completion or error, regardless of demand

```java
@ServiceMethod(firstSignalTimeoutMillis = 5_000, idleTimeoutMillis = 1_000, streamTimeoutMillis = 60_000)
Flowable<Price> prices(String symbol);
```

- Time during which the subscriber requested nothing (backpressure) is never counted by the first-signal and idle
  timeouts. While paused this way the clock still wakes up once per limit to recheck, which is cheap; limits of a
  second or more are recommended.
- On the client, the first-signal and idle timeouts never count the time the subscriber spends inside `onNext`, and
  no timeout fires while `onNext` is running, also when it suspends a virtual thread (for example with
  `Future.await()`); `streamTimeoutMillis` counts that time like any other, but fires only once `onNext` returns.
  The service measures how long its source stays silent while the client's demand is outstanding, regardless of how
  fast the subscriber consumes.
- Exceeding a timeout fails the subscriber with `ServiceTimeoutException` (failure code `504`, `getKind()` is
  `FIRST_SIGNAL`, `IDLE` or `STREAM`) and cancels the remote stream.
- Client and service both enforce the timeouts, each reading the annotation of its own copy of the interface, so a
  stalled stream is also released on the service side.
- A client that disappears after receiving everything it requested is only reclaimed by `streamTimeoutMillis`, since
  the other two timeouts do not run without demand.
- The service batches the items that a source emits synchronously inside a single `request(n)`: after the first
  one it sends them every 128 items and when that call returns. A slow synchronous producer can therefore look
  silent to the client; make slow sources asynchronous, or size the timeouts accordingly.

## Serialization

- A client and a service on the same node share values: arguments, results and stream items are handed over by
  reference, so they must not be mutated afterwards.
- Between nodes every argument, result and stream item is encoded as JSON with Vert.x's Jackson mapper
  (`DatabindCodec.mapper()`) and decoded by the receiver with the generic type its copy of the interface declares,
  for example `List<Price>`, `Map<String, Long>`, `Boolean[]`, `short`, `Set<UUID>` or a generic record.
- On a clustered Vert.x instance (without `localOnly`) the library encodes every value before sending it, also when
  the receiver turns out to be on the same node, so that a value that cannot be encoded fails the call or the stream
  (see [Failures](#failures)) instead of being dropped by the event bus, which would leave the caller waiting for its
  timeout. A receiver on the same node still gets the original object, not a decoded copy.
- Values that cross nodes therefore need to be encodable and decodable by Jackson (on a clustered instance every
  value must at least be encodable): records, enums, collections, arrays, `BigDecimal` (exactly),
  `JsonObject`/`JsonArray`, `Instant` and `byte[]` work out of the box; `Optional` and other `java.time` types need
  the matching Jackson module (`jackson-datatype-jdk8`, `jackson-datatype-jsr310`) registered on
  `DatabindCodec.mapper()`. A parameter or result declared as `Object` receives `JsonObject`, `JsonArray`, `String`,
  numbers or booleans; nested elements declared as `Object` (in a `List<Object>`, say) receive Jackson's `Map` and
  `List`.
- Configure the mapper the same way on every node: each node decodes with its own configuration.
- A root `byte[]` (an argument, a result or a stream item) is sent as a base64 string in the standard alphabet and
  accepted in either the standard or the URL-safe alphabet. A root `Instant` is accepted both as an ISO-8601 string
  (Vert.x's default) and as a number of epoch seconds, possibly with a fraction (what `jackson-datatype-jsr310`
  writes by default); a mapper configured to write epoch milliseconds is not supported.

## Failures

Calls fail with a `RemoteServiceException` (a `RuntimeException`), whose message starts with
`Remote service error (code N): ` followed by the remote failure:

- The service method failed (an error signal, or an exception thrown while calling it): code `500`,
  `getFailureType()` is `null`, and the message continues with the full remote stack trace, causes and suppressed
  exceptions included. There is no cause, so a service that forwards the failure sends the trace on only once.
- The event bus failed the call: code `-1`, `getFailureType()` is `TIMEOUT`, `NO_HANDLERS` (no service registered
  at the address) or `ERROR`, and the cause is Vert.x's `ReplyException`. A unary call that exceeded `timeout` is
  always this `TIMEOUT`, whether the client or the service gave up first; a `TimeoutException` of the service method
  itself is a code `500` failure like any other.
- The library rejected the call: `400` (arguments that do not match the service's copy of the interface, invalid
  stream demand), `410` (stream already closed).
- A closing service fails a `Flowable` with `ServiceUnavailableException` (a `RemoteServiceException`, code `503`):
  it rejected a new `Flowable` call, or its shutdown aborted a `Flowable` it was serving (a client that had not
  registered for its stream yet gets the error with its registration, which the shutdown waits up to two seconds
  for; a later registration fails with `NO_HANDLERS`, or in a cluster can time out like the unary calls below). The
  service method did not fail, so a retry, against the restarted or another node, is as safe as the call is. Unary
  calls are still served until the consumers are unregistered, then fail with `NO_HANDLERS`. In a cluster, a call
  that a client node still routes to the service after its consumers are gone is dropped by Vert.x without a reply,
  so it fails with `TIMEOUT` once `timeout` has passed, although the method did not run; a `TIMEOUT` alone does not
  show that, so it is not safe to retry in general. A call of any kind that reaches a method consumer while it
  unregisters, or that has too many requests queued, gets `ServiceUnavailableException`, since the method never ran.
- A stream timeout fails a `Flowable` with `ServiceTimeoutException` (a `RemoteServiceException`, code `504`).
- An argument that cannot be encoded fails the call on the client with Vert.x's `EncodeException`; a result or
  stream item that cannot be encoded fails it with code `500` and the encoder's stack trace.

`Flowable` failures reach `onError`, serialized with `onNext`, and cancel the remote stream.

## Closing

- `ServiceServer.rxClose()` (or Vert.x-style `close(Completable)`) unregisters the method consumers, then fails the
  streams still open with `Flowable stream closed by service shutdown`. It does its work when subscribed.
- The deprecated blocking `close()` throws `IllegalStateException` on any Vert.x context, where it could deadlock.
- In a cluster, consumers are registered asynchronously: a call from another node right after constructing the
  server can fail with `NO_HANDLERS`.

## Addressing Scheme

Event Bus addresses are derived from the interface simple name and method name:

```
t_service_{InterfaceSimpleName}#methodName
```

`ServiceServer.eventBusAddresses(serviceInterface)` returns them. They are a compatibility contract between nodes:
renaming an interface or a method changes its address, while two copies of an interface with the same simple name
(even in different packages) talk to each other. Streams use per-call addresses of the form `r.<id>.<n>` (client
side) and `c.<id>.<n>` (service side).

## Configuration and Environment

- Event Bus locality: constructors take `localOnly` to restrict communication to the local event bus if desired.
- Cluster/transport configuration is provided by Vert.x itself; configure Vert.x clustering as usual if you need a distributed bus.

No environment variables are required by this library itself.

## Build, Test, and Run

Common Maven commands:

```
mvn -v                 # show Maven info
mvn clean              # clean build outputs
mvn test               # run unit tests (JUnit 5)
mvn package            # build JAR
mvn install            # install to local repository
mvn -Pbenchmark verify # run JMH benchmarks
```

Pass `-Drevision=<version>` to build a release: the version is written into the installed and deployed POM.

Tests use JUnit Jupiter (5.x). Besides single-instance tests, they encode every message as a cluster hop would, and
start a two-node Hazelcast cluster inside the test JVM, bound to free ports of `127.0.0.1`.

Benchmarks use JMH and are kept behind the `benchmark` Maven profile so normal test runs stay fast.
The default profile runs the RPC benchmark suite with one fork, three warmup iterations, five measurement iterations and the JMH GC profiler.
The benchmark suite includes throughput, average-latency, sample-latency and direct in-process baseline measurements.
JMH reports allocation rate and bytes/op via `-prof gc`; use those numbers as regression guardrails, not as mathematical proof of optimality.
For quick smoke checks, override the profile properties, for example:

```
mvn -Pbenchmark -DskipTests \
  -Djmh.includes=it.cavallium.vertx.rpcservice.service.ServiceRpcBenchmark.flowableRpcRangeSumThroughput \
  -Djmh.warmupIterations=1 -Djmh.measurementIterations=1 \
  -Djmh.warmupTime=100ms -Djmh.measurementTime=100ms \
  verify
```

## Project Structure

```
src/main/java/it/cavallium/vertx/rpcservice/
  ServiceClass.java               # Annotation for service interfaces
  ServiceMethod.java              # Annotation for RPC methods (timeouts)
  ServiceClient.java              # Builds the client proxy, including the remote Flowable subscription
  ServiceServer.java              # Registers event-bus consumers and dispatches to the implementation
  RemoteServiceException.java     # Failure of a remote call
  ServiceTimeoutException.java    # Stream timeout failure
  ServiceUnavailableException.java # The service could not take the call (503)
  RxCloseable.java                # Rx-friendly Closeable implemented by ServiceServer
  StreamTimeouts.java             # Flowable first-signal, idle and stream timeouts
  ReturnArity.java                # Supported return types
  ServiceUtils.java               # Method selection, addresses, codec registration, JSON encoding and decoding
  ServiceMethodRequest.java       # Request message and codec
  ServiceMethodReturnValue.java   # Reply message and codec
  ServiceStreamControl.java       # Flowable demand/cancellation message and codec
  ServiceStreamMessage.java       # Flowable item/terminal message and codec

src/test/java/it/cavallium/vertx/rpcservice/
  WireCodecs.java                 # Test helper: makes a local event bus encode messages like a cluster hop
  WireCodecTest.java              # Codec tests
  WireTypesTest.java              # Typed decoding tests
  ClusterTest.java                # Two-node Hazelcast cluster tests
  ServiceUnavailableTest.java     # Closing-service 503 tests
  StreamDemandFailureTest.java    # A demand nobody answers fails the stream
  UnaryTimeoutTest.java           # A unary timeout looks the same whichever side fires first
  service/                        # Example MathService and the client, server and Flowable tests; JMH benchmark
```

## Scripts and Entry Points

This is a library and does not provide a runnable main entry point. Use it from your Vert.x application by constructing `ServiceServer` and `ServiceClient` as shown above.
