package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Single;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceMethod;

/**
 * Defined again by a child class loader in {@link ServiceDefinitionValidationTest}.
 */
@ServiceClass
public interface ChildLoaderService {

	@ServiceMethod
	Single<String> value();
}
