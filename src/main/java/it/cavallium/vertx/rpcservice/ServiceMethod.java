package it.cavallium.vertx.rpcservice;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ServiceMethod {
    /**
     * Request timeout, in seconds; must be at least 1.
     * <p>For {@code Single}, {@code Maybe} and {@code Completable} methods: the maximum time from subscription to the result.
     * The service disposes the method's result after the same time.
     * <p>For {@code Flowable} methods: the maximum time of each exchange of the stream protocol (opening the stream,
     * every demand or cancellation message) and the time the service waits for the client to attach to a freshly
     * opened stream. It does not limit how long a stream runs or stays silent; see
     * {@link #firstSignalTimeoutMillis()}, {@link #idleTimeoutMillis()} and {@link #streamTimeoutMillis()}.
     */
    int timeout() default 30;

    /**
     * {@code Flowable} only: maximum time, in milliseconds, to wait for the first signal ({@code onNext},
     * {@code onComplete} or {@code onError}) while the subscriber has outstanding demand. The clock starts when the
     * subscriber first requests items and does not run while every requested item has been delivered.
     * {@code 0} (default) uses {@link #idleTimeoutMillis()}.
     */
    long firstSignalTimeoutMillis() default 0;

    /**
     * {@code Flowable} only: maximum time, in milliseconds, between two signals while the subscriber has outstanding
     * demand. Time during which the subscriber requested nothing (backpressure) is never counted. {@code 0} (default)
     * disables it.
     */
    long idleTimeoutMillis() default 0;

    /**
     * {@code Flowable} only: maximum time, in milliseconds, from subscription to completion or error, regardless of
     * demand. {@code 0} (default) disables it.
     * <p>Exceeding any stream timeout fails the subscriber with {@link ServiceTimeoutException} and cancels the remote
     * stream. Client and service both enforce them, each reading this annotation from the shared interface.
     */
    long streamTimeoutMillis() default 0;
}
