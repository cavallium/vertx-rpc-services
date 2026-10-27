package it.cavallium.vertx.rpcservice;

import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import org.jetbrains.annotations.Nullable;

/**
 * Exception that wraps a remote service error, preserving the remote stacktrace information.
 * <p>The message is {@code Remote service error (code N): } followed by the remote failure, which for a failed service
 * method is its full stack trace.
 */
public class RemoteServiceException extends RuntimeException {

	private final int failureCode;
	private final @Nullable ReplyFailure failureType;

	public RemoteServiceException(int failureCode, String remoteMessage, String remoteStackTrace) {
		super(buildMessage(failureCode, remoteMessage, remoteStackTrace));
		this.failureCode = failureCode;
		this.failureType = null;
	}

	protected RemoteServiceException(int failureCode, String message) {
		super(message);
		this.failureCode = failureCode;
		this.failureType = null;
	}

	/**
	 * Maps a failed event bus request. When the event bus failed it, the {@link ReplyException} is kept as the cause;
	 * when the service failed it, there is no cause: the exception would only repeat the remote stack trace, which
	 * would then double at every service that forwards the failure.
	 */
	public RemoteServiceException(ReplyException replyException) {
		super(buildMessage(replyException.failureCode(), replyException.getMessage(), null),
			replyException.failureType() == ReplyFailure.RECIPIENT_FAILURE ? null : replyException);
		this.failureCode = replyException.failureCode();
		var type = replyException.failureType();
		this.failureType = type == ReplyFailure.RECIPIENT_FAILURE ? null : type;
	}

	private static String buildMessage(int failureCode, String remoteMessage, String remoteStackTrace) {
		var sb = new StringBuilder();
		sb.append("Remote service error (code ").append(failureCode).append("): ").append(remoteMessage);
		if (remoteStackTrace != null && !remoteStackTrace.isEmpty()) {
			sb.append("\nRemote stacktrace:\n").append(remoteStackTrace);
		}
		return sb.toString();
	}

	/**
	 * The code the call failed with:
	 * <ul>
	 *   <li>{@code 500}: the service method failed, or its result could not be encoded</li>
	 *   <li>{@code 400}: the service rejected the arguments or the stream demand</li>
	 *   <li>{@code 410}: the stream was already closed</li>
	 *   <li>{@code 503}: the service is closing</li>
	 *   <li>{@code 504}: a stream timeout, see {@link ServiceTimeoutException}</li>
	 *   <li>{@code -1}: the event bus failed the call, see {@link #getFailureType()}</li>
	 * </ul>
	 */
	public int getFailureCode() {
		return failureCode;
	}

	/**
	 * How the event bus failed the call: {@link ReplyFailure#TIMEOUT}, {@link ReplyFailure#NO_HANDLERS} (no service
	 * registered at the address) or {@link ReplyFailure#ERROR}; {@code null} when the remote service itself failed it.
	 */
	public @Nullable ReplyFailure getFailureType() {
		return failureType;
	}
}
