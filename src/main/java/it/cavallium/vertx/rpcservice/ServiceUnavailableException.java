package it.cavallium.vertx.rpcservice;

/**
 * The service could not take the call: it rejected a new {@code Flowable} call while closing, its shutdown aborted a
 * {@code Flowable} it was serving, or a call of any kind reached a method consumer that was unregistering or had too
 * many requests queued. Nothing failed in the service method itself, so retrying, typically against another or the
 * restarted node, is safe whenever the call is. Unary calls are still served while the service closes; once its
 * consumers are unregistered they fail with {@code NO_HANDLERS}, like any call to a missing service, or in a cluster,
 * if the client's node still routes to this one, with {@code TIMEOUT} when the call's timeout passes.
 */
public class ServiceUnavailableException extends RemoteServiceException {

	public static final int FAILURE_CODE = 503;

	public ServiceUnavailableException(String remoteMessage) {
		super(FAILURE_CODE, remoteMessage);
	}
}
