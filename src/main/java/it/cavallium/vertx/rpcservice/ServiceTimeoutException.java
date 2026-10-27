package it.cavallium.vertx.rpcservice;

import java.util.Objects;

/**
 * Signalled to a remote {@code Flowable}'s subscriber when a stream timeout of its {@link ServiceMethod} was exceeded.
 * The remote stream is being cancelled. Detected by the client or the service; same exception either way.
 */
public class ServiceTimeoutException extends RemoteServiceException {

	public static final int FAILURE_CODE = 504;

	public enum Kind {
		FIRST_SIGNAL,
		IDLE,
		STREAM
	}

	private final Kind kind;

	public ServiceTimeoutException(Kind kind, String message) {
		super(FAILURE_CODE, message);
		this.kind = Objects.requireNonNull(kind);
	}

	public Kind getKind() {
		return kind;
	}
}
