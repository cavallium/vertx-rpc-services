package it.cavallium.vertx.rpcservice;

import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.lang.reflect.Method;

enum ReturnArity {
	COMPLETABLE,
	FLOWABLE,
	MAYBE,
	SINGLE;

	static ReturnArity of(Method method) {
		var returnType = method.getReturnType();
		if (returnType == Completable.class) {
			return COMPLETABLE;
		} else if (returnType == Flowable.class) {
			return FLOWABLE;
		} else if (returnType == Maybe.class) {
			return MAYBE;
		} else if (returnType == Single.class) {
			return SINGLE;
		}
		throw new UnsupportedOperationException("Method return type is not valid for method \"" + method
			+ "\", it should be Single<?>, Maybe<?>, Flowable<?>, or Completable");
	}
}
