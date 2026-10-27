package it.cavallium.vertx.rpcservice.service;

import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import it.cavallium.vertx.rpcservice.ServiceClass;
import it.cavallium.vertx.rpcservice.ServiceMethod;
import java.util.List;

@ServiceClass
public interface MathService {

	@ServiceMethod
	Single<Boolean> calculateNot(boolean a);

	@ServiceMethod
	Single<Boolean> calculateAnd(boolean a, boolean b);

	@ServiceMethod
	Single<Boolean> calculateOr(boolean a, boolean b);

	@ServiceMethod
	Completable calculateCompletable();

	@ServiceMethod
	Single<Boolean[]> calculateMergeToArray(boolean a, boolean b);

	@ServiceMethod
	Single<List<Boolean>> calculateMergeToList(boolean a, boolean b);

	@ServiceMethod
	Single<Boolean> calculateListOr(List<Boolean> input);

	@ServiceMethod
	Single<Boolean> calculateArrayOr(Boolean[] input);

	@ServiceMethod
	Maybe<Boolean> calculateMaybe(boolean shouldReturn);

	@ServiceMethod
	Single<ComputedBooleanOperation> calculateCustomRecordOr(BooleanOperation op);

	@ServiceMethod
	Single<Boolean> failWithNestedThrowable();

	@ServiceMethod
	Flowable<Integer> calculateRange(int start, int count);

	@ServiceMethod
	Flowable<Integer> calculateBackpressuredRange(int count);

	@ServiceMethod
	Flowable<Integer> calculateTrackedWindowRange(int count);

	@ServiceMethod
	Flowable<Integer> calculateEmptyFlowable();

	@ServiceMethod
	Flowable<Integer> failWithNestedThrowableFlowable();

	@ServiceMethod
	Flowable<Integer> failFlowableAfterItems(int count);

	@ServiceMethod
	Flowable<Integer> calculateNeverFlowable();

	@ServiceMethod
	Flowable<byte[]> calculateBytesFlowable(byte[] input);

	@ServiceMethod(firstSignalTimeoutMillis = 800, idleTimeoutMillis = 300)
	Flowable<Integer> timedRange(int count, int firstDelayMillis, int gapMillis);

	@ServiceMethod(idleTimeoutMillis = 300)
	Flowable<Integer> timedStall(int count);

	@ServiceMethod(streamTimeoutMillis = 300)
	Flowable<Integer> timedForever(int gapMillis);

	@ServiceMethod(idleTimeoutMillis = 300)
	Flowable<Integer> timedSlowOpen(int openDelayMillis);

	@ServiceMethod(timeout = 1)
	Flowable<Integer> slowSynchronousItem(int delayMillis);

	@ServiceMethod(timeout = 1)
	Single<Integer> neverSingle();

	@ServiceMethod(timeout = 1)
	Completable neverCompletable();

	record BooleanOperation(boolean a, Boolean b) {}

	record ComputedBooleanOperation(BooleanOperation input, boolean result) {}

	default String test() {
		return "true";
	}
}
